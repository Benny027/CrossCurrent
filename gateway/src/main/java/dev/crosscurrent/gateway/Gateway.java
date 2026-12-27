package dev.crosscurrent.gateway;

import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Where players connect. Their connection stays here the whole time, whichever worker runs them.
 *
 * <p>Only from the home network for now, because nothing here stands an attack from the internet yet.
 */
public final class Gateway {
    final Cluster cluster;
    final ClusterKey key;
    /** For the workers. Whoever knows it can say who a player is. */
    final byte[] secret;
    final String sessionServer;

    Gateway(Cluster cluster, ClusterKey key, String sessionServer) {
        this.cluster = cluster;
        this.key = key;
        this.secret = key.forPlayers().getBytes(StandardCharsets.UTF_8);
        this.sessionServer = sessionServer;
    }

    /** Doesn't return. Players is where they connect. */
    public static void run(Address players, Address master, Address storage, ClusterKey key) throws IOException {
        run("gateway", players, master, storage, key, Account.MOJANG);
    }

    /** Tests use their own login server here. The program itself only ever asks Mojang. */
    static void run(String name, Address players, Address master, Address storage, ClusterKey key, String sessionServer) throws IOException {
        try (ServerSocket listener = new ServerSocket(players.port(), 50, players.inet())) {
            Gateway gateway = new Gateway(new Cluster(name, master, storage, key), key, sessionServer);
            System.out.println("Gateway ready on port " + players.port());
            while (true) {
                Socket socket = listener.accept();
                if (!Address.isAllowed(socket.getInetAddress())) {
                    socket.close();
                    continue;
                }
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
