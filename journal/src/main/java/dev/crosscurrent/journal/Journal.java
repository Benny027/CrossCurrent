package dev.crosscurrent.journal;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.core.SaveGuard;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The official copy of the world. Workers save here, and nothing is ever written over: every save goes at the
 * end of a file. compact() moves what's saved into normal Minecraft world files.
 *
 * <p>When a future from here is done, it's really on the disk, also if the power goes out right after. A save
 * from a lease that isn't the newest one for its chunks is rejected. If writing ever fails, nothing more is
 * saved until the journal is opened again. The journal never makes a chunk: one that
 * nobody saved is just empty.
 *
 * <p>All regions share one file. Making sure that something is really on the disk is slow, and this way it's
 * done once for everything that's waiting, no matter how many regions there are.
 *
 * <p>Safe to use from many threads. All writing happens on one of its own.
 */
public final class Journal implements AutoCloseable {
    /**
     * What was found when it opened.
     *
     * @param cutOff ends of files that couldn't be read, now in their own files to look at. After a crash that's
     *     normal: it's a save that wasn't done, so nobody was told that it worked.
     * @param damaged entries that the disk broke afterward. Those saves are lost, and older ones are used instead.
     */
    public record Recovery(int files, int savedChunks, List<Path> cutOff, int damaged) {}

    /** What one round of compacting did. */
    public record Compacted(int chunks, int worldFiles, int journalFiles) {}

    private static final String ENDING = ".journal";
    private static final int MOST_WAITING = 1024;

    /** Where the newest save of a chunk is. */
    private record Place(Path file, Entries.Saved saved) {}

    private static final class Task<T> {
        interface Work<T> {
            T run() throws IOException;
        }

        final Work<T> work;
        final CompletableFuture<T> done = new CompletableFuture<>();
        T result;
        RuntimeException refused;

        Task(Work<T> work) {
            this.work = work;
        }

        void run() throws IOException {
            try {
                result = work.run();
            } catch (IllegalArgumentException | IllegalStateException e) {
                refused = e; // Only this one was wrong. The others go on.
            }
        }

        /** On another thread, so whatever the caller does next can't hold up the journal. */
        void finish() {
            if (refused != null) done.completeExceptionally(refused);
            else done.completeAsync(() -> result);
        }
    }

    private final Path folder;
    private final WorldFiles world;
    private final FileChannel lockFile;
    private final Recovery recovery;
    private final Map<ChunkKey, Place> newest = new ConcurrentHashMap<>();
    private final BlockingQueue<Task<?>> waiting = new ArrayBlockingQueue<>(MOST_WAITING);
    private final Thread writer = new Thread(this::writeForever, "journal");
    private final Object compacting = new Object();
    /** For tests: called between the steps of compact(). */
    Consumer<String> steps = step -> {};

    // Only the writer thread uses these after the constructor.
    private final SaveGuard guard = new SaveGuard();
    private final Map<Long, Checkpoint.Opened> leases = new TreeMap<>();
    private long lastFile;
    /** The file that everything goes into, or null until there's something to write since the last compacting. */
    private Path file;
    private FileChannel out;
    private long size;
    private boolean dirty;
    private boolean folderChanged;

    private volatile boolean closed;
    private volatile IOException broken;

    /** Opens the journal in a folder, or starts a new one. The world can already have chunks in it. */
    public Journal(Path folder, WorldFiles world) throws IOException {
        this.folder = folder;
        this.world = world;
        Files.createDirectories(folder);
        lockFile = FileChannel.open(folder.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock;
            try {
                lock = lockFile.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) throw new IOException("Another program is using the journal in " + folder);
            recovery = recover();
        } catch (IOException | RuntimeException e) {
            lockFile.close();
            throw e;
        }
        writer.setDaemon(true);
        writer.start();
    }

    public Recovery recovery() {
        return recovery;
    }

    /**
     * Lets a lease save, and from then on rejects every older one in its region. Do this before loading the
     * region's chunks. False means a newer lease is there already.
     */
    public CompletableFuture<Boolean> open(Lease lease) {
        return submit(() -> {
            Checkpoint.Opened known = leases.get(lease.version());
            if (known != null && !known.lease().equals(lease)) {
                throw new IllegalArgumentException("Version " + lease.version() + " is used twice: " + known.lease() + " and " + lease);
            }
            if (!guard.open(lease)) return false;
            if (known == null) {
                append(Entries.open(lease));
                leases.put(lease.version(), new Checkpoint.Opened(lease, false));
            }
            return true;
        });
    }

    /**
     * Saves chunks for a lease. All of them are kept or none, so things that belong together, like a chunk and
     * the entities in it, should go in one save. An empty Optional takes a chunk out. False means the lease isn't
     * the newest one for all of these chunks, and nothing was kept.
     */
    public CompletableFuture<Boolean> save(long version, Map<ChunkKey, Optional<ChunkData>> chunks) {
        Map<ChunkKey, Optional<ChunkData>> copy = Map.copyOf(chunks);
        copy.keySet().forEach(world::file); // Says so right away if a dimension is unknown.
        return submit(() -> {
            for (ChunkKey key : copy.keySet()) if (!guard.accepts(version, key.chunk())) return false;
            if (copy.isEmpty()) return true;
            startFile();
            List<Entries.Saved> saved = new ArrayList<>();
            append(Entries.save(version, copy, size, saved::add));
            for (Entries.Saved s : saved) newest.put(s.key(), new Place(file, s));
            return true;
        });
    }

