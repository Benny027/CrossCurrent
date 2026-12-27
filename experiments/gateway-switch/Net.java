import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Minecraft's packet format, without compression or encryption. */
final class Net implements Closeable {
    static final int PROTOCOL = 774; // Minecraft 1.21.11

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;

    Net(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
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
        return packet;
    }

    /** Sends nothing until flush(). */
    synchronized void queue(byte[] packet) throws IOException {
        out.write(new Out().varInt(packet.length).done());
        out.write(packet);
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

    static String string(ByteBuffer b) {
        byte[] text = new byte[varInt(b)];
        b.get(text);
        return new String(text, StandardCharsets.UTF_8);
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

        Out string(String s) {
            byte[] text = s.getBytes(StandardCharsets.UTF_8);
            return varInt(text.length).put(d -> d.write(text));
        }

        Out rest(ByteBuffer b) { return put(d -> d.write(b.array(), b.position(), b.remaining())); }

        byte[] done() { return bytes.toByteArray(); }
    }
}
