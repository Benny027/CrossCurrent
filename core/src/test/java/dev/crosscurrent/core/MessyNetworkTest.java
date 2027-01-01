package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.LeaseTable.Events;
import dev.crosscurrent.core.LeaseTable.Placement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * A master and its workers with a bad network between them: messages are late, out of order or lost,
 * the clocks don't agree, and workers freeze. Two workers may never run the same chunk.
 */
class MessyNetworkTest {
    private static final LeaseSettings SETTINGS = LeaseSettings.DEFAULT;
    private static final Region WORLD = Region.between(Dimension.OVERWORLD, -16, -16, 15, 15);
    private static final int WORKERS = 5;
    private static final int STEP = 10;

    private record Message(long at, long order, Runnable deliver) {}

    private static final class Worker {
        final String name;
        final HeldLeases leases;
        final long clockOff;
        /** What it knows about that: its clock isn't further off than 45 ms and this. */
        final long extra;
        long frozenUntil;

        Worker(String name, long clockOff, long extra) {
            this.extra = extra;
            this.name = name;
            this.leases = new HeldLeases(name, SETTINGS);
            this.clockOff = clockOff;
        }
    }

    private final PriorityQueue<Message> network =
            new PriorityQueue<>(Comparator.comparingLong(Message::at).thenComparingLong(Message::order));
    private final List<Worker> workers = new ArrayList<>();
    private Random random;
    private LeaseTable table;
    private long now;
    private long sent;
    private boolean calm;
    /** Whether some workers have connections that are too slow to know the time well. */
    private boolean slow;
    private int executed;
    private int cancelled;
    private int expired;

    @Test
    void neverTwoOwners() {
        int allExecuted = 0;
        int allCancelled = 0;
        int allExpired = 0;
        for (int seed = 0; seed < 120; seed++) {
            MessyNetworkTest cluster = new MessyNetworkTest();
            cluster.slow = seed % 2 == 1;
            cluster.run(seed);
            allExecuted += cluster.executed;
            allCancelled += cluster.cancelled;
            allExpired += cluster.expired;
        }
        System.out.println(allExecuted + " changes done, " + allCancelled + " cancelled, " + allExpired + " leases expired");
        // Otherwise this didn't test much.
        assertTrue(allExecuted > 500 && allCancelled > 100 && allExpired > 100);
    }

    private void run(int seed) {
        random = new Random(seed);
        table = new LeaseTable(SETTINGS, 1);
        // The clocks are at most 90 ms apart, which is less than the margin of 100. Slow workers can be further off, but know it.
        for (int i = 0; i < WORKERS; i++) {
            long extra = slow && i % 2 == 0 ? random.nextInt(301) : 0;
            workers.add(new Worker("worker-" + i, (random.nextBoolean() ? 1 : -1) * (extra == 0 ? random.nextInt(46) : 45 + extra), extra));
        }
        grant(table.grant(WORLD, workers.get(0).name, 0));

        for (now = STEP; now < 180_000; now += STEP) {
            // The last 40 seconds have a good network and no new changes, so everything has to settle.
            calm = now >= 140_000;
            step();
            check(seed);
        }
        for (int x = WORLD.minX(); x <= WORLD.maxX(); x++) {
            for (int z = WORLD.minZ(); z <= WORLD.maxZ(); z++) {
                ChunkPos chunk = new ChunkPos(Dimension.OVERWORLD, x, z);
                Lease owner = table.ownerOf(chunk).orElseThrow();
                assertTrue(worker(owner.worker()).leases.mayRun(chunk, now), "seed " + seed + ": nobody runs " + chunk);
            }
        }
    }

    private void step() {
        while (!network.isEmpty() && network.peek().at <= now) network.poll().deliver.run();

        Events events = table.advance(now);
        executed += events.executed().size();
        cancelled += events.cancelled().size();
        expired += events.expired().size();
        for (Change change : events.cancelled()) {
            for (String name : change.workers()) toWorker(name, w -> w.leases.cancelled(change.id()));
        }
        for (Lease lease : table.leases()) {
            if (table.ownerOf(corner(lease)).isEmpty()) {
                try {
                    grant(table.reassign(lease.version(), anyWorker().name, now));
                } catch (IllegalStateException e) {
                    // A committed change is about to give it to someone.
                }
            }
        }
        if (!calm && random.nextInt(60) == 0) planChange();
        for (Worker w : workers) {
            if (!calm && random.nextInt(4000) == 0) w.frozenUntil = now + random.nextInt(15_000);
            if (now >= w.frozenUntil && (now / STEP + workers.indexOf(w)) % 300 == 0) askToRenew(w);
        }
    }

