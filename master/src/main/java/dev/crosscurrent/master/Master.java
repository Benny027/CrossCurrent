package dev.crosscurrent.master;

import dev.crosscurrent.core.Change;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.LeaseSettings;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.link.ClusterSnapshot;
import dev.crosscurrent.link.CommandSet;
import dev.crosscurrent.link.Wire;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.protocol.Vitals;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.Refusals;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The master's program: connects Cluster to the real workers, the disk, the clock and the GUI. It only
 * coordinates. Players, chunks and block changes never go through it.
 */
public final class Master implements Closeable {
    private static final long STARTED = System.currentTimeMillis();
    private static final long STARTED_NANOS = System.nanoTime();
    private static final int TICK_MILLIS = 20;
    private static final int HISTORY = 40;
    private static final int MAX_LOG = 500;
    private static final double GB = 1 << 30;
    /** What the lease map calls itself. */
    private static final String MAP = "map";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final List<String> COMMANDS = List.of("/help", "/workers list", "/workers drain <worker>", "/workers resume <worker>",
            "/region list", "/region info <region>", "/region move <region> <worker>", "/region split <region> <worker>", "/region join <region>",
            "/region follow on", "/region follow off", "/machine shutdown <machine>");

    /** One program somewhere, for the GUI. */
    private static final class Machine {
        final String name;
        final String role;
        Link link;
        long lastReply;
        Message.Stats stats;
        double megabits;
        final double[][] history = new double[4][HISTORY];

        Machine(String name, String role) {
            this.name = name;
            this.role = role;
        }
    }

    /** Everything below is only touched by this one thread. */
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread t = new Thread(task, "master");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Machine> machines = new TreeMap<>();
    private final Deque<ClusterSnapshot.LogLine> log = new ArrayDeque<>();
    private final Deque<ClusterSnapshot.Trigger> triggers = new ArrayDeque<>();
    private long nextLogId;
    private Cluster cluster;
    private final Machine self = new Machine("master", "Master");

    private final Refusals refusals = new Refusals(text -> log(text, true));
    private final ServerSocket server;
    private final GuiServer gui;

    public Master(Path stateFile, Region area, List<Region> regions, Address at, Address guiAt, ClusterKey key) throws IOException {
        State saved = State.read(stateFile, now());
        cluster = new Cluster(LeaseSettings.DEFAULT, area, regions, saved, new Cluster.Outside() {
            @Override
            public void send(String worker, Message message) {
                Machine m = machines.get(worker);
                if (m != null && m.link != null) m.link.send(message);
            }

            @Override
            public void prepare(String worker, Change change) {
                Machine m = machines.get(worker);
                if (m == null || m.link == null) return; // It's cancelled when it's due.
                m.link.ask(new Message.Prepare(change)).whenComplete((answer, error) -> thread.execute(() -> guard(() ->
                        cluster.ready(change.id(), worker, answer instanceof Message.Ready r && r.ok(), answer instanceof Message.Ready r ? r.why() : "it didn't answer", now()))));
            }

            @Override
            public void map(Message.RoutingMap map) {
                for (Machine m : machines.values()) if (m.link != null && !m.role.equals("Storage")) m.link.send(map);
            }

            @Override
            public void save(State state) {
                try {
                    state.write(stateFile);
                } catch (IOException e) {
                    throw new UncheckedIOException("Can't write down who owns what", e);
                }
            }

            @Override
            public void log(String text, boolean warning) {
                Master.this.log(text, warning);
            }

            @Override
            public void triggered(String worker, String reason) {
                trigger(worker, reason);
            }
        }, now());
        cluster.follow(!"off".equals(System.getProperty("crosscurrent.follow"))); // For tests, where the land has to stay where it is.
        self.lastReply = now();
        thread.scheduleAtFixedRate(() -> guard(() -> cluster.tick(now())), 0, TICK_MILLIS, TimeUnit.MILLISECONDS);
        thread.scheduleAtFixedRate(() -> guard(this::everySecond), 0, 1, TimeUnit.SECONDS);
        server = Links.listen(at, key, () -> Links.me("master", "master", at, 0), new Handler(), link -> thread.execute(() -> guard(() -> joined(link))));
        gui = new GuiServer(this, guiAt, key);
        log("Master ready", false);
    }

