package dev.crosscurrent.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The master's list of who runs what. Regions in it never overlap, and a change only leaves a gap if that's asked for.
 *
 * <p>It never looks at the clock itself: every time is passed in, in milliseconds on the cluster's
 * shared clock. It isn't safe to use from more than one thread at once.
 */
public final class LeaseTable {
    /** A region and the worker that should run it. */
    public record Placement(Region region, String worker) {}

    /** What happened in advance(). Expired regions have no owner until reassign() gives them one. */
    public record Events(List<Change> executed, List<Change> cancelled, List<Lease> expired) {}

    private static final class Entry {
        final Lease lease;
        long expiresAt;
        boolean expired;
        /** The change it's part of, or null. */
        Pending change;

        Entry(Lease lease, long expiresAt) {
            this.lease = lease;
            this.expiresAt = expiresAt;
        }
    }

    private static final class Pending {
        final Change change;
        final Set<String> waitingFor;

        Pending(Change change) {
            this.change = change;
            this.waitingFor = new HashSet<>(change.workers());
        }

        boolean committed() {
            return waitingFor.isEmpty();
        }
    }

    private final LeaseSettings settings;
    private final Map<Long, Entry> entries = new TreeMap<>();
    private final Map<Long, Pending> changes = new TreeMap<>();
    private long nextVersion;

    /**
     * @param firstVersion has to be higher than every version ever used in this world, also after the
     *     master restarts. Otherwise old saves could look new.
     */
    public LeaseTable(LeaseSettings settings, long firstVersion) {
        this.settings = settings;
        this.nextVersion = firstVersion;
    }

    /** The version the next lease or change gets. */
    public long nextVersion() {
        return nextVersion;
    }

    /** A version that this table won't use for anything else. */
    public long reserveVersion() {
        return nextVersion++;
    }

    /** Every lease, also expired ones that are waiting for a new owner. */
    public List<Lease> leases() {
        return entries.values().stream().map(e -> e.lease).toList();
    }

    /** The lease for a chunk, or empty if nobody runs it. */
    public Optional<Lease> ownerOf(ChunkPos chunk) {
        for (Entry e : entries.values()) {
            if (e.lease.region().contains(chunk)) return e.expired ? Optional.empty() : Optional.of(e.lease);
        }
        return Optional.empty();
    }

    /** Gives a worker a region that nobody has yet. */
    public Lease grant(Region region, String worker, long now) {
        for (Entry e : entries.values()) {
            if (e.lease.region().overlaps(region)) throw new IllegalArgumentException(region + " overlaps " + e.lease);
        }
        return add(new Lease(nextVersion++, region, worker), now);
    }

    /** Puts a lease back after the master restarted. Its worker may still run it, so it gets the full time to renew. */
    public void restore(Lease lease, long now) {
        if (lease.version() >= nextVersion) throw new IllegalArgumentException(lease + " is newer than the next version");
        for (Entry e : entries.values()) {
            if (e.lease.region().overlaps(lease.region())) throw new IllegalArgumentException(lease + " overlaps " + e.lease);
        }
        add(lease, now);
    }

    /**
     * Renews each lease on its own and returns the ones that worked. The others aren't the worker's
     * anymore. A renewed lease keeps its version.
     */
    public Set<Long> renew(String worker, Collection<Long> versions, long now) {
        Set<Long> renewed = new LinkedHashSet<>();
        for (long version : versions) {
            Entry e = entries.get(version);
            if (e == null || e.expired || now >= e.expiresAt || !e.lease.worker().equals(worker)) continue;
            e.expiresAt = Math.max(e.expiresAt, expiry(now));
            renewed.add(version);
        }
        return renewed;
    }

    /** Whether any lease runs out by then if nobody renews it. */
    public boolean anyEndsBy(long time) {
        return entries.values().stream().anyMatch(e -> !e.expired && e.expiresAt <= time);
    }

    /** Takes a region out of the table. Only for when its worker has saved it and stopped running it. */
    public void release(long version) {
        Entry e = entry(version);
        if (e.change != null) throw new IllegalStateException(e.lease + " is being changed");
        entries.remove(version);
    }

    /** Gives an expired region to a worker, with a new version. */
    public Lease reassign(long version, String worker, long now) {
        Entry e = entry(version);
        if (!e.expired) throw new IllegalStateException(e.lease + " hasn't expired");
        if (e.change != null) throw new IllegalStateException(e.lease + " is being changed");
        entries.remove(version);
        return add(new Lease(nextVersion++, e.lease.region(), worker), now);
    }

    /**
     * For the watchdog: cancels changes with this worker that weren't committed yet. Its leases still end on their own
     * time. The worker may only be frozen, and wake up while it still thinks that it owns them.
     */
    public List<Change> workerLost(String worker) {
        List<Change> cancelled = new ArrayList<>();
        for (Pending p : List.copyOf(changes.values())) {
            if (!p.committed() && p.change.workers().contains(worker)) cancelled.add(drop(p));
        }
        return cancelled;
    }

    /**
     * Plans a change. The new regions have to cover exactly the same chunks as the old leases. Send it
     * to every worker in it, then pass their answers to confirm().
     */
    public Change schedule(Collection<Long> from, List<Placement> to, long executeAt, long now) {
        return schedule(from, to, executeAt, now, false);
    }

