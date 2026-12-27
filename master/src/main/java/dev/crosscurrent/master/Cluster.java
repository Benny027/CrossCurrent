package dev.crosscurrent.master;

import dev.crosscurrent.core.Change;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.LeaseSettings;
import dev.crosscurrent.core.LeaseTable;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.protocol.Message;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Decides which worker runs which land. It has no connections, files or clock of its own, so tests can run
 * hours of a cluster in a moment. It isn't safe to use from more than one thread at once.
 */
final class Cluster {
    /** What the decisions lead to. */
    interface Outside {
        void send(String worker, Message message);

        /** The worker's answer goes to ready(). */
        void prepare(String worker, Change change);

        /** For every worker and gateway. */
        void map(Message.RoutingMap map);

        /** Has to be on the disk when this returns. */
        void save(State state);

        void log(String text, boolean warning);

        /** The watchdog gave up on a worker. */
        void triggered(String worker, String reason);
    }

    static final long WATCHDOG = 10_000;
    /** How long workers get to agree to a change before it happens. */
    private static final long LEAD = 1_000;
    /** At the start all workers get time to show up, so the land doesn't have to move again right away. */
    private static final long GATHER = 3_000;
    private static final long REST = 2_000;
    /** After this many failed moves in a row it doesn't wait any longer than before: half a minute. */
    private static final int MOST_FAILED = 15;
    /** A worker that was silent for this long gets nothing new. */
    private static final long QUIET = 3_000;
    private static final long LAST_PLAYERS = 10_000;
    /** Workers renew every second, so a lease with less time left than this isn't being renewed anymore. */
    private static final long ENDING = 1_000;

    static final class Worker {
        final String name;
        Message.Hello hello;
        boolean connected;
        /** It gets the time with its first renewal. Before that, it can't tell when land becomes its own. */
        boolean knowsTime;
        long lastReply;
        Message.Stats stats;
        boolean draining;
        boolean turningOff;
        long emptySince;
        boolean off;
        boolean triggered;

        Worker(String name) {
            this.name = name;
        }
    }

    private final LeaseSettings settings;
    private final Region area;
    private final List<Region> regions;
    private final Outside outside;
    private final LeaseTable table;
    private final Map<String, Worker> workers = new TreeMap<>();
    /** Every worker there ever was. The place in the list is the worker's number. */
    private final List<String> numbers;
    /** Leases that their worker has loaded. */
    private final Set<Long> running = new HashSet<>();
    private final Set<Long> expired = new HashSet<>();
    private Change change;
    private long restUntil;
    /** In a row. */
    private int failedMoves;
    private long gatherUntil;
    private long mapNumber;

    Cluster(LeaseSettings settings, Region area, List<Region> regions, State saved, Outside outside, long now) {
        this.settings = settings;
        this.area = area;
        this.regions = List.copyOf(regions);
        this.outside = outside;
        this.table = new LeaseTable(settings, saved.next());
        this.numbers = new ArrayList<>(saved.workers());
        this.mapNumber = now;
        for (Lease lease : saved.leases()) table.restore(lease, now);
        // Until these answer or time out, they count as if they were just here.
        for (Lease lease : saved.leases()) workers.computeIfAbsent(lease.worker(), Worker::new).lastReply = now;
        if (!saved.leases().isEmpty()) outside.log("Remembered " + saved.leases().size() + " regions from before the restart", false);
    }

    // ---- What workers say ----

    void joined(Message.Hello hello, long now) {
        Worker w = workers.computeIfAbsent(hello.name(), Worker::new);
        if (w.off) w.draining = false;
        w.hello = hello;
        w.connected = true;
        w.knowsTime = false;
        w.lastReply = now;
        w.turningOff = false;
        w.off = false;
        w.triggered = false;
        if (!numbers.contains(w.name)) {
            numbers.add(w.name);
            save();
        }
        gatherUntil = now + GATHER;
        outside.log(w.name + " joined", false);
        outside.send(w.name, new Message.Welcome(numbers.indexOf(w.name), settings.duration(), settings.margin(), settings.smallestSide(), area));
        sendMap();
    }

    void left(String name) {
        Worker w = workers.get(name);
        if (w == null || !w.connected) return;
        w.connected = false;
        if (w.off) outside.log(name + " is off", false);
        else outside.log("Lost the connection to " + name, true);
    }

