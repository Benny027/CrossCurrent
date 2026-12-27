package dev.crosscurrent.journal;

import dev.crosscurrent.core.ChunkPos;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Minecraft's own file format for 32 by 32 chunks (.mca). The first 4096 bytes say where every chunk is, the
 * next 4096 when it was saved, and the chunks come after that in pieces of 4096 bytes.
 *
 * <p>A chunk is never written over its old copy. The new one goes in an empty spot, and only when it's safely
 * on the disk does the list at the start point to it. So a crash leaves the old chunk or the new one.
 */
final class RegionFile {
    private static final int SECTOR = 4096;
    private static final int LIST_SECTORS = 2;
    private static final int MOST_SECTORS = 255;
    /** Added to the compression number when the chunk is too big and has its own file (.mcc). */
    private static final int OWN_FILE = 0x80;

    private RegionFile() {}

    static Optional<ChunkData> read(Path file, ChunkPos chunk) throws IOException {
        try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
            if (in.size() < LIST_SECTORS * SECTOR) return Optional.empty();
            int place = Disk.read(in, slot(chunk) * 4L, 4).getInt();
            if (place == 0) return Optional.empty();
            long at = (long) (place >>> 8) * SECTOR;
            // Damaged isn't the same as missing, so it never looks like there's no chunk.
            if (at < LIST_SECTORS * SECTOR || at + 5 > in.size()) throw damaged(file, chunk);
            ByteBuffer start = Disk.read(in, at, 5);
            int length = start.getInt() - 1;
            int compression = start.get() & 0xff;
            if ((compression & OWN_FILE) != 0) {
                return Optional.of(new ChunkData((byte) (compression & ~OWN_FILE), Files.readAllBytes(ownFile(file, chunk))));
            }
            if (length < 0 || length + 5 > (place & 0xff) * SECTOR || at + 5 + length > in.size()) throw damaged(file, chunk);
            return Optional.of(new ChunkData((byte) compression, Disk.read(in, at + 5, length).array()));
        } catch (NoSuchFileException e) {
            if (e.getFile() != null && e.getFile().equals(file.toString())) return Optional.empty();
            throw e;
        }
    }

    /** Saves all of these, or takes chunks out where there's no data. */
    static void write(Path file, Map<ChunkPos, Optional<ChunkData>> chunks, int seconds) throws IOException {
        if (!Files.exists(file)) {
            if (chunks.values().stream().allMatch(Optional::isEmpty)) return;
            Files.createDirectories(file.getParent());
        }
        List<Path> notNeeded = new ArrayList<>();
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            boolean fresh = out.size() < LIST_SECTORS * SECTOR;
            ByteBuffer list = fresh ? ByteBuffer.allocate(LIST_SECTORS * SECTOR) : Disk.read(out, 0, LIST_SECTORS * SECTOR);
            BitSet used = new BitSet();
            used.set(0, LIST_SECTORS);
            for (int i = 0; i < 1024; i++) {
                int place = list.getInt(i * 4);
                used.set(place >>> 8, (place >>> 8) + (place & 0xff));
            }
            for (Map.Entry<ChunkPos, Optional<ChunkData>> e : chunks.entrySet()) {
                int slot = slot(e.getKey()) * 4;
                Path own = ownFile(file, e.getKey());
                if (e.getValue().isEmpty()) {
                    list.putInt(slot, 0).putInt(SECTOR + slot, 0);
                    notNeeded.add(own);
                    continue;
                }
                ChunkData data = e.getValue().get();
                int sectors = (data.bytes().length + 5 + SECTOR - 1) / SECTOR;
                ByteBuffer piece;
                if (sectors > MOST_SECTORS) {
                    Disk.replace(own, ByteBuffer.wrap(data.bytes()));
                    sectors = 1;
                    piece = ByteBuffer.allocate(SECTOR).putInt(1).put((byte) (data.compression() | OWN_FILE));
                } else {
                    notNeeded.add(own);
                    piece = ByteBuffer.allocate(sectors * SECTOR).putInt(data.bytes().length + 1).put(data.compression()).put(data.bytes());
                }
                // The old copy still counts as used, so nothing here can land on it.
                int free = findFree(used, sectors);
                used.set(free, free + sectors);
                Disk.write(out, piece.position(0).limit(piece.capacity()), (long) free * SECTOR);
                list.putInt(slot, free << 8 | sectors).putInt(SECTOR + slot, seconds);
            }
            out.force(true);
            Disk.write(out, list.position(0), 0);
            out.force(true);
            if (fresh) Disk.syncFolder(file.getParent());
        }
        for (Path own : notNeeded) Files.deleteIfExists(own);
    }

    private static int findFree(BitSet used, int sectors) {
        int from = LIST_SECTORS;
        while (true) {
            int start = used.nextClearBit(from);
            int end = used.nextSetBit(start);
            if (end < 0 || end - start >= sectors) return start;
            from = end;
        }
    }

    private static int slot(ChunkPos chunk) {
        return (chunk.x() & 31) + (chunk.z() & 31) * 32;
    }

    private static Path ownFile(Path file, ChunkPos chunk) {
        return file.resolveSibling("c." + chunk.x() + "." + chunk.z() + ".mcc");
    }

    private static IOException damaged(Path file, ChunkPos chunk) {
        return new IOException("Chunk " + chunk.x() + ", " + chunk.z() + " is damaged in " + file);
    }
}
