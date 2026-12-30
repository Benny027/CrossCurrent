package dev.crosscurrent.journal;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Message.PlayerData;
import dev.crosscurrent.protocol.Message.Spot;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Player data, in the same files as a normal Paper server. A small file next to each one says where the player is,
 * so the gateway knows which worker to use without reading Minecraft's format.
 *
 * <p>Everyone is saved every second, and waiting for the disk takes longer than writing. So saves go to a log first, and
 * all that came in meanwhile only wait for the disk once. Now and then the newest save of each player goes into the files.
 */
final class Players implements AutoCloseable {
    private static final Spot UNKNOWN = new Spot(Dimension.OVERWORLD, 0, 0, 0, 0, 0);
    /** Length and checksum. */
    private static final int HEADER = 8;
    private static final int LARGEST = 64 << 20;

    private record Save(Spot spot, byte[] data) {}

    private record Waiting(byte[] entry, CompletableFuture<Boolean> done) {}

    private final Path data;
    private final Path spots;
    private final Path logs;
    private final Map<UUID, Long> turns = new HashMap<>();
    /** What isn't in the files yet. */
    private final Map<UUID, Save> newest = new HashMap<>();
    private List<Waiting> waiting = new ArrayList<>();
    private boolean closed;
    private final Thread writer = new Thread(this::writeForever, "players");

    /** For the log below. */
    private final Object logLock = new Object();
    private FileChannel log;
    private long logNumber;
    private long logEnd;

    Players(Path world, Path journal) throws IOException {
        data = Files.createDirectories(world.resolve("players/data"));
        spots = Files.createDirectories(journal.resolve("spots"));
        logs = Files.createDirectories(journal.resolve("players"));
        for (var old : oldLogs().entrySet()) {
            read(old.getValue());
            logNumber = old.getKey();
        }
        nextLog();
        writeFiles();
        writer.setDaemon(true);
        writer.start();
    }

    PlayerData load(UUID player) throws IOException {
        synchronized (this) {
            Save s = newest.get(player);
            if (s != null) return new PlayerData(true, s.spot, s.data);
        }
        try {
            return new PlayerData(true, spot(player), Files.readAllBytes(data.resolve(player + ".dat")));
        } catch (NoSuchFileException e) {
            return new PlayerData(false, UNKNOWN, new byte[0]);
        }
    }

    private Spot spot(UUID player) throws IOException {
        try {
            return spot(Files.readString(spots.resolve(player.toString())));
        } catch (NoSuchFileException | IndexOutOfBoundsException | NumberFormatException e) {
            return UNKNOWN; // From an older world. The worker finds out, and moves the player if it has to.
        }
    }

