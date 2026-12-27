package dev.crosscurrent.journal;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/**
 * What a journal file looks like inside. Every entry is its length, a checksum and then the entry itself:
 * the format number, a lease that may save from now on, saved chunks, or a lease that's done. They're in the
 * order in which they happened.
 */
final class Entries {
    static final int FORMAT = 1;
    private static final byte START = 0;
    private static final byte OPEN = 1;
    private static final byte SAVE = 2;
    private static final byte SEAL = 3;

    /** Where a saved chunk is inside a file. Removed is for a chunk that was saved as empty. */
    record Saved(ChunkKey key, boolean removed, byte compression, long at, int length, int checksum) {}

    /**
     * How reading a file went. Good is where the last readable entry ends, and size is where the file ends.
     * Skipped entries were damaged, but the ones after them are fine.
     */
    record Scan(long good, long size, int skipped) {}

    /** Gets what's in a file, in order. */
    interface Reader {
        void opened(Lease lease);

        void saved(Saved saved);

        void sealed(long version);
    }

    interface Writer {
        void to(DataOutputStream out) throws IOException;
    }

    private Entries() {}

    static ByteBuffer start() {
        return entry(START, out -> out.writeInt(FORMAT));
    }

    static ByteBuffer open(Lease lease) {
        return entry(OPEN, out -> write(out, lease));
    }

    static ByteBuffer seal(long version) {
        return entry(SEAL, out -> out.writeLong(version));
    }

    /** All of these are kept, or none. The entry starts at a place in the file, and saves gets where each chunk is. */
    static ByteBuffer save(long version, Map<ChunkKey, Optional<ChunkData>> chunks, long at, Consumer<Saved> saves) {
        return entry(SAVE, out -> {
            out.writeLong(version); // Not needed to read it back, but it shows who saved what.
            out.writeInt(chunks.size());
            for (Map.Entry<ChunkKey, Optional<ChunkData>> e : chunks.entrySet()) {
                ChunkKey key = e.getKey();
                out.writeByte(key.kind().ordinal());
                writeText(out, key.chunk().dimension().id());
                out.writeInt(key.chunk().x());
                out.writeInt(key.chunk().z());
                byte[] bytes = e.getValue().map(ChunkData::bytes).orElse(new byte[0]);
                byte compression = e.getValue().map(ChunkData::compression).orElse((byte) 0);
                out.writeBoolean(e.getValue().isEmpty());
                out.writeByte(compression);
                out.writeInt(bytes.length);
                saves.accept(new Saved(key, e.getValue().isEmpty(), compression, at + 8 + out.size(), bytes.length, checksum(ByteBuffer.wrap(bytes))));
                out.write(bytes);
            }
        });
    }

    static Scan scan(FileChannel file, Reader reader) throws IOException {
        long size = file.size();
        long at = 0;
        int skipped = 0;
        while (true) {
            ByteBuffer body = readEntry(file, at, size);
            if (body == null) {
                // A crash only breaks the end. If a good entry comes next, the disk damaged this one, and
                // everything after it can still be saved.
                long next = afterEntry(file, at, size);
                if (next < 0 || readEntry(file, next, size) == null) return new Scan(at, size, skipped);
                skipped++;
                at = next;
                continue;
            }
            at += 8 + body.remaining();
            byte type = body.get();
            switch (type) {
                case START -> {
                    int format = body.getInt();
                    // Not damage, but a newer CrossCurrent. Going on could lose saves.
                    if (format != FORMAT) throw new IOException("Unknown journal format " + format);
                }
                case OPEN -> reader.opened(readLease(body));
                case SEAL -> reader.sealed(body.getLong());
                case SAVE -> {
                    long start = at - body.limit();
                    body.getLong();
                    for (int count = body.getInt(); count > 0; count--) reader.saved(readSaved(body, start));
                }
                default -> throw new IOException("Unknown journal entry " + type);
            }
        }
    }

    /** Where the entry after this one would start, or -1 if there can't be one. */
    private static long afterEntry(FileChannel file, long at, long size) throws IOException {
        if (size - at < 9) return -1;
        int length = Disk.read(file, at, 4).getInt();
        return length < 1 || length > size - at - 8 ? -1 : at + 8 + length;
    }

    /** Null if there's no good entry here. */
    private static ByteBuffer readEntry(FileChannel file, long at, long size) throws IOException {
        long next = afterEntry(file, at, size);
        if (next < 0) return null;
        int checksum = Disk.read(file, at + 4, 4).getInt();
        ByteBuffer body = Disk.read(file, at + 8, (int) (next - at - 8));
        return checksum(body.duplicate()) == checksum ? body : null;
    }

    static void write(DataOutputStream out, Lease lease) throws IOException {
        Region r = lease.region();
        out.writeLong(lease.version());
        writeText(out, lease.worker());
        writeText(out, r.dimension().id());
        out.writeInt(r.minX());
        out.writeInt(r.minZ());
        out.writeInt(r.maxX());
        out.writeInt(r.maxZ());
    }

    static Lease readLease(ByteBuffer in) {
        long version = in.getLong();
        String worker = readText(in);
        return new Lease(version, new Region(new Dimension(readText(in)), in.getInt(), in.getInt(), in.getInt(), in.getInt()), worker);
    }

    private static Saved readSaved(ByteBuffer in, long fileAt) {
        ChunkKey.Kind kind = ChunkKey.Kind.values()[in.get()];
        ChunkKey key = new ChunkKey(kind, new ChunkPos(new Dimension(readText(in)), in.getInt(), in.getInt()));
        boolean removed = in.get() != 0;
        byte compression = in.get();
        int length = in.getInt();
        int start = in.position();
        in.position(start + length);
        return new Saved(key, removed, compression, fileAt + start, length, checksum(in.duplicate().flip().position(start)));
    }

    static int checksum(ByteBuffer data) {
        CRC32C crc = new CRC32C();
        crc.update(data);
        return (int) crc.getValue();
    }

    static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readText(ByteBuffer in) {
        byte[] bytes = new byte[in.getInt()];
        in.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static ByteBuffer entry(byte type, Writer writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(type);
            writer.to(out);
        } catch (IOException e) {
            throw new IllegalStateException(e); // Memory doesn't fail.
        }
        byte[] body = bytes.toByteArray();
        return ByteBuffer.allocate(8 + body.length).putInt(body.length).putInt(checksum(ByteBuffer.wrap(body))).put(body).flip();
    }
}
