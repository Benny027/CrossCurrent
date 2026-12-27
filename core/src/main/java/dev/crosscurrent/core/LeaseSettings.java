package dev.crosscurrent.core;

/**
 * All times are in milliseconds.
 *
 * @param duration how long a lease lasts without being renewed
 * @param margin how long after the old owner stops the new one may start. It has to be more than the
 *     biggest difference between the clocks of any two machines.
 * @param smallestSide the fewest chunks a split or a border shift may leave on any side of a region
 */
public record LeaseSettings(long duration, long margin, int smallestSide) {
    /** Examples from the design. The real defaults are still to be tuned in load tests. */
    public static final LeaseSettings DEFAULT = new LeaseSettings(10_000, 100, 4);

    public LeaseSettings {
        if (duration <= 0 || margin < 0 || smallestSide < 1) throw new IllegalArgumentException("Bad lease settings");
    }
}
