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
    /** Someone who just joined on their worker, also while another one still runs the land there. */
    private ChunkPos justJoined;
    private List<Region> regions = REGIONS;
    /** For regions around players: which worker someone joined that nobody runs the land of. */
    private final Map<ChunkPos, String> guests = new HashMap<>();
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
        /** When in every second it asks for more time. */
        long second;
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
            if (now % 1_000 == second) {
                long asked = now;
                List<Long> versions = held.toRenew(now);
                int run = masterRun;
                Message.Stats stats = stats(name, held.running(now));
                out.send(() -> {
                    Set<Long> ok = master.renew(name, versions, stats, now);
                    if (run == masterRun) in.send(() -> held.renewed(ok, asked));
                });
            }
        }
    }

    private Message.Stats stats(String worker, List<Lease> leases) {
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
            for (ChunkPos p : people) if (r.contains(p) && !p.equals(justJoined)) here.add(new Message.Online(new UUID(0, here.size()), "Someone", 0, p.x() * 16 + 3, p.z() * 16 + 3));
        }
        for (ChunkPos p : people) {
            String first = workers.values().stream().filter(f -> f.alive && now >= f.frozenUntil).map(f -> f.name).findFirst().orElse("");
            if (!guests.getOrDefault(p, first).equals(worker)) continue;
            boolean elsewhere = workers.values().stream().anyMatch(f -> f.alive && f.held.running(now).stream().anyMatch(l -> l.region().contains(p)));
            if (!elsewhere || p.equals(justJoined)) here.add(new Message.Online(new UUID(1, here.size()), "Someone", 0, p.x() * 16 + 3, p.z() * 16 + 3));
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
        master = new Cluster(LeaseSettings.DEFAULT, AREA, regions, saved, new Cluster.Outside() {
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
                    f.out.send(() -> { if (run == masterRun) master.ready(c.id(), worker, ok, "", now); });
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

    // ---- Regions around players ----

    private static ChunkPos at(int x, int z) { return new ChunkPos(Dimension.OVERWORLD, x, z); }

    private void aroundPlayers(String... names) {
        regions = List.of();
        startMaster();
        for (String n : names) join(n);
        run(5_000);
    }

    private String at(ChunkPos p) {
        return workers.values().stream().filter(f -> f.alive && f.held.running(now).stream().anyMatch(l -> l.region().contains(p))).map(f -> f.name).findFirst().orElse("nobody");
    }

    /** Whether everything this far around someone runs somewhere. */
    private boolean hasLand(ChunkPos p, int far) {
        for (int x = Math.max(-24, p.x() - far); x <= Math.min(23, p.x() + far); x++)
            for (int z = Math.max(-16, p.z() - far); z <= Math.min(15, p.z() + far); z++) if (at(at(x, z)).equals("nobody")) return false;
        return true;
    }

    @Test
    void withoutPlayersNobodyHasALease() {
        aroundPlayers("worker-a", "worker-b", "worker-c", "worker-d");
        run(30_000);
        assertEquals(0, owned());
        assertEquals(0, map.leases().size());
        people.add(at(3, 2));
        run(2_000);
        assertEquals(1, owned(), "One player needs one region");
        assertTrue(hasLand(at(3, 2), Cluster.NEED));
        people.clear();
        run(9_000);
        assertEquals(1, owned(), "They could come right back");
        run(8_000);
        assertEquals(0, owned());
        assertEquals(0, map.leases().size());
        people.add(at(3, 2));
        run(2_000);
        assertEquals(1, owned());
        assertTrue(triggers.isEmpty());
    }

    @Test
    void theRegionGrowsAheadOfAPlayerAndEndsBehindThem() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(-22, 0));
        run(3_000);
        // As fast as an elytra with fireworks: more than two chunks a second.
        for (int x = -22; x <= 22; x++) {
            people.set(0, at(x, x % 5));
            run(400);
            assertTrue(hasLand(at(x, x % 5), 3), "Too late at " + x);
        }
        run(20_000);
        assertEquals(1, owned());
        assertEquals("nobody", at(at(-22, 0)));
        assertTrue(land() <= 32 * 32, land() + " chunks");
        long before = saves;
        run(60_000);
        assertEquals(before, saves, "Someone who stands still changes nothing");
    }

    @Test
    void someoneFarAwayGetsAWorkerOfTheirOwn() {
        aroundPlayers("worker-a", "worker-b", "worker-c");
        people.add(at(-20, -12));
        run(2_000);
        people.add(at(20, 12));
        run(2_000);
        people.add(at(18, 10));
        run(5_000);
        assertEquals(2, owned());
        assertNotEquals(at(at(-20, -12)), at(at(20, 12)));
        assertEquals(at(at(20, 12)), at(at(18, 10)));
    }

    @Test
    void twoWhoMeetKeepOneBorderBetweenThem() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(-20, 0));
        run(2_000);
        people.add(at(20, 0));
        run(2_000);
        for (int i = 20; i >= 2; i--) {
            people.set(0, at(-i, 0));
            people.set(1, at(i, 0));
            run(1_000);
            for (ChunkPos p : people) assertTrue(hasLand(p, 6));
        }
        run(30_000);
        assertNotEquals(at(people.get(0)), at(people.get(1)));
        // One goes home. The other needs what they had, so it doesn't stay with an empty worker.
        people.remove(1);
        run(40_000);
        assertEquals(1, owned());
        assertTrue(hasLand(people.get(0), Cluster.NEED));
    }

    @Test
    void aCrashDoesntLeaveAPlayerWithoutLand() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(0, 0));
        run(3_000);
        String had = at(at(0, 0));
        String other = had.equals("worker-a") ? "worker-b" : "worker-a";
        workers.get(had).alive = false;
        master.left(had);
        guests.put(at(0, 0), other); // The gateway brings them there.
        run(13_000);
        assertEquals(other, at(at(0, 0)));
        assertTrue(hasLand(at(0, 0), Cluster.NEED));
        // Land that nobody's on isn't given to anyone after a crash.
        workers.get(other).alive = false;
        master.left(other);
        people.clear();
        join("worker-c");
        run(15_000);
        assertEquals(0, owned());
        assertEquals(0, map.leases().size());
    }

    @Test
    void whoeverTookOverKeepsThePlayersWhenTheCrashedOneIsBack() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(0, 0));
        run(3_000);
        String had = at(at(0, 0));
        String other = had.equals("worker-a") ? "worker-b" : "worker-a";
        workers.get(had).alive = false;
        master.left(had);
        guests.put(at(0, 0), other);
        run(5_000);
        join(had);
        run(10_000);
        assertEquals(other, at(at(0, 0)));
    }

    /** The old owner still runs it for up to a second, and only the old master knew. */
    @Test
    void aMasterThatCrashesWhileLandIsGivenUpDoesntGiveItToSomeoneElseTooEarly() {
        for (int millis = 0; millis < 1_600; millis += 40) {
            workers.clear();
            guests.clear();
            people.clear();
            saved = State.fresh(now);
            aroundPlayers("worker-a", "worker-b");
            workers.get("worker-b").second = 400;
            people.add(at(-18, 0));
            guests.put(at(-18, 0), "worker-a");
            run(3_000);
            people.clear();
            long had = workers.get("worker-a").held.running(now).getFirst().version();
            for (int i = 0; i < 1_000 && saved.leases().stream().anyMatch(l -> l.version() == had); i++) run(STEP);
            assertTrue(saved.leases().stream().noneMatch(l -> l.version() == had));
            run(millis);
            // Someone else arrives right then, on the other worker.
            justJoined = at(-18, 1);
            people.add(at(-18, 1));
            guests.put(at(-18, 1), "worker-b");
            startMaster();
            for (Fake w : workers.values()) master.joined(new Message.Hello(0, "worker", w.name, "127.0.0.1", 1, 2), now);
            run(3_000); // This looks at every moment whether two run the same land.
            justJoined = null;
            run(11_000);
            assertTrue(hasLand(at(-18, 1), Cluster.NEED));
        }
    }

    @Test
    void someoneWhoStandsStillHasOneRegionWhereverTheyWentBefore() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(0, 0));
        for (int i = 0; i < 60; i++) {
            ChunkPos to = people.getFirst();
            for (int j = 0; j < 4; j++) {
                to = at(Math.clamp(to.x() + random.nextInt(9) - 4, -24, 23), Math.clamp(to.z() + random.nextInt(9) - 4, -16, 15));
                people.set(0, to);
                run(1_000);
            }
            run(20_000);
            assertEquals(1, owned(), "At " + to);
            assertTrue(hasLand(to, Cluster.NEED));
        }
    }

    @Test
    void landNextToAPlayerGoesToTheirWorkerAfterACrash() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(-14, 0));
        run(3_000);
        // On the way, so there are pieces that aren't joined yet.
        for (int x = -14; x <= 4; x++) {
            people.set(0, at(x, 0));
            guests.put(at(x, 0), "worker-b");
            run(400);
        }
        String had = at(at(4, 0));
        String other = had.equals("worker-a") ? "worker-b" : "worker-a";
        assertTrue(runs(had) > 1);
        guests.put(at(4, 0), other);
        workers.get(had).alive = false;
        master.left(had);
        run(3_000);
        join(had);
        for (int i = 0; i < 12_000 / STEP; i++) {
            run(STEP);
            assertEquals(0, runs(had), "Every piece should go to the worker that has the player");
        }
        assertTrue(hasLand(at(4, 0), Cluster.NEED));
    }

    @Test
    void someoneWhoIsNotOnAnyListForAMomentKeepsTheirLand() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(-20, 0));
        run(2_000);
        people.add(at(20, 0));
        run(2_000);
        people.set(0, at(-14, 0));
        run(2_000);
        for (int i = 20; i >= -3; i--) {
            people.set(1, at(i, 0));
            run(1_000);
        }
        run(20_000);
        String had = at(at(-14, 0));
        assertNotEquals(had, at(at(-3, 0)));
        for (int i = 0; i < 10; i++) {
            people.remove(at(-14, 0));
            run(1_500);
            assertEquals(had, at(at(-14, 0)));
            people.add(at(-14, 0));
            run(4_000);
            assertEquals(had, at(at(-14, 0)));
        }
    }

    @Test
    void oldRegionsEndAfterAnUpdate() {
        startMaster();
        join("worker-a");
        join("worker-b");
        run(10_000);
        assertEquals(8, owned());
        people.add(at(-20, 0));
        regions = List.of();
        startMaster();
        for (Fake f : workers.values()) master.joined(new Message.Hello(0, "worker", f.name, "127.0.0.1", 1, 2), now);
        run(60_000);
        assertTrue(hasLand(at(-20, 0), Cluster.NEED));
        assertTrue(land() < 32 * 32, land() + " chunks");
        assertEquals("nobody", at(at(20, 0)));
    }

    @Test
    void aDrainedWorkerKeepsNothing() {
        aroundPlayers("worker-a", "worker-b");
        people.add(at(0, 0));
        run(3_000);
        String had = at(at(0, 0));
        assertNull(master.drain(had, false, now));
        for (int x = 0; x < 20; x++) {
            people.set(0, at(x, 0));
            run(1_000);
        }
        run(5_000);
        assertEquals(0, runs(had));
        assertTrue(hasLand(people.get(0), Cluster.NEED));
    }

    /** Like the bots: everyone flies from one random place to another, 5 to 12 blocks a second. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6})
    void flyingPlayersAreSharedEvenly(long seed) {
        random.setSeed(seed);
        aroundPlayers("worker-a", "worker-b");
        double[][] all = new double[20][5]; // Where they are, where they go, and how fast.
        for (double[] f : all) {
            for (int i = 0; i < 4; i++) f[i] = i % 2 == 0 ? random.nextDouble(-22, 22) : random.nextDouble(-14, 14);
            f[4] = random.nextDouble(0.3, 0.75);
            people.add(at((int) Math.floor(f[0]), (int) Math.floor(f[1])));
        }
        int gaps = 0, bad = 0, longest = 0, inARow = 0, noLand = 0;
        int seconds = 600;
        for (int second = -30; second < seconds; second++) {
            for (int i = 0; i < all.length; i++) {
                double[] f = all[i];
                double far = Math.hypot(f[2] - f[0], f[3] - f[1]);
                if (far < f[4]) {
                    f[2] = random.nextDouble(-22, 22);
                    f[3] = random.nextDouble(-14, 14);
                } else {
                    f[0] += (f[2] - f[0]) / far * f[4];
                    f[1] += (f[3] - f[1]) / far * f[4];
                }
                people.set(i, at((int) Math.floor(f[0]), (int) Math.floor(f[1])));
            }
            crowd.clear();
            for (ChunkPos p : people) crowd.merge(p, 0.4, Double::sum);
            run(1_000);
            if (second < 0) continue;
            for (ChunkPos p : people) if (!hasLand(p, 3)) noLand++;
            int gap = Math.abs(people("worker-a") - people("worker-b"));
            gaps += gap;
            inARow = gap >= 8 ? inARow + 1 : 0;
            if (gap >= 8) bad++;
            longest = Math.max(longest, inARow);
        }
        System.out.printf("flying %d: gap %.1f on average, 8 or more for %d%% of the time and %d s in a row, %d cuts and moves, %d leases, %d without land%n", seed,
                gaps / (double) seconds, bad * 100 / seconds, longest, changes(), map.leases().size(), noLand);
        assertTrue(gaps <= 4.5 * seconds, "One worker has far more players: " + said);
        assertTrue(longest <= 20, "Uneven for " + longest + " seconds: " + said);
        assertTrue(changes() <= 40, changes() + " changes: " + said);
    }

    /** Everything at once: players everywhere, crashes, frozen workers and new masters. Two may never run the same land. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30})
    void playersEverywhereAndThingsGoingWrong(long seed) {
        random.setSeed(seed);
        aroundPlayers("worker-a", "worker-b", "worker-c", "worker-d");
        for (int i = 0; i < 12; i++) people.add(at(random.nextInt(48) - 24, random.nextInt(32) - 16));
        for (int second = 0; second < 400; second++) {
            for (int i = 0; i < people.size(); i++) {
                ChunkPos p = people.get(i);
                if (random.nextInt(60) == 0) p = at(random.nextInt(48) - 24, random.nextInt(32) - 16);
                people.set(i, at(Math.clamp(p.x() + random.nextInt(3) - 1, -24, 23), Math.clamp(p.z() + random.nextInt(3) - 1, -16, 15)));
            }
            Fake f = new ArrayList<>(workers.values()).get(random.nextInt(4));
            if (random.nextInt(40) == 0) f.frozenUntil = now + random.nextInt(15_000);
            if (random.nextInt(60) == 0) {
                f.alive = false;
                master.left(f.name);
                join(f.name);
            }
            if (random.nextInt(90) == 0) {
                startMaster();
                for (Fake w : workers.values()) master.joined(new Message.Hello(0, "worker", w.name, "127.0.0.1", 1, 2), now);
            }
            run(1_000);
        }
        for (Fake f : workers.values()) f.frozenUntil = 0;
        run(60_000);
        for (ChunkPos p : people) assertTrue(hasLand(p, Cluster.NEED), p + " has no land");
        List<Lease> all = workers.values().stream().flatMap(f -> f.held.running(now).stream()).toList();
        assertEquals(all.size(), map.leases().size());
        assertTrue(all.size() <= 20, all.size() + " regions: " + all);
    }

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
