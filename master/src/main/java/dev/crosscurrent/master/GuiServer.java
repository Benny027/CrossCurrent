package dev.crosscurrent.master;

import dev.crosscurrent.link.ClusterSnapshot;
import dev.crosscurrent.link.Wire;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Sends the real cluster's numbers to any GUI on this computer, the same way the simulator does. */
final class GuiServer implements Closeable {
    private static final int SEND_EVERY_MILLIS = 250;

    private final Master master;
    private final ServerSocket server;

    GuiServer(Master master, int port) throws IOException {
        this.master = master;
        this.server = new ServerSocket(port, 5, InetAddress.getLoopbackAddress());
        daemon("gui-server", this::acceptForever);
    }

    int port() {
        return server.getLocalPort();
    }

    private void acceptForever() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                daemon("gui-send", () -> send(socket));
                daemon("gui-receive", () -> receive(socket));
            } catch (IOException e) {
                // Closed, or one bad connection. The loop decides which.
            }
        }
    }

    private void send(Socket socket) {
        try (socket) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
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

    private void receive(Socket socket) {
        try {
            DataInputStream in = new DataInputStream(socket.getInputStream());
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
