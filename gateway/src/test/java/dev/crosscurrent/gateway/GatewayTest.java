package dev.crosscurrent.gateway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** The parts that work without a real server. The cluster test does the rest. */
class GatewayTest {
    @Test
    void readsJson() {
        assertEquals(Map.of("a", List.of(1.0, -2.5e3, true, "x\"\\\n\u00e9"), "b", Map.of()),
                Json.read(" {\"a\": [1, -2.5e3, true, \"x\\\"\\\\\\n\\u00e9\"], \"b\": {} } "));
        assertNull(Json.read("null"));
        for (String wrong : List.of("", "{", "[1,", "{\"a\"}", "\"abc", "\"\\u12", "1 2", "nul", "[".repeat(100_000))) {
            assertThrows(IllegalArgumentException.class, () -> Json.read(wrong), wrong.length() > 50 ? "very deep" : wrong);
        }
    }

    @Test
    void writesTextThatCanBeReadAgain() {
        String text = "\"quotes\" \\ \n\t\u0001 \u00e9 \ud83d\ude00";
        assertEquals(text, Json.read(Json.write(text)));
    }

    /** These three are known from how Minecraft's login works. */
    @Test
    void joinNumbersAreLikeMinecrafts() {
        assertEquals("4ed1f46bbe04bc756bcb17c0c7ce3e4632f06a48", Account.joinNumber("Notch".getBytes(StandardCharsets.UTF_8)));
        assertEquals("-7c9d5b0044c130109a5d7b5fb5c317c02b4e28c1", Account.joinNumber("jeb_".getBytes(StandardCharsets.UTF_8)));
        assertEquals("88e16a1019277b15d58faf0541e11910eb756f6", Account.joinNumber("simon".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsMojangsAnswer() throws IOException {
        Account a = Account.read("{\"id\":\"0123456789abcdeffedcba9876543210\",\"name\":\"Someone\",\"properties\":[{\"name\":\"textures\",\"value\":\"v\",\"signature\":\"s\"}]}");
        assertEquals(UUID.fromString("01234567-89ab-cdef-fedc-ba9876543210"), a.uuid());
        assertEquals("Someone", a.name());
        assertEquals(List.of(new Account.Property("textures", "v", "s")), a.properties());
        for (String wrong : List.of("", "[]", "{}", "{\"id\":\"12\"}", "{\"id\":5}", "<html>")) assertThrows(IOException.class, () -> Account.read(wrong), wrong);
    }

    @Test
    void vouchingIsSignedOverEverything() throws Exception {
        byte[] secret = "the secret".getBytes(StandardCharsets.UTF_8);
        UUID id = new UUID(1, 2);
        byte[] all = new Account(id, "Someone", List.of(new Account.Property("textures", "v", null))).vouch(secret, "127.0.0.1");
        byte[] data = Arrays.copyOfRange(all, 32, all.length);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        assertArrayEquals(mac.doFinal(data), Arrays.copyOf(all, 32));
        ByteBuffer b = ByteBuffer.wrap(data);
        assertEquals(4, Net.varInt(b));
        assertEquals("127.0.0.1", Net.string(b));
        assertEquals(id, new UUID(b.getLong(), b.getLong()));
        assertEquals("Someone", Net.string(b));
        assertEquals(1, Net.varInt(b));
        assertEquals("textures", Net.string(b));
        assertEquals("v", Net.string(b));
        assertEquals(0, b.get());
        assertFalse(b.hasRemaining());
    }

    @Test
    void packetsArriveTheWayTheyWereSent() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Net a = new Net(new Socket(server.getInetAddress(), server.getLocalPort())); Net b = new Net(server.accept())) {
            a.silence(5_000);
            b.silence(5_000);
            Random random = new Random(1);
            for (int step = 0; step < 3; step++) {
                if (step == 1) { byte[] key = new byte[16]; random.nextBytes(key); a.encrypt(key); b.encrypt(key); }
                if (step == 2) { a.compress(); b.compress(); }
                for (int size : new int[] {1, 127, 128, Net.COMPRESS_FROM - 1, Net.COMPRESS_FROM, 20_000}) {
                    byte[] packet = new byte[size];
                    for (int i = 0; i < size; i++) packet[i] = (byte) random.nextInt(4);
                    if (step == 2 && size > 1_000) a.compressEarly(packet);
                    a.send(packet);
                    assertArrayEquals(packet, b.read());
                    b.send(packet);
                    assertArrayEquals(packet, a.read());
                }
            }
        }
    }

    /** Anyone can send this before they're logged in, so it may not cost any memory. */
    @Test
    void decryptsLikeMinecraft() throws Exception {
        java.util.Random random = new java.util.Random(4);
        byte[] secret = new byte[16], text = new byte[50_000];
        random.nextBytes(secret);
        random.nextBytes(text);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CFB8/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(secret, "AES"), new javax.crypto.spec.IvParameterSpec(secret));
        Decrypting in = new Decrypting(new java.io.ByteArrayInputStream(cipher.doFinal(text)), secret);
        byte[] read = new byte[text.length];
        for (int at = 0; at < read.length; ) at += in.read(read, at, Math.min(read.length - at, 1 + random.nextInt(random.nextBoolean() ? 20 : 9_000)));
        assertArrayEquals(text, read);
        assertEquals(-1, in.read());
    }

