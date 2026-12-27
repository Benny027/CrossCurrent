package dev.crosscurrent.secure;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;

/**
 * A connection between two machines that have the same cluster key. Everything on it is encrypted, and it ends when
 * anything was changed on the way. One thread may read while another one writes.
 */
public final class SecureConnection implements Closeable {
    /** What a connection can be for. Both sides have to mean the same. */
    public static final String MACHINES = "machines";
    public static final String PLAYERS = "players";
    public static final String GUI = "gui";

    /** Trying again doesn't help. */
    public static final class Refused extends IOException {
        private Refused(String why) {
            super(why);
        }
    }

    private static final int CONNECT_MILLIS = 2_000;
    /** Whoever hasn't shown the key by then has to go. */
    public static final int HANDSHAKE_MILLIS = 5_000;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    private SecureConnection(Socket socket, boolean initiator, ClusterKey key, String use) throws IOException, GeneralSecurityException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(HANDSHAKE_MILLIS);
        DataInputStream from = new DataInputStream(socket.getInputStream());
        OutputStream to = socket.getOutputStream();
        Handshake handshake = new Handshake(initiator, key, use);
        if (initiator) to.write(handshake.write());
        handshake.read(from.readNBytes(Handshake.MESSAGE));
        if (!initiator) to.write(handshake.write());
        in = new In(from, handshake.receiving());
        out = new Out(to, handshake.sending());
        socket.setSoTimeout(0);
    }

    public static SecureConnection connect(Address other, ClusterKey key, String use) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(other.inet(), other.port()), CONNECT_MILLIS);
            return new SecureConnection(socket, true, key, use);
        } catch (GeneralSecurityException e) {
            socket.close();
            // It hangs up when it's the other side that notices, so both can happen.
            throw new Refused("It refused this machine. Both need the same " + ClusterKey.FILE + " and the same version of CrossCurrent");
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** For a new connection from someone else. Until this returns, it could be anyone. */
    public static SecureConnection accept(Socket socket, ClusterKey key, String use) throws IOException {
        try {
            if (!Address.isAllowed(socket.getInetAddress())) throw new IOException("isn't in your home network");
            return new SecureConnection(socket, false, key, use);
        } catch (GeneralSecurityException e) {
            socket.close();
            throw new IOException("doesn't have the same " + ClusterKey.FILE);
        } catch (SocketTimeoutException e) {
            socket.close();
            throw new IOException("said nothing");
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    public InputStream in() {
        return in;
    }

    /** Every write is one message, so put something in front of it that collects small ones. */
    public OutputStream out() {
        return out;
    }

    /** How long the other side may be silent before reading fails. */
    public void silence(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    /** Whether the other side is on this computer too. */
    public boolean isHere() {
        return socket.getInetAddress().isLoopbackAddress() || socket.getInetAddress().equals(socket.getLocalAddress());
    }

    public String otherHost() {
        return socket.getInetAddress().getHostAddress();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    /** Each message has its length in front, which is the only thing that others can see. */
    private static final class In extends InputStream {
        private final DataInputStream from;
        private final Sealer sealer;
        private ByteBuffer open = ByteBuffer.allocate(0);

        In(DataInputStream from, Sealer sealer) {
            this.from = from;
            this.sealer = sealer;
        }

        @Override
        public int read() throws IOException {
            return more() ? open.get() & 255 : -1;
        }

        @Override
        public int read(byte[] to, int at, int length) throws IOException {
            if (length == 0) return 0;
            if (!more()) return -1;
            int count = Math.min(length, open.remaining());
            open.get(to, at, count);
            return count;
        }

        @Override
        public int available() {
            return open.remaining();
        }

        private boolean more() throws IOException {
            while (!open.hasRemaining()) {
                byte[] sealed;
                try {
                    sealed = new byte[from.readUnsignedShort()];
                } catch (EOFException e) {
                    return false;
                }
                from.readFully(sealed);
                try {
                    open = ByteBuffer.wrap(sealer.open(sealed, 0, sealed.length));
                } catch (GeneralSecurityException e) {
                    throw new IOException("sent something that was changed on the way");
                }
            }
            return true;
        }
    }

    private static final class Out extends OutputStream {
        private final OutputStream to;
        private final Sealer sealer;

        Out(OutputStream to, Sealer sealer) {
            this.to = to;
            this.sealer = sealer;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] data, int from, int length) throws IOException {
            for (int at = 0; at < length; at += Sealer.BIGGEST) {
                byte[] sealed;
                try {
                    sealed = sealer.seal(data, from + at, Math.min(Sealer.BIGGEST, length - at));
                } catch (GeneralSecurityException e) {
                    throw new IOException(e);
                }
                // In one piece, so it's also one packet.
                to.write(ByteBuffer.allocate(2 + sealed.length).putShort((short) sealed.length).put(sealed).array());
            }
        }
    }
}
