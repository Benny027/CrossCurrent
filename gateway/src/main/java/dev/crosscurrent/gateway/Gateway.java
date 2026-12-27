package dev.crosscurrent.gateway;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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

    /** Port and the file with the secret. */
    public static void main(String[] args) throws IOException {
        run("gateway", Integer.parseInt(args[0]), Path.of(args[1]), Account.MOJANG);
    }

    /** Doesn't return. Tests use their own login server here. The program itself only ever asks Mojang. */
    static void run(String name, int port, Path secretFile, String sessionServer) throws IOException {
        byte[] secret = Files.readString(secretFile).strip().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) throw new IOException("The secret in " + secretFile + " is too short");
        Gateway gateway = new Gateway(new Cluster(name, 25600, 25601), secret, sessionServer);
        try (ServerSocket listener = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
            System.out.println("Gateway ready on port " + port);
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
