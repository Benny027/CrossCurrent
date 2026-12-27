package dev.crosscurrent.journal;

import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.protocol.Vitals;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.Refusals;
import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** The storage machine's program: lets workers use the journal over the network, and compacts it by itself. */
public final class JournalServer implements Link.Handler, Closeable {
    private static final long COMPACT_EVERY_SECONDS = 30;
    private static final long CHECK_SEAL_MILLIS = 5;
    private static final int LAST_SAVES_SECONDS = 30;
    /** Workers save every second. */
    private static final long ONE_MORE_SAVE_MILLIS = 2_000;
    /** Someone who's gone for this long has crashed, and isn't only connecting again. */
    private static final long GONE_NANOS = 1_000_000_000;

    private final String name;
    private final Address at;
    private final ClusterKey key;
    private final Path world;
    private final Journal journal;
    private final Players players;
    private final Set<Link> links = ConcurrentHashMap.newKeySet();
    /** The leases that were opened and not sealed since this program started. */
    private final Map<Long, Lease> open = new ConcurrentHashMap<>();
    private final Map<String, Long> goneSince = new ConcurrentHashMap<>();
    /** Reading and player files. More than one, so a slow read doesn't hold up the others. */
    private final ScheduledExecutorService disk = Executors.newScheduledThreadPool(8, task -> {
        Thread thread = new Thread(task, "disk");
        thread.setDaemon(true);
        return thread;
    });
    /** Only one, so the saves of a player stay in order. */
    private final ScheduledExecutorService playerFiles = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "players");
        thread.setDaemon(true);
        return thread;
    });
    private final ServerSocket listener;
    private volatile boolean closed;

    /** Server is a folder with a normal Paper world in it. */
    public JournalServer(Path folder, Path server, String name, Address at, ClusterKey key) throws IOException {
        this.name = name;
        this.at = at;
        this.key = key;
        world = server.resolve("world");
        journal = new Journal(folder, WorldFiles.paper(server, "world"));
        players = new Players(world, folder);
        Journal.Recovery r = journal.recovery();
        log("Opened the journal: " + r.savedChunks() + " saves waiting to be compacted" + (r.cutOff().isEmpty() ? "" : ", one unfinished save was cut off"));
        disk.scheduleWithFixedDelay(this::compact, COMPACT_EVERY_SECONDS, COMPACT_EVERY_SECONDS, TimeUnit.SECONDS);
        listener = Links.listen(at, key, () -> Links.me("storage", name, at, 0), this, links::add);
    }

    /** Which port it listens on. */
    public int port() {
        return listener.getLocalPort();
    }

    /** Moves all saves into the world files. */
    public void compact() {
        try {
            if (journal.waitingChunks() == 0) return;
            Journal.Compacted c = journal.compact();
            log("Compacted " + c.chunks() + " saves into " + c.worldFiles() + " world files");
        } catch (IOException | RuntimeException e) {
            if (!closed) log("Compacting failed, trying again later: " + e);
        }
    }

    @Override
    public void message(Link link, Message message) {
        log("Unexpected " + message.getClass().getSimpleName() + " from " + link.other().name());
    }

    @Override
    public CompletableFuture<? extends Message> asked(Link link, Message question) {
        return switch (question) {
            case Message.SaveChunks s -> {
                Map<ChunkKey, Optional<ChunkData>> chunks = new HashMap<>();
                for (Message.Piece p : s.pieces()) {
                    chunks.put(new ChunkKey(kind(p.kind()), p.chunk()), p.data().length == 0 ? Optional.empty() : Optional.of(new ChunkData(p.compression(), p.data())));
                }
                yield journal.save(s.version(), chunks).thenApply(Message.Answer::new);
            }
            case Message.LoadChunk l -> onDisk(() -> journal.load(new ChunkKey(kind(l.kind()), l.chunk()))
                    .map(d -> new Message.Loaded(true, d.compression(), d.bytes())).orElse(new Message.Loaded(false, (byte) 0, new byte[0])));
            case Message.OpenLease o -> {
                CompletableFuture<Message> done = new CompletableFuture<>();
                open(o, System.nanoTime() + o.waitMillis() * 1_000_000, link.other().name(), done);
                yield done;
            }
            case Message.Seal s -> journal.seal(s.version()).thenApply(done -> {
                open.remove(s.version());
                return new Message.Answer(true);
            });
            case Message.LoadWorld w -> onDisk(() -> new Message.World(Files.readAllBytes(world.resolve("level.dat")), worldId()));
            case Message.LoadPlayer l -> inOrder(() -> players.load(l.player()));
            case Message.ClaimPlayer c -> inOrder(() -> new Message.Claimed(players.claim(c.player())));
            case Message.SavePlayer s -> inOrder(() -> new Message.Answer(players.save(s.player(), s.turn(), s.spot(), s.data())));
            default -> Link.Handler.super.asked(link, question);
        };
    }

    /** Paper gives every world one. A world from somewhere else gets it here, in the same format. */
    private synchronized byte[] worldId() throws IOException {
        Path file = world.resolve("uid.dat");
        if (!Files.exists(file)) {
            UUID id = UUID.randomUUID();
            Disk.replace(file, ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).flip());
        }
        return Files.readAllBytes(file);
    }

    @Override
    public void closed(Link link) {
        links.remove(link);
        goneSince.put(link.other().name(), System.nanoTime());
    }

    /** False if everyone who had this region is gone, so there's nothing to wait for. */
    private boolean canStillSave(Region region) {
        List<Lease> old = open.values().stream().filter(l -> l.region().overlaps(region)).toList();
        return old.isEmpty() || old.stream().anyMatch(l -> links.stream().anyMatch(link -> link.other().name().equals(l.worker()))
                || System.nanoTime() - goneSince.getOrDefault(l.worker(), 0L) < GONE_NANOS);
    }

    /** Waits until the old owner has sealed the region, so its last saves are in. A crashed one never does. */
    private void open(Message.OpenLease o, long until, String worker, CompletableFuture<Message> done) {
        journal.isSealed(o.lease().region()).thenAccept(sealed -> {
            if (!sealed && System.nanoTime() < until && canStillSave(o.lease().region())) {
                disk.schedule(() -> open(o, until, worker, done), CHECK_SEAL_MILLIS, TimeUnit.MILLISECONDS);
                return;
            }
            journal.open(o.lease()).whenComplete((ok, error) -> {
                if (error != null) {
                    done.completeExceptionally(error);
                    return;
                }
                if (ok) {
                    open.values().removeIf(l -> o.lease().region().contains(l.region()));
                    open.put(o.lease().version(), o.lease());
                }
                done.complete(new Message.Answer(ok));
            });
        }).exceptionally(error -> {
            done.completeExceptionally(error);
            return null;
        });
    }

    private interface Work {
        Message run() throws IOException;
    }

    private CompletableFuture<Message> onDisk(Work work) {
        return on(disk, work);
    }

    private CompletableFuture<Message> inOrder(Work work) {
        return on(playerFiles, work);
    }

    private static CompletableFuture<Message> on(ScheduledExecutorService threads, Work work) {
        CompletableFuture<Message> done = new CompletableFuture<>();
        threads.execute(() -> {
            try {
                done.complete(work.run());
            } catch (IOException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    private static ChunkKey.Kind kind(Message.Kind kind) {
        return ChunkKey.Kind.valueOf(kind.name());
    }

    private static void log(String text) {
        System.out.println("[" + LocalTime.now().truncatedTo(ChronoUnit.SECONDS) + "] " + text);
    }

    @Override
    public void close() throws IOException {
        closed = true;
        listener.close();
        links.forEach(Link::close);
        disk.shutdown();
        playerFiles.shutdown();
        try {
            playerFiles.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        journal.close();
    }

    /** Tells the master how it's going, for the GUI. */
    public void reportTo(Address master) {
        Refusals refusals = new Refusals(JournalServer::log);
        Links.keepConnected(master, key, () -> Links.me("storage", name, at, 0), (link, message) -> {
            if (message instanceof Message.Refused r) refusals.add("the master", "says: " + r.why());
        }, this::report, () -> !closed);
    }

    /**
     * For when the program stops. If everything on this computer is turned off at once, its workers still have to save, so
     * it waits for them. Those on other computers go on without it, and connect again later. Then it moves everything into
     * the world folder, for backups and other tools.
     */
    public void finish() {
        try {
            List<String> here = connectedWorkers(true);
            if (!here.isEmpty()) log("Waiting for the last saves of " + String.join(" and ", here));
            for (int i = 0; i < LAST_SAVES_SECONDS * 10 && !connectedWorkers(true).isEmpty(); i++) Thread.sleep(100);
            if (!connectedWorkers(false).isEmpty()) Thread.sleep(ONE_MORE_SAVE_MILLIS);
            compact();
            close();
            log("Closed the journal");
        } catch (IOException e) {
            log("Closing failed: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<String> connectedWorkers(boolean here) {
        return links.stream().filter(l -> l.isHere() == here).map(Link::other).filter(o -> o.role().equals("worker")).map(Message.Hello::name).sorted().toList();
    }

    private void report(Link master) {
        disk.scheduleWithFixedDelay(() -> {
            if (!master.isOpen()) throw new IllegalStateException("Closed"); // Stops repeating it.
            master.ask(new Message.Renew(List.of(), Vitals.of(0, 0, links.stream().mapToLong(Link::bytes).sum(), List.of(), List.of())));
        }, 0, 1, TimeUnit.SECONDS);
    }
}
