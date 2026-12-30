package dev.crosscurrent.journal;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** A normal Minecraft world on the disk. Only the compactor writes to it, so other programs can always read it. */
public final class WorldFiles {
    private final Map<Dimension, Path> folders;
    /** So nobody reads a chunk while its file is being changed. */
    private final Map<Path, ReadWriteLock> locks = new ConcurrentHashMap<>();

    /** The folder for each dimension is the one that has "region" in it. */
    public WorldFiles(Map<Dimension, Path> folders) {
        this.folders = Map.copyOf(folders);
    }

    /** Where Minecraft 26 keeps the three dimensions of a world. */
    public static WorldFiles paper(Path serverFolder, String world) {
        Path dimensions = serverFolder.resolve(world).resolve("dimensions/minecraft");
        return new WorldFiles(Map.of(
                Dimension.OVERWORLD, dimensions.resolve("overworld"),
                Dimension.NETHER, dimensions.resolve("the_nether"),
                Dimension.END, dimensions.resolve("the_end")));
    }

    /** Empty if the chunk was never saved. Throws if it's there but damaged. */
    public Optional<ChunkData> read(ChunkKey key) throws IOException {
        Path file = file(key);
        ReadWriteLock lock = lock(file);
        lock.readLock().lock();
        try {
            return RegionFile.read(file, key.chunk());
        } finally {
            lock.readLock().unlock();
        }
    }

    /** All of these have to be in the same file. */
    void write(Path file, Map<ChunkPos, Optional<ChunkData>> chunks, int seconds) throws IOException {
        ReadWriteLock lock = lock(file);
        lock.writeLock().lock();
        try {
            RegionFile.write(file, chunks, seconds);
        } finally {
            lock.writeLock().unlock();
        }
    }

    Path file(ChunkKey key) {
        ChunkPos chunk = key.chunk();
        Path folder = folders.get(chunk.dimension());
        if (folder == null) throw new IllegalArgumentException("No folder for " + chunk.dimension().id());
        return folder.resolve(key.kind().folder).resolve("r." + (chunk.x() >> 5) + "." + (chunk.z() >> 5) + ".mca");
    }

    private ReadWriteLock lock(Path file) {
        return locks.computeIfAbsent(file, f -> new ReentrantReadWriteLock());
    }
}
