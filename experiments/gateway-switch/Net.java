import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Minecraft's packet format. */
final class Net implements Closeable {
    static final int PROTOCOL = 774; // Minecraft 1.21.11
    /** Smaller packets are sent as they are. */
    static final int COMPRESS_FROM = 256;
    private static final int BIGGEST = 1 << 23; // Minecraft's own limit.

    private final Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private volatile boolean compressed;
    /** Packets that were compressed before it was time to send them. */
    private final Map<byte[], byte[]> early = new IdentityHashMap<>();
    /** How many bytes went out, after compression. */
    long sent;

    Net(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
    }

    /** From here on everything is encrypted, both ways. Nothing may be waiting to be sent. */
    synchronized void encrypt(byte[] secret) throws IOException {
        try {
            SecretKeySpec key = new SecretKeySpec(secret, "AES");
            Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            decrypt.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(secret));
            Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            encrypt.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(secret));
            in = new DataInputStream(new BufferedInputStream(new CipherInputStream(in, decrypt), 1 << 16));
            out = new BufferedOutputStream(new CipherOutputStream(out, encrypt), 1 << 16);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** From here on big packets are compressed, both ways. */
    void compress() {
        compressed = true;
    }

    /** Does the slow part of sending this exact packet now, so sending it later is quick. */
    synchronized void compressEarly(byte[] packet) {
        early.put(packet, pack(packet));
    }

    /** What goes over the connection, without the length in front. */
    private byte[] pack(byte[] packet) {
        if (!compressed) return packet;
        if (packet.length < COMPRESS_FROM) return new Out().varInt(0).put(d -> d.write(packet)).done();
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(packet);
            deflater.finish();
            Out out = new Out().varInt(packet.length);
            byte[] part = new byte[1 << 13];
            while (!deflater.finished()) {
                int count = deflater.deflate(part);
                out.put(d -> d.write(part, 0, count));
            }
            return out.done();
        } finally {
            deflater.end();
        }
    }

    private static byte[] unpack(byte[] packed) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(packed);
        int size = varInt(b);
        if (size < 0 || size > BIGGEST) throw new IOException("Bad packet size");
        byte[] packet = new byte[size == 0 ? b.remaining() : size];
        if (size == 0) {
            b.get(packet);
            return packet;
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(b);
            int done = 0;
            while (done < size) {
                int count = inflater.inflate(packet, done, size - done);
                if (count == 0) throw new IOException("Bad compression");
                done += count;
            }
            return packet;
        } catch (DataFormatException e) {
            throw new IOException(e);
        } finally {
            inflater.end();
        }
    }

    String address() {
        return socket.getInetAddress().getHostAddress();
    }

    byte[] read() throws IOException {
        int length = 0;
        for (int shift = 0; ; shift += 7) {
            int b = in.readUnsignedByte();
            length |= (b & 127) << shift;
            if (b < 128) break;
            if (shift > 14) throw new IOException("Bad packet length");
        }
        byte[] packet = new byte[length];
        in.readFully(packet);
        return compressed ? unpack(packet) : packet;
    }

    /** Sends nothing until flush(). */
    synchronized void queue(byte[] packet) throws IOException {
        byte[] ready = early.remove(packet);
        if (ready == null) ready = pack(packet);
        byte[] length = new Out().varInt(ready.length).done();
        out.write(length);
        out.write(ready);
        sent += length.length + ready.length;
    }

    synchronized void flush() throws IOException {
        out.flush();
    }

    synchronized void send(byte[] packet) throws IOException {
        queue(packet);
        flush();
    }

    @Override
    public void close() {
        try { socket.close(); } catch (IOException e) { /* Already closed. */ }
    }

    static int varInt(ByteBuffer b) {
        int value = 0;
        for (int shift = 0; ; shift += 7) {
            int next = b.get();
            value |= (next & 127) << shift;
            if (next >= 0) return value;
        }
    }

    static byte[] bytes(ByteBuffer b) {
        byte[] bytes = new byte[varInt(b)];
        b.get(bytes);
        return bytes;
    }

    static String string(ByteBuffer b) {
        return new String(bytes(b), StandardCharsets.UTF_8);
    }

    static int id(byte[] packet) {
        return varInt(ByteBuffer.wrap(packet));
    }

    /** Builds a packet. */
    static final class Out {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream data = new DataOutputStream(bytes);

        interface Write { void to(DataOutputStream data) throws IOException; }

        static Out packet(int id) { return new Out().varInt(id); }

        Out put(Write write) {
            try { write.to(data); } catch (IOException e) { throw new UncheckedIOException(e); }
            return this;
        }

        Out varInt(int value) {
            return put(d -> {
                int v = value;
                while ((v & ~127) != 0) { d.write(v & 127 | 128); v >>>= 7; }
                d.write(v);
            });
        }

        Out bytes(byte[] b) { return varInt(b.length).put(d -> d.write(b)); }

        Out string(String s) {
            return bytes(s.getBytes(StandardCharsets.UTF_8));
        }

        Out rest(ByteBuffer b) { return put(d -> d.write(b.array(), b.position(), b.remaining())); }

        byte[] done() { return bytes.toByteArray(); }
    }
}
