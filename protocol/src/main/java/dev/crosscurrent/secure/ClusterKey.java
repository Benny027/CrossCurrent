package dev.crosscurrent.secure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The secret that all machines of a cluster share. Whoever has it is one of them. */
public final class ClusterKey {
    public static final String FILE = "cluster.key";
    private static final int LENGTH = 32;

    private final byte[] key;

    private ClusterKey(byte[] key) {
        this.key = key;
    }

    public static ClusterKey random() {
        byte[] key = new byte[LENGTH];
        new SecureRandom().nextBytes(key);
        return new ClusterKey(key);
    }

    /** What's wrong is written for whoever runs the machine. */
    public static ClusterKey read(Path file) throws IOException {
        String text;
        try {
            text = Files.readAllLines(file).stream().filter(l -> !l.startsWith("#")).map(String::strip).collect(Collectors.joining());
        } catch (NoSuchFileException e) {
            throw new IOException("There's no " + file + ". Every machine needs the same one, so copy it from the folder of another machine.");
        }
        if (!text.matches("[0-9a-f]{" + LENGTH * 2 + "}")) throw new IOException(file + " is damaged. Copy it again from the folder of another machine.");
        return new ClusterKey(HexFormat.of().parseHex(text));
    }

    /** Only the owner of the file can read it, where the computer knows such a thing. */
    public void write(Path file) throws IOException {
        if (!Files.exists(file)) Files.createFile(file);
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, """
                # The key of your cluster. Every machine needs the same one.
                # Never share it: whoever has it can change your world and join as anyone.
                """ + HexFormat.of().formatHex(key) + "\n");
    }

    /** For the connections between the machines. */
    byte[] forConnections() {
        return derive("connections");
    }

    /** With this the gateway vouches for players. Paper keeps it in its own settings, so it can't be the key itself. */
    public String forPlayers() {
        return HexFormat.of().formatHex(derive("players"));
    }

    private byte[] derive(String use) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(("CrossCurrent " + use).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every Java has this", e);
        }
    }
}
