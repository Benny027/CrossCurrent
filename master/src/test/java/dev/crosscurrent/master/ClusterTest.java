package dev.crosscurrent.master;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.*;
import dev.crosscurrent.protocol.Message;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs the master with pretend workers, a pretend clock and a slow, unreliable network. */
class ClusterTest {
    private static final Region AREA = Region.between(Dimension.OVERWORLD, -24, -16, 23, 15);
    private static final List<Region> REGIONS = Master.cut(AREA, 12, 16);
    private static final int STEP = 20;

    private final Random random = new Random(5);
    private long now = 1_000_000;
    private State saved = State.fresh(now);
    private Cluster master;
    private int masterRun;
    private final Map<String, Fake> workers = new TreeMap<>();
    private final List<String> triggers = new ArrayList<>();
    private Message.RoutingMap map;
    /** Players and what each of them costs, in milliseconds for each tick. */
    private final Map<ChunkPos, Double> crowd = new HashMap<>();
    /** Players that cost nothing. */
    private final List<ChunkPos> people = new ArrayList<>();
    private int saves;
    private final List<String> said = new ArrayList<>();

    private record Later(long at, Runnable what) {}

    /** Messages arrive in order, but late. */
    private final class Wire {
        final ArrayDeque<Later> queue = new ArrayDeque<>();

        void send(Runnable what) {
            long at = now + random.nextInt(60);
            if (!queue.isEmpty()) at = Math.max(at, queue.getLast().at());
            queue.add(new Later(at, what));
        }

        void deliver() {
            while (!queue.isEmpty() && queue.getFirst().at() <= now) queue.removeFirst().what().run();
        }
    }

    private final class Fake {
        final String name;
        final Wire in = new Wire();
        final Wire out = new Wire();
        HeldLeases held;
        final Map<Long, Change> planned = new HashMap<>();
        final Set<Long> loaded = new HashSet<>();
        long frozenUntil;
        boolean alive = true;
        boolean off;

        Fake(String name) {
            this.name = name;
            held = new HeldLeases(name, LeaseSettings.DEFAULT);
        }

        void arrived(Message m) {
            switch (m) {
                case Message.Grant g -> held.granted(g.lease(), g.grantedAt());
                case Message.Commit c -> { if (planned.containsKey(c.change())) held.committed(planned.remove(c.change())); }
                case Message.Cancel c -> { planned.remove(c.change()); held.cancelled(c.change()); }
                case Message.Welcome w -> loaded.clear(); // It says again what it runs, because the master may have restarted.
                case Message.TurnOff t -> { off = true; alive = false; }
                default -> {}
            }
        }

        void step() {
            if (!alive || now < frozenUntil) return;
            in.deliver();
            for (Lease l : held.running(now)) if (loaded.add(l.version())) out.send(() -> master.running(name, l.version()));
            if (now % 1_000 == 0) {
                long asked = now;
                List<Long> versions = held.toRenew(now);
                int run = masterRun;
                Message.Stats stats = stats(held.running(now));
                out.send(() -> {
                    Set<Long> ok = master.renew(name, versions, stats, now);
                    if (run == masterRun) in.send(() -> held.renewed(ok, asked));
                });
            }
        }
    }

    private Message.Stats stats(List<Lease> leases) {
        double load = 2;
        List<Message.Busy> regions = new ArrayList<>();
        List<Message.Online> here = new ArrayList<>();
        for (Lease l : leases) {
            Region r = l.region();
            int[] x = new int[(int) r.sizeX()], z = new int[(int) r.sizeZ()];
            for (var c : crowd.entrySet()) {
                if (!r.contains(c.getKey())) continue;
                double cost = c.getValue() * (0.85 + random.nextDouble() * 0.3); // It's never quite the same.
                load += cost;
                x[c.getKey().x() - r.minX()] += (int) (cost * 1000);
                z[c.getKey().z() - r.minZ()] += (int) (cost * 1000);
            }
            regions.add(new Message.Busy(l.version(), 0, 0, 0, x, z));
            for (ChunkPos p : people) if (r.contains(p)) here.add(new Message.Online(new UUID(0, here.size()), "Someone", 0, p.x() * 16 + 3, p.z() * 16 + 3));
        }
        return new Message.Stats(20, load, 0, 0, 0, 0, 0, 0, 0, here, regions);
    }

