package dev.crosscurrent.master;

import dev.crosscurrent.core.Region;

/**
 * How many milliseconds of each tick a region takes, and where in it: for every row of chunks from west to east, and
 * from north to south. Both add up to the same.
 */
record Cost(double[] fromWest, double[] fromNorth) {
    static Cost none(Region r) {
        return new Cost(new double[(int) r.sizeX()], new double[(int) r.sizeZ()]);
    }

    /** From what a worker says, in microseconds. */
    static Cost of(int[] fromWest, int[] fromNorth) {
        Cost c = new Cost(new double[fromWest.length], new double[fromNorth.length]);
        for (int i = 0; i < fromWest.length; i++) c.fromWest[i] = Math.max(0, fromWest[i]) / 1e3;
        for (int i = 0; i < fromNorth.length; i++) c.fromNorth[i] = Math.max(0, fromNorth[i]) / 1e3;
        return c;
    }

    boolean fits(Region r) {
        return fromWest.length == r.sizeX() && fromNorth.length == r.sizeZ();
    }

    double total() {
        return sum(fromWest, 0, fromWest.length);
    }

    static double sum(double[] rows, int from, int to) {
        double sum = 0;
        for (int i = Math.max(0, from); i < Math.min(to, rows.length); i++) sum += rows[i];
        return sum;
    }

    /** Between two measurements, so one bad second doesn't count too much. */
    Cost blend(Cost next, double share) {
        return new Cost(blend(fromWest, next.fromWest, share), blend(fromNorth, next.fromNorth, share));
    }

    private static double[] blend(double[] a, double[] b, double share) {
        double[] c = new double[a.length];
        for (int i = 0; i < c.length; i++) c[i] = a[i] * (1 - share) + b[i] * share;
        return c;
    }

    /** Adds what this region's part of another one probably costs. Only the worker that runs it can say exactly. */
    void addPartOf(Region other, Cost cost, Region mine) {
        Region both = other.overlap(mine).orElse(null);
        double total = cost.total();
        if (both == null || total <= 0) return;
        double west = sum(cost.fromWest, both.minX() - other.minX(), both.maxX() - other.minX() + 1);
        double north = sum(cost.fromNorth, both.minZ() - other.minZ(), both.maxZ() - other.minZ() + 1);
        for (int x = both.minX(); x <= both.maxX(); x++) fromWest[x - mine.minX()] += cost.fromWest[x - other.minX()] * north / total;
        for (int z = both.minZ(); z <= both.maxZ(); z++) fromNorth[z - mine.minZ()] += cost.fromNorth[z - other.minZ()] * west / total;
    }
}
