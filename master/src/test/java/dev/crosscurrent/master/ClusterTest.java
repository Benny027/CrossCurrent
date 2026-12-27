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
                out.send(() -> {
                    Set<Long> ok = master.renew(name, versions, stats(), now);
                    if (run == masterRun) in.send(() -> held.renewed(ok, asked));
                });
            }
        }
    }

    private static Message.Stats stats() {
        return new Message.Stats(20, 5, 0, 0, 0, 0, 0, 0, 0, List.of(), List.of());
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
            @Override public void save(State s) { assertTrue(s.next() >= saved.next()); saved = s; }
            @Override public void log(String text, boolean warning) {}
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
        Map<ChunkPos, String> owner = new HashMap<>();
        for (Fake f : workers.values()) {
            if (!f.alive || now < f.frozenUntil) continue; // Not running anything.
            for (Lease l : f.held.running(now)) {
                ChunkPos corner = new ChunkPos(l.region().dimension(), l.region().minX(), l.region().minZ());
                String other = owner.put(corner, f.name);
                if (other != null) fail(corner + " is run by " + other + " and " + f.name);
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
            switch (random.nextInt(6)) {
                case 0 -> { if (f.alive) { f.alive = false; master.left(f.name); crashes++; } }
                case 1, 2 -> { if (!f.alive) join(f.name); }
                case 3 -> f.frozenUntil = now + random.nextInt(25_000);
                case 4 -> {
                    startMaster();
                    for (Fake o : workers.values()) if (o.alive) master.joined(new Message.Hello(0, "worker", o.name, "127.0.0.1", 1, 2), now);
                }
                default -> master.drain(f.name, false, now);
            }
            run(random.nextInt(20_000));
        }
        assertTrue(crashes > 30);
        for (Fake f : List.copyOf(workers.values())) { if (!f.alive) join(f.name); else f.frozenUntil = 0; master.resume(f.name); }
        run(60_000);
        assertEquals(8, owned());
        for (String w : workers.keySet()) assertTrue(runs(w) >= 2, w + " has " + runs(w));
    }
}
