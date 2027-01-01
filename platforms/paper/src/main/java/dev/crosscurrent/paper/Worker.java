package dev.crosscurrent.paper;

import dev.crosscurrent.core.Change;
import dev.crosscurrent.core.HeldLeases;
import dev.crosscurrent.core.LeaseSettings;
import dev.crosscurrent.core.SharedClock;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.protocol.Vitals;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.clock.WorldClocks;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/** Connects this server to the rest of the cluster, and passes everything on to Land, Mobs and People. */
final class Worker implements Link.Handler {
    private static final long STARTED = System.nanoTime();

    private record Later(long tick, Runnable task) {}

    private final JavaPlugin plugin;
    private final MinecraftServer server = MinecraftServer.getServer();
    private final String name;
    private final WorkerSettings settings;
    private final ClusterKey key;
    private final Store store = new Store();
    private final ExecutorService background = Executors.newFixedThreadPool(4, task -> {
        Thread t = new Thread(task, "crosscurrent");
        t.setDaemon(true);
        return t;
    });

    private ServerLevel level;
    private Land land;
    private Mobs mobs;
    private People people;

    private Link master;
    private HeldLeases held;
    private final SharedClock clock = new SharedClock();
    /** While it does what another worker said about the weather. */
    private boolean toldWeather;
    private boolean clockWasExact = true;
    /** Changes that this worker is ready for, until they're committed or cancelled. */
    private final Map<Long, Change> planned = new HashMap<>();
    private final Map<String, Link> peers = new HashMap<>();
    private final Set<Link> gateways = new HashSet<>();
    private final Map<String, Closeable> connecting = new HashMap<>();
    private final Set<String> wanted = ConcurrentHashMap.newKeySet();
    private Message.RoutingMap map;
    private ServerSocket listener;
    private final List<Closeable> connections = new ArrayList<>();

    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final List<Later> laters = new ArrayList<>();
    private long tick;
    private long lastSecond;
    private long lastRenew;
    /** The master makes land where players are, so it hears about someone without any right away. */
    private static final long SOON = 200;
    /** While the clock may be further off than this, in milliseconds, it asks the master for the time all the time. */
    private static final long GOOD_CLOCK = 12;
    private static final int ASK_TIME_TICKS = 4;
    private boolean askingTime;
    private volatile boolean closed;

    Worker(JavaPlugin plugin, WorkerSettings settings, ClusterKey key) {
        this.plugin = plugin;
        this.name = settings.name();
        this.settings = settings;
        this.key = key;
        connections.add(Links.keepConnected(settings.storage(), key, this::me, (link, message) -> {}, store::connected, () -> !closed));
    }

    private Message.Hello me() {
        return Links.me("worker", name, settings.address(), server.getPort());
    }

    /** Before any chunk is loaded. */
    void start(ServerLevel level) throws IOException, ReflectiveOperationException, InterruptedException {
        for (int i = 0; !store.isConnected(); i++) {
            if (i > 300) throw new IOException("The storage program isn't running");
            Thread.sleep(100);
        }
        this.level = level;
        land = new Land(this, store, level);
        mobs = new Mobs(this, land, level);
        people = new People(this, land, store, level);
        Hooks.install(level, land, plugin.getDataPath());
        Bukkit.getPluginManager().registerEvents(new Rules(this, land), plugin);
    }

    /** Once the server is up and ticking. */
    void join() throws IOException {
        listener = Links.listen(settings.address(), key, this::me, this, this::opened);
        connections.add(Links.keepConnected(settings.master(), key, this::me, this, this::opened, () -> !closed));
    }

    void close() {
        if (land == null) return;
        if (listener != null) quietly(listener);
        people.saveEveryone();
        land.close();
        closed = true;
        store.close();
        connections.forEach(Worker::quietly);
        connecting.values().forEach(Worker::quietly);
        peers.values().forEach(Link::close);
        gateways.forEach(Link::close);
    }

