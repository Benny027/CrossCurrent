package dev.crosscurrent.gateway;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** What the gateway knows about the other machines: who's there, and who runs which land. */
final class Cluster implements Link.Handler, Closeable {
    private final String name;
    private final ClusterKey key;
    private final Refusals refusals = new Refusals(System.out::println);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("timer").factory());
    private final Map<UUID, Player> players = new ConcurrentHashMap<>();
    /** Connections to the workers. */
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    /** Only for the master's thread. */
    private final Map<String, Closeable> connecting = new ConcurrentHashMap<>();
    private final Set<String> wanted = ConcurrentHashMap.newKeySet();
    private final Closeable masterConnection;
    private final Closeable storageConnection;
    private volatile Link master;
    private volatile Link storage;
    private volatile Message.RoutingMap map = new Message.RoutingMap(0, List.of(), List.of());
    private volatile boolean closed;

    Cluster(String name, Address masterAddress, Address storageAddress, ClusterKey key) {
        this.name = name;
        this.key = key;
        masterConnection = Links.keepConnected(masterAddress, key, this::me, this, link -> {
            master = link;
            map = new Message.RoutingMap(0, map.leases(), map.workers()); // A new master may count from 0 again.
        }, () -> !closed);
        storageConnection = Links.keepConnected(storageAddress, key, this::me, (link, message) -> {}, link -> storage = link, () -> !closed);
        timer.scheduleWithFixedDelay(this::report, 1, 1, TimeUnit.SECONDS);
    }

    private Message.Hello me() {
        return Links.me("gateway", name);
    }

    private void report() {
        Link to = master;
        if (to == null || !to.isOpen()) return;
        // An error here would stop the timer.
        long bytes = to.bytes() + links.values().stream().mapToLong(Link::bytes).sum();
        to.ask(new Message.Renew(List.of(), Vitals.of(0, 0, bytes, players.values().stream().map(Player::online).toList(), List.of())));
    }

    @Override
    public void close() throws IOException {
        closed = true;
        timer.shutdownNow();
        masterConnection.close();
        storageConnection.close();
        for (Closeable c : connecting.values()) c.close();
    }

    // ---- For the players ----

    void later(long millis, Runnable task) {
        if (!closed) timer.schedule(() -> Thread.ofVirtual().start(task), millis, TimeUnit.MILLISECONDS);
    }

    int online() {
        return players.size();
    }

    /** Joining twice means that the first one has to go. */
    void joined(UUID id, Player player) throws InterruptedException {
        Player old = players.put(id, player);
        if (old == null) return;
        old.kick("You logged in from another location");
        Thread.sleep(500); // Its worker still has to save it.
    }

    void left(UUID id, Player player) {
        if (!players.remove(id, player)) return;
        // The player's worker takes them off its list, but someone who's just moving away from there could miss that.
        later(2_000, () -> {
            if (!players.containsKey(id)) players.values().forEach(p -> p.takeOffList(id));
        });
    }

    /** Where the player was, when they were saved last. */
    Optional<Message.Spot> lastSpot(UUID id) throws IOException {
        Link from = storage;
        if (from == null) throw new IOException("Not connected to storage");
        try {
            Message.PlayerData data = (Message.PlayerData) from.ask(new Message.LoadPlayer(id)).get(5, TimeUnit.SECONDS);
            return data.found() ? Optional.of(data.spot()) : Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (Exception e) {
            throw new IOException("Storage doesn't answer", e);
        }
    }

    Optional<Message.Worker> worker(String name) {
        return map.workers().stream().filter(w -> w.name().equals(name)).findFirst();
    }

    /** Closer than this, in chunks, two players probably get the same land. */
    private static final int TOGETHER = 12;

    /**
     * Who runs this place, or land close to it. If nobody does, the master makes a region there once the player is
     * somewhere. So that's with whoever has a player close by, or else the worker with the fewest players.
     */
    Optional<Message.Worker> workerAt(double x, double z, Player who) {
        ChunkPos chunk = new ChunkPos(Dimension.OVERWORLD, (int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
        Message.RoutingMap now = map;
        Optional<String> nearest = now.leases().stream().filter(l -> isUp(l.worker()) && distance(l.region(), chunk) <= TOGETHER * TOGETHER)
                .min(Comparator.comparingLong((Lease l) -> distance(l.region(), chunk))).map(Lease::worker);
        if (nearest.isPresent()) return nearest.flatMap(this::worker);
        Map<String, Integer> counts = new HashMap<>();
        Player friend = null;
        for (Player p : players.values()) {
            String on = p == who ? null : p.worker();
            if (on == null || !isUp(on)) continue;
            counts.merge(on, 1, Integer::sum);
            if (p.distance(x, z) <= TOGETHER * 16 && (friend == null || p.distance(x, z) < friend.distance(x, z))) friend = p;
        }
        String with = friend == null ? null : friend.worker();
        if (with != null) return worker(with);
        return now.workers().stream().filter(w -> isUp(w.name())).min(Comparator.comparingInt((Message.Worker w) -> counts.getOrDefault(w.name(), 0)).thenComparing(Message.Worker::name));
    }

    private static long distance(Region r, ChunkPos c) {
        long x = Math.max(0, Math.max((long) r.minX() - c.x(), (long) c.x() - r.maxX()));
        long z = Math.max(0, Math.max((long) r.minZ() - c.z(), (long) c.z() - r.maxZ()));
        return x * x + z * z;
    }

    private boolean isUp(String worker) {
        Link link = links.get(worker);
        return link != null && link.isOpen();
    }

    void send(String worker, Message message) {
        Link link = links.get(worker);
        if (link != null) link.send(message);
    }

    // ---- From the other machines ----

    @Override
    public void message(Link link, Message message) {
        String from = link.other().name();
        switch (message) {
            case Message.RoutingMap m -> map(m);
            case Message.Refused r -> refusals.add("the master", "says: " + r.why());
            // These can take a while, and this thread has other messages to read.
            case Message.Move m -> withPlayer(m.player(), p -> p.move(from, m.worker()));
            case Message.MoveFailed m -> withPlayer(m.player(), p -> p.staysAt(from));
            default -> System.err.println("Unexpected " + message.getClass().getSimpleName() + " from " + from);
        }
    }

    private void withPlayer(UUID id, java.util.function.Consumer<Player> task) {
        Player p = players.get(id);
        if (p != null) Thread.ofVirtual().start(() -> task.accept(p));
    }

    @Override
    public void closed(Link link) {
        String worker = link.other().name();
        if (closed || !links.remove(worker, link)) return;
        System.out.println("Lost the connection to " + worker);
        // If it only froze, the players' own connections would stay open and nothing would ever arrive.
        Thread.ofVirtual().start(() -> players.values().forEach(p -> p.lostWorker(worker)));
    }

    private synchronized void map(Message.RoutingMap m) {
        if (m.number() <= map.number()) return;
        map = m;
        Set<String> now = new HashSet<>();
        for (Message.Worker w : m.workers()) {
            now.add(w.name());
            if (connecting.containsKey(w.name())) continue;
            wanted.add(w.name());
            connecting.put(w.name(), Links.keepConnected(new Address(w.host(), w.port()), key, this::me, this, link -> {
                links.put(w.name(), link);
                System.out.println("Connected to " + w.name());
            }, () -> !closed && wanted.contains(w.name())));
        }
        for (String old : List.copyOf(connecting.keySet())) {
            // A master that just restarted hasn't heard from everyone yet.
            if (now.contains(old) || isUp(old)) continue;
            wanted.remove(old);
            try {
                connecting.remove(old).close();
            } catch (IOException e) {
                // It's gone anyway.
            }
        }
    }
}
