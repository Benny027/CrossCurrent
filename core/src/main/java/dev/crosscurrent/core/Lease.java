package dev.crosscurrent.core;

import java.util.Objects;

/**
 * Says that one worker runs one region. No two leases ever have the same version, so the version alone
 * says which region and which worker. A lease is never edited: any change makes a new one with a
 * higher version.
 */
public record Lease(long version, Region region, String worker) {
    public Lease {
        Objects.requireNonNull(region);
        Objects.requireNonNull(worker);
    }
}
