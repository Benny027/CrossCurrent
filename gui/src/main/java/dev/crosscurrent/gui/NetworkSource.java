package dev.crosscurrent.gui;

import dev.crosscurrent.link.ClusterSnapshot;
import dev.crosscurrent.link.ClusterSource;
import dev.crosscurrent.link.Wire;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.SecureConnection;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/** Reads snapshots from the master, or from the simulator. Keeps trying whenever it's not connected. */
public final class NetworkSource implements ClusterSource {
    private static final int SILENCE_MILLIS = 3000;
    private static final int RETRY_MILLIS = 1000;
    private static final int MAX_LOG = 1000;

    private final Address feeder;
    private final ClusterKey key;
    private final Deque<ClusterSnapshot.LogLine> log = new ArrayDeque<>();
    private final BlockingQueue<String> outgoing = new LinkedBlockingQueue<>();
    private long nextLogId;
    private volatile ClusterSnapshot latest;
    private volatile Consumer<ClusterSnapshot> listener = snapshot -> { };

    /** The key is null for the simulator, which only runs on this computer and has nothing to protect. */
    public NetworkSource(Address feeder, ClusterKey key) {
        if (key == null && !feeder.isOnlyThisComputer()) throw new IllegalArgumentException("Another computer needs the key");
        this.feeder = feeder;
        this.key = key;
    }

    public void start() {
        daemon("cluster-link", this::connectForever);
    }

    private void connectForever() {
        String lastProblem = "";
        while (true) {
            try (Connection connection = connect()) {
                DataInputStream in = new DataInputStream(new BufferedInputStream(connection.in));
                if (in.readInt() != Wire.HEADER) throw new IOException("Not a matching CrossCurrent version");
                outgoing.clear();
                Thread sender = daemon("cluster-commands", () -> sendCommands(connection.out));
                try {
                    while (true) receive(Wire.read(in));
                } finally {
                    sender.interrupt();
                }
            } catch (IOException e) {
                // Not running, closed, or went silent. Blank the window and try again.
                String problem = "Not connected to " + feeder + ": " + e.getMessage();
                if (!problem.equals(lastProblem)) System.err.println(problem);
                lastProblem = problem;
            }
            latest = null;
            listener.accept(null);
            try {
                Thread.sleep(RETRY_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private record Connection(Closeable socket, InputStream in, OutputStream out) implements Closeable {
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** No data for a while counts as disconnected. */
    private Connection connect() throws IOException {
        if (key != null) {
            SecureConnection c = SecureConnection.connect(feeder, key, SecureConnection.GUI);
            c.silence(SILENCE_MILLIS);
            return new Connection(c, c.in(), c.out());
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(feeder.inet(), feeder.port()), 2000);
            socket.setSoTimeout(SILENCE_MILLIS);
            return new Connection(socket, socket.getInputStream(), socket.getOutputStream());
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private void receive(ClusterSnapshot snapshot) {
        synchronized (log) {
            for (ClusterSnapshot.LogLine line : snapshot.newLog()) {
                // Renumbered here, because a restarted feeder starts counting from zero again.
                log.addLast(new ClusterSnapshot.LogLine(nextLogId++, line.text(), line.warning()));
            }
            while (log.size() > MAX_LOG) log.removeFirst();
        }
        latest = snapshot;
        listener.accept(snapshot);
    }

    private void sendCommands(OutputStream to) {
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(to));
            while (true) {
                out.writeUTF(outgoing.take());
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // The connection ended; the reading side handles it.
        }
    }

    private static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Override
    public ClusterSnapshot snapshot() {
        return latest;
    }

    @Override
    public List<ClusterSnapshot.LogLine> log() {
        synchronized (log) {
            return List.copyOf(log);
        }
    }

    @Override
    public void onUpdate(Consumer<ClusterSnapshot> listener) {
        this.listener = listener;
    }

    @Override
    public void execute(String command) {
        if (latest != null) outgoing.add(command);
    }
}
