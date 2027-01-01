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
import java.util.Locale;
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
    private static final String STILL_MOVING = "Something else is still moving, try again in a moment";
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

    // Minecraft has 50 milliseconds for a tick. All of these are what a worker needs for one.
    /** A worker that stays above this gives something away. */
    static final double BUSY = 30;
    /** A worker below this has room for more land. */
    static final double ROOM = 20;
    /** Moving something has to take at least this much off the busiest one, or it isn't worth it. */
    private static final double WORTH_IT = 5;
    /** Pieces of a region that take less than this together become one again. */
    static final double QUIET_LAND = 8;
    /** What a new border costs both sides, more or less. */
    private static final double BORDER = 2;
    private static final long BUSY_FOR = 10_000;
    /** If it's already too slow, it doesn't wait that long. */
    private static final double TOO_SLOW = 50;
    private static final long TOO_SLOW_FOR = 4_000;
    /** Land that was just moved or cut stays like that for a while, so it never goes back and forth. */
    private static final long SETTLE = 30_000;
    /** How long players have to be shared unevenly before land follows them, so running past a border does nothing. */
    private static final long UNEVEN_FOR = 5_000;
    /** Land that followed players may change again sooner than land that was too slow. */
    private static final long FOLLOW_SETTLE = 15_000;
    /** Following has to take at least this many players off the worker with the most. */
    private static final double WORTH_FOLLOWING = 1;
    /** What it counts, in players, when someone who follows would still have land of the old worker around them. */
    private static final double LEFT_BEHIND = 0.5;
    /** A worker takes this many players at once. More would have to wait on land that isn't their worker's anymore, and notice it. */
    private static final int MOST_FOLLOWING = 8;
    // Only when regions are made around players. In chunks.
    /** This much around every player always has a lease. Minecraft runs up to 6 chunks around them. */
    static final int NEED = 8;
    /** Land that's farther away than this is given up. */
    static final int KEEP = 12;
    /** How long land without anyone around it stays, for someone who comes right back. */
    private static final long END_AFTER = 10_000;
    /** The same for a part of a region where someone else still is, and for land that only another worker's players need. */
    private static final long TRIM_AFTER = 5_000;
    /** After a change, workers still report the average from before for this long. */
    private static final long OLD_NUMBERS = 6_000;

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
        /** Milliseconds for each tick, without the ups and downs. */
        double load;
        boolean measured;
        /** Until then its numbers are from before the last change, so what was expected counts instead. */
        long oldNumbersUntil;
        /** Since when it's too busy, or 0. */
        long busySince;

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
    /** By version. */
    private final Map<Long, Cost> costs = new HashMap<>();
    /** By version: until when it stays where it is and how it is. */
    private final Map<Long, Long> settled = new HashMap<>();
    /** Regions that should be in one piece again right away: someone asked for it, or it's half done. */
    private final Set<Region> joinAnyway = new HashSet<>();
    /** The most chunks that a region has when it isn't cut. */
    private final long whole;
    /** Regions are made where players are, and end when nobody's there. Otherwise it's always the same regions, and all of the world. */
    private final boolean aroundPlayers;
    /** Someone said where their players are. */
    private boolean lookAgain;
    /** Land that was just given up, and until when nobody else may have it. */
    private final Map<Region, Long> cooling = new HashMap<>();
    /**
     * What the change that's planned now gives up. Its old owner runs it until the change is due. If the master restarts
     * right before that, it has to remember this, or it could give the land to someone else too early.
     */
    private List<Lease> givenUp = List.of();
    /** Leases of a worker that just joined, until it says that it still has them. After a crash it doesn't. */
    private final Set<Long> unsure = new HashSet<>();
    /** By version: since when nobody of its worker's players is around. */
    private final Map<Long, Long> emptySince = new HashMap<>();
    /** By worker: since when some of its land lies together, but doesn't make one rectangle. */
    private final Map<String, Long> raggedSince = new HashMap<>();
    /** By version: since when some of it isn't needed. */
    private final Map<Long, Long> unusedSince = new HashMap<>();
    /** What to say about the change once it's done, or null. */
    private String story;
    /** How long the land stays like that afterwards. */
    private long settle = SETTLE;
    /** Whether land follows the players, also when nobody is busy. */
    private boolean following = true;
    /** Since when one worker has many more players than another, or 0. */
    private long unevenSince;
    /** Workers say where their players are once a second, so looking more often is no use. */
    private long nextFollow;
    private Change change;
    private long restUntil;
    /** In a row. */
    private int failedMoves;
    private long gatherUntil;
    private long mapNumber;

    /** Without any regions, it makes them around players. */
    Cluster(LeaseSettings settings, Region area, List<Region> regions, State saved, Outside outside, long now) {
        this.settings = settings;
        this.area = area;
        this.regions = List.copyOf(regions);
        this.aroundPlayers = regions.isEmpty();
        this.whole = regions.stream().mapToLong(Region::chunks).max().orElse(1);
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
        for (Lease l : leases(w.name)) unsure.add(l.version());
        w.stats = null; // After a crash, the players it had are somewhere else.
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
        lookAgain = true;
        measure(w, stats, now);
        if (w.triggered) {
            w.triggered = false;
            outside.log(name + " is back", false);
        }
        Set<Long> renewed = table.renew(name, versions, now);
        unsure.removeAll(renewed);
        return renewed;
    }

    private void measure(Worker w, Message.Stats stats, long now) {
        if (now >= w.oldNumbersUntil) {
            w.load = w.measured ? w.load * 0.7 + stats.load() * 0.3 : stats.load();
            w.measured = true;
            for (Message.Busy b : stats.regions()) {
                Lease l = lease(b.version()).orElse(null);
                Cost c = Cost.of(b.fromWest(), b.fromNorth());
                if (l != null && l.worker().equals(w.name) && c.fits(l.region())) costs.merge(b.version(), c, (old, next) -> old.blend(next, 0.3));
            }
        }
        if (w.load < BUSY) w.busySince = 0;
        else if (w.busySince == 0) w.busySince = now;
    }

    double cost(Lease lease) {
        Cost c = costs.get(lease.version());
        return c == null ? 0 : c.total();
    }

    /** Land has new leases. Until its workers have measured it, the old numbers say what it probably costs. */
    private void expect(List<Lease> old, List<Lease> next, long now) {
        Map<String, Double> moved = new HashMap<>();
        for (Lease l : next) {
            Cost c = Cost.none(l.region());
            for (Lease o : old) if (costs.containsKey(o.version())) c.addPartOf(o.region(), costs.get(o.version()), l.region());
            // If nobody measured the old ones yet, it stays unknown. That's not the same as quiet.
            if (old.stream().filter(o -> o.region().overlaps(l.region())).allMatch(o -> costs.containsKey(o.version()))) costs.put(l.version(), c);
            moved.merge(l.worker(), c.total(), Double::sum);
        }
        for (Lease o : old) {
            moved.merge(o.worker(), -cost(o), Double::sum);
            costs.remove(o.version());
            settled.remove(o.version());
            running.remove(o.version());
            expired.remove(o.version());
            unusedSince.remove(o.version());
            emptySince.remove(o.version());
            unsure.remove(o.version());
        }
        for (var m : moved.entrySet()) {
            Worker w = workers.get(m.getKey());
            // When it only joined its own land, everything it measures is still right.
            if (w == null || Math.abs(m.getValue()) < 0.01 && aroundPlayers) continue;
            w.load = Math.max(0, w.load + m.getValue());
            w.oldNumbersUntil = now + OLD_NUMBERS;
            w.busySince = 0;
        }
    }

    /** Why is only for the log, if it isn't ok. */
    void ready(long id, String worker, boolean ok, String why, long now) {
        if (!ok) {
            outside.log(worker + " wasn't ready to move land" + (why.isEmpty() ? "" : ": " + why), true);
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
        // Around players it would say this with every few steps they take.
        if (!aroundPlayers) lease(version).ifPresent(l -> outside.log(worker + " runs " + name(l.region()), false));
    }

    // ---- Every few milliseconds ----

    void tick(long now) {
        LeaseTable.Events events = table.advance(now);
        if (!events.executed().isEmpty()) failedMoves = 0;
        for (Change done : events.executed()) {
            boolean told = change != null && change.id() == done.id() && story != null;
            if (told && !story.isEmpty()) outside.log(story, false);
            if (!told) outside.log("Moved " + done.stops().size() + (done.stops().size() == 1 ? " region" : " regions") + " to "
                    + String.join(", ", new java.util.TreeSet<>(done.starts().stream().map(Lease::worker).toList())), false);
            for (Lease l : done.starts()) {
                // Land that was only tidied up stays settled for as long as it was.
                long until = told && !story.isEmpty() ? now + settle : done.stops().stream().filter(o -> o.region().overlaps(l.region()))
                        .mapToLong(o -> settled.getOrDefault(o.version(), 0L)).max().orElse(0);
                if (until > now) settled.put(l.version(), until);
            }
            List<Region> stay = done.starts().stream().map(Lease::region).toList();
            for (Lease o : done.stops()) for (Region r : Zones.without(o.region(), stay)) cooling.put(r, now + settings.margin());
            expect(done.stops(), done.starts(), now);
        }
        for (Change off : events.cancelled()) tellCancelled(off);
        boolean changed = !events.executed().isEmpty() | noteExpired(events.expired());
        if (change != null && (events.executed().contains(change) || events.cancelled().contains(change))) {
            change = null;
            story = null;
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
        if (aroundPlayers) changed |= makeLand(now);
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
        long all = table.leases().stream().mapToLong(l -> l.region().chunks()).sum() + never.stream().mapToLong(Region::chunks).sum();
        long share = Math.ceilDiv(all, able.size() * whole) * whole;
        // Nobody is on it now, so this is the best moment to put pieces together again.
        for (Region r : regions) {
            List<Lease> pieces = pieces(r);
            if (pieces.size() < 2 || !pieces.stream().allMatch(l -> expired.contains(l.version()) && !isCommitted(l)) || !cover(pieces, r)
                    || !isQuiet(pieces)) continue;
            String to = pick(r, able, share);
            for (Lease l : pieces) {
                expired.remove(l.version());
                table.release(l.version());
            }
            Lease one = table.grant(r, to, now);
            expect(pieces, List.of(one), now);
            given.add(one);
        }
        if (now >= gatherUntil) {
            never.sort(order);
            for (Region r : never) given.add(table.grant(r, pick(r, able, share), now));
        }
        boolean ended = false;
        for (Lease l : table.leases().stream().sorted(Comparator.comparing(Lease::region, order)).toList()) {
            if (!expired.contains(l.version()) || isCommitted(l)) continue;
            if (aroundPlayers && people().stream().noneMatch(p -> Zones.around(p.x, p.z, KEEP, area).orElseThrow().overlaps(l.region()))) {
                // Its worker stopped running it a while ago, and nobody's there to need it.
                table.release(l.version());
                expect(List.of(l), List.of(), now);
                ended = true;
                continue;
            }
            // Picked while it still counts as expired. Otherwise it would count for its old owner.
            String to = pick(l.region(), able, share);
            expired.remove(l.version());
            Lease next = table.reassign(l.version(), to, now);
            expect(List.of(l), List.of(next), now);
            given.add(next);
        }
        if (given.isEmpty()) return ended;
        save(); // Before anyone hears about the new versions.
        for (Lease l : given) outside.send(l.worker(), new Message.Grant(l, now));
        Map<String, Integer> counts = new TreeMap<>();
        for (Lease l : given) counts.merge(l.worker(), 1, Integer::sum);
        counts.forEach((worker, count) -> outside.log("Gave " + count + (count == 1 ? " region" : " regions") + " without an owner to " + worker, false));
        return true;
    }

    /** The worker with the most land next to it that still has room, so everyone's land stays in one piece. */
    private String pick(Region region, List<Worker> from, long share) {
        if (aroundPlayers) {
            // Whoever stood there may be with another worker already, and then doesn't have to move again. Someone close to it
            // needs it too, or they'd get a border right next to them.
            Map<String, Long> there = new HashMap<>();
            for (Person p : people()) {
                if (isIn(region, p)) there.merge(p.worker, 1_000L, Long::sum);
                else if (Zones.around(p.x, p.z, KEEP, area).orElseThrow().overlaps(region)) there.merge(p.worker, 1L, Long::sum);
            }
            return from.stream().max(Comparator.comparingLong((Worker w) -> there.getOrDefault(w.name, 0L)).thenComparing(w -> w.load < ROOM)
                    .thenComparing(w -> -w.stats.players().size()).thenComparing(w -> -land(w.name)).thenComparing(w -> w.name, Comparator.reverseOrder())).orElseThrow().name;
        }
        List<Worker> room = from.stream().filter(w -> land(w.name) < share && w.load < ROOM).toList();
        if (room.isEmpty()) room = from.stream().filter(w -> land(w.name) < share).toList();
        return (room.isEmpty() ? from : room).stream().max(Comparator.<Worker>comparingLong(w -> touching(region, w.name))
                .thenComparing(w -> -land(w.name)).thenComparing(w -> w.name, Comparator.reverseOrder())).orElseThrow().name;
    }

    /** One change at a time: first workers that should be empty, then busy ones, then players, then land that was cut and is quiet now. */
    private void balance(long now) {
        List<Worker> able = able(now);
        // Land that's still loading somewhere shouldn't move on already.
        if (able.isEmpty() || !aroundPlayers && table.leases().stream().anyMatch(l -> !running.contains(l.version()))) return;
        if (aroundPlayers) {
            if (!empty(able, now) && !relieve(able, now) && !follow(able, now)) tidy(now);
            return;
        }
        if (!empty(able, now) && !relieve(able, now) && !follow(able, now) && !join(able, now)) spread(able, now);
    }

    private boolean empty(List<Worker> able, long now) {
        for (Worker w : workers.values()) {
            List<Lease> its = leases(w.name).stream().filter(l -> running.contains(l.version())).toList();
            if (!w.draining || its.isEmpty() || !able(w, now, true)) continue;
            long share = Math.ceilDiv(table.leases().stream().mapToLong(l -> l.region().chunks()).sum(), able.size() * whole) * whole;
            // All to one worker at a time. The rest goes with the next change.
            Worker to = able.stream().min(Comparator.<Worker, Boolean>comparing(o -> o.load >= ROOM).thenComparing(o -> land(o.name))).orElseThrow();
            List<Lease> moves = closest(its, to.name, Math.max(1, share - land(to.name)));
            if (moves.isEmpty()) moves = closest(its, to.name, Long.MAX_VALUE).subList(0, 1);
            move(moves, to.name, null, now);
            return true;
        }
        return false;
    }

    /** Something that would make a busy worker faster. Rest is what the busy one keeps, or null if the whole region moves. */
    private record Relief(Lease lease, Region moves, Region rest, Worker to, double cost, double score) {}

    private boolean relieve(List<Worker> able, long now) {
        List<Worker> busy = able.stream().filter(w -> w.busySince != 0 && now - w.busySince >= (w.load >= TOO_SLOW ? TOO_SLOW_FOR : BUSY_FOR))
                .sorted(Comparator.comparingDouble((Worker w) -> -w.load)).toList();
        for (Worker w : busy) {
            Relief best = null;
            for (Lease l : leases(w.name)) {
                if (isSettled(l, now) || !costs.containsKey(l.version())) continue;
                for (Worker to : able) {
                    if (to == w) continue;
                    for (Relief r : reliefs(l, w, to)) if (best == null || r.score < best.score) best = r;
                }
            }
            if (best == null || w.load - best.score < Math.max(WORTH_IT, w.load * 0.15)) continue;
            String why = String.format(Locale.ROOT, ", because %s needed %.0f ms for a tick", w.name, w.load);
            if (best.rest == null) move(List.of(best.lease), best.to.name, "Moved " + name(best.moves) + " to " + best.to.name + why, now);
            else cut(best.lease, best.rest, best.moves, best.to.name, why, now);
            return true;
        }
        return false;
    }

    private List<Relief> reliefs(Lease l, Worker from, Worker to) {
        Region r = l.region();
        Cost c = costs.get(l.version());
        double near = touching(r, to.name) * 0.01; // Only if two are about as good.
        List<Relief> all = new ArrayList<>();
        all.add(new Relief(l, r, null, to, c.total(), after(from, to, c.total()) - near));
        for (Cut cut : cuts(r, c)) {
            // Whoever stands right at a new border is work for both sides.
            double border = BORDER + cut.near * 0.25;
            all.add(new Relief(l, cut.first, cut.second, to, cut.firstCost, after(from, to, cut.firstCost) + border - near));
            all.add(new Relief(l, cut.second, cut.first, to, cut.secondCost, after(from, to, cut.secondCost) + border - near));
        }
        return all;
    }

    /** What the busier of the two would need if this moves. */
    private static double after(Worker from, Worker to, double cost) {
        return Math.max(from.load - cost, to.load + cost);
    }

    /** Shares the players evenly: cuts land between them, or moves it. Groups stay together, that's only cut when it's too slow. */
    private boolean follow(List<Worker> able, long now) {
        if (!following || able.size() < 2 || now < nextFollow) return false;
        nextFollow = now + 1_000;
        List<int[]> players = positions();
        Map<String, Integer> counts = new HashMap<>();
        for (Worker w : able) counts.put(w.name, players(w.name, players));
        List<Worker> most = able.stream().sorted(Comparator.comparingInt((Worker w) -> -counts.get(w.name))).toList();
        int uneven = uneven(players.size(), able.size());
        if (counts.get(most.getFirst().name) - counts.get(most.getLast().name) < uneven) {
            unevenSince = 0;
            return false;
        }
        if (unevenSince == 0) unevenSince = now;
        if (now - unevenSince < UNEVEN_FOR) return false;
        for (Worker w : most) {
            int has = counts.get(w.name);
            Relief best = null;
            for (Lease l : leases(w.name)) {
                if (isSettled(l, now) || !costs.containsKey(l.version()) || players(l.region(), players) == 0) continue;
                for (Worker to : able) {
                    if (has - counts.get(to.name) < uneven) continue;
                    for (Relief r : follows(l, to, has, counts.get(to.name), players)) {
                        if (best != null && r.score >= best.score) continue; // It can only get worse.
                        double score = r.score + (aroundPlayers ? leftBehind(r) * LEFT_BEHIND : 0);
                        if (best == null || score < best.score) best = new Relief(r.lease, r.moves, r.rest, r.to, r.cost, score);
                    }
                }
            }
            if (best == null || has - best.score < WORTH_FOLLOWING - 0.2) continue;
            String why = ", because " + w.name + " had " + has + " players and " + best.to.name + " had " + counts.get(best.to.name);
            if (best.rest == null) move(List.of(best.lease), best.to.name, "Moved " + name(best.moves) + " to " + best.to.name + why, now);
            else cut(best.lease, best.rest, best.moves, best.to.name, why, now);
            settle = FOLLOW_SETTLE;
            unevenSince = 0; // And the next one after a look at how it is then.
            return true;
        }
        return false;
    }

    /**
     * How many of those who'd go along still have other land of the old worker around them. Someone who's on their way
     * there would change to the new worker, and a moment later back again. For one player that isn't worth it. But when
     * many fly around, there's always someone like that, and it can't keep everyone else on a full worker.
     */
    private long leftBehind(Relief r) {
        List<Region> others = leases(r.lease.worker()).stream().filter(l -> l != r.lease).map(Lease::region).toList();
        return people().stream().filter(p -> isIn(r.moves, p)).filter(p -> {
            Region needs = Zones.around(p.x, p.z, NEED, area).orElseThrow();
            return others.stream().anyMatch(needs::overlaps);
        }).count();
    }

    /** With many players, a few more or less on one worker don't matter. */
    private static int uneven(int players, int workers) {
        return Math.max(2, players / workers / 2);
    }

    /** The score is how many players the fuller of the two would have, and a bit more if it isn't a nice place for a border. */
    private List<Relief> follows(Lease l, Worker to, int has, int other, List<int[]> players) {
        Region r = l.region();
        double near = Math.min(0.09, touching(r, to.name) * 0.002);
        List<Relief> all = new ArrayList<>();
        int here = players(r, players);
        if (to.load + cost(l) < ROOM && isWorthIt(here, has, other)) all.add(new Relief(l, r, null, to, cost(l), Math.max(has - here, other + here) - near));
        for (Cut cut : cuts(r, costs.get(l.version()))) {
            int first = players(cut.first, players);
            // Everyone who's two chunks or less from the line would see the other side all the time.
            boolean west = cut.first.maxX() != r.maxX();
            int line = west ? cut.second.minX() : cut.second.minZ();
            long close = players.stream().filter(p -> isIn(r, p) && (west ? p[0] : p[1]) >= line - 2 && (west ? p[0] : p[1]) < line + 2).count();
            // Of all the lines between two groups, the one that cuts the land most evenly.
            double border = 0.1 + close * 0.5 + 0.05 * Math.abs(cut.first.chunks() - cut.second.chunks()) / r.chunks();
            if (to.load + cut.firstCost < ROOM && isWorthIt(first, has, other)) all.add(new Relief(l, cut.first, cut.second, to, cut.firstCost, Math.max(has - first, other + first) + border - near));
            int second = here - first;
            if (to.load + cut.secondCost < ROOM && isWorthIt(second, has, other)) all.add(new Relief(l, cut.second, cut.first, to, cut.secondCost, Math.max(has - second, other + second) + border - near));
        }
        return all;
    }

    /** Not when most of them only trade places, like a whole crowd that goes from one worker to an empty one. */
    private static boolean isWorthIt(int moving, int has, int other) {
        return moving > 0 && moving <= MOST_FOLLOWING && has - Math.max(has - moving, other + moving) >= moving / 2.0;
    }

    /** The chunk of every player. Which worker says it doesn't matter, so this is right at any moment, also during a change. */
    private List<int[]> positions() {
        List<int[]> all = new ArrayList<>();
        for (Worker w : workers.values()) {
            if (w.connected && !w.off && w.stats != null) for (Message.Online p : w.stats.players()) all.add(new int[] {p.x() >> 4, p.z() >> 4});
        }
        return all;
    }

    private static boolean isIn(Region r, int[] chunk) {
        return chunk[0] >= r.minX() && chunk[0] <= r.maxX() && chunk[1] >= r.minZ() && chunk[1] <= r.maxZ();
    }

    private static int players(Region r, List<int[]> players) {
        return (int) players.stream().filter(p -> isIn(r, p)).count();
    }

    private int players(String worker, List<int[]> players) {
        return leases(worker).stream().mapToInt(l -> players(l.region(), players)).sum();
    }

    /** Whether players would be shared so unevenly after this that the land would follow them right back. */
    private boolean makesUneven(List<Lease> moves, String to, List<Worker> able) {
        if (!following) return false;
        List<int[]> players = positions();
        int moving = moves.stream().mapToInt(l -> players(l.region(), players)).sum();
        if (moving == 0) return false;
        int after = players(to, players) + moving;
        return able.stream().filter(w -> !w.name.equals(to)).mapToInt(w -> players(w.name, players)
                - moves.stream().filter(l -> l.worker().equals(w.name)).mapToInt(l -> players(l.region(), players)).sum()).anyMatch(left -> after - left >= uneven(players.size(), able.size()));
    }

    /** Near is what the two rows on each side of the line cost. */
    private record Cut(Region first, Region second, double firstCost, double secondCost, double near) {}

    private List<Cut> cuts(Region r, Cost c) {
        List<Cut> all = new ArrayList<>();
        int side = settings.smallestSide();
        double total = c.total();
        for (int i = side; i <= r.sizeX() - side; i++) {
            if (aroundPlayers && !Zones.isOnGrid(r.minX() + i, area.minX())) continue;
            List<Region> halves = r.splitAtX(r.minX() + i);
            double first = Cost.sum(c.fromWest(), 0, i);
            all.add(new Cut(halves.get(0), halves.get(1), first, total - first, Cost.sum(c.fromWest(), i - 2, i + 2)));
        }
        for (int i = side; i <= r.sizeZ() - side; i++) {
            if (aroundPlayers && !Zones.isOnGrid(r.minZ() + i, area.minZ())) continue;
            List<Region> halves = r.splitAtZ(r.minZ() + i);
            double first = Cost.sum(c.fromNorth(), 0, i);
            all.add(new Cut(halves.get(0), halves.get(1), first, total - first, Cost.sum(c.fromNorth(), i - 2, i + 2)));
        }
        return all;
    }

    // ---- Land around players ----

    private record Person(String worker, int x, int z) {}

    /** Everyone in the world, with the worker they're on now. */
    private List<Person> people() {
        List<Person> all = new ArrayList<>();
        for (Worker w : workers.values()) {
            if (!w.connected || w.off || w.stats == null) continue;
            for (Message.Online p : w.stats.players()) {
                Person one = new Person(w.name, p.x() >> 4, p.z() >> 4);
                if (isIn(area, one)) all.add(one);
            }
        }
        return all;
    }

    private static boolean isIn(Region r, Person p) {
        return p.x >= r.minX() && p.x <= r.maxX() && p.z >= r.minZ() && p.z <= r.maxZ();
    }

    /** Everyone by the worker whose land they're on, whoever they're connected to. Those on nobody's land aren't in it. */
    private Map<String, List<Zones.Need<Person>>> needs(List<Person> people, int far) {
        Map<String, List<Zones.Need<Person>>> all = new TreeMap<>();
        for (Person p : people) {
            for (Lease l : table.leases()) {
                if (expired.contains(l.version()) || unsure.contains(l.version()) || !isIn(l.region(), p)) continue;
                all.computeIfAbsent(nextWorker(l, p), w -> new ArrayList<>()).add(new Zones.Need<>(Zones.around(p.x, p.z, far, area).orElseThrow(), p));
            }
        }
        return all;
    }

    /** Who runs the land under someone after the change that's planned now. What's ahead of them should be with the same worker. */
    private String nextWorker(Lease l, Person p) {
        if (change == null || !change.stops().contains(l)) return l.worker();
        return change.starts().stream().filter(s -> isIn(s.region(), p)).map(Lease::worker).findFirst().orElse(l.worker());
    }

    /** Whoever comes close to land without a lease gets it before they're there. It goes to the worker they're on, if that has room. */
    private boolean makeLand(long now) {
        cooling.values().removeIf(until -> now >= until);
        if (!lookAgain) return false;
        List<Worker> able = able(now);
        if (able.isEmpty()) return false;
        lookAgain = !cooling.isEmpty(); // Something may have to wait for that.
        List<Person> people = people();
        Map<String, List<Zones.Need<Person>>> needs = needs(people, NEED);
        for (String name : List.copyOf(needs.keySet())) if (able.stream().noneMatch(w -> w.name.equals(name))) needs.remove(name);
        Set<Lease> fresh = new HashSet<>();
        for (Person p : people) {
            if (table.leases().stream().anyMatch(l -> isIn(l.region(), p))) continue;
            // With friends who are close. Otherwise with the worker that has the fewest players, so everyone's spread out from the start.
            String to = needs.entrySet().stream().filter(e -> e.getValue().stream().anyMatch(n -> isIn(n.square(), p))).map(Map.Entry::getKey).findFirst()
                    .orElseGet(() -> able.stream().min(Comparator.comparing((Worker w) -> w.load >= ROOM).thenComparing(w -> needs.getOrDefault(w.name, List.of()).size())
                            .thenComparing(w -> !w.name.equals(p.worker)).thenComparing(w -> w.load)).orElseThrow().name);
            needs.computeIfAbsent(to, w -> new ArrayList<>()).add(new Zones.Need<>(Zones.around(p.x, p.z, NEED, area).orElseThrow(), p));
        }
        List<Lease> given = new ArrayList<>();
        needs.forEach((worker, its) -> {
            for (Zones.Group<Person> g : Zones.groups(its)) {
                if (Zones.without(g.box(), taken()).isEmpty()) continue;
                // As much as makes one rectangle with what's there already, so it can be joined.
                Region all = g.box();
                boolean first = true;
                for (Lease l : leases(worker)) {
                    if (g.members().stream().noneMatch(p -> isIn(l.region(), p))) continue;
                    all = Zones.box(all, l.region());
                    first = false;
                }
                for (Region r : Zones.without(all, taken())) given.add(table.grant(r, worker, now));
                if (first) outside.log("Made a region for " + g.members().size() + (g.members().size() == 1 ? " player" : " players") + " on " + worker, false);
            }
        });
        if (given.isEmpty()) return false;
        save(); // Before anyone hears about the new versions.
        for (Lease l : given) outside.send(l.worker(), new Message.Grant(l, now));
        return true;
    }

    private List<Region> taken() {
        List<Region> all = new ArrayList<>(table.leases().stream().map(Lease::region).toList());
        all.addAll(cooling.keySet());
        return all;
    }

    /** Joins what belongs together, gives up what nobody needs anymore, and hands over what only someone else needs. All in one change. */
    private void tidy(long now) {
        List<Lease> free = table.leases().stream().filter(l -> running.contains(l.version()) && !expired.contains(l.version()) && able(workers.get(l.worker()), now, true)).toList();
        Map<String, List<Region>> boxes = new TreeMap<>();
        Map<Region, List<Person>> members = new HashMap<>();
        needs(people(), KEEP).forEach((worker, its) -> boxes.put(worker, Zones.groups(its).stream().map(g -> {
            members.put(g.box(), g.members());
            return g.box();
        }).toList()));
        List<Lease> stops = new ArrayList<>();
        List<LeaseTable.Placement> starts = new ArrayList<>();
        List<String> ended = new ArrayList<>();
        for (Worker w : workers.values()) {
            List<Region> mine = boxes.getOrDefault(w.name, List.of());
            List<Lease> used = new ArrayList<>();
            for (Lease l : free) {
                if (!l.worker().equals(w.name)) continue;
                if (mine.stream().anyMatch(b -> b.overlaps(l.region()))) {
                    used.add(l);
                    emptySince.remove(l.version());
                    if (Zones.without(l.region(), mine).isEmpty()) unusedSince.remove(l.version());
                    else unusedSince.putIfAbsent(l.version(), now);
                    continue;
                }
                // Someone who's just changing to another worker isn't on anyone's list for a moment.
                long since = emptySince.computeIfAbsent(l.version(), v -> now);
                if (now - since < TRIM_AFTER) continue;
                LeaseTable.Placement other = able(now).stream().filter(o -> o != w).flatMap(o -> boxes.getOrDefault(o.name, List.of()).stream()
                                .flatMap(b -> b.overlap(l.region()).stream()).map(r -> new LeaseTable.Placement(r, o.name)))
                        .max(Comparator.comparingLong(p -> p.region().chunks())).orElse(null);
                if (other != null && fits(other.region(), List.of(l))) {
                    stops.add(l);
                    starts.add(other);
                } else if (other == null && now - since >= END_AFTER) {
                    stops.add(l);
                    ended.add(name(l.region()));
                }
            }
            List<Region> then = new ArrayList<>();
            boolean ragged = false;
            for (Region b : mine) {
                List<Region> kept = Zones.join(used.stream().flatMap(l -> l.region().overlap(b).stream()).toList());
                if (kept.size() > 1) {
                    // Without what's only kept in case someone turns around, it's often one rectangle.
                    List<Region> needed = Zones.groups(members.get(b).stream().map(p -> new Zones.Need<>(Zones.around(p.x, p.z, NEED, area).orElseThrow(), p)).toList())
                            .stream().flatMap(g -> Zones.join(used.stream().flatMap(l -> l.region().overlap(g.box()).stream()).toList()).stream()).toList();
                    if (needed.size() < kept.size()) {
                        ragged = true;
                        if (now - raggedSince.getOrDefault(w.name, now) >= TRIM_AFTER) kept = needed;
                    }
                }
                then.addAll(kept);
            }
            if (ragged) raggedSince.putIfAbsent(w.name, now);
            else raggedSince.remove(w.name);
            List<Lease> changes = used.stream().filter(l -> !then.contains(l.region())).toList();
            then.removeIf(r -> used.stream().anyMatch(l -> l.region().equals(r)));
            boolean trims = changes.stream().anyMatch(l -> now - unusedSince.getOrDefault(l.version(), now) >= TRIM_AFTER);
            if (changes.isEmpty() || then.size() >= changes.size() && !trims || !then.stream().allMatch(r -> fits(r, changes))) continue;
            stops.addAll(changes);
            for (Region r : then) starts.add(new LeaseTable.Placement(r, w.name));
        }
        if (stops.isEmpty()) return;
        for (String name : ended) outside.log("Nobody is at " + name + " anymore, so it has no lease", false);
        change = table.schedule(stops.stream().map(Lease::version).toList(), starts, now + LEAD, now, true);
        List<Region> stay = starts.stream().map(LeaseTable.Placement::region).toList();
        givenUp = stops.stream().flatMap(l -> Zones.without(l.region(), stay).stream().map(r -> new Lease(table.reserveVersion(), r, l.worker()))).toList();
        story = "";
        save();
        for (String worker : change.workers()) outside.prepare(worker, change);
    }

    /** Too small ones are only allowed if they were like that before. */
    private boolean fits(Region r, List<Lease> before) {
        return Math.min(r.sizeX(), r.sizeZ()) >= settings.smallestSide() || before.stream().anyMatch(l -> l.region().equals(r));
    }

    /** Puts pieces together again once they're quiet. If they're on different workers, one of them gets all first. */
    private boolean join(List<Worker> able, long now) {
        for (Region r : regions) {
            List<Lease> pieces = pieces(r);
            if (pieces.size() < 2) {
                joinAnyway.remove(r);
                continue;
            }
            boolean anyway = joinAnyway.contains(r);
            if (!cover(pieces, r) || !anyway && (!isQuiet(pieces) || pieces.stream().anyMatch(l -> isSettled(l, now)))) continue;
            Worker to = able.stream().filter(w -> pieces.stream().anyMatch(l -> l.worker().equals(w.name)))
                    .max(Comparator.comparingLong(w -> pieces.stream().filter(l -> l.worker().equals(w.name)).mapToLong(l -> l.region().chunks()).sum())).orElse(null);
            if (to == null) continue;
            List<Lease> others = pieces.stream().filter(l -> !l.worker().equals(to.name)).toList();
            if (others.isEmpty()) {
                joinAnyway.remove(r);
                schedule(pieces, List.of(new LeaseTable.Placement(r, to.name)), "Put " + name(r) + " together again on " + to.name, now);
                if (following) settle = FOLLOW_SETTLE;
                return true;
            }
            if (!anyway && (to.load + others.stream().mapToDouble(this::cost).sum() >= ROOM || makesUneven(others, to.name, able))) continue;
            joinAnyway.add(r); // Right after this, before anything else wants to move them.
            move(others, to.name, "Moved the pieces of " + name(r) + " to " + to.name, now);
            return true;
        }
        return false;
    }

    /** When nobody is busy, everyone gets about the same amount of land. */
    private void spread(List<Worker> able, long now) {
        List<Worker> room = able.stream().filter(w -> w.load < ROOM).toList();
        if (room.isEmpty()) return;
        Worker least = room.stream().min(Comparator.comparingLong(w -> land(w.name))).orElseThrow();
        for (Worker most : able.stream().sorted(Comparator.comparingLong((Worker w) -> -land(w.name)).thenComparing(w -> w.name, Comparator.reverseOrder())).toList()) {
            long much = land(most.name) - land(least.name);
            if (much < 2 * whole) return;
            List<Lease> free = leases(most.name).stream().filter(l -> !isSettled(l, now) && least.load + cost(l) < ROOM).toList();
            List<Lease> moves = closest(free, least.name, much / 2);
            // Many small ones could still be too much together.
            while (!moves.isEmpty() && least.load + moves.stream().mapToDouble(this::cost).sum() >= ROOM) moves = moves.subList(0, moves.size() - 1);
            while (!moves.isEmpty() && makesUneven(moves, least.name, able)) moves = moves.subList(0, moves.size() - 1);
            if (moves.isEmpty()) continue;
            move(moves, least.name, null, now);
            return;
        }
    }

    /** The regions that are best to move: few players on them, next to the new owner's land, and at the edge of the old one's. */
    private List<Lease> closest(List<Lease> from, String to, long chunks) {
        List<Lease> left = new ArrayList<>(from);
        List<Lease> chosen = new ArrayList<>();
        while (true) {
            long room = chunks - chosen.stream().mapToLong(l -> l.region().chunks()).sum();
            Lease best = left.stream().filter(l -> l.region().chunks() <= room).min(Comparator.<Lease>comparingLong(l -> {
                long gain = touching(l.region(), to) + chosen.stream().mapToLong(c -> touching(l.region(), c.region())).sum();
                long loss = left.stream().mapToLong(o -> touching(l.region(), o.region())).sum();
                return players(l) * 1_000L + loss - gain;
            }).thenComparing(l -> -l.region().minX()).thenComparing(l -> -l.region().minZ())).orElse(null);
            if (best == null) return chosen;
            left.remove(best);
            chosen.add(best);
        }
    }

    private void move(List<Lease> leases, String to, String story, long now) {
        schedule(leases, leases.stream().map(l -> new LeaseTable.Placement(l.region(), to)).toList(), story, now);
    }

    private void cut(Lease lease, Region stays, Region moves, String to, String why, long now) {
        schedule(List.of(lease), List.of(new LeaseTable.Placement(stays, lease.worker()), new LeaseTable.Placement(moves, to)),
                "Cut " + name(lease.region()) + " in two: " + name(moves) + " (" + moves.sizeX() + " x " + moves.sizeZ() + " chunks) goes to " + to + why, now);
    }

    /** Without a story it only says what moved. With one, the land also stays like that for a while. */
    private void schedule(List<Lease> stops, List<LeaseTable.Placement> starts, String story, long now) {
        change = table.schedule(stops.stream().map(Lease::version).toList(), starts, now + LEAD, now);
        givenUp = List.of();
        this.story = story;
        this.settle = SETTLE;
        save();
        for (String worker : change.workers()) outside.prepare(worker, change);
    }

    /** Its change happens for sure, so it isn't free, also if it ran out just before that. */
    private boolean isCommitted(Lease l) {
        return table.committed().stream().anyMatch(c -> c.stops().contains(l));
    }

    /** Only if they're all measured. After a restart, the master doesn't know anything about them at first. */
    private boolean isQuiet(List<Lease> pieces) {
        return pieces.stream().allMatch(l -> costs.containsKey(l.version())) && pieces.stream().mapToDouble(this::cost).sum() < QUIET_LAND;
    }

    private boolean isSettled(Lease l, long now) {
        return now < settled.getOrDefault(l.version(), 0L) || !running.contains(l.version());
    }

    /** What a region was cut into, or only itself. */
    private List<Lease> pieces(Region r) {
        return table.leases().stream().filter(l -> r.contains(l.region())).toList();
    }

    /** They never overlap, so counting is enough. */
    private static boolean cover(List<Lease> pieces, Region r) {
        return pieces.stream().mapToLong(l -> l.region().chunks()).sum() == r.chunks();
    }

    private long land(String worker) {
        return leases(worker).stream().mapToLong(l -> l.region().chunks()).sum();
    }

    private void cancel(long id, long now) {
        if (!table.cancel(id)) return;
        if (change != null && change.id() == id) {
            tellCancelled(change);
            change = null;
            story = null;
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
        if (change != null || !running.contains(lease.version())) return STILL_MOVING;
        move(List.of(lease), to, null, now);
        restUntil = 0;
        return null;
    }

    /** Cuts a region where both halves are about as busy, and gives one of them to a worker. */
    String split(String region, String to, long now) {
        Lease lease = lease(region).orElse(null);
        Worker w = workers.get(to);
        if (lease == null) return "There's no region " + region;
        if (w == null || !able(w, now, false)) return to + " can't take regions right now";
        if (change != null || !running.contains(lease.version())) return STILL_MOVING;
        Region r = lease.region();
        double total = cost(lease);
        // Land that nobody is on is cut in the middle.
        Cut best = cuts(r, costs.getOrDefault(lease.version(), Cost.none(r))).stream().min(Comparator.comparingDouble(c -> Math.abs(c.firstCost - c.secondCost)
                + (total + 1) * Math.abs(c.first.chunks() - c.second.chunks()) / r.chunks() + c.near * 0.25)).orElse(null);
        if (best == null) return region + " is too small to cut";
        cut(lease, best.first, best.second, to, "", now);
        restUntil = 0;
        return null;
    }

    void follow(boolean on) {
        following = on;
        unevenSince = 0;
    }

    /** Puts all pieces of a region together again, as soon as it can. */
    String join(String region) {
        Lease lease = lease(region).orElse(null);
        if (lease == null) return "There's no region " + region;
        if (aroundPlayers) return "Regions around players join by themselves";
        Region whole = regions.stream().filter(r -> r.contains(lease.region())).findFirst().orElse(null);
        if (whole == null || pieces(whole).size() < 2) return region + " isn't cut";
        joinAnyway.add(whole);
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

    Region area() {
        return area;
    }

    /** Whether its worker has loaded it. */
    boolean runs(Lease lease) {
        return running.contains(lease.version());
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
            // Nobody renews these, so after a restart they end by themselves.
            if (c.equals(change)) for (Lease l : givenUp) leases.put(l.version(), l);
        }
        outside.save(new State(table.nextVersion(), numbers, leases.values().stream().sorted(Comparator.comparingLong(Lease::version)).toList()));
    }
}
