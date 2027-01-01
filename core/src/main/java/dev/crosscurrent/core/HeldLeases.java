package dev.crosscurrent.core;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * A worker's own list of what it may run. It gives a region up a little before the master would hand
 * it to someone else, even when messages are late or lost.
 *
 * <p>All times are passed in, in milliseconds on the cluster's shared clock. It isn't safe to use from
 * more than one thread at once.
 */
public final class HeldLeases {
    private static final class Held {
        final Lease lease;
        final long startAt;
        long expiresAt;
        /** The newest change that ends this lease, or null. */
        Change ending;
        /** When that is. A bit before the change is due if this worker doesn't know the time well. */
        long endsAt;
        /** This worker's own leases that it goes on from, if they had all of its chunks. */
        Set<Long> follows = Set.of();

        Held(Lease lease, long startAt, long expiresAt) {
            this.lease = lease;
            this.startAt = startAt;
            this.expiresAt = expiresAt;
        }

        boolean stopped(long now) {
            return now >= expiresAt || ending != null && now >= endsAt;
        }

        boolean runs(long now) {
            return now >= startAt && !stopped(now);
        }
    }

    private final String worker;
    private final LeaseSettings settings;
    private final Map<Long, Held> held = new TreeMap<>();

    public HeldLeases(String worker, LeaseSettings settings) {
        this.worker = worker;
        this.settings = settings;
    }

    /** A new lease from grant() or reassign(). GrantedAt is the time the master used, not when it arrived. */
    public void granted(Lease lease, long grantedAt) {
        checkMine(lease);
        held.putIfAbsent(lease.version(), new Held(lease, grantedAt, grantedAt + settings.duration()));
    }

    /** What to ask the master to renew. A lease that stopped isn't in it, so the master can give it away. */
    public List<Long> toRenew(long now) {
        return held.values().stream().filter(h -> !h.stopped(now)).map(h -> h.lease.version()).toList();
    }

    /** The master's answer. The time counts from when the worker asked, not from when the answer arrived. */
    public void renewed(Collection<Long> versions, long askedAt) {
        for (long version : versions) {
            Held h = held.get(version);
            if (h != null) h.expiresAt = Math.max(h.expiresAt, askedAt + settings.duration());
        }
    }

    /**
     * The master plans a change. From now on the old leases stop when it's due, even if no other message
     * arrives. Returns false if this worker can't take part. If it's true, confirm to the master once
     * everything is saved or loaded.
     */
    public boolean prepare(Change change, long now) {
        return prepare(change, now, 0);
    }

    /** With an inexact clock, the old leases stop earlier by this much extra. See SharedClock.extraAt(). */
    public boolean prepare(Change change, long now, long extra) {
        long endsAt = change.executeAt() - extra;
        if (now >= endsAt) return false;
        List<Lease> mine = change.stops().stream().filter(l -> l.worker().equals(worker)).toList();
        for (Lease lease : mine) {
            Held h = held.get(lease.version());
            if (h == null || h.stopped(now) || h.ending != null && h.ending.id() > change.id()) return false;
        }
        for (Lease lease : mine) {
            Held h = held.get(lease.version());
            h.ending = change;
            h.endsAt = endsAt;
        }
        return true;
    }

    /** Everyone was ready, so the new leases start when the change is due. */
    public void committed(Change change) {
        committed(change, 0);
    }

    /** With an inexact clock, land from other workers starts later by this much extra. */
    public void committed(Change change, long extra) {
        for (Lease lease : change.starts()) {
            if (!lease.worker().equals(worker)) continue;
            // Chunks this worker already runs can go on right away. Others wait until their old owner has surely stopped.
            List<Lease> mine = change.stops().stream().filter(old -> old.worker().equals(worker) && old.region().overlaps(lease.region())).toList();
            List<Region> others = List.of(lease.region());
            for (Lease old : mine) others = others.stream().flatMap(r -> r.without(old.region()).stream()).toList();
            boolean alreadyMine = others.isEmpty();
            // Its own land goes on exactly when the old lease ends, or it would stand still in between.
            long startAt = alreadyMine ? mine.stream().map(old -> held.get(old.version())).filter(h -> h != null && h.ending != null && h.ending.id() == change.id())
                    .mapToLong(h -> h.endsAt).max().orElse(change.executeAt()) : change.executeAt() + settings.margin() + extra;
            Held h = new Held(lease, startAt, change.executeAt() + settings.duration() - extra);
            if (alreadyMine) h.follows = mine.stream().map(Lease::version).collect(Collectors.toUnmodifiableSet());
            held.putIfAbsent(lease.version(), h);
        }
    }

    /**
     * After a split or when regions join: the worker's own leases that had all of this one's chunks until it started.
     * Nobody else can have run them in between, so they don't have to be loaded again. Empty for any other lease.
     */
    public Set<Long> follows(long version) {
        Held h = held.get(version);
        return h == null ? Set.of() : h.follows;
    }

    /** The change won't happen, so the old leases go on. */
    public void cancelled(long changeId) {
        for (Held h : held.values()) if (h.ending != null && h.ending.id() == changeId) h.ending = null;
    }

    /** Whether this worker may run a chunk right now. */
    public boolean mayRun(ChunkPos chunk, long now) {
        return held.values().stream().anyMatch(h -> h.runs(now) && h.lease.region().contains(chunk));
    }

    /** Everything this worker may run right now. */
    public List<Lease> running(long now) {
        return held.values().stream().filter(h -> h.runs(now)).map(h -> h.lease).toList();
    }

    /** The master's clock went back this far, so what's left of every lease has to go back with it. */
    public void clockWentBack(long millis) {
        for (long version : List.copyOf(held.keySet())) {
            Held h = held.get(version);
            Held moved = new Held(h.lease, h.startAt - millis, h.expiresAt - millis);
            moved.ending = h.ending;
            moved.endsAt = h.endsAt;
            moved.follows = h.follows;
            held.put(version, moved);
        }
    }

    /** Forgets a lease, once its region is saved and out of memory. */
    public void forget(long version) {
        held.remove(version);
    }

    private void checkMine(Lease lease) {
        if (!lease.worker().equals(worker)) throw new IllegalArgumentException(lease + " isn't for " + worker);
    }
}