    private double load(String worker) {
        List<Lease> has = workers.get(worker).held.running(now);
        return crowd.entrySet().stream().filter(c -> has.stream().anyMatch(l -> l.region().contains(c.getKey()))).mapToDouble(Map.Entry::getValue).sum();
    }

    /** Players spread around a place. */
    private void gather(int x, int z, int around, int players, double cost) {
        for (int i = 0; i < players; i++) {
            crowd.merge(new ChunkPos(Dimension.OVERWORLD, Math.clamp(x + (int) (random.nextGaussian() * around), -24, 23), Math.clamp(z + (int) (random.nextGaussian() * around), -16, 15)), cost, Double::sum);
        }
    }

    private long land() {
        return workers.values().stream().filter(f -> f.alive).flatMap(f -> f.held.running(now).stream()).mapToLong(l -> l.region().chunks()).sum();
    }

    private void startMaster() {
        masterRun++;
        int run = masterRun;
        master = new Cluster(LeaseSettings.DEFAULT, AREA, REGIONS, saved, new Cluster.Outside() {
            @Override public void send(String worker, Message m) {
                Fake f = workers.get(worker);
                if (f != null && f.alive) f.in.send(() -> f.arrived(m));
            }
            @Override public void prepare(String worker, Change c) {
                Fake f = workers.get(worker);
                if (f == null || !f.alive) return;
                f.in.send(() -> {
                    boolean ok = f.held.prepare(c, now);
                    if (ok) f.planned.put(c.id(), c);
                    f.out.send(() -> { if (run == masterRun) master.ready(c.id(), worker, ok, now); });
                });
            }
            @Override public void map(Message.RoutingMap m) { map = m; }
            @Override public void save(State s) { assertTrue(s.next() >= saved.next()); saved = s; saves++; }
            @Override public void log(String text, boolean warning) { said.add(text); }
            @Override public void triggered(String worker, String reason) { triggers.add(worker); }
        }, now);
    }

    private Fake join(String name) {
        Fake f = new Fake(name);
        workers.put(name, f);
        master.joined(new Message.Hello(0, "worker", name, "127.0.0.1", 1, 2), now);
        return f;
    }

    private void run(long millis) {
        for (long end = now + millis; now < end; now += STEP) {
            for (Fake f : workers.values()) { f.out.deliver(); f.step(); }
            if (master != null) master.tick(now);
            check();
        }
    }

    /** The one thing that may never happen: two workers running the same land. */
    private void check() {
        List<Lease> all = new ArrayList<>();
        for (Fake f : workers.values()) {
            if (!f.alive || now < f.frozenUntil) continue; // Not running anything.
            for (Lease l : f.held.running(now)) {
                for (Lease o : all) if (o.region().overlaps(l.region())) fail(o + " and " + l + " both run");
                all.add(l);
            }
        }
    }

    private int runs(String worker) { return workers.get(worker).held.running(now).size(); }

    private int owned() { return workers.values().stream().filter(f -> f.alive).mapToInt(f -> f.held.running(now).size()).sum(); }