    private static Spot spot(String text) {
        String[] parts = text.strip().split(" ");
        return new Spot(new Dimension(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                Float.parseFloat(parts[4]), Float.parseFloat(parts[5]));
    }

    private static String text(Spot s) {
        return s.dimension().id() + " " + s.x() + " " + s.y() + " " + s.z() + " " + s.yaw() + " " + s.pitch();
    }

    /** From now on only this turn may save the player. Based on the clock, so it's higher than before a restart too. */
    synchronized long claim(UUID player) {
        long turn = Math.max(System.currentTimeMillis(), turns.getOrDefault(player, 0L) + 1);
        turns.put(player, turn);
        return turn;
    }

    /** Answers once it's on the disk. False if another worker has claimed the player since. */
    synchronized CompletableFuture<Boolean> save(UUID player, long turn, Spot s, byte[] bytes) {
        if (closed) return CompletableFuture.failedFuture(new IOException("Closed"));
        if (turn < turns.getOrDefault(player, 0L)) return CompletableFuture.completedFuture(false);
        turns.put(player, turn);
        newest.put(player, new Save(s, bytes));
        Waiting w = new Waiting(entry(player, s, bytes), new CompletableFuture<>());
        waiting.add(w);
        notifyAll();
        return w.done;
    }

    // ---- The log ----

    private static byte[] entry(UUID player, Spot s, byte[] bytes) {
        ByteArrayOutputStream all = new ByteArrayOutputStream(bytes.length + 128);
        try (DataOutputStream out = new DataOutputStream(all)) {
            out.writeLong(0); // The header
            out.writeLong(player.getMostSignificantBits());
            out.writeLong(player.getLeastSignificantBits());
            out.writeUTF(text(s));
            out.write(bytes);
        } catch (IOException e) {
            throw new IllegalStateException(e); // It only writes to memory.
        }
        byte[] entry = all.toByteArray();
        ByteBuffer.wrap(entry).putInt(entry.length - HEADER).putInt(checksum(entry));
        return entry;
    }

    private static int checksum(byte[] entry) {
        CRC32 sum = new CRC32();
        sum.update(entry, HEADER, entry.length - HEADER);
        return (int) sum.getValue();
    }

    private void writeForever() {
        while (true) {
            List<Waiting> now;
            synchronized (this) {
                while (waiting.isEmpty()) {
                    if (closed) return;
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                now = waiting;
                waiting = new ArrayList<>();
            }
            try {
                append(now);
                now.forEach(w -> w.done.complete(true));
            } catch (IOException | RuntimeException e) {
                now.forEach(w -> w.done.completeExceptionally(e));
            }
        }
    }

    private void append(List<Waiting> all) throws IOException {
        ByteBuffer together = ByteBuffer.allocate(all.stream().mapToInt(w -> w.entry.length).sum());
        all.forEach(w -> together.put(w.entry));
        together.flip();
        synchronized (logLock) {
            int length = together.remaining();
            try {
                Disk.write(log, together, logEnd);
                log.force(false);
            } catch (IOException e) {
                log.truncate(logEnd); // Or what's left of it could look like a newer save later.
                throw e;
            }
            logEnd += length;
        }
    }

    private void nextLog() throws IOException {
        synchronized (logLock) {
            FileChannel next = FileChannel.open(logs.resolve(logNumber + 1 + ".log"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                next.force(true);
                Disk.syncFolder(logs);
            } catch (IOException e) {
                next.close();
                throw e;
            }
            if (log != null) log.close();
            log = next;
            logNumber++;
            logEnd = 0;
        }
    }

    private TreeMap<Long, Path> oldLogs() throws IOException {
        TreeMap<Long, Path> found = new TreeMap<>();
        try (Stream<Path> files = Files.list(logs)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (name.matches("\\d{1,18}\\.log")) found.put(Long.parseLong(name.substring(0, name.length() - 4)), file);
            }
        }
        return found;
    }

    /** Until the first entry that isn't complete. Nobody was told that this one is saved. */
    private void read(Path file) throws IOException {
        ByteBuffer all = ByteBuffer.wrap(Files.readAllBytes(file));
        while (all.remaining() > HEADER) {
            int length = all.getInt(all.position());
            if (length <= 0 || length > LARGEST || length > all.remaining() - HEADER) return;
            byte[] entry = new byte[HEADER + length];
            all.get(entry);
            if (ByteBuffer.wrap(entry).getInt(4) != checksum(entry)) return;
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(entry, HEADER, length));
            UUID player = new UUID(in.readLong(), in.readLong());
            Spot spot = spot(in.readUTF());
            newest.put(player, new Save(spot, in.readAllBytes()));
        }
    }

    // ---- The files ----

    /** Afterward the older logs aren't needed anymore. If it fails, they stay, and nothing is lost. */
    void writeFiles() throws IOException {
        synchronized (spots) { // Only one at a time.
            Map<UUID, Save> now;
            long keep;
            synchronized (this) {
                if (newest.isEmpty() && log != null && logEnd == 0 && oldLogs().size() <= 1) return;
            }
            nextLog();
            synchronized (this) { // Everything in the older logs is in here, or something newer.
                now = new HashMap<>(newest);
            }
            synchronized (logLock) {
                keep = logNumber;
            }
            for (var e : now.entrySet()) {
                Disk.replaceUnsynced(data.resolve(e.getKey() + ".dat"), ByteBuffer.wrap(e.getValue().data));
                Disk.replaceUnsynced(spots.resolve(e.getKey().toString()), ByteBuffer.wrap(text(e.getValue().spot).getBytes(StandardCharsets.UTF_8)));
            }
            Disk.syncFolder(data);
            Disk.syncFolder(spots);
            for (Path old : oldLogs().headMap(keep).values()) Files.delete(old);
            synchronized (this) {
                now.forEach(newest::remove); // Only if there's nothing newer.
            }
        }
    }

    /** Everything that was asked before is on the disk afterward, and in the files. */
    @Override
    public void close() throws IOException {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        try {
            writer.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writeFiles();
        synchronized (logLock) {
            log.close();
        }
    }
}
