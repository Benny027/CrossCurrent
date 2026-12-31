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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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

    /** What a world starts with. The rest of its files is only for the storage. */
    private static final List<String> WORLD_SETTINGS = List.of(
            "level.dat",
            "dimensions/minecraft/overworld/data/minecraft/world_gen_settings.dat",
            "dimensions/minecraft/overworld/data/minecraft/game_rules.dat",
            "dimensions/minecraft/overworld/data/minecraft/world_clocks.dat",
            "dimensions/minecraft/overworld/data/minecraft/weather.dat",
            "dimensions/minecraft/overworld/data/minecraft/world_border.dat",
            "dimensions/minecraft/overworld/data/paper/level_overrides.dat",
            "dimensions/minecraft/overworld/data/paper/metadata.dat");
    /** Not uid.dat, because then Paper thinks that it's an older world, and converts it. */
    private static final String WORLD_ID = "crosscurrent.id";

    private final String name;
    private final Address at;
    private final ClusterKey key;
    private final Path world;
    private final Journal journal;
    private final Players players;
    private final Set<Link> links = ConcurrentHashMap.newKeySet();
    /** Who may still save, and where: a lease without the parts that newer ones have taken over. */
    private record Open(String worker, List<Region> land) {}

    /** The leases that were opened and not sealed since this program started. */
    private final Map<Long, Open> open = new ConcurrentHashMap<>();
    private final Map<String, Long> goneSince = new ConcurrentHashMap<>();
    /** Reading and player files. More than one, so a slow read doesn't hold up the others. */
    private final ScheduledExecutorService disk = Executors.newScheduledThreadPool(8, task -> {
        Thread thread = new Thread(task, "disk");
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
            players.writeFiles();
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
            case Message.LoadWorld w -> onDisk(() -> new Message.World(worldSettings(), worldId()));
            case Message.LoadPlayer l -> onDisk(() -> players.load(l.player()));
            case Message.ClaimPlayer c -> CompletableFuture.completedFuture(new Message.Claimed(players.claim(c.player())));
            case Message.SavePlayer s -> players.save(s.player(), s.turn(), s.spot(), s.data()).thenApply(Message.Answer::new);
            default -> Link.Handler.super.asked(link, question);
        };
    }

    /** Some of them only exist once something was changed. */
    private List<Message.WorldFile> worldSettings() throws IOException {
        List<Message.WorldFile> files = new ArrayList<>();
        for (String path : WORLD_SETTINGS) {
            Path file = world.resolve(path);
            if (Files.exists(file)) files.add(new Message.WorldFile(path, Files.readAllBytes(file)));
        }
        return files;
    }

    private synchronized UUID worldId() throws IOException {
        Path file = world.resolve(WORLD_ID);
        if (!Files.exists(file)) Disk.replace(file, ByteBuffer.wrap(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
        return UUID.fromString(Files.readString(file).strip());
    }

    @Override
    public void closed(Link link) {
        links.remove(link);
        goneSince.put(link.other().name(), System.nanoTime());
    }

    /** False if everyone who had this region is gone, so there's nothing to wait for. */
    private boolean canStillSave(Region region) {
        List<Open> old = open.values().stream().filter(o -> o.land.stream().anyMatch(r -> r.overlaps(region))).toList();
        return old.isEmpty() || old.stream().anyMatch(o -> links.stream().anyMatch(link -> link.other().name().equals(o.worker))
                || System.nanoTime() - goneSince.getOrDefault(o.worker, 0L) < GONE_NANOS);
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
                    open.replaceAll((version, old) -> new Open(old.worker, old.land.stream().flatMap(r -> r.without(o.lease().region()).stream()).toList()));
                    open.values().removeIf(old -> old.land.isEmpty());
                    open.put(o.lease().version(), new Open(o.lease().worker(), List.of(o.lease().region())));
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
        CompletableFuture<Message> done = new CompletableFuture<>();
        disk.execute(() -> {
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
        try {
            players.close();
        } finally {
            journal.close();
        }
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
