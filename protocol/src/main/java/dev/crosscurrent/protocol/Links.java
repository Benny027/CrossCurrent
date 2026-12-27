package dev.crosscurrent.protocol;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Makes connections: listens for them, or keeps trying to reach another machine. */
public final class Links {
    private static final int RETRY_MILLIS = 300;

    private Links() {}

    /** Who I am, for Hello. */
    public static Message.Hello me(String role, String name, int port, int gamePort) {
        return new Message.Hello(Codec.FORMAT, role, name, "127.0.0.1", port, gamePort);
    }

    /** Listens on this computer only, never on the network. Opened gets each link before anything arrives on it. */
    public static ServerSocket listen(int port, Supplier<Message.Hello> me, Link.Handler handler, Consumer<Link> opened) throws IOException {
        ServerSocket server = new ServerSocket(port, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().name("listen " + server.getLocalPort()).start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> {
                        try {
                            Link link = Link.open(socket, me.get(), handler);
                            opened.accept(link);
                            link.start();
                        } catch (IOException e) {
                            System.err.println("Refused a connection: " + e.getMessage());
                        }
                    });
                } catch (IOException e) {
                    // Closed, or one bad connection. The loop decides which.
                }
            }
        });
        return server;
    }

    /** Stays connected to another machine for as long as it's wanted. */
    public static Closeable keepConnected(String host, int port, Supplier<Message.Hello> me, Link.Handler handler, Consumer<Link> opened, BooleanSupplier wanted) {
        Link[] current = new Link[1];
        Thread thread = Thread.ofPlatform().daemon().name("connect " + port).start(() -> {
            String lastProblem = "";
            while (wanted.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                try {
                    if (current[0] == null || !current[0].isOpen()) {
                        Socket socket = new Socket();
                        socket.connect(new InetSocketAddress(host, port), 2_000);
                        Link link = Link.open(socket, me.get(), handler);
                        current[0] = link;
                        opened.accept(link);
                        link.start();
                        lastProblem = "";
                    }
                } catch (IOException e) {
                    String problem = String.valueOf(e.getMessage());
                    if (!problem.equals(lastProblem)) System.err.println("Can't connect to port " + port + " yet: " + problem);
                    lastProblem = problem;
                }
                try {
                    Thread.sleep(RETRY_MILLIS);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (current[0] != null) current[0].close();
        });
        return thread::interrupt;
    }
}
