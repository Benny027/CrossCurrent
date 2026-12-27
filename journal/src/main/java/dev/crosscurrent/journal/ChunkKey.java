package dev.crosscurrent.journal;

import dev.crosscurrent.core.ChunkPos;
import java.util.Objects;

/** One thing to save: a chunk's blocks, its entities or its points of interest. */
public record ChunkKey(Kind kind, ChunkPos chunk) {
    /** Minecraft keeps these in separate folders. */
    public enum Kind {
        BLOCKS("region"), ENTITIES("entities"), POI("poi");

        final String folder;

        Kind(String folder) {
            this.folder = folder;
        }
    }

    public ChunkKey {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(chunk);
    }
}
