package dev.crosscurrent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** A rectangle of chunks in one dimension. Both corners are part of it. */
public record Region(Dimension dimension, int minX, int minZ, int maxX, int maxZ) {
    public Region {
        Objects.requireNonNull(dimension);
        if (minX > maxX || minZ > maxZ) throw new IllegalArgumentException("The first corner has to be the lower one");
    }

    /** From any two opposite corners. */
    public static Region between(Dimension dimension, int x1, int z1, int x2, int z2) {
        return new Region(dimension, Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2));
    }

    /** How many chunks it is from west to east. */
    public long sizeX() {
        return (long) maxX - minX + 1;
    }

    /** How many chunks it is from north to south. */
    public long sizeZ() {
        return (long) maxZ - minZ + 1;
    }

    public long chunks() {
        return Math.multiplyExact(sizeX(), sizeZ());
    }

    public boolean contains(ChunkPos chunk) {
        return dimension.equals(chunk.dimension())
                && chunk.x() >= minX && chunk.x() <= maxX && chunk.z() >= minZ && chunk.z() <= maxZ;
    }

    public boolean contains(Region other) {
        return dimension.equals(other.dimension)
                && other.minX >= minX && other.maxX <= maxX && other.minZ >= minZ && other.maxZ <= maxZ;
    }

    public boolean overlaps(Region other) {
        return dimension.equals(other.dimension)
                && minX <= other.maxX && other.minX <= maxX && minZ <= other.maxZ && other.minZ <= maxZ;
    }

    /** The chunks that are in both. */
    public Optional<Region> overlap(Region other) {
        if (!overlaps(other)) return Optional.empty();
        return Optional.of(new Region(dimension, Math.max(minX, other.minX), Math.max(minZ, other.minZ),
                Math.min(maxX, other.maxX), Math.min(maxZ, other.maxZ)));
    }

    /** Cuts it into a west and an east part. The east part starts at x. */
    public List<Region> splitAtX(int x) {
        if (x <= minX || x > maxX) throw new IllegalArgumentException("x " + x + " doesn't cut " + this);
        return List.of(new Region(dimension, minX, minZ, x - 1, maxZ), new Region(dimension, x, minZ, maxX, maxZ));
    }

    /** Cuts it into a north and a south part. The south part starts at z. */
    public List<Region> splitAtZ(int z) {
        if (z <= minZ || z > maxZ) throw new IllegalArgumentException("z " + z + " doesn't cut " + this);
        return List.of(new Region(dimension, minX, minZ, maxX, z - 1), new Region(dimension, minX, z, maxX, maxZ));
    }

    /** Both as one region, or empty if they don't make a rectangle together. */
    public Optional<Region> merge(Region other) {
        if (!dimension.equals(other.dimension) || overlaps(other)) return Optional.empty();
        Region around = new Region(dimension, Math.min(minX, other.minX), Math.min(minZ, other.minZ),
                Math.max(maxX, other.maxX), Math.max(maxZ, other.maxZ));
        boolean sideBySide = minZ == other.minZ && maxZ == other.maxZ && around.sizeX() == sizeX() + other.sizeX();
        boolean stacked = minX == other.minX && maxX == other.maxX && around.sizeZ() == sizeZ() + other.sizeZ();
        return sideBySide || stacked ? Optional.of(around) : Optional.empty();
    }

    /** What's left after taking the other region out, as up to four rectangles. */
    public List<Region> without(Region other) {
        Region hole = overlap(other).orElse(null);
        if (hole == null) return List.of(this);
        List<Region> left = new ArrayList<>(4);
        if (hole.minZ > minZ) left.add(new Region(dimension, minX, minZ, maxX, hole.minZ - 1));
        if (hole.maxZ < maxZ) left.add(new Region(dimension, minX, hole.maxZ + 1, maxX, maxZ));
        if (hole.minX > minX) left.add(new Region(dimension, minX, hole.minZ, hole.minX - 1, hole.maxZ));
        if (hole.maxX < maxX) left.add(new Region(dimension, hole.maxX + 1, hole.minZ, maxX, hole.maxZ));
        return left;
    }
}
