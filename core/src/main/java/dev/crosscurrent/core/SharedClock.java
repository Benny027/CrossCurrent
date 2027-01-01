package dev.crosscurrent.core;

/**
 * The master's clock, as another machine knows it. That machine's own clock doesn't matter and may be hours off: it
 * asks the master what time it is about every second, and only counts by itself in between.
 *
 * <p>The answer is from some moment between asking and getting it, so nobody can know the time better than that. All
 * times are in milliseconds, and "here" is a counter on this machine that never goes back. Only for one thread.
 */
public final class SharedClock {
    /** How far two counters can drift apart. Real ones do much less. */
    private static final double DRIFT = 0.0005;
    /** With this on both sides, and up to a tick until a server notices, two owners still never overlap: see LeaseSettings. */
    public static final long MOST_ERROR = 25;
    /** With more than this on top of it, land would stand still for too long when it moves. */
    public static final long MOST_EXTRA = 300;
    /** Going back a bit is hidden by standing still. */
    private static final long SMALL_STEP = 100;

    private boolean known;
    private double offset;
    private double error;
    private long measuredAt;
    private long last = Long.MIN_VALUE;

    /**
     * The master said this time in an answer. Returns how far the clock went back, or 0. That only happens if the
     * master restarted with another clock.
     */
    public long measured(long askedHere, long answeredHere, long masterTime) {
        double newOffset = masterTime - (askedHere + answeredHere) / 2.0;
        double newError = (answeredHere - askedHere) / 2.0 + 1; // Both only count whole milliseconds.
        boolean jumped = known && Math.abs(newOffset - offset) > newError + errorAt(answeredHere);
        // A slow answer says less than what's known already.
        if (known && !jumped && newError > errorAt(answeredHere)) return 0;
        known = true;
        offset = newOffset;
        error = newError;
        measuredAt = answeredHere;
        long back = last == Long.MIN_VALUE ? 0 : last - at(answeredHere);
        if (back <= SMALL_STEP) return 0;
        last = Long.MIN_VALUE;
        return back;
    }

    /** Whether the master ever said what time it is. */
    public boolean isKnown() {
        return known;
    }

    /** Whether it's exact enough to take over land at an agreed time without any extra waiting. */
    public boolean isExact(long here) {
        return known && errorAt(here) <= MOST_ERROR;
    }

    /**
     * How much longer than usual this machine has to stay away from land that changes its owner, because it doesn't
     * know the time better. It stops this much earlier and starts this much later, so two owners still never overlap.
     */
    public long extraAt(long here) {
        long ahead = last == Long.MIN_VALUE ? 0 : Math.max(0, last - at(here));
        return Math.max(0, errorAt(here) + ahead - MOST_ERROR);
    }

    /** Whether it's good enough to take part when land changes its owner. */
    public boolean isGoodEnough(long here) {
        return known && extraAt(here) <= MOST_EXTRA;
    }

    /** How wrong it can be at most. */
    public long errorAt(long here) {
        return (long) Math.ceil(error + Math.max(0, here - measuredAt) * DRIFT);
    }

    /** What the master's clock says now. It never goes back, except when measured() said so. */
    public long now(long here) {
        last = Math.max(last, at(here));
        return last;
    }

    /** What the master's clock said at some other moment. */
    public long at(long here) {
        return Math.round(here + offset);
    }
}
