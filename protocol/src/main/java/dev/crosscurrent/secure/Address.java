package dev.crosscurrent.secure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Where a machine can be reached, like 192.168.1.20:25600.
 *
 * <p>Only this computer and the home network are allowed. The connections are encrypted, but nothing here is made to
 * stand attacks from the whole internet yet.
 */
public record Address(String host, int port) {
    private static final String THIS_COMPUTER = "127.0.0.1";

    /** What's wrong with it is written so it can be shown to whoever filled in the settings. */
    public static Address parse(String name, String text) {
        int colon = text.lastIndexOf(':');
        int port;
        try {
            port = Integer.parseInt(text.substring(colon + 1).strip());
        } catch (NumberFormatException e) {
            port = 0;
        }
        if (colon < 1 || port < 1 || port > 65_535) {
            throw new IllegalArgumentException(name + " has to be an address and a port, like 127.0.0.1:25600, and not \"" + text + "\"");
        }
        return new Address(host(name, text.substring(0, colon)), port);
    }

    /** An address without a port. Only numbers, because a name could lead anywhere. */
    public static String host(String name, String text) {
        String host = text.strip();
        if (host.equals("localhost")) return THIS_COMPUTER;
        if (host.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            try {
                InetAddress address = InetAddress.getByName(host);
                if (isAllowed(address)) return address.getHostAddress();
            } catch (UnknownHostException e) {
                // One of the numbers is too big. Said below.
            }
        }
        throw new IllegalArgumentException(name + " can only be 127.0.0.1, which is this computer, or an address in your home network, like 192.168.1.20, and not \""
                + host + "\". The internet isn't allowed yet.");
    }

    /** This computer, or 10.x.x.x, 172.16.x.x to 172.31.x.x and 192.168.x.x, which don't exist on the internet. */
    public static boolean isAllowed(InetAddress address) {
        return address.isLoopbackAddress() || address.isSiteLocalAddress();
    }

    public boolean isOnlyThisComputer() {
        return host.equals(THIS_COMPUTER);
    }

    public InetAddress inet() {
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw new UncheckedIOException(e); // It's only numbers, so nothing has to be looked up.
        }
    }

    /** Otherwise nothing can listen there. */
    public void checkIsHere(String name) {
        try {
            if (NetworkInterface.getByInetAddress(inet()) != null) return;
        } catch (SocketException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalArgumentException(name + " is " + host + ", but that isn't this computer. " + ofThisComputer());
    }

    /** For whoever has to fill one in. */
    public static String ofThisComputer() {
        try {
            List<String> found = NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses)
                    .filter(InetAddress::isSiteLocalAddress).map(InetAddress::getHostAddress).distinct().toList();
            return found.isEmpty() ? "It has no address in a home network right now." : "This computer has: " + String.join(", ", found);
        } catch (IOException e) {
            return "";
        }
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
