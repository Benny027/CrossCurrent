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
    void lengthsThatCantBeRightAreRefused() {
        for (int length : new int[] {5, 1_000_000_000, Integer.MAX_VALUE, -1}) {
            byte[] packet = new Net.Out().varInt(length).put(d -> d.writeInt(0)).done();
            assertThrows(BufferUnderflowException.class, () -> Net.string(ByteBuffer.wrap(packet)), "length " + length);
        }
        assertEquals("abcd", Net.string(ByteBuffer.wrap(new Net.Out().string("abcd").done())));
        assertTrue(Net.string(ByteBuffer.wrap(new byte[] {0})).isEmpty());
    }
}