    /** The lease's owner saved everything and is done. Nothing it sends after this is kept. */
    public CompletableFuture<Void> seal(long version) {
        return submit(() -> {
            Checkpoint.Opened known = leases.get(version);
            if (known == null || known.sealed()) return null;
            append(Entries.seal(version));
            leases.put(version, new Checkpoint.Opened(known.lease(), true));
            guard.seal(version);
            return null;
        });
    }

    /** True once the last owner of every chunk in the region has sealed it, so nothing is still on its way. */
    public CompletableFuture<Boolean> isSealed(Region region) {
        return submit(() -> guard.isSealed(region));
    }

    /** The newest save of a chunk, from the journal or the world files. Empty if there is none. */
    public Optional<ChunkData> load(ChunkKey key) throws IOException {
        while (true) {
            Place place = newest.get(key);
            if (place == null) return world.read(key);
            Entries.Saved saved = place.saved;
            if (saved.removed()) return Optional.empty();
            try (FileChannel in = FileChannel.open(place.file, StandardOpenOption.READ)) {
                ByteBuffer bytes = Disk.read(in, saved.at(), saved.length());
                if (Entries.checksum(bytes.duplicate()) != saved.checksum()) {
                    throw new IOException("A saved chunk is damaged in " + place.file + ": " + key);
                }
                return Optional.of(new ChunkData(saved.compression(), bytes.array()));
            } catch (NoSuchFileException e) {
                // It was just compacted, so it's in the world files now. If it wasn't, the file is really gone.
                if (place.equals(newest.get(key))) throw e;
            }
        }
    }

    /**
     * Moves everything saved so far into the world files and deletes the journal files that aren't needed
     * anymore. Saving and loading go on meanwhile. If it's stopped anywhere in the middle, nothing is lost and
     * the next time does it again.
     */
    public Compacted compact() throws IOException {
        synchronized (compacting) {
            record Frozen(Map<ChunkKey, Place> places, Checkpoint checkpoint) {}
            Frozen frozen = get(submit(() -> {
                closeFile(); // The next save starts a new one.
                leases.keySet().retainAll(guard.versions());
                return new Frozen(Map.copyOf(newest), new Checkpoint(lastFile, List.copyOf(leases.values())));
            }));
            steps.accept("frozen");

            Map<Path, List<Place>> byWorldFile = new HashMap<>();
            for (Place p : frozen.places.values()) byWorldFile.computeIfAbsent(world.file(p.saved.key()), f -> new ArrayList<>()).add(p);
            int seconds = (int) (System.currentTimeMillis() / 1000);
            for (Map.Entry<Path, List<Place>> e : byWorldFile.entrySet()) {
                world.write(e.getKey(), readAll(e.getValue()), seconds);
                steps.accept("world file");
            }

            frozen.checkpoint.write(folder);
            steps.accept("checkpoint");
            frozen.places.forEach(newest::remove); // Only the ones that weren't saved again.
            int deleted = 0;
            for (Path file : journalFiles()) {
                if (number(file) > frozen.checkpoint.file()) continue;
                Files.delete(file);
                deleted++;
                steps.accept("deleted");
            }
            return new Compacted(frozen.places.size(), byWorldFile.size(), deleted);
        }
    }

    /** How many chunks are waiting to be compacted. */
    public int waitingChunks() {
        return newest.size();
    }

    /** Finishes everything that was asked for, then closes. */
    @Override
    public void close() throws IOException {
        synchronized (compacting) {
            if (closed) return;
            try {
                get(submit(() -> {
                    closed = true;
                    closeFile();
                    return null;
                }));
            } finally {
                closed = true;
                writer.interrupt();
                lockFile.close();
            }
        }
    }

    // ---- Opening ----