    /** The clock that the whole cluster goes by. Nobody can change it while this runs, not even whoever sets the computer's clock. */
    private static long now() {
        return STARTED + (System.nanoTime() - STARTED_NANOS) / 1_000_000;
    }

    /** If it can't write down who owns what, it may not go on. The workers keep running until their leases end. */
    private void guard(Runnable task) {
        try {
            task.run();
        } catch (UncheckedIOException e) {
            e.printStackTrace();
            Runtime.getRuntime().halt(1);
        } catch (RuntimeException e) {
            e.printStackTrace(); // One bad message shouldn't stop everything else.
        }
    }

    // ---- Connections ----

    private final class Handler implements Link.Handler {
        @Override
        public void message(Link link, Message message) {
            if (message instanceof Message.Running r) thread.execute(() -> guard(() -> cluster.running(link.other().name(), r.version())));
        }

        @Override
        public CompletableFuture<? extends Message> asked(Link link, Message question) {
            if (question instanceof Message.AskTime) return CompletableFuture.completedFuture(new Message.Time(now())); // Right away, without waiting for anything else.
            if (question instanceof Message.AskLeases) return CompletableFuture.supplyAsync(Master.this::leases, thread);
            if (!(question instanceof Message.Renew r)) return Link.Handler.super.asked(link, question);
            return CompletableFuture.supplyAsync(() -> {
                String name = link.other().name();
                Machine m = machines.get(name);
                long now = now();
                if (m == null || m.link != link) return new Message.Renewed(List.of(), now); // It has connected again since.
                if (m.stats != null && now > m.lastReply) m.megabits = Math.max(0, r.stats().networkBytes() - m.stats.networkBytes()) * 8 / 1e3 / (now - m.lastReply);
                m.lastReply = now;
                m.stats = r.stats();
                if (!link.other().role().equals("worker")) return new Message.Renewed(List.of(), now);
                return new Message.Renewed(List.copyOf(cluster.renew(name, r.versions(), r.stats(), now)), now);
            }, thread);
        }

        @Override
        public void closed(Link link) {
            if (thread.isShutdown()) return;
            thread.execute(() -> guard(() -> {
                Machine m = machines.get(link.other().name());
                if (m == null || m.link != link) return;
                m.link = null;
                if (link.other().role().equals("worker")) cluster.left(m.name);
                else log("Lost the connection to " + m.name, true);
            }));
        }
    }

    private void joined(Link link) {
        Message.Hello hello = link.other();
        if (hello.role().equals(MAP)) return; // It only looks, so it isn't one of the machines, and there can be many.
        if (!hello.name().matches("[a-z0-9-]+")) {
            log("Refused " + hello.name() + ": names can only have small letters, numbers and dashes", true);
            link.close();
            return;
        }
        Machine m = machines.computeIfAbsent(hello.name(), n -> new Machine(n, hello.role().substring(0, 1).toUpperCase(Locale.ROOT) + hello.role().substring(1)));
        if (m.link != null && m.link.isOpen() && !m.link.otherHost().equals(link.otherHost())) {
            // Taking turns would only make both of them lose their land again and again.
            String why = "There's already a " + m.name + " on " + m.link.otherHost() + ", so the one on " + link.otherHost() + " can't join. Only one of them may run.";
            refusals.add(link.otherHost(), "also calls itself " + m.name + ", like the one on " + m.link.otherHost());
            link.send(new Message.Refused(why));
            thread.schedule(link::close, 1, TimeUnit.SECONDS); // So it still arrives.
            return;
        }
        if (m.link != null) m.link.close();
        m.link = link;
        m.lastReply = now();
        m.stats = null;
        if (hello.role().equals("worker")) {
            cluster.joined(hello, now());
        } else {
            log(m.name + " joined", false);
            if (hello.role().equals("gateway")) link.send(cluster.map());
        }
    }

    private Message.Leases leases() {
        List<Message.LeaseBox> boxes = new ArrayList<>();
        for (Lease l : cluster.leases()) {
            Message.LeaseState state = cluster.isExpired(l) ? Message.LeaseState.NOBODY : cluster.isChanging(l) ? Message.LeaseState.CHANGING
                    : cluster.runs(l) ? Message.LeaseState.RUNS : Message.LeaseState.LOADING;
            boxes.add(new Message.LeaseBox(l, state, cluster.players(l), cluster.cost(l)));
        }
        List<Message.Owner> owners = new ArrayList<>();
        List<Message.Online> players = new ArrayList<>();
        for (Cluster.Worker w : cluster.workers()) {
            Message.Stats s = w.connected && !w.off ? w.stats : null;
            owners.add(new Message.Owner(w.name, w.connected && !w.off, s == null ? 0 : s.tps(), s == null ? 0 : s.load()));
            if (s != null) players.addAll(s.players());
        }
        return new Message.Leases(cluster.area(), boxes, owners, players);
    }

