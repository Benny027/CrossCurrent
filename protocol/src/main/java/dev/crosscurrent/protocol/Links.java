package dev.crosscurrent.protocol;

import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.Refusals;
import dev.crosscurrent.secure.SecureConnection;
import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Makes connections: listens for them, or keeps trying to reach another machine. */
public final class Links {
    private static final int RETRY_MILLIS = 300;

    private Links() {}

    /** Where to say what goes wrong. */
    public static volatile Consumer<String> log = System.err::println;

    /** Who I am, for Hello. */
    public static Message.Hello me(String role, String name, Address address, int gamePort) {
        return new Message.Hello(Codec.FORMAT, role, name, address.host(), address.port(), gamePort);
    }

    /** For someone that nobody has to reach. */
    public static Message.Hello me(String role, String name) {
        return new Message.Hello(Codec.FORMAT, role, name, "", 0, 0);
    }

    /** Listens on this address only. Opened gets each link before anything arrives on it. */
    public static ServerSocket listen(Address at, ClusterKey key, Supplier<Message.Hello> me, Link.Handler handler, Consumer<Link> opened) throws IOException {
        ServerSocket server = new ServerSocket(at.port(), 50, at.inet());
        Refusals refusals = new Refusals(text -> log.accept(text));
        Thread.ofPlatform().daemon().name("listen " + server.getLocalPort()).start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> {
                        try {
                            Link link = Link.open(SecureConnection.accept(socket, key, SecureConnection.MACHINES), me.get(), handler);
                            opened.accept(link);
                            link.start();
                        } catch (IOException e) {
                            refusals.add(socket.getInetAddress().getHostAddress(), e.getMessage());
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
    public static Closeable keepConnected(Address other, ClusterKey key, Supplier<Message.Hello> me, Link.Handler handler, Consumer<Link> opened, BooleanSupplier wanted) {
        Link[] current = new Link[1];
        Thread thread = Thread.ofPlatform().daemon().name("connect " + other).start(() -> {
            String lastProblem = "";
            while (wanted.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                try {
                    if (current[0] == null || !current[0].isOpen()) {
                        Link link = Link.open(SecureConnection.connect(other, key, SecureConnection.MACHINES), me.get(), handler);
                        current[0] = link;
                        opened.accept(link);
                        link.start();
                        lastProblem = "";
                    }
                } catch (IOException e) {
                    String problem = String.valueOf(e.getMessage());
                    if (!problem.equals(lastProblem)) log.accept("Can't connect to " + other + " yet: " + problem);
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