    private Recovery recover() throws IOException {
        Checkpoint checkpoint = Checkpoint.read(folder);
        lastFile = checkpoint.file();
        for (Checkpoint.Opened o : checkpoint.leases()) {
            guard.open(o.lease());
            if (o.sealed()) guard.seal(o.lease().version());
            leases.put(o.lease().version(), o);
        }
        int files = 0;
        int damaged = 0;
        List<Path> cutOff = new ArrayList<>();
        for (Path file : journalFiles()) {
            lastFile = Math.max(lastFile, number(file));
            if (number(file) <= checkpoint.file()) {
                Files.delete(file); // Compacted already, but it stopped before deleting this.
                continue;
            }
            Entries.Scan scan;
            try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
                scan = Entries.scan(in, new Entries.Reader() {
                    @Override
                    public void opened(Lease lease) {
                        guard.open(lease);
                        leases.put(lease.version(), new Checkpoint.Opened(lease, false));
                    }

                    @Override
                    public void saved(Entries.Saved saved) {
                        newest.put(saved.key(), new Place(file, saved));
                    }

                    @Override
                    public void sealed(long version) {
                        guard.seal(version);
                        leases.computeIfPresent(version, (v, o) -> new Checkpoint.Opened(o.lease(), true));
                    }
                });
            }
            files++;
            damaged += scan.skipped();
            if (scan.good() < scan.size()) cutOff.add(cutOff(file, scan));
        }
        return new Recovery(files, newest.size(), cutOff, damaged);
    }

    /** Keeps the part of a file that's right, and moves the rest to its own file. */
    private static Path cutOff(Path file, Entries.Scan scan) throws IOException {
        Path aside = file.resolveSibling(file.getFileName() + ".cut-off");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
                FileChannel rest = FileChannel.open(aside, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (long at = scan.good(); at < scan.size(); ) at += channel.transferTo(at, scan.size() - at, rest);
            rest.force(true);
            channel.truncate(scan.good());
            channel.force(true);
        }
        Disk.syncFolder(file.getParent());
        return aside;
    }

    private List<Path> journalFiles() throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.filter(f -> f.getFileName().toString().endsWith(ENDING)).sorted().toList();
        }
    }

    private static long number(Path file) {
        String name = file.getFileName().toString();
        return Long.parseLong(name.substring(0, name.length() - ENDING.length()));
    }

    // ---- Writing ----

    private <T> CompletableFuture<T> submit(Task.Work<T> work) {
        Task<T> task = new Task<>(work);
        try {
            waiting.put(task); // Waits when the disk can't keep up, instead of filling the memory.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.done.completeExceptionally(e);
            return task.done;
        }
        // The writer may have stopped just before this was added, and then nobody would answer.
        if (closed) failWaiting();
        return task.done;
    }

    private static <T> T get(CompletableFuture<T> future) throws IOException {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof IOException io) throw new IOException(io.getMessage(), io);
            throw e;
        }
    }

    private void writeForever() {
        List<Task<?>> batch = new ArrayList<>();
        while (!closed) {
            batch.clear();
            try {
                batch.add(waiting.take());
            } catch (InterruptedException e) {
                continue;
            }
            waiting.drainTo(batch, MOST_WAITING);
            try {
                if (broken != null) throw broken;
                for (Task<?> task : batch) {
                    if (closed) task.refused = new IllegalStateException("The journal is closed");
                    else task.run();
                }
                sync();
                batch.forEach(Task::finish);
            } catch (IOException | RuntimeException | Error e) {
                // After a failed write nobody knows what's on the disk. Opening it again finds out. Whatever it
                // is, everyone who's waiting has to hear about it.
                if (broken == null) broken = new IOException("The journal can't write: " + e, e);
                for (Task<?> task : batch) task.done.completeExceptionally(broken);
            }
        }
        failWaiting();
    }

    private void failWaiting() {
        for (Task<?> task = waiting.poll(); task != null; task = waiting.poll()) {
            task.done.completeExceptionally(new IllegalStateException("The journal is closed"));
        }
    }

    private void startFile() throws IOException {
        if (out != null) return;
        file = folder.resolve(String.format("%019d", ++lastFile) + ENDING);
        out = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        size = 0;
        folderChanged = true;
        append(Entries.start());
    }

    private void append(ByteBuffer entry) throws IOException {
        startFile();
        int length = entry.remaining();
        dirty = true;
        Disk.write(out, entry, size);
        size += length;
    }

    private void closeFile() throws IOException {
        if (out == null) return;
        sync();
        out.close();
        out = null;
    }

    private void sync() throws IOException {
        if (dirty) out.force(false);
        dirty = false;
        if (folderChanged) Disk.syncFolder(folder);
        folderChanged = false;
    }

    // ---- Compacting ----

    /** Reads chunks from the journal, one file at a time. */
    private static Map<ChunkPos, Optional<ChunkData>> readAll(List<Place> places) throws IOException {
        Map<ChunkPos, Optional<ChunkData>> chunks = new HashMap<>();
        Map<Path, List<Entries.Saved>> byFile = new HashMap<>();
        for (Place p : places) byFile.computeIfAbsent(p.file, f -> new ArrayList<>()).add(p.saved);
        for (Map.Entry<Path, List<Entries.Saved>> e : byFile.entrySet()) {
            try (FileChannel in = FileChannel.open(e.getKey(), StandardOpenOption.READ)) {
                for (Entries.Saved s : e.getValue()) {
                    if (s.removed()) {
                        chunks.put(s.key().chunk(), Optional.empty());
                        continue;
                    }
                    ByteBuffer bytes = Disk.read(in, s.at(), s.length());
                    if (Entries.checksum(bytes.duplicate()) != s.checksum()) throw new IOException("A saved chunk is damaged in " + e.getKey() + ": " + s.key());
                    chunks.put(s.key().chunk(), Optional.of(new ChunkData(s.compression(), bytes.array())));
                }
            }
        }
        return chunks;
    }
}