    private void everySecond() {
        self.lastReply = now();
        self.stats = Vitals.of(0, 0, 0, List.of(), List.of());
        List<Machine> all = new ArrayList<>(machines.values());
        all.add(self);
        for (Machine m : all) {
            Message.Stats s = m.stats;
            boolean here = s != null && (m == self || m.link != null);
            double[] values = here ? new double[] {s.cpu(), s.memoryUsed() / (double) s.memoryTotal(), 0, Math.min(1, m.megabits / 100)} : new double[4];
            for (int i = 0; i < values.length; i++) {
                System.arraycopy(m.history[i], 1, m.history[i], 0, HISTORY - 1);
                m.history[i][HISTORY - 1] = Math.max(0, Math.min(1, values[i]));
            }
        }
    }

    // ---- For the GUI ----

    private void log(String text, boolean warning) {
        String line = "[" + LocalTime.now().format(CLOCK) + " " + (warning ? "WARN" : "INFO") + "] " + text;
        System.out.println(line);
        log.addLast(new ClusterSnapshot.LogLine(nextLogId++, line, warning));
        while (log.size() > MAX_LOG) log.removeFirst();
    }

    private void trigger(String machine, String reason) {
        triggers.addFirst(new ClusterSnapshot.Trigger(LocalTime.now().format(CLOCK), machine, reason));
        while (triggers.size() > 50) triggers.removeLast();
        log("Watchdog: " + machine + ": " + reason, true);
    }