    /**
     * With gaps, the new regions may leave some of the old land without a lease, or all of it. Nobody may get that land
     * until the margin after the change is over, because the old owner's clock could be a bit behind.
     */
    public Change schedule(Collection<Long> from, List<Placement> to, long executeAt, long now, boolean gaps) {
        if (executeAt <= now) throw new IllegalArgumentException("It's too late to do that");
        List<Entry> old = new ArrayList<>();
        for (long version : new LinkedHashSet<>(from)) {
            Entry e = entry(version);
            if (e.expired || now >= e.expiresAt) throw new IllegalStateException(e.lease + " has expired");
            if (e.change != null) throw new IllegalStateException(e.lease + " is already being changed");
            old.add(e);
        }
        checkSameChunks(old.stream().map(e -> e.lease.region()).toList(), to.stream().map(Placement::region).toList(), gaps);

        List<Lease> starts = new ArrayList<>();
        for (Placement p : to) starts.add(new Lease(nextVersion++, p.region(), p.worker()));
        Change change = new Change(nextVersion++, old.stream().map(e -> e.lease).toList(), starts, executeAt);
        Pending pending = new Pending(change);
        changes.put(change.id(), pending);
        for (Entry e : old) e.change = pending;
        return change;
    }

    /**
     * A worker is ready. Returns the change once everyone is: it's committed then, can't be cancelled
     * anymore, and every worker in it has to be told.
     */
    public Optional<Change> confirm(long changeId, String worker, long now) {
        Pending p = changes.get(changeId);
        if (p == null || p.committed() || now >= p.change.executeAt()) return Optional.empty();
        p.waitingFor.remove(worker);
        return p.committed() ? Optional.of(p.change) : Optional.empty();
    }

    /** Cancels a change, for example because a worker isn't ready. Returns false if it's too late for that. */
    public boolean cancel(long changeId) {
        Pending p = changes.get(changeId);
        if (p == null || p.committed()) return false;
        drop(p);
        return true;
    }

    /** Changes that will surely happen, but not yet. */
    public List<Change> committed() {
        return changes.values().stream().filter(Pending::committed).map(p -> p.change).toList();
    }

    /** Does everything that's due. Call it many times a second. */
    public Events advance(long now) {
        List<Change> executed = new ArrayList<>();
        List<Change> cancelled = new ArrayList<>();
        List<Lease> expired = new ArrayList<>();
        for (Pending p : List.copyOf(changes.values())) {
            if (now < p.change.executeAt()) continue;
            if (!p.committed()) {
                cancelled.add(drop(p));
                continue;
            }
            changes.remove(p.change.id());
            for (Lease lease : p.change.stops()) entries.remove(lease.version());
            for (Lease lease : p.change.starts()) add(lease, now);
            executed.add(p.change);
        }
        for (Entry e : entries.values()) {
            if (!e.expired && now >= e.expiresAt) expire(e, expired, cancelled);
        }
        return new Events(executed, cancelled, expired);
    }

    private void expire(Entry e, List<Lease> expired, List<Change> cancelled) {
        e.expired = true;
        expired.add(e.lease);
        // A committed change goes on: its new owners were already told to start.
        if (e.change != null && !e.change.committed()) cancelled.add(drop(e.change));
    }

    private Change drop(Pending p) {
        changes.remove(p.change.id());
        for (Lease lease : p.change.stops()) entries.get(lease.version()).change = null;
        return p.change;
    }

    private Lease add(Lease lease, long now) {
        entries.put(lease.version(), new Entry(lease, expiry(now)));
        return lease;
    }

    /** Later than the worker's own time, so the worker has always stopped before anyone else gets the region. */
    private long expiry(long now) {
        return now + settings.duration() + settings.margin();
    }

    private Entry entry(long version) {
        Entry e = entries.get(version);
        if (e == null) throw new IllegalArgumentException("No lease with version " + version);
        return e;
    }

    private void checkSameChunks(List<Region> old, List<Region> wanted, boolean gaps) {
        if (old.isEmpty()) throw new IllegalArgumentException("Nothing to change");
        for (int i = 0; i < wanted.size(); i++) {
            Region region = wanted.get(i);
            for (Region other : wanted.subList(0, i)) {
                if (region.overlaps(other)) throw new IllegalArgumentException(region + " overlaps " + other);
            }
            // A region that only moves can stay as small as it is.
            if (!old.contains(region) && Math.min(region.sizeX(), region.sizeZ()) < settings.smallestSide()) {
                throw new IllegalArgumentException(region + " is too small");
            }
        }
        // Neither list overlaps itself, so they match when nothing of the old regions is left over
        // and both have the same number of chunks.
        if (gaps) {
            List<Region> outside = wanted;
            for (Region region : old) outside = outside.stream().flatMap(r -> r.without(region).stream()).toList();
            if (!outside.isEmpty()) throw new IllegalArgumentException("The new regions have chunks that the old ones didn't");
            return;
        }
        List<Region> left = old;
        for (Region region : wanted) left = left.stream().flatMap(r -> r.without(region).stream()).toList();
        long before = old.stream().mapToLong(Region::chunks).sum();
        long after = wanted.stream().mapToLong(Region::chunks).sum();
        if (!left.isEmpty() || before != after) {
            throw new IllegalArgumentException("The new regions don't cover the same chunks as the old ones");
        }
    }
}
