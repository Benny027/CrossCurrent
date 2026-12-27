package dev.crosscurrent.core;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * A split, merge, border shift or move. Every old lease stops and every new one starts at the same
 * moment, or nothing changes at all.
 *
 * <p>First every worker in it gets ready and confirms. Then the master commits it. A new owner never
 * starts without the commit, because it can't know if the others were ready.
 */
public record Change(long id, List<Lease> stops, List<Lease> starts, long executeAt) {
    public Change {
        stops = List.copyOf(stops);
        starts = List.copyOf(starts);
    }

    /** Every worker that has to confirm. */
    public Set<String> workers() {
        Set<String> workers = new TreeSet<>();
        for (Lease lease : stops) workers.add(lease.worker());
        for (Lease lease : starts) workers.add(lease.worker());
        return workers;
    }
}