    Set<Long> renew(String name, Collection<Long> versions, Message.Stats stats, long now) {
        Worker w = workers.get(name);
        if (w == null) return Set.of();
        w.lastReply = now;
        w.knowsTime = true;
        w.stats = stats;
        if (w.triggered) {
            w.triggered = false;
            outside.log(name + " is back", false);
        }
        return table.renew(name, versions, now);
    }

    void ready(long id, String worker, boolean ok, long now) {
        if (!ok) {
            outside.log(worker + " wasn't ready to move land", true);
            cancel(id, now);
            // It could be like that for a while, for example if its connection is slow.
            restUntil = Math.max(restUntil, now + REST * Math.min(++failedMoves, MOST_FAILED));
            return;
        }
        Optional<Change> committed = table.confirm(id, worker, now);
        if (committed.isEmpty()) return;
        // Written down as if it already happened. If the master stops now, the new owners can still renew.
        save();
        for (String name : committed.get().workers()) outside.send(name, new Message.Commit(id));
    }

    void running(String worker, long version) {
        running.add(version);
        lease(version).ifPresent(l -> outside.log(worker + " runs " + name(l.region()), false));
    }

    // ---- Every few milliseconds ----

    void tick(long now) {
        LeaseTable.Events events = table.advance(now);
        if (!events.executed().isEmpty()) failedMoves = 0;
        for (Change done : events.executed()) {
            outside.log("Moved " + done.stops().size() + (done.stops().size() == 1 ? " region" : " regions") + " to "
                    + String.join(", ", new java.util.TreeSet<>(done.starts().stream().map(Lease::worker).toList())), false);
            for (Lease l : done.stops()) running.remove(l.version());
        }
        for (Change off : events.cancelled()) tellCancelled(off);
        boolean changed = !events.executed().isEmpty() | noteExpired(events.expired());
        if (change != null && (events.executed().contains(change) || events.cancelled().contains(change))) {
            change = null;
            restUntil = now + REST;
        }
        for (Worker w : workers.values()) {
            if (w.off || w.triggered || now - w.lastReply < WATCHDOG) continue;
            w.triggered = true;
            outside.triggered(w.name, "No reply for " + WATCHDOG / 1_000 + "s");
            // Its land is over when its leases are, which is about now. Until then it may still run it.
            for (Change off : table.workerLost(w.name)) {
                tellCancelled(off);
                if (off.equals(change)) change = null;
            }
        }
        changed |= giveOut(now);
        if (changed) {
            save();
            sendMap();
        }
        if (change == null && now >= restUntil) balance(now);
        for (Worker w : workers.values()) if (w.turningOff && !w.off) turnOff(w, now);
    }

    private boolean noteExpired(List<Lease> leases) {
        for (Lease l : leases) {
            running.remove(l.version());
            expired.add(l.version());
            outside.log("Nobody runs " + name(l.region()) + " now, " + l.worker() + " lost it", true);
        }
        return !leases.isEmpty();
    }

    /** Gives land without an owner to someone. */
    private boolean giveOut(long now) {
        List<Region> never = new ArrayList<>(regions);
        for (Lease l : table.leases()) never = new ArrayList<>(never.stream().flatMap(r -> r.without(l.region()).stream()).toList());
        List<Lease> given = new ArrayList<>();
        Comparator<Region> order = Comparator.comparingInt(Region::minX).thenComparingInt(Region::minZ);
        List<Worker> able = able(now);
        if (able.isEmpty()) return false;
        // Land that ends together is given out together. Otherwise the rest still counts for its old owner.
        if (table.anyEndsBy(now + ENDING)) return false;
        int share = Math.ceilDiv(table.leases().size() + never.size(), able.size());
        if (now >= gatherUntil) {
            never.sort(order);
            for (Region r : never) given.add(table.grant(r, pick(r, able, share), now));
        }
        for (Lease l : table.leases().stream().sorted(Comparator.comparing(Lease::region, order)).toList()) {
            if (!expired.contains(l.version())) continue;
            // Picked while it still counts as expired. Otherwise it would count for its old owner.
            String to = pick(l.region(), able, share);
            expired.remove(l.version());
            given.add(table.reassign(l.version(), to, now));
        }
        if (given.isEmpty()) return false;
        save(); // Before anyone hears about the new versions.
        for (Lease l : given) outside.send(l.worker(), new Message.Grant(l, now));
        Map<String, Integer> counts = new TreeMap<>();
        for (Lease l : given) counts.merge(l.worker(), 1, Integer::sum);
        counts.forEach((worker, count) -> outside.log("Gave " + count + (count == 1 ? " region" : " regions") + " without an owner to " + worker, false));
        return true;
    }

