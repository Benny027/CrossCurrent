package dev.crosscurrent.protocol;

import java.util.Set;

/**
 * Where one of the programs can be reached, like 127.0.0.1:25600.
 *
 * <p>Only this computer is allowed for now, because nothing between the machines is encrypted yet.
 */
public record Address(String host, int port) {
    private static final Set<String> HERE = Set.of("127.0.0.1", "localhost");

    /** What's wrong with it is written so it can be shown to whoever filled in the settings. */
    public static Address parse(String name, String text) {
        int colon = text.lastIndexOf(':');
        String host = text.substring(0, Math.max(0, colon)).strip();
        int port;
        try {
            port = Integer.parseInt(text.substring(colon + 1).strip());
        } catch (NumberFormatException e) {
            port = 0;
        }
        if (host.isEmpty() || port < 1 || port > 65_535) {
            throw new IllegalArgumentException(name + " has to be an address and a port, like 127.0.0.1:25600, and not \"" + text + "\"");
        }
        if (!HERE.contains(host)) {
            throw new IllegalArgumentException(name + " can only be 127.0.0.1 for now, which is this computer. Nothing between the machines is encrypted yet.");
        }
        return new Address("127.0.0.1", port);
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
