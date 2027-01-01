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
    /** What's sent on it is packed, see Packer. The number is there so that versions from before that are refused. */
    public static final String PLAYERS = "players 2";
    public static final String GUI = "gui";
    /**
     * For connections that there's one of for every player. By default each can use many megabytes of the computer's
     * network memory. With 100 players on one Mac, that's more than there is, and then all of them stop for seconds.
     */
    public static final int PLAYER_BUFFER = 1 << 17;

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
        byte[] other = from.readNBytes(Handshake.MESSAGE);
        // Programs that only look whether a port is open do that. It says nothing about their key.
        if (!initiator && other.length < Handshake.MESSAGE) throw new EOFException("hung up before it said who it is");
        handshake.read(other);
        if (!initiator) to.write(handshake.write());
        boolean packed = use.equals(PLAYERS);
        in = new In(from, handshake.receiving(), packed ? new Packer(false) : null);
        out = new Out(to, handshake.sending(), packed ? new Packer(!isHere()) : null);
        socket.setSoTimeout(0);
    }

    public static SecureConnection connect(Address other, ClusterKey key, String use) throws IOException {
        Socket socket = new Socket();
        try {
            if (use.equals(PLAYERS)) { // Before connecting, or the other side doesn't hear about it.
                socket.setReceiveBufferSize(PLAYER_BUFFER);
                socket.setSendBufferSize(PLAYER_BUFFER);
            }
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
        private final InputStream from;
        private final Sealer sealer;
        /** Or null. */
        private final Packer packer;
        /** What arrived already. Asking the network for every small message would take longer than opening it. */
        private final byte[] arrived = new byte[2 + 0xffff];
        private int start;
        private int end;
        private ByteBuffer open = ByteBuffer.allocate(0);

        In(InputStream from, Sealer sealer, Packer packer) {
            this.from = from;
            this.sealer = sealer;
            this.packer = packer;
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

        /** What can be read without waiting, more or less. */
        @Override
        public int available() {
            return open.remaining() + (hasNext() ? nextLength() : 0);
        }

        private boolean hasNext() {
            return end - start >= 2 && end - start >= 2 + nextLength();
        }

        private int nextLength() {
            return (arrived[start] & 255) << 8 | arrived[start + 1] & 255;
        }

        private boolean more() throws IOException {
            while (!open.hasRemaining()) {
                while (!hasNext()) {
                    if (start > 0) {
                        System.arraycopy(arrived, start, arrived, 0, end - start);
                        end -= start;
                        start = 0;
                    }
                    int count = from.read(arrived, end, arrived.length - end);
                    if (count < 0) {
                        if (end - start < 2) return false;
                        throw new EOFException();
                    }
                    end += count;
                }
                int length = nextLength();
                try {
                    byte[] data = sealer.open(arrived, start + 2, length);
                    open = ByteBuffer.wrap(packer == null ? data : packer.unpack(data));
                } catch (GeneralSecurityException e) {
                    throw new IOException("sent something that was changed on the way");
                }
                start += 2 + length;
            }
            return true;
        }
    }

    private static final class Out extends OutputStream {
        private final OutputStream to;
        private final Sealer sealer;
        /** Or null. */
        private final Packer packer;

        Out(OutputStream to, Sealer sealer, Packer packer) {
            this.to = to;
            this.sealer = sealer;
            this.packer = packer;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] data, int from, int length) throws IOException {
            int most = packer == null ? Sealer.BIGGEST : Packer.BIGGEST;
            for (int at = 0; at < length; at += most) {
                int count = Math.min(most, length - at);
                byte[] sealed;
                try {
                    if (packer == null) {
                        sealed = sealer.seal(data, from + at, count);
                    } else {
                        byte[] packed = packer.pack(data, from + at, count);
                        sealed = sealer.seal(packed, 0, packed.length);
                    }
                } catch (GeneralSecurityException e) {
                    throw new IOException(e);
                }
                // In one piece, so it's also one packet.
                to.write(ByteBuffer.allocate(2 + sealed.length).putShort((short) sealed.length).put(sealed).array());
            }
        }
    }
}
