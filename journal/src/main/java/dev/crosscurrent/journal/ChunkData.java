package dev.crosscurrent.journal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * A chunk the way Minecraft's region files hold it: compressed, with a number that says how. The journal
 * never looks inside, so new Minecraft versions don't change anything here. Don't change the bytes.
 */
public record ChunkData(byte compression, byte[] bytes) {
    public static final byte GZIP = 1;
    public static final byte ZLIB = 2;
    public static final byte NONE = 3;

    public ChunkData {
        Objects.requireNonNull(bytes);
    }

    /** Compresses a chunk's NBT like Minecraft does by default. */
    public static ChunkData compress(byte[] nbt) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflate = new DeflaterOutputStream(out)) {
            deflate.write(nbt);
        } catch (IOException e) {
            throw new IllegalStateException(e); // Memory doesn't fail.
        }
        return new ChunkData(ZLIB, out.toByteArray());
    }

    /** The chunk's NBT. */
    public byte[] decompress() throws IOException {
        ByteArrayInputStream in = new ByteArrayInputStream(bytes);
        return switch (compression) {
            case GZIP -> new GZIPInputStream(in).readAllBytes();
            case ZLIB -> new InflaterInputStream(in).readAllBytes();
            case NONE -> bytes.clone();
            default -> throw new IOException("Unknown compression " + compression);
        };
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ChunkData d && compression == d.compression && Arrays.equals(bytes, d.bytes);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(bytes) + compression;
    }

    @Override
    public String toString() {
        return "ChunkData[" + bytes.length + " bytes, compression " + compression + "]";
    }
}
