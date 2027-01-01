package dev.crosscurrent.secure;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.crypto.KeyAgreement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecureConnectionTest {
    private static final HexFormat HEX = HexFormat.of();
    private final ClusterKey key = ClusterKey.random();

    // ---- The published numbers ----

    /** A fixed key pair. Java can't work out the public half by itself, but it's what you agree on with the point 9. */
    private static KeyPair pair(String secret) throws Exception {
        KeyFactory keys = KeyFactory.getInstance("X25519");
        var mine = keys.generatePrivate(new PKCS8EncodedKeySpec(HEX.parseHex("302e020100300506032b656e04220420" + secret)));
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(mine);
        agreement.doPhase(keys.generatePublic(new X509EncodedKeySpec(HEX.parseHex("302a300506032b656e032100" + "09" + "00".repeat(31)))), true);
        return new KeyPair(keys.generatePublic(new X509EncodedKeySpec(HEX.parseHex("302a300506032b656e032100" + HEX.formatHex(agreement.generateSecret())))), mine);
    }

    /** Noise_NNpsk0_25519_AESGCM_SHA256 from github.com/flynn/noise, vectors.txt. */
    @Test
    void itIsReallyNoise() throws Exception {
        byte[] psk = HEX.parseHex("2176657279736563726574766572797365637265747665727973656372657421");
        Handshake a = new Handshake(true, psk, new byte[0], pair("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"));
        Handshake b = new Handshake(false, psk, new byte[0], pair("4142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60"));
        byte[] first = a.write();
        assertEquals("358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd1662544833316e6c21d899aec6c5f0c6e85e13", HEX.formatHex(first));
        b.read(first);
        byte[] second = b.write();
        assertEquals("64b101b1d0be5a8704bd078f9895001fc03e8e9f9522f188dd128d9846d48466d3ec4419885d86e6d7310fb1d2263afd", HEX.formatHex(second));
        a.read(second);
        byte[] yellow = HEX.parseHex("79656c6c6f777375626d6172696e65");
        byte[] sealed = a.sending().seal(yellow, 0, yellow.length);
        assertEquals("6a7b199c69a64cc2ea3c556cf17489fd2ae452d3f3c2a0871cebd327fc31c6", HEX.formatHex(sealed));
        assertArrayEquals(yellow, b.receiving().open(sealed, 0, sealed.length));
        byte[] submarine = HEX.parseHex("7375626d6172696e6579656c6c6f77");
        byte[] back = b.sending().seal(submarine, 0, submarine.length);
        assertEquals("e58d43e0c69d8c15df523586b2c58ca40cb0472b5b3775f1cca807fee28a71", HEX.formatHex(back));
        assertArrayEquals(submarine, a.receiving().open(back, 0, back.length));
    }

    // ---- Attacks on the messages ----

    private Sealer[] sealers() throws GeneralSecurityException {
        Handshake a = new Handshake(true, key, "test");
        Handshake b = new Handshake(false, key, "test");
        b.read(a.write());
        a.read(b.write());
        return new Sealer[] {a.sending(), b.receiving(), b.sending(), a.receiving()};
    }

    @Test
    void anythingChangedRepeatedOrMovedIsNoticed() throws Exception {
        byte[] data = "Give worker-a all the land".getBytes();
        for (int i = 0; i < data.length + Sealer.TAG; i++) {
            Sealer[] s = sealers();
            byte[] sealed = s[0].seal(data, 0, data.length);
            sealed[i] ^= 1;
            assertThrows(GeneralSecurityException.class, () -> s[1].open(sealed, 0, sealed.length));
        }
        Sealer[] s = sealers();
        byte[] one = s[0].seal(data, 0, data.length);
        byte[] two = s[0].seal(data, 0, data.length);
        assertFalse(Arrays.equals(one, two), "The same text never looks the same twice");
        assertThrows(GeneralSecurityException.class, () -> s[1].open(two, 0, two.length), "One was left out");
        assertArrayEquals(data, s[1].open(one, 0, one.length));
        assertThrows(GeneralSecurityException.class, () -> s[1].open(one, 0, one.length), "One was repeated");
        assertThrows(GeneralSecurityException.class, () -> s[3].open(one, 0, one.length), "It was sent back to where it came from");
        Sealer[] other = sealers();
        assertThrows(GeneralSecurityException.class, () -> other[1].open(one, 0, one.length), "It's from another connection");
    }

    @Test
    void onlyTheSameKeyAndUseWork() throws Exception {
        byte[] first = new Handshake(true, key, "test").write();
        assertThrows(GeneralSecurityException.class, () -> new Handshake(false, ClusterKey.random(), "test").read(first));
        assertThrows(GeneralSecurityException.class, () -> new Handshake(false, key, "other").read(first));
        for (int i = 0; i < first.length; i++) {
            byte[] changed = first.clone();
            changed[i] ^= 1;
            assertThrows(GeneralSecurityException.class, () -> new Handshake(false, key, "test").read(changed));
        }
        byte[] zeros = new byte[Handshake.MESSAGE];
        assertThrows(GeneralSecurityException.class, () -> new Handshake(false, key, "test").read(zeros));
    }

    @Test
    void theKeyChangesOnBothSidesAtOnce() throws Exception {
        Sealer[] s = sealers();
        for (int i = 0; i < (1 << 20) + 5; i++) {
            byte[] sealed = s[0].seal(new byte[] {(byte) i}, 0, 1);
            assertEquals((byte) i, s[1].open(sealed, 0, sealed.length)[0]);
        }
    }

    @Test
    void packedThingsComeOutTheSame() throws Exception {
        Packer there = new Packer(true), same = new Packer(false), here = new Packer(false);
        Random random = new Random(4);
        for (int size : new int[] {0, 1, 255, 256, 257, 5_000, Packer.BIGGEST}) {
            byte[] noise = new byte[size + 3], blocks = new byte[size + 3];
            random.nextBytes(noise);
            for (int i = 0; i < blocks.length; i++) blocks[i] = (byte) (i / 16 % 5);
            for (byte[] data : new byte[][] {noise, blocks}) {
                for (Packer p : List.of(there, same)) {
                    byte[] packed = p.pack(data, 3, size);
                    assertTrue(packed.length <= size + 1);
                    if (p == there && data == blocks && size > 4_000) assertTrue(packed.length < size / 10);
                    assertArrayEquals(Arrays.copyOfRange(data, 3, size + 3), here.unpack(packed));
                }
            }
        }
        assertThrows(java.security.GeneralSecurityException.class, () -> here.unpack(new byte[] {1, 2, 3}));
        assertThrows(java.security.GeneralSecurityException.class, () -> here.unpack(new byte[0]));
    }

    // ---- Real connections ----

    private record Pair(SecureConnection from, SecureConnection to) {}

    private Pair connect(ClusterKey mine, ClusterKey theirs) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<SecureConnection> accepted = CompletableFuture.supplyAsync(() -> {
                try {
                    return SecureConnection.accept(server.accept(), theirs, SecureConnection.MACHINES);
                } catch (IOException e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            });
            try {
                return new Pair(SecureConnection.connect(new Address("127.0.0.1", server.getLocalPort()), mine, SecureConnection.MACHINES), accepted.get(5, TimeUnit.SECONDS));
            } catch (IOException e) {
                assertThrows(ExecutionException.class, () -> accepted.get(5, TimeUnit.SECONDS));
                throw e;
            }
        }
    }

    @Test
    void bigAndSmallThingsArrive() throws Exception {
        Pair p = connect(key, key);
        byte[] data = new byte[300_000];
        new Random(1).nextBytes(data);
        Thread.ofVirtual().start(() -> {
            try {
                p.from.out().write(7);
                p.from.out().write(data);
                p.from.close();
            } catch (IOException e) {
                fail(e);
            }
        });
        assertEquals(7, p.to.in().read());
        assertArrayEquals(data, p.to.in().readNBytes(data.length));
        assertEquals(-1, p.to.in().read());
        assertTrue(p.to.isHere());
    }

    /** The network cuts and joins what's sent wherever it wants. */
    @Test
    void itDoesntMatterWhereTheNetworkCuts() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); ServerSocket middle = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try {
                    Socket a = middle.accept(), b = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                    b.setTcpNoDelay(true);
                    Thread.ofVirtual().start(() -> { try { b.getInputStream().transferTo(a.getOutputStream()); } catch (IOException e) { /* It's over. */ } });
                    Random cuts = new Random(2);
                    while (true) {
                        byte[] part = new byte[cuts.nextInt(4) == 0 ? 1 + cuts.nextInt(100_000) : 1 + cuts.nextInt(40)];
                        int count = a.getInputStream().read(part);
                        if (count < 0) break;
                        b.getOutputStream().write(part, 0, count);
                    }
                    b.close();
                } catch (IOException e) {
                    // The test notices.
                }
            });
            CompletableFuture<SecureConnection> accepted = CompletableFuture.supplyAsync(() -> {
                try { return SecureConnection.accept(server.accept(), key, SecureConnection.PLAYERS); } catch (IOException e) { throw new java.util.concurrent.CompletionException(e); }
            });
            SecureConnection from = SecureConnection.connect(new Address("127.0.0.1", middle.getLocalPort()), key, SecureConnection.PLAYERS);
            byte[] data = new byte[2_000_000];
            new Random(1).nextBytes(data);
            Thread.ofVirtual().start(() -> {
                Random sizes = new Random(3);
                try {
                    for (int at = 0; at < data.length; ) {
                        int size = Math.min(data.length - at, sizes.nextInt(50) == 0 ? Sealer.BIGGEST : 1 + sizes.nextInt(300));
                        from.out().write(data, at, size);
                        at += size;
                    }
                    from.close();
                } catch (IOException e) {
                    // The test notices.
                }
            });
            assertArrayEquals(data, accepted.get(5, TimeUnit.SECONDS).in().readNBytes(data.length + 1));
        }
    }

    /** The gateway sends things on together if more has already arrived. */
    @Test
    void itKnowsThatMoreHasArrived() throws Exception {
        Pair p = connect(key, key);
        for (int i = 1; i <= 3; i++) p.from.out().write(new byte[i]);
        Thread.sleep(200);
        assertEquals(0, p.to.in().available());
        assertEquals(1, p.to.in().read(new byte[10]));
        assertEquals(true, p.to.in().available() > 0);
        assertEquals(2, p.to.in().read(new byte[10]));
        assertEquals(3, p.to.in().read(new byte[10]));
        assertEquals(0, p.to.in().available());
    }

    @Test
    void aWrongKeyIsRefusedOnBothSides() {
        assertTrue(assertThrows(IOException.class, () -> connect(key, ClusterKey.random())).getMessage().contains("the same cluster.key"));
    }

    @Test
    void someoneWithoutAKeyGetsNothing() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); Socket stranger = new Socket(server.getInetAddress(), server.getLocalPort())) {
            stranger.getOutputStream().write("GET / HTTP/1.1\r\nHost: somewhere.example\r\n\r\n and more".getBytes());
            assertThrows(IOException.class, () -> SecureConnection.accept(server.accept(), key, SecureConnection.MACHINES));
            try {
                assertEquals(-1, stranger.getInputStream().read());
            } catch (IOException e) {
                // Hanging up on what it still wanted to say looks like this.
            }
        }
    }

    // ---- The file and the addresses ----

    @Test
    void theFileKeepsTheKey(@TempDir Path folder) throws Exception {
        Path file = folder.resolve(ClusterKey.FILE);
        assertTrue(assertThrows(IOException.class, () -> ClusterKey.read(file)).getMessage().contains("copy it from the folder of another machine"));
        key.write(file);
        assertArrayEquals(key.forConnections(), ClusterKey.read(file).forConnections());
        assertFalse(Files.readString(file).contains(key.forPlayers()));
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) assertEquals("[OWNER_READ, OWNER_WRITE]", new java.util.TreeSet<>(Files.getPosixFilePermissions(file)).toString());
        Files.writeString(file, Files.readString(file).substring(0, 150));
        assertTrue(assertThrows(IOException.class, () -> ClusterKey.read(file)).getMessage().contains("damaged"));
    }

    @Test
    void onlyThisComputerAndTheHomeNetworkAreAllowed() {
        for (String good : new String[] {"127.0.0.1", "10.0.0.7", "172.16.0.1", "172.31.255.254", "192.168.1.20"}) assertEquals(good, Address.host("address", good));
        assertEquals("127.0.0.1", Address.host("address", " localhost "));
        for (String bad : new String[] {"", "0.0.0.0", "8.8.8.8", "172.32.0.1", "192.169.1.1", "192.168.1.300", "192.168.1", "example.com", "169.254.1.1", "::1", "255.255.255.255"}) {
            assertThrows(IllegalArgumentException.class, () -> Address.host("address", bad), bad);
        }
        assertEquals(new Address("192.168.1.20", 25600), Address.parse("master", "192.168.1.20:25600"));
        for (String bad : new String[] {"192.168.1.20", "192.168.1.20:", ":25600", "192.168.1.20:0", "192.168.1.20:70000"}) assertThrows(IllegalArgumentException.class, () -> Address.parse("master", bad), bad);
    }
}
