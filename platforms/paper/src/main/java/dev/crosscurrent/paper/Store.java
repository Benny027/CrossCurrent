package dev.crosscurrent.paper;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

/** The storage machine, as this worker sees it. Safe to use from any thread. */
final class Store {
    private record Key(Message.Kind kind, ChunkPos chunk) {}

    private volatile Link link;
    private volatile boolean closed;
    /** Saves that are still on their way. Reading the same chunk has to wait for them. */
    private final Map<Key, CompletableFuture<Boolean>> saving = new ConcurrentHashMap<>();

    void connected(Link link) {
        this.link = link;
    }

    /** Everything is saved and nothing more is loaded, so nobody has to wait for chunks anymore. */
    void close() {
        closed = true;
    }

    boolean isClosed() {
        return closed;
    }

    boolean isConnected() {
        return link != null && link.isOpen();
    }

    long bytes() {
        return link == null ? 0 : link.bytes();
    }

    CompletableFuture<Message> ask(Message question) {
        Link now = link;
        return now == null ? CompletableFuture.failedFuture(new IOException("Not connected to storage")) : now.ask(question);
    }

    CompletableFuture<Boolean> askOk(Message question) {
        return ask(question).thenApply(a -> a instanceof Message.Answer yes && yes.ok());
    }

    /** False if the lease isn't the newest one anymore. */
    CompletableFuture<Boolean> save(long version, List<Message.Piece> pieces) {
        return askOk(new Message.SaveChunks(version, pieces));
    }

    /** These chunks are about to be saved. From now on, reading them waits for that. */
    void expect(List<ChunkPos> chunks, CompletableFuture<Boolean> save) {
        for (ChunkPos c : chunks) {
            for (Message.Kind kind : Message.Kind.values()) {
                Key key = new Key(kind, c);
                saving.put(key, save);
                save.whenComplete((ok, error) -> saving.remove(key, save));
            }
        }
    }

    /** Completes once no save of this chunk is on its way. */
    CompletableFuture<Boolean> settled(ChunkPos chunk) {
        CompletableFuture<Boolean> save = saving.get(new Key(Message.Kind.BLOCKS, chunk));
        return save == null ? CompletableFuture.completedFuture(true) : save.handle((ok, error) -> true);
    }

    CompletableFuture<Message.Loaded> load(Message.Kind kind, ChunkPos chunk) {
        CompletableFuture<Boolean> save = saving.get(new Key(kind, chunk));
        CompletableFuture<Boolean> first = save == null ? CompletableFuture.completedFuture(true) : save.handle((ok, error) -> true);
        return first.thenCompose(x -> ask(new Message.LoadChunk(kind, chunk))).thenApply(Message.Loaded.class::cast);
    }

    /** For Paper's own loading threads. Keeps trying, because a chunk that can't be read must never look like an empty one. */
    Message.Loaded loadNow(Message.Kind kind, ChunkPos chunk) throws IOException {
        for (int tries = 0; ; tries++) {
            try {
                return load(kind, chunk).get(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (Exception e) {
                if (closed || tries >= 100) throw new IOException("Can't load " + chunk + " from storage", e);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException stop) {
                    throw new IOException(stop);
                }
            }
        }
    }

    // ---- Minecraft's format ----

    static DataInputStream open(byte compression, byte[] data) throws IOException {
        InputStream bytes = new ByteArrayInputStream(data);
        return new DataInputStream(switch (compression) {
            case 1 -> new GZIPInputStream(bytes);
            case 2 -> new java.io.BufferedInputStream(new InflaterInputStream(bytes));
            case 3 -> bytes;
            default -> throw new IOException("Unknown compression " + compression);
        });
    }

    static CompoundTag read(Message.Loaded loaded) {
        if (!loaded.found()) return null;
        try (DataInputStream in = open(loaded.compression(), loaded.data())) {
            return NbtIo.read(in);
        } catch (IOException e) {
            throw new IllegalStateException("Broken data from storage", e);
        }
    }

    static Message.Piece piece(Message.Kind kind, ChunkPos chunk, CompoundTag tag) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            NbtIo.write(tag, out);
        } catch (IOException e) {
            throw new IllegalStateException(e); // It only writes to memory.
        }
        return new Message.Piece(kind, chunk, (byte) 2, bytes.toByteArray());
    }

    static byte[] write(CompoundTag tag) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        try {
            NbtIo.write(tag, new DataOutputStream(bytes));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    static CompoundTag read(byte[] data) {
        try {
            return NbtIo.read(new DataInputStream(new ByteArrayInputStream(data)));
        } catch (IOException e) {
            throw new IllegalStateException("Broken data", e);
        }
    }
}
