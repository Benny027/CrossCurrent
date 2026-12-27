package dev.crosscurrent.core;

import java.util.Objects;

/** A dimension, by its Minecraft name. Each one is split into its own regions. */
public record Dimension(String id) {
    public static final Dimension OVERWORLD = new Dimension("minecraft:overworld");
    public static final Dimension NETHER = new Dimension("minecraft:the_nether");
    public static final Dimension END = new Dimension("minecraft:the_end");

    public Dimension {
        Objects.requireNonNull(id);
    }
}
