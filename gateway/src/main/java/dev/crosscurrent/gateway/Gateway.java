package dev.crosscurrent.gateway;

import dev.crosscurrent.protocol.Address;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Where players connect. Their connection stays here the whole time, whichever worker runs them.
 *
 * <p>Only on this computer for now, because nothing between the machines is encrypted yet.
 */
public final class Gateway {
    final Cluster cluster;
    /** Shared with the workers. Whoever knows it can say who a player is. */
    final byte[] secret;
    final String sessionServer;

    Gateway(Cluster cluster, byte[] secret, String sessionServer) {
        this.cluster = cluster;
        this.secret = secret;
        this.sessionServer = sessionServer;
    }

    /** Doesn't return. Players is where they connect. */
    public static void run(Address players, Address master, Address storage, String secret) throws IOException {
        run("gateway", players, master, storage, secret, Account.MOJANG);
    }

    /** Tests use their own login server here. The program itself only ever asks Mojang. */
    static void run(String name, Address players, Address master, Address storage, String secret, String sessionServer) throws IOException {
        if (secret.length() < 32) throw new IllegalArgumentException("The secret is too short");
        try (ServerSocket listener = new ServerSocket(players.port(), 50, InetAddress.getLoopbackAddress())) {
            Gateway gateway = new Gateway(new Cluster(name, master, storage), secret.getBytes(StandardCharsets.UTF_8), sessionServer);
            System.out.println("Gateway ready on port " + players.port());
            while (true) {
                Socket socket = listener.accept();
                Thread.ofVirtual().start(() -> {
                    try {
                        new Player(gateway, new Net(socket)).run();
                    } catch (IOException e) {
                        // It left.
                    }
                });
            }
        }
    }
}
