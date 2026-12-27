package dev.crosscurrent.master;

import dev.crosscurrent.link.ClusterSnapshot;
import dev.crosscurrent.link.Wire;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.Refusals;
import dev.crosscurrent.secure.SecureConnection;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;

/** Sends the real cluster's numbers to every GUI with the cluster key, the same way the simulator does. */
final class GuiServer implements Closeable {
    private static final int SEND_EVERY_MILLIS = 250;

    private final Master master;
    private final ClusterKey key;
    private final Refusals refusals = new Refusals(System.err::println);
    private final ServerSocket server;

    GuiServer(Master master, Address at, ClusterKey key) throws IOException {
        this.master = master;
        this.key = key;
        this.server = new ServerSocket(at.port(), 5, at.inet());
        daemon("gui-server", this::acceptForever);
    }

    int port() {
        return server.getLocalPort();
    }

    private void acceptForever() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                daemon("gui-send", () -> start(socket));
            } catch (IOException e) {
                // Closed, or one bad connection. The loop decides which.
            }
        }
    }

    private void start(Socket socket) {
        SecureConnection gui;
        try {
            gui = SecureConnection.accept(socket, key, SecureConnection.GUI);
        } catch (IOException e) {
            refusals.add(socket.getInetAddress().getHostAddress(), e.getMessage());
            return;
        }
        daemon("gui-receive", () -> receive(gui));
        send(gui);
    }

    private void send(SecureConnection gui) {
        try (gui) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gui.out(), 1 << 15));
            out.writeInt(Wire.HEADER);
            long lastLogId = -1;
            while (!server.isClosed()) {
                ClusterSnapshot snapshot = master.snapshot(lastLogId);
                if (!snapshot.newLog().isEmpty()) lastLogId = snapshot.newLog().getLast().id();
                Wire.write(out, snapshot);
                out.flush();
                Thread.sleep(SEND_EVERY_MILLIS);
            }
        } catch (IOException | InterruptedException e) {
            // The GUI closed.
        }
    }

    private void receive(SecureConnection gui) {
        try {
            DataInputStream in = new DataInputStream(gui.in());
            while (true) master.execute(in.readUTF());
        } catch (IOException e) {
            // The GUI closed.
        }
    }

    private static void daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