    @Test
    void landIsSharedFairlyAndInOnePiece() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(5_000);
        assertEquals(8, REGIONS.size());
        assertEquals(4, runs("worker-a"));
        assertEquals(4, runs("worker-b"));
        for (Lease l : workers.get("worker-a").held.running(now)) assertTrue(l.region().maxX() < 0, "a should have the west");
        assertEquals(8, map.leases().size());
        join("worker-c");
        run(30_000);
        assertEquals(8, owned());
        for (String w : workers.keySet()) assertTrue(runs(w) >= 2, w + " has " + runs(w));
        assertTrue(triggers.isEmpty());
    }

    @Test
    void aCrashedWorkersLandGoesToTheOthers() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        workers.get("worker-a").alive = false;
        master.left("worker-a");
        run(9_000);
        assertEquals(4, owned()); // Too early: it could still be running it.
        run(3_000);
        assertEquals(8, runs("worker-b"));
        assertEquals(List.of("worker-a"), triggers);
        join("worker-a");
        run(10_000);
        assertEquals(4, runs("worker-a"));
        assertEquals(8, owned());
    }

    @Test
    void aMasterRestartChangesNothing() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        List<Lease> before = workers.get("worker-a").held.running(now);
        run(3_000);
        startMaster();
        for (Fake f : workers.values()) master.joined(new Message.Hello(0, "worker", f.name, "127.0.0.1", 1, 2), now);
        run(30_000);
        assertEquals(before, workers.get("worker-a").held.running(now));
        assertEquals(8, owned());
        assertTrue(triggers.isEmpty());
    }

    /** However the land was shared before, after everything was off the border is one straight line again. */
    @Test
    void aFullRestartNeverMakesAPatchwork() {
        for (int before = 0; before < 6_561; before += before < 256 ? 1 : 23) {
            // The first 256 only had two workers. The rest also had a third one that doesn't come back.
            int base = before < 256 ? 2 : 3;
            for (int[] late : new int[][] {{2_000, 2_200}, {9_700, 10_400}, {12_000, 11_500}, {9_000, 25_000}}) {
                List<Lease> leases = new ArrayList<>();
                for (int i = 0, left = before; i < REGIONS.size(); i++, left /= base) {
                    leases.add(new Lease(100 + i, REGIONS.get(i), List.of("worker-a", "worker-b", "worker-c").get(left % base)));
                }
                saved = new State(200, List.of("worker-a", "worker-b", "worker-c"), leases);
                workers.clear();
                startMaster();
                String first = late[0] < late[1] ? "worker-a" : "worker-b";
                run(Math.min(late[0], late[1]));
                join(first);
                run(Math.abs(late[0] - late[1]));
                join(first.equals("worker-a") ? "worker-b" : "worker-a");
                run(20_000);
                String what = "Shared like " + before + " before, joined after " + Arrays.toString(late) + ", now " + map.leases();
                assertEquals(4, runs("worker-a"), what);
                assertEquals(4, runs("worker-b"), what);
                String west = map.leases().stream().filter(l -> l.region().maxX() < 0).map(Lease::worker).distinct().reduce("", String::concat);
                assertTrue(west.equals("worker-a") || west.equals("worker-b"), what);
            }
        }
    }

    @Test
    void commands() {
        startMaster();
        join("worker-a");
        assertNotNull(master.drain("worker-a", false, now));
        join("worker-b");
        run(10_000);
        String region = Cluster.name(workers.get("worker-a").held.running(now).getFirst().region());
        assertNull(master.move(region, "worker-b", now));
        run(1_900);
        assertEquals(5, runs("worker-b"));
        run(20_000); // The balancing may move something back.
        assertEquals(4, runs("worker-b"));
        assertNull(master.drain("worker-b", true, now));
        run(15_000);
        assertEquals(8, runs("worker-a"));
        assertTrue(workers.get("worker-b").off);
        assertTrue(triggers.isEmpty());
        assertNotNull(master.move("overworld.9.9", "worker-a", now));
    }

    @Test
    void aCrowdIsSharedAndLaterEverythingIsWholeAgain() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c", "worker-d")) join(w);
        run(15_000);
        gather(-18, -8, 3, 100, 0.8); // 80 ms in one region
        run(120_000);
        for (String w : workers.keySet()) assertTrue(load(w) < 36, w + " still needs " + load(w) + ", " + said);
        assertEquals(48 * 32, land());
        assertTrue(map.leases().size() > 8);
        int before = saves;
        run(300_000);
        assertEquals(before, saves, "It found a good way and stays like that: " + said);
        crowd.clear();
        said.clear();
        run(180_000);
        assertTrue(said.stream().filter(t -> !t.contains(" runs ")).count() <= 5, "It gets there without detours: " + said);
        assertEquals(REGIONS.stream().sorted(Comparator.comparing(Region::toString)).toList(),
                map.leases().stream().map(Lease::region).sorted(Comparator.comparing(Region::toString)).toList());
        for (String w : workers.keySet()) assertEquals(2, runs(w), w);
        assertTrue(triggers.isEmpty());
    }

    /** A new master knows who has what, but not how busy it is. That may not look like quiet land. */
    @Test
    void aRestartDoesntPutACrowdTogether() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c", "worker-d")) join(w);
        run(15_000);
        gather(-18, -8, 3, 100, 0.8);
        run(120_000);
        List<Lease> before = map.leases();
        assertTrue(before.size() > 8);
        said.clear();
        startMaster();
        run(60_000);
        assertEquals(before.stream().map(Lease::region).collect(java.util.stream.Collectors.toSet()),
                map.leases().stream().map(Lease::region).collect(java.util.stream.Collectors.toSet()), "It's all still like before: " + said);
    }

    @Test
    void busyRegionsMoveInOnePieceIfThatsEnough() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        // Both on the same worker, 20 ms each.
        List<Lease> mine = workers.get("worker-a").held.running(now);
        for (Lease l : mine.subList(0, 2)) crowd.put(new ChunkPos(Dimension.OVERWORLD, l.region().minX() + 5, l.region().minZ() + 5), 20.0);
        run(60_000);
        assertEquals(20, load("worker-a"));
        assertEquals(20, load("worker-b"));
        assertEquals(8, map.leases().size(), "Nothing had to be cut");
    }

    @Test
    void whatCantBeSharedStaysWhereItIs() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        crowd.put(new ChunkPos(Dimension.OVERWORLD, -10, -10), 70.0); // All in one chunk
        run(60_000);
        int before = saves;
        run(300_000);
        assertEquals(before, saves, "Moving it around wouldn't help: " + said);
        assertEquals(48 * 32, land());
    }

    /** A player's cost that goes up and down around the limits may not make land go back and forth. */
    @Test
    void itDoesntGoBackAndForth() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c")) join(w);
        run(15_000);
        said.clear();
        for (int minute = 0; minute < 60; minute++) {
            crowd.clear();
            gather(-12, 0, 5, 40, 0.65 + random.nextDouble() * 0.3); // 26 to 38 ms
            run(60_000);
        }
        long changes = said.stream().filter(t -> t.startsWith("Moved") || t.startsWith("Cut") || t.startsWith("Put")).count();
        assertTrue(changes <= 40, changes + " changes in an hour: " + said);
    }

    private void person(int x, int z) {
        people.add(new ChunkPos(Dimension.OVERWORLD, x, z));
    }

    private int people(String worker) {
        List<Lease> has = workers.get(worker).held.running(now);
        return (int) people.stream().filter(p -> has.stream().anyMatch(l -> l.region().contains(p))).count();
    }

    private long changes() {
        return said.stream().filter(t -> t.startsWith("Moved") || t.startsWith("Cut") || t.startsWith("Put")).count();
    }

    @Test
    void landFollowsThePlayersAndIsWholeAgainWithoutThem() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c", "worker-d")) join(w);
        run(15_000);
        // Four players, each in their own corner of one region.
        person(-23, -15);
        person(-14, -15);
        person(-23, -2);
        person(-14, -2);
        run(4_000);
        assertEquals(8, map.leases().size(), "Not right away");
        run(60_000);
        for (String w : workers.keySet()) assertEquals(1, people(w), w + ": " + said);
        assertEquals(11, map.leases().size());
        assertEquals(48 * 32, land());
        long before = changes();
        run(300_000);
        assertEquals(before, changes(), "Everyone stays, so the land does too: " + said);
        people.clear();
        run(120_000);
        assertEquals(8, map.leases().size(), "It's all in one piece again: " + said);
        assertTrue(triggers.isEmpty());
    }

    @Test
    void aGroupStaysTogether() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b")) join(w);
        run(15_000);
        said.clear();
        for (int i = 0; i < 6; i++) person(-18 + i % 2, -8 + i % 3);
        run(300_000);
        assertEquals(8, map.leases().size(), "Nobody gets a border through their group: " + said);
        assertTrue(changes() <= 1, "And they don't get passed around: " + said);
    }

    /** Everyone in one place, and a few who aren't. Only a few may be moved at once, and never the whole crowd for a small gain. */
    @Test
    void aBigCrowdIsntPassedAround() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c", "worker-d")) join(w);
        run(15_000);
        for (int i = 0; i < 95; i++) person(-18 + i % 3, -8 + i % 4);
        for (int i = 0; i < 4; i++) person(-23, -15 + i);
        String has = workers.keySet().stream().filter(w -> people(w) > 90).findFirst().orElseThrow();
        for (int i = 0; i < 300; i++) {
            run(1_000);
            assertTrue(people(has) >= 95, said.toString());
        }
    }

    @Test
    void walkingPlayersKeepTheLandMovingButNotTooMuch() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c", "worker-d")) join(w);
        run(15_000);
        said.clear();
        for (int i = 0; i < 12; i++) person(random.nextInt(48) - 24, random.nextInt(32) - 16);
        for (int step = 0; step < 600; step++) { // 20 minutes, and a chunk every two seconds
            people.replaceAll(p -> new ChunkPos(p.dimension(), Math.clamp(p.x() + random.nextInt(3) - 1, -24, 23), Math.clamp(p.z() + random.nextInt(3) - 1, -16, 15)));
            run(2_000);
        }
        assertEquals(48 * 32, land());
        assertTrue(changes() >= 20, changes() + " changes");
        assertTrue(changes() <= 200, changes() + " changes: " + said);
        System.out.println("walking: " + changes() + " changes in 20 minutes, " + map.leases().size() + " leases");
    }

    @Test
    void followingCanBeTurnedOff() {
        startMaster();
        for (String w : List.of("worker-a", "worker-b")) join(w);
        run(15_000);
        said.clear();
        master.follow(false);
        person(-23, -15);
        person(-14, -2);
        run(120_000);
        assertEquals(0, changes(), said.toString());
    }

    @Test
    void cuttingAndJoiningByHand() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        String region = Cluster.name(workers.get("worker-a").held.running(now).getFirst().region());
        Lease old = master.lease(region).orElseThrow();
        assertNull(master.split(region, "worker-b", now));
        run(1_900);
        assertEquals(9, map.leases().size());
        // The half that stays goes on without a break, and doesn't have to be loaded again.
        Lease stays = workers.get("worker-a").held.running(now).stream().filter(l -> old.region().contains(l.region())).findFirst().orElseThrow();
        assertEquals(Set.of(old.version()), workers.get("worker-a").held.follows(stays.version()));
        assertEquals(old.region().chunks() / 2, stays.region().chunks());
        run(3_000);
        assertNull(master.join(region));
        run(15_000);
        assertEquals(8, map.leases().size());
        assertNotNull(master.join(region));
        assertNotNull(master.split("overworld.9.9", "worker-a", now));
        assertEquals(48 * 32, land());
    }

    /** Hours of crashes, freezes, restarts of workers and of the master. Each number is another story. */
    @ParameterizedTest
    @ValueSource(longs = {5, 7, 12, 40, 44, 87, 94})
    void nothingEverRunsTwice(long story) {
        random.setSeed(story);
        startMaster();
        for (String w : List.of("worker-a", "worker-b", "worker-c")) join(w);
        int crashes = 0;
        for (int i = 0; i < 600; i++) {
            List<Fake> all = List.copyOf(workers.values());
            Fake f = all.get(random.nextInt(all.size()));
            switch (random.nextInt(9)) {
                case 0 -> { if (f.alive) { f.alive = false; master.left(f.name); crashes++; } }
                case 1, 2 -> { if (!f.alive) join(f.name); }
                case 3 -> f.frozenUntil = now + random.nextInt(25_000);
                case 4 -> {
                    startMaster();
                    for (Fake o : workers.values()) if (o.alive) master.joined(new Message.Hello(0, "worker", o.name, "127.0.0.1", 1, 2), now);
                }
                case 5 -> {
                    crowd.clear();
                    gather(random.nextInt(48) - 24, random.nextInt(32) - 16, 1 + random.nextInt(8), 100, random.nextDouble() * 1.5);
                }
                case 6 -> {
                    Lease l = map.leases().isEmpty() ? null : map.leases().get(random.nextInt(map.leases().size()));
                    if (l != null) master.split(Cluster.name(l.region()), f.name, now);
                }
                case 7 -> master.resume(f.name);
                default -> master.drain(f.name, false, now);
            }
            run(random.nextInt(20_000));
        }
        assertTrue(crashes > 30);
        for (Fake f : List.copyOf(workers.values())) { if (!f.alive) join(f.name); else f.frozenUntil = 0; master.resume(f.name); }
        crowd.clear();
        run(300_000);
        assertEquals(48 * 32, land());
        assertEquals(8, owned(), "Everything is whole again");
        for (String w : workers.keySet()) assertTrue(runs(w) >= 2, w + " has " + runs(w));
    }
}
