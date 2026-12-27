package dev.crosscurrent.core;

import java.util.Objects;

/** One chunk: 16 by 16 blocks, in one dimension. */
public record ChunkPos(Dimension dimension, int x, int z) {
    public ChunkPos {
        Objects.requireNonNull(dimension);
    }

    /** The chunk a block is in. */
    public static ChunkPos ofBlock(Dimension dimension, int blockX, int blockZ) {
        return new ChunkPos(dimension, blockX >> 4, blockZ >> 4);
    }
}