    private static void quietly(Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // It's closing anyway.
        }
    }

    // ---- For the others ----

    String name() {
        return name;
    }

    JavaPlugin plugin() {
        return plugin;
    }

    Mobs mobs() {
        return mobs;
    }

    People people() {
        return people;
    }

    ExecutorService background() {
        return background;
    }

    boolean isMain() {
        return Thread.currentThread() == server.getRunningThread();
    }

    boolean isLevel(World world) {
        return level != null && level.getWorld().equals(world);
    }

    void log(String text) {
        plugin.getLogger().info(text);
    }

    /** Runs it on the server's own thread, in order, usually within a few milliseconds. */
    void main(Runnable task) {
        tasks.add(task);
        server.execute(this::runTasks);
    }

    void later(int ticks, Runnable task) {
        laters.add(new Later(tick + ticks, task));
    }

    private void runTasks() {
        // While the server turns off, it runs them right where they came from, in the middle of the last save.
        if (!isMain()) return;
        for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) safely(task);
    }

    /** One thing going wrong shouldn't stop everything after it. */
    void safely(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Something went wrong", e);
        }
    }

    Collection<String> peers() {
        return peers.keySet();
    }

    /** The connection to another worker, or null. */
    Link peer(String name) {
        Link link = peers.get(name);
        return link != null && link.isOpen() ? link : null;
    }

    void tellMaster(Message message) {
        if (master != null) master.send(message);
    }

    void tellGateways(Message message) {
        gateways.forEach(g -> g.send(message));
    }

    void forget(long version) {
        held.forget(version);
    }

    // ---- Every tick ----

    /** Only counts up on this machine. The computer's clock isn't used for anything, because it could be wrong or change. */
    private static long here() {
        return (System.nanoTime() - STARTED) / 1_000_000;
    }

    void tickStart() {
        runTasks();
        if (held != null && clock.isKnown()) land.update(held.running(clock.now(here())), held::follows);
        land.tickStart();
    }

    void tickEnd() {
        tick++;
        runTasks();
        for (Later l : List.copyOf(laters)) {
            if (l.tick() > tick) continue;
            laters.remove(l);
            safely(l.task());
        }
        safely(land::tickEnd);
        safely(mobs::tickEnd);
        safely(people::tickEnd);
        if (here() - lastRenew >= SOON && people.someoneNeedsLand()) safely(this::renew);
        if (tick % ASK_TIME_TICKS == 0) safely(this::askTime);
        if (here() - lastSecond < 1_000) return;
        lastSecond = here();
        safely(this::renew);
        safely(() -> land.saveChanged(tick % 100 < 20));
        safely(land::updateHolds);
        if (peers.keySet().stream().allMatch(p -> p.compareTo(name) > 0)) tellTime();
    }

    private void renew() {
        lastRenew = here();
        if (master == null || held == null) return;
        long asked = here();
        List<Long> versions = clock.isKnown() ? held.toRenew(clock.now(asked)) : List.of();
        long bytes = store.bytes() + master.bytes() + peers.values().stream().mapToLong(Link::bytes).sum() + gateways.stream().mapToLong(Link::bytes).sum();
        Message.Stats stats = Vitals.of(Math.min(20, Bukkit.getTPS()[0]), Bukkit.getAverageTickTime(), bytes, people.online(), land.busy(mobs.byChunk(), Bukkit.getAverageTickTime()));
        master.ask(new Message.Renew(versions, stats)).thenAccept(answer -> {
            long answered = here(); // Before it waits for its turn.
            main(() -> renewed((Message.Renewed) answer, asked, answered));
        });
    }

    private void renewed(Message.Renewed answer, long asked, long answered) {
        measured(asked, answered, answer.now());
        held.renewed(answer.versions(), clock.at(asked) - clock.extraAt(answered));
    }

    /**
     * On Wi-Fi most answers take too long to say the time exactly, but not all of them. The clock keeps the best one, so
     * asking often is what helps. Renewing is no good for that: it's big, and has to wait for the master.
     */
    private void askTime() {
        if (master == null || held == null || askingTime || clock.isKnown() && clock.errorAt(here()) <= GOOD_CLOCK) return;
        askingTime = true;
        long asked = here();
        master.ask(new Message.AskTime()).whenComplete((answer, error) -> {
            long answered = here();
            main(() -> {
                askingTime = false;
                if (answer instanceof Message.Time t) measured(asked, answered, t.now());
            });
        });
    }

    private void measured(long asked, long answered, long masterTime) {
        boolean first = !clock.isKnown();
        long back = clock.measured(asked, answered, masterTime);
        if (back > 0) held.clockWentBack(back);
        if (first) checkOwnClock(answered);
        boolean exact = clock.isExact(answered);
        if (exact == clockWasExact) return;
        clockWasExact = exact;
        if (exact) log("The connection to the master is fast enough again");
        else plugin.getLogger().warning("The connection to the master is slow (its time could be " + clock.errorAt(answered)
                + " ms off here). Land stands still a bit longer when it moves to or from this worker until that's better");
    }

    /** Only for whoever reads the logs. */
    private void checkOwnClock(long here) {
        long off = (System.currentTimeMillis() - clock.at(here)) / 1_000;
        if (Math.abs(off) < 2) return;
        plugin.getLogger().warning("This computer's clock is " + Math.abs(off) + " seconds " + (off > 0 ? "ahead of" : "behind")
                + " the master's. That's no problem, because everything goes by the master's. Only the times in the logs don't match");
    }

    /** Someone here changed the weather. What another worker said isn't sent back, because it could undo what changed there since. */
    void weatherChanged() {
        if (!toldWeather) later(1, this::tellTime);
    }

    void tellTime() {
        Message.Clock clock = new Message.Clock(level.getOverworldClockTime(), level.getWeatherData().isRaining(), level.getWeatherData().isThundering());
        for (Link p : peers.values()) p.send(clock);
    }

    private void time(Message.Clock c) {
        if (Math.abs(level.getOverworldClockTime() - c.dayTime()) > 10) level.clockManager().setTotalTicks(level.registryAccess().lookupOrThrow(Registries.WORLD_CLOCK).getOrThrow(WorldClocks.OVERWORLD), c.dayTime());
        if (level.getWeatherData().isRaining() == c.raining() && level.getWeatherData().isThundering() == c.thundering()) return;
        int long_ = 20 * 60 * 60; // Whoever keeps the time also decides when it ends.
        toldWeather = true;
        try {
            server.setWeatherParameters(level, c.raining() ? 0 : long_, c.raining() ? long_ : 0, c.raining(), c.thundering());
        } finally {
            toldWeather = false;
        }
    }

    // ---- Connections ----

    private void opened(Link link) {
        main(() -> {
            String other = link.other().name();
            switch (link.other().role()) {
                case "master" -> master = link;
                case "worker" -> {
                    Link old = peers.put(other, link);
                    if (old != null) {
                        old.close();
                        mobs.peerLeft(other);
                        land.peerLeft(other);
                    }
                    log("Connected to " + other);
                    land.peerJoined(other);
                    people.peerJoined(other);
                }
                case "gateway" -> gateways.add(link);
                default -> link.close();
            }
        });
    }

    @Override
    public void closed(Link link) {
        if (closed) return;
        main(() -> {
            String other = link.other().name();
            switch (link.other().role()) {
                case "master" -> { if (master == link) master = null; }
                case "worker" -> {
                    if (!peers.remove(other, link)) return;
                    log("Lost the connection to " + other);
                    mobs.peerLeft(other);
                    land.peerLeft(other);
                    people.peerLeft(other);
                }
                default -> gateways.remove(link);
            }
        });
    }

    @Override
    public void message(Link link, Message message) {
        main(() -> handle(link, message));
    }

    private void handle(Link link, Message message) {
        String from = link.other().name();
        switch (message) {
            case Message.Welcome w -> welcome(w);
            case Message.Grant g -> held.granted(g.lease(), g.grantedAt() - clock.extraAt(here()));
            case Message.Commit c -> {
                Change change = planned.remove(c.change());
                if (change != null) held.committed(change, clock.extraAt(here()));
            }
            case Message.Cancel c -> {
                planned.remove(c.change());
                held.cancelled(c.change());
            }
            case Message.TurnOff t -> {
                log("The master turned this worker off");
                Bukkit.shutdown();
            }
            case Message.Refused r -> {
                plugin.getLogger().severe(r.why());
                Bukkit.shutdown();
            }
            case Message.RoutingMap m -> map(m);
            case Message.Unwatch u -> land.unwatch(from, u.chunk());
            case Message.Blocks b -> land.blocks(from, b);
            case Message.AskBlocks a -> land.askBlocks(link, a);
            case Message.Entities e -> mobs.receive(from, e);
            case Message.Hit h -> mobs.hit(h);
            case Message.Say s -> people.say(s);
            case Message.PlayerList l -> people.list(from, l);
            case Message.Clock c -> time(c);
            case Message.TakePlayer t -> people.take(t);
            case Message.MoveReady m -> people.moveReady(m.player());
            case Message.MoveFailed m -> people.moveFailed(m.player());
            case Message.RecoverPlayer r -> people.recover(r);
            case Message.StartPlayer s -> people.startWithout(s.player());
            default -> log("Unexpected " + message.getClass().getSimpleName() + " from " + from);
        }
    }

    @Override
    public CompletableFuture<? extends Message> asked(Link link, Message question) {
        CompletableFuture<Message> answer = new CompletableFuture<>();
        main(() -> {
            try {
                CompletableFuture<? extends Message> later = switch (question) {
                    case Message.Prepare p -> {
                        String why = held == null ? "it's still joining"
                                : !clock.isGoodEnough(here()) ? "its connection to the master is too slow to know the time exactly (" + (clock.isKnown() ? "up to " + clock.errorAt(here()) + " ms off" : "no answer yet") + ")"
                                : !held.prepare(p.change(), clock.now(here()), clock.extraAt(here())) ? "it doesn't have that land anymore, or heard about it too late" : "";
                        boolean ok = why.isEmpty();
                        if (ok) planned.put(p.change().id(), p.change());
                        yield CompletableFuture.completedFuture(new Message.Ready(p.change().id(), ok, why));
                    }
                    case Message.Watch w -> land.watch(link.other().name(), w);
                    case Message.TakeEntity t -> mobs.take(t);
                    default -> Link.Handler.super.asked(link, question);
                };
                later.whenComplete((message, error) -> {
                    if (error != null) answer.completeExceptionally(error);
                    else answer.complete(message);
                });
            } catch (RuntimeException e) {
                answer.completeExceptionally(e);
            }
        });
        return answer;
    }

    private void welcome(Message.Welcome w) {
        if (held != null) { // The master restarted. Everything we have is still ours, but it doesn't know what's running.
            land.announceAgain();
            renew(); // Its clock may be another one now.
            return;
        }
        try {
            Hooks.entityNumbers(w.number());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        land.area(w.area());
        held = new HeldLeases(name, new LeaseSettings(w.leaseMillis(), w.marginMillis(), w.smallestSide()));
        log("Joined the cluster as number " + w.number());
        renew(); // Nothing runs before it knows what time it is.
    }

    private void map(Message.RoutingMap m) {
        if (map != null && m.number() <= map.number()) return;
        map = m;
        Set<String> now = new HashSet<>();
        for (Message.Worker w : m.workers()) {
            now.add(w.name());
            // One connection for every two workers, made by the one that comes first in the alphabet.
            if (w.name().compareTo(name) <= 0 || connecting.containsKey(w.name())) continue;
            wanted.add(w.name());
            connecting.put(w.name(), Links.keepConnected(new Address(w.host(), w.port()), key, this::me, this, this::opened, () -> !closed && wanted.contains(w.name())));
        }
        for (String old : List.copyOf(connecting.keySet())) {
            // A master that just restarted hasn't heard from everyone yet.
            if (now.contains(old) || peer(old) != null) continue;
            wanted.remove(old);
            quietly(connecting.remove(old));
        }
        land.map(m);
    }
}