    ClusterSnapshot snapshot(long afterLogId) throws InterruptedException {
        try {
            return thread.submit(() -> takeSnapshot(afterLogId)).get();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    private ClusterSnapshot takeSnapshot(long afterLogId) {
        long now = now();
        Map<String, Cluster.Worker> workers = new HashMap<>();
        for (Cluster.Worker w : cluster.workers()) workers.put(w.name, w);
        List<ClusterSnapshot.Machine> machineViews = new ArrayList<>();
        machineViews.add(view(self, null, now));
        for (Machine m : machines.values()) machineViews.add(view(m, workers.get(m.name), now));

        List<ClusterSnapshot.Worker> workerViews = new ArrayList<>();
        Map<UUID, Integer> pings = new HashMap<>();
        for (Machine m : machines.values()) if (m.role.equals("Gateway") && m.stats != null) for (Message.Online p : m.stats.players()) pings.put(p.id(), p.ping());
        List<ClusterSnapshot.Player> players = new ArrayList<>();
        for (Cluster.Worker w : cluster.workers()) {
            int healthy = 0;
            int changing = 0;
            int expired = 0;
            for (Lease l : cluster.leases()) {
                if (!l.worker().equals(w.name)) continue;
                if (cluster.isExpired(l)) expired++;
                else if (cluster.isChanging(l)) changing++;
                else healthy++;
            }
            boolean here = w.connected && !w.off;
            Message.Stats s = here ? w.stats : null;
            workerViews.add(new ClusterSnapshot.Worker(w.name, here, w.draining, s == null ? 0 : s.tps(), s == null ? 0 : s.load(),
                    s == null ? 0 : s.players().size(), s == null ? 0 : s.heapUsed() / GB, s == null ? 0 : s.heapMax() / GB, healthy, changing, expired));
            if (s != null) for (Message.Online p : s.players()) players.add(new ClusterSnapshot.Player(p.name(), w.name, pings.getOrDefault(p.id(), p.ping())));
        }

        List<String> workerNames = workers.keySet().stream().sorted().toList();
        CommandSet commands = new CommandSet(COMMANDS, Map.of("<worker>", workerNames, "<machine>", workerNames,
                "<region>", cluster.leases().stream().map(l -> Cluster.name(l.region())).sorted().toList()));
        return new ClusterSnapshot("Live data", Cluster.WATCHDOG / 1e3, machineViews, workerViews, players, List.copyOf(triggers),
                log.stream().filter(l -> l.id() > afterLogId).toList(), List.of(), commands);
    }

    private ClusterSnapshot.Machine view(Machine m, Cluster.Worker w, long now) {
        Message.Stats s = m.stats;
        boolean off = w != null && w.off && m.link == null;
        boolean drained = w != null && w.draining && cluster.count(m.name) == 0;
        return new ClusterSnapshot.Machine(m.name, m.role, m == self || m.link != null, (now - m.lastReply) / 1e3, m != self, drained, off,
                s == null ? 0 : s.cpu(), s == null ? 0 : s.memoryUsed() / GB, s == null ? 0 : s.memoryTotal() / GB, s == null ? 0 : (int) (s.diskFree() / GB),
                m.megabits, m.history[0].clone(), m.history[1].clone(), m.history[2].clone(), m.history[3].clone());
    }

    /** A command, the way it's typed in the GUI. */
    public void execute(String typed) {
        thread.execute(() -> guard(() -> command(typed.strip())));
    }

    private void command(String typed) {
        log("> " + typed, false);
        String[] words = typed.split(" +");
        String key = words.length > 1 ? words[0] + " " + words[1] : words[0];
        String problem = switch (key + " " + words.length) {
            case "/help 1" -> {
                for (String c : COMMANDS) log("  " + c, false);
                yield null;
            }
            case "/workers list 2" -> {
                for (Cluster.Worker w : cluster.workers()) {
                    String state = w.off ? "off" : !w.connected ? "offline" : w.draining ? "draining" : "online";
                    log(String.format(Locale.ROOT, "  %s: %s, %d regions, %d players, MSPT %.1f", w.name, state, cluster.count(w.name),
                            w.stats == null ? 0 : w.stats.players().size(), w.stats == null ? 0 : w.stats.load()), false);
                }
                yield null;
            }
            case "/workers drain 3" -> cluster.drain(words[2], false, now());
            case "/workers resume 3" -> cluster.resume(words[2]);
            case "/machine shutdown 3" -> cluster.drain(words[2], true, now());
            case "/region split 4" -> cluster.split(words[2], words[3], now());
            case "/region join 3" -> cluster.join(words[2]);
            case "/region follow 3" -> {
                if (!words[2].matches("on|off")) yield "Type /region follow on, or /region follow off";
                cluster.follow(words[2].equals("on"));
                log(words[2].equals("on") ? "Land follows the players" : "Land only changes when a worker is too slow", false);
                yield null;
            }
            case "/region list 2" -> {
                List<Lease> all = new ArrayList<>(cluster.leases());
                all.sort(Comparator.comparingDouble(l -> -cluster.cost(l)));
                for (Lease l : all) log("  " + describe(l), false);
                yield null;
            }
            case "/region move 4" -> cluster.move(words[2], words[3], now());
            case "/region info 3" -> {
                Lease l = cluster.lease(words[2]).orElse(null);
                if (l == null) yield "There's no region " + words[2];
                log("  " + describe(l), false);
                yield null;
            }
            default -> "Unknown or incomplete command. Type /help for the list";
        };
        if (problem != null) log(problem, true);
    }

    private String describe(Lease l) {
        Region r = l.region();
        return String.format(Locale.ROOT, "%s: blocks %d, %d to %d, %d, %d players, %.1f ms, %s, v%d", Cluster.name(r), r.minX() * 16, r.minZ() * 16,
                r.maxX() * 16 + 15, r.maxZ() * 16 + 15, cluster.players(l), cluster.cost(l), cluster.isExpired(l) ? "nobody" : l.worker(), l.version());
    }

    @Override
    public void close() throws IOException {
        server.close();
        gui.close();
        thread.shutdownNow();
        for (Machine m : List.copyOf(machines.values())) if (m.link != null) m.link.close();
    }

    /** Cuts an area into equal regions, as far as it goes. */
    public static List<Region> cut(Region area, int sizeX, int sizeZ) {
        List<Region> regions = new ArrayList<>();
        for (int x = area.minX(); x <= area.maxX(); x += sizeX) {
            for (int z = area.minZ(); z <= area.maxZ(); z += sizeZ) {
                regions.add(new Region(area.dimension(), x, z, Math.min(x + sizeX - 1, area.maxX()), Math.min(z + sizeZ - 1, area.maxZ())));
            }
        }
        return regions;
    }
}