    private void planChange() {
        List<Lease> all = table.leases();
        Lease lease = all.get(random.nextInt(all.size()));
        Region r = lease.region();
        List<Long> from = new ArrayList<>(List.of(lease.version()));
        List<Placement> to = new ArrayList<>();
        switch (random.nextInt(4)) {
            case 0 -> to.add(new Placement(r, anyWorker().name));
            case 1 -> {
                if (r.sizeX() < 8) return;
                for (Region part : r.splitAtX(r.minX() + 4)) to.add(new Placement(part, anyWorker().name));
            }
            case 2 -> {
                if (r.sizeZ() < 8) return;
                for (Region part : r.splitAtZ(r.maxZ() - 3)) to.add(new Placement(part, anyWorker().name));
            }
            default -> {
                Lease other = all.stream().filter(l -> l.region().merge(r).isPresent()).findAny().orElse(null);
                if (other == null) return;
                from.add(other.version());
                to.add(new Placement(r.merge(other.region()).orElseThrow(), random.nextBoolean() ? lease.worker() : anyWorker().name));
            }
        }
        Change change;
        try {
            change = table.schedule(from, to, now + 1500, now);
        } catch (IllegalStateException e) {
            return; // It's already changing, or it expired.
        }
        for (String name : change.workers()) {
            toWorker(name, w -> {
                if (w.leases.prepare(change, now + w.clockOff, w.extra)) toMaster(() -> confirm(change, w));
            });
        }
    }

    private void confirm(Change change, Worker from) {
        table.confirm(change.id(), from.name, now).ifPresent(done -> {
            for (String name : done.workers()) toWorker(name, w -> w.leases.committed(done, w.extra));
        });
    }

    private void askToRenew(Worker w) {
        long askedAt = now + w.clockOff;
        List<Long> versions = w.leases.toRenew(askedAt);
        toMaster(() -> {
            Set<Long> renewed = table.renew(w.name, versions, now);
            toWorker(w.name, again -> again.leases.renewed(renewed, askedAt - w.extra));
        });
    }

    private void grant(Lease lease) {
        long grantedAt = now;
        toWorker(lease.worker(), w -> w.leases.granted(lease, grantedAt - w.extra));
    }

    private void toWorker(String name, java.util.function.Consumer<Worker> action) {
        Worker w = worker(name);
        send(() -> {
            // A frozen worker reads its messages when it wakes up.
            if (now < w.frozenUntil) network.add(new Message(w.frozenUntil, sent++, () -> action.accept(w)));
            else action.accept(w);
        });
    }

    private void toMaster(Runnable action) {
        send(action);
    }

    private void send(Runnable action) {
        if (!calm && random.nextInt(10) == 0) return;
        int delay = calm ? 5 : random.nextInt(20) == 0 ? random.nextInt(12_000) : random.nextInt(300);
        network.add(new Message(now + delay, sent++, action));
    }

    /** The world is always covered exactly once, and at most one worker runs each part of it. */
    private void check(int seed) {
        List<Lease> all = table.leases();
        assertEquals(WORLD.chunks(), all.stream().mapToLong(l -> l.region().chunks()).sum());
        assertNoOverlap(all, seed);
        List<Lease> running = new ArrayList<>();
        for (Worker w : workers) running.addAll(w.leases.running(now + w.clockOff));
        assertNoOverlap(running, seed);
    }

    private void assertNoOverlap(List<Lease> leases, int seed) {
        for (int i = 0; i < leases.size(); i++) {
            for (int j = 0; j < i; j++) {
                Lease a = leases.get(i);
                Lease b = leases.get(j);
                if (a.region().overlaps(b.region())) fail("seed " + seed + " at " + now + ": " + a + " and " + b);
            }
        }
    }

    private static ChunkPos corner(Lease lease) {
        return new ChunkPos(lease.region().dimension(), lease.region().minX(), lease.region().minZ());
    }

    private Worker anyWorker() {
        return workers.get(random.nextInt(WORKERS));
    }

    private Worker worker(String name) {
        return workers.stream().filter(w -> w.name.equals(name)).findAny().orElseThrow();
    }
}