    /** The worker with the most land next to it that still has room, so everyone's land stays in one piece. */
    private String pick(Region region, List<Worker> from, int share) {
        List<Worker> room = from.stream().filter(w -> count(w.name) < share).toList();
        return (room.isEmpty() ? from : room).stream().max(Comparator.<Worker>comparingLong(w -> touching(region, w.name))
                .thenComparing(w -> -count(w.name)).thenComparing(w -> w.name, Comparator.reverseOrder())).orElseThrow().name;
    }

    private void balance(long now) {
        List<Worker> able = able(now);
        // Land that's still loading somewhere shouldn't move on already.
        if (able.isEmpty() || table.leases().stream().anyMatch(l -> !running.contains(l.version()))) return;
        for (Worker w : workers.values()) {
            if (!w.draining || count(w.name) == 0 || !able(w, now, true)) continue;
            Map<Lease, String> moves = new LinkedHashMap<>();
            int share = Math.ceilDiv(table.leases().size(), able.size());
            // All to one worker at a time. The rest goes with the next change.
            Worker to = able.stream().min(Comparator.comparingInt(o -> count(o.name))).orElseThrow();
            for (Lease l : closest(w.name, to.name, Math.max(1, share - count(to.name)))) moves.put(l, to.name);
            schedule(moves, now);
            return;
        }
        Worker most = able.stream().max(Comparator.comparingInt(w -> count(w.name))).orElseThrow();
        Worker least = able.stream().min(Comparator.comparingInt(w -> count(w.name))).orElseThrow();
        int move = (count(most.name) - count(least.name)) / 2;
        if (move < 1) return;
        Map<Lease, String> moves = new LinkedHashMap<>();
        for (Lease l : closest(most.name, least.name, move)) moves.put(l, least.name);
        schedule(moves, now);
    }

    /** The regions that are best to move: few players on them, next to the new owner's land, and at the edge of the old one's. */
    private List<Lease> closest(String from, String to, int count) {
        List<Lease> left = new ArrayList<>(leases(from));
        List<Lease> chosen = new ArrayList<>();
        while (chosen.size() < count && !left.isEmpty()) {
            Lease best = left.stream().min(Comparator.<Lease>comparingLong(l -> {
                long gain = touching(l.region(), to) + chosen.stream().mapToLong(c -> touching(l.region(), c.region())).sum();
                long loss = left.stream().mapToLong(o -> touching(l.region(), o.region())).sum();
                return players(l) * 1_000L + loss - gain;
            }).thenComparing(l -> -l.region().minX()).thenComparing(l -> -l.region().minZ())).orElseThrow();
            left.remove(best);
            chosen.add(best);
        }
        return chosen;
    }

    private void schedule(Map<Lease, String> moves, long now) {
        List<LeaseTable.Placement> to = moves.entrySet().stream().map(m -> new LeaseTable.Placement(m.getKey().region(), m.getValue())).toList();
        change = table.schedule(moves.keySet().stream().map(Lease::version).toList(), to, now + LEAD, now);
        save();
        for (String worker : change.workers()) outside.prepare(worker, change);
    }

    private void cancel(long id, long now) {
        if (!table.cancel(id)) return;
        if (change != null && change.id() == id) {
            tellCancelled(change);
            change = null;
            restUntil = now + REST;
        }
    }

    private void tellCancelled(Change off) {
        outside.log("Didn't move " + off.stops().size() + " regions, they stay where they are", true);
        for (String worker : off.workers()) outside.send(worker, new Message.Cancel(off.id()));
    }

    private void turnOff(Worker w, long now) {
        if (count(w.name) > 0 || change != null) return;
        if (w.emptySince == 0) w.emptySince = now;
        boolean empty = w.stats == null || w.stats.players().isEmpty();
        if (!empty && now - w.emptySince < LAST_PLAYERS) return;
        w.off = true;
        outside.send(w.name, new Message.TurnOff());
    }

    // ---- Commands ----