    private static byte[] chunk(int x, int z, int what) {
        return Net.Out.packet(46).put(d -> { d.writeInt(x); d.writeInt(z); }).varInt(0).put(d -> d.writeInt(what)).done();
    }

    private static long block(long x, long y, long z) {
        return (x & 0x3ffffff) << 38 | (z & 0x3ffffff) << 12 | y & 0xfff;
    }

    @Test
    void onlyChunksThatAreExactlyTheSameCountAsSeen() {
        byte[] chunk = chunk(-3, 7, 1);
        List<byte[]> changes = List.of(
                Net.Out.packet(8).put(d -> d.writeLong(block(-48, 64, 112))).varInt(1).done(),
                Net.Out.packet(6).put(d -> d.writeLong(block(-33, -60, 127))).done(),
                Net.Out.packet(7).put(d -> d.writeLong(block(-32, 64, 112))).done(), // A piston next to it
                Net.Out.packet(86).put(d -> d.writeLong(-3L << 42 | 7L << 20 | 4)).done(),
                Net.Out.packet(49).varInt(-3).varInt(7).done(),
                Net.Out.packet(38).put(d -> { d.writeInt(7); d.writeInt(-3); }).done(),
                Net.Out.packet(84).done());
        for (byte[] change : changes) {
            Seen seen = new Seen();
            assertFalse(seen.has(chunk));
            seen.sent(46, chunk);
            assertTrue(seen.has(chunk(-3, 7, 1)));
            assertFalse(seen.has(chunk(-3, 7, 2)));
            assertFalse(seen.has(chunk(7, -3, 1)));
            seen.sent(8, Net.Out.packet(8).put(d -> d.writeLong(block(-49, 64, 112))).varInt(1).done()); // The chunk next to it
            assertTrue(seen.has(chunk));
            seen.sent(Net.id(change), change);
            assertFalse(seen.has(chunk), "After packet " + Net.id(change));
        }
        // Height maps: two of them, with one number each. Only the order is different.
        Net.Out here = Net.Out.packet(46).put(d -> d.writeLong(5)).varInt(2);
        Net.Out there = Net.Out.packet(46).put(d -> d.writeLong(5)).varInt(2);
        Net.Out other = Net.Out.packet(46).put(d -> d.writeLong(5)).varInt(2);
        for (int kind : new int[] {1, 4}) here.varInt(kind).varInt(1).put(d -> d.writeLong(kind * 10));
        for (int kind : new int[] {4, 1}) there.varInt(kind).varInt(1).put(d -> d.writeLong(kind * 10));
        for (int kind : new int[] {4, 1}) other.varInt(kind).varInt(1).put(d -> d.writeLong(50 - kind * 10));
        Seen heights = new Seen();
        heights.sent(46, here.done());
        assertTrue(heights.has(there.done()));
        assertFalse(heights.has(other.done()));
        Seen far = new Seen();
        far.viewDistance(8);
        far.sent(46, chunk);
        far.sent(46, chunk(-3 + 22, 7, 1));
        assertTrue(far.has(chunk));
        far.sent(46, chunk(-3 + 23, 7, 1)); // Takes its place in the player's game.
        assertFalse(far.has(chunk));
        far.sent(97, Net.Out.packet(97).varInt(10).done());
        assertFalse(far.has(chunk(-3 + 23, 7, 1)));
    }

    @Test
    void lengthsThatCantBeRightAreRefused() {
        for (int length : new int[] {5, 1_000_000_000, Integer.MAX_VALUE, -1}) {
            byte[] packet = new Net.Out().varInt(length).put(d -> d.writeInt(0)).done();
            assertThrows(BufferUnderflowException.class, () -> Net.string(ByteBuffer.wrap(packet)), "length " + length);
        }
        assertEquals("abcd", Net.string(ByteBuffer.wrap(new Net.Out().string("abcd").done())));
        assertTrue(Net.string(ByteBuffer.wrap(new byte[] {0})).isEmpty());
    }
}