    /** What went wrong, or null. */
    String drain(String name, boolean thenOff, long now) {
        Worker w = workers.get(name);
        if (w == null || !w.connected) return name + " is offline";
        if (able(now).stream().allMatch(o -> o == w)) return "Can't drain the last available worker";
        w.draining = true;
        w.turningOff = thenOff;
        w.emptySince = 0;
        restUntil = 0;
        return null;
    }

    String resume(String name) {
        Worker w = workers.get(name);
        if (w == null || !w.connected) return name + " is offline";
        w.draining = false;
        w.turningOff = false;
        return null;
    }

    String move(String region, String to, long now) {
        Lease lease = lease(region).orElse(null);
        Worker w = workers.get(to);
        if (lease == null) return "There's no region " + region;
        if (lease.worker().equals(to)) return region + " is already on " + to;
        if (w == null || !able(w, now, false)) return to + " can't take regions right now";
        if (change != null || !running.contains(lease.version())) return "Something else is still moving, try again in a moment";
        schedule(Map.of(lease, to), now);
        restUntil = 0;
        return null;
    }

    // ---- What's going on ----

    Collection<Worker> workers() {
        return workers.values();
    }

    List<Lease> leases() {
        return table.leases();
    }

    Optional<Lease> lease(String region) {
        return table.leases().stream().filter(l -> name(l.region()).equals(region)).findFirst();
    }

    private Optional<Lease> lease(long version) {
        return table.leases().stream().filter(l -> l.version() == version).findFirst();
    }

    boolean isExpired(Lease lease) {
        return expired.contains(lease.version());
    }

    /** Loading, or about to move. */
    boolean isChanging(Lease lease) {
        return !running.contains(lease.version()) || change != null && change.stops().contains(lease);
    }

    int count(String worker) {
        return leases(worker).size();
    }

    /** Dots between the parts, because the GUI splits names there and a dash could be a minus sign. */
    static String name(Region r) {
        return r.dimension().id().replace("minecraft:", "") + "." + r.minX() + "." + r.minZ();
    }

    int players(Lease lease) {
        Worker w = workers.get(lease.worker());
        if (w == null || w.stats == null) return 0;
        return w.stats.regions().stream().filter(b -> b.version() == lease.version()).mapToInt(Message.Busy::players).sum();
    }

    private List<Lease> leases(String worker) {
        return table.leases().stream().filter(l -> l.worker().equals(worker) && !expired.contains(l.version())).toList();
    }

    private List<Worker> able(long now) {
        return workers.values().stream().filter(w -> able(w, now, false)).toList();
    }

    private static boolean able(Worker w, long now, boolean drainingToo) {
        return w.connected && w.knowsTime && !w.off && (drainingToo || !w.draining) && now - w.lastReply < QUIET;
    }

    private long touching(Region region, String worker) {
        return leases(worker).stream().mapToLong(l -> touching(region, l.region())).sum();
    }

    /** How many chunks long the border between two regions is. */
    private static long touching(Region a, Region b) {
        if (!a.dimension().equals(b.dimension()) || a.overlaps(b)) return 0;
        long x = Math.min(a.maxX(), b.maxX()) - (long) Math.max(a.minX(), b.minX()) + 1;
        long z = Math.min(a.maxZ(), b.maxZ()) - (long) Math.max(a.minZ(), b.minZ()) + 1;
        if (x == 0 && z > 0) return z;
        return z == 0 && x > 0 ? x : 0;
    }

    private void sendMap() {
        outside.map(map());
    }

    Message.RoutingMap map() {
        List<Message.Worker> known = workers.values().stream().filter(w -> w.hello != null && !w.off && !w.triggered)
                .map(w -> new Message.Worker(w.name, w.hello.host(), w.hello.port(), w.hello.gamePort())).toList();
        return new Message.RoutingMap(++mapNumber, table.leases().stream().filter(l -> !expired.contains(l.version())).toList(), known);
    }

    /** A committed change counts as done already. */
    private void save() {
        Map<Long, Lease> leases = new HashMap<>();
        for (Lease l : table.leases()) if (!expired.contains(l.version())) leases.put(l.version(), l);
        for (Change c : table.committed()) {
            for (Lease l : c.stops()) leases.remove(l.version());
            for (Lease l : c.starts()) leases.put(l.version(), l);
        }
        outside.save(new State(table.nextVersion(), numbers, leases.values().stream().sorted(Comparator.comparingLong(Lease::version)).toList()));
    }
}
