import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;

/**
 * A pretend player that flies back and forth over the border and counts everything a real one would notice.
 *
 * It has no real account, so it starts its own gateway on another port, with a pretend version of Mojang's login
 * server. It also tries to cheat its way in.
 */
final class Bot {
    static final int PORT = 25566;
    static final String SKIN = "pretend-skin";
    /** What the pretend login server knows: who's joining, and with which number. */
    static final Map<String, String> joining = new ConcurrentHashMap<>();
    static int chatNumber;
    static final Set<String> chatWaiting = new HashSet<>();
    static final Set<Integer> MOVES = Set.of(35, 51, 52, 54, 81, 97, 99, 123, 129);
    static final Map<String, Integer> seen = new TreeMap<>();
    static final Set<Integer> entities = new HashSet<>();
    static final Set<Long> chunks = new HashSet<>();
    static double x, y, z;
    static boolean placed, failed;
    static int self, chunksGot;
    static long last, longestGap, longestBlank;

    static void note(String what) { seen.merge(what, 1, Integer::sum); }

    /** Name, how many crossings, how far to each side. Or just "cheat". */
    public static void main(String[] args) throws Exception {
        String name = args[0];
        startGateway();
        if (name.equals("cheat")) { cheat(); return; }
        int crossings = Integer.parseInt(args[1]);
        double far = Double.parseDouble(args[2]);
        Net net = new Net(new Socket(InetAddress.getLoopbackAddress(), PORT));
        net.queue(handshake());
        net.send(hello(name));
        encrypt(net, name, true);
        ByteBuffer in = ByteBuffer.wrap(net.read());
        if (Net.varInt(in) != 3) throw new IllegalStateException("Expected compression: " + text(in));
        net.compress();
        in = ByteBuffer.wrap(net.read());
        if (Net.varInt(in) != 2) throw new IllegalStateException("Login failed: " + text(in));
        if (!new UUID(in.getLong(), in.getLong()).equals(uuid(name)) || !Net.string(in).equals(name) || !text(in).contains(SKIN)) {
            throw new IllegalStateException("Logged in as someone else");
        }
        net.queue(new byte[] {3});
        net.send(Net.Out.packet(0).string("en_us").put(d -> d.write(8)).varInt(0).put(d -> { d.write(1); d.write(127); }).varInt(1)
                .put(d -> { d.write(0); d.write(1); }).varInt(0).done());
        for (boolean done = false; !done; ) {
            byte[] p = net.read();
            switch (Net.id(p)) {
                case 14 -> { p[0] = 7; net.send(p); }
                case 4 -> net.send(p);
                case 3 -> { net.send(new byte[] {3}); done = true; }
                default -> {}
            }
        }
        Thread.ofVirtual().start(() -> {
            try { while (true) { byte[] p = net.read(); synchronized (Bot.class) { handle(net, p); } } }
            catch (Exception e) { if (!closing) { System.out.println("DISCONNECTED: " + e); failed = true; } }
        });
        while (!placed) { Thread.sleep(20); if (failed) System.exit(1); }
        net.send(new byte[] {39, 2}); // flying
        Thread.sleep(2000);
        synchronized (Bot.class) { seen.clear(); last = System.nanoTime(); longestGap = 0; }

        // No crossings: fly away from the border, to compare with.
        double direction = (x < 0) == (crossings > 0) ? 1 : -1;
        int crossed = 0;
        long blankSince = 0;
        for (long tick = 0, start = System.nanoTime(); !failed && (crossed < crossings || Math.abs(x) < far); tick++) {
            synchronized (Bot.class) {
                double before = x;
                if (y < 150) y += 0.4;
                else x += 0.5 * direction; // 10 blocks a second, about creative flying speed
                if (before < 0 != x < 0) crossed++;
                if (tick % 60 == 10) chat(net, "message " + tick);
                if (Math.abs(x) >= far && x * direction > 0 && crossed < crossings) direction = -direction;
                net.queue(Net.Out.packet(30).put(d -> { d.writeDouble(x); d.writeDouble(y); d.writeDouble(z); d.writeFloat(0); d.writeFloat(0); d.writeByte(0); }).done());
                net.send(new byte[] {12});
                boolean blank = false;
                int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
                for (int i = -5; i <= 5; i++) for (int j = -5; j <= 5; j++) blank |= !chunks.contains(key(cx + i, cz + j));
                if (blank) { note("ticks with a hole in the world"); if (blankSince == 0) blankSince = tick; longestBlank = Math.max(longestBlank, tick - blankSince + 1); }
                else blankSince = 0;
            }
            Thread.sleep(Math.max(0, (start + (tick + 1) * 50_000_000L - System.nanoTime()) / 1_000_000));
        }
        Thread.sleep(3000);
        closing = true;
        net.close();
        for (String bad : List.of("loading screen", "new login", "respawn", "snapped back", "kicked", "entity added twice", "update for unknown entity", "ticks with a hole in the world", "chat number wrong", "own skin missing"))
            seen.putIfAbsent(bad, 0);
        seen.put("chat messages that never came back", chatWaiting.size());
        System.out.println(name + ": " + crossed + " crossings, ended at x " + x + ", longest time without any packet " + longestGap / 1_000_000 + " ms, chunks received " + chunksGot
                + ", entities now " + entities.size());
        seen.forEach((k, v) -> System.out.println("  " + k + ": " + v));
        System.exit(failed ? 1 : 0);
    }

    static UUID uuid(String name) { return UUID.nameUUIDFromBytes(("Bot:" + name).getBytes(StandardCharsets.UTF_8)); }

    static String text(ByteBuffer b) { return new String(b.array(), b.position(), b.remaining(), StandardCharsets.UTF_8); }

    static byte[] hello(String name) {
        return Net.Out.packet(0).string(name).put(d -> { d.writeLong(uuid(name).getMostSignificantBits()); d.writeLong(uuid(name).getLeastSignificantBits()); }).done();
    }

    static byte[] handshake() {
        return Net.Out.packet(0).varInt(Net.PROTOCOL).string("localhost").put(d -> d.writeShort(25565)).varInt(2).done();
    }

    /** Like a real client with signed chat, but with a made-up signature. The servers never look at it. */
    static void chat(Net net, String message) throws IOException {
        chatWaiting.add(message);
        byte[] signature = new byte[256];
        new SecureRandom().nextBytes(signature);
        net.send(Net.Out.packet(8).string(message).put(d -> {
            d.writeLong(System.currentTimeMillis());
            d.writeLong(1);
            d.writeBoolean(true);
            d.write(signature);
        }).varInt(0).put(d -> d.write(new byte[4])).done());
    }

    static void startGateway() throws IOException {
        HttpServer mojang = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mojang.createContext("/session/minecraft/hasJoined", e -> {
            Map<String, String> asked = new HashMap<>();
            for (String part : e.getRequestURI().getQuery().split("&")) asked.put(part.split("=")[0], part.split("=")[1]);
            String name = asked.get("username");
            if (!asked.get("serverId").equals(joining.get(name))) {
                e.sendResponseHeaders(204, -1);
            } else {
                byte[] answer = ("{ \"id\" : \"" + uuid(name).toString().replace("-", "") + "\", \"name\" : \"" + name + "\", \"properties\" : [ {"
                        + " \"name\" : \"textures\", \"value\" : \"" + SKIN + "\", \"signature\" : \"none\" } ], \"profileActions\" : [] }").getBytes();
                e.sendResponseHeaders(200, answer.length);
                e.getResponseBody().write(answer);
            }
            e.close();
        });
        mojang.start();
        Thread gateway = new Thread(() -> {
            try { Gateway.listen(PORT, "http://127.0.0.1:" + mojang.getAddress().getPort()); } catch (IOException e) { e.printStackTrace(); System.exit(1); }
        });
        gateway.setDaemon(true);
        gateway.start();
        for (int i = 0; i < 100; i++) {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), PORT)) { return; } catch (IOException e) { sleep(20); }
        }
    }

    static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    /** Answers the gateway's encryption request like a real client does. */
    static void encrypt(Net net, String name, boolean tellMojang) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(net.read());
        if (Net.varInt(b) != 1) throw new IllegalStateException("Expected an encryption request");
        String server = Net.string(b);
        byte[] key = Net.bytes(b), challenge = Net.bytes(b);
        byte[] secret = new byte[16];
        new SecureRandom().nextBytes(secret);
        if (tellMojang) joining.put(name, Account.joinNumber(server.getBytes(), secret, key));
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(key)));
        net.send(Net.Out.packet(1).bytes(rsa.doFinal(secret)).bytes(rsa.doFinal(challenge)).done());
        net.encrypt(secret);
    }

    /** Every one of these has to be refused. */
    static void cheat() throws Exception {
        Net net = new Net(new Socket(InetAddress.getLoopbackAddress(), PORT));
        net.queue(handshake());
        net.send(hello("NotMyAccount"));
        encrypt(net, "NotMyAccount", false);
        refused("someone else's name, without their account", net);

        net = new Net(new Socket(InetAddress.getLoopbackAddress(), 25565));
        net.queue(handshake());
        net.send(hello("NotMyAccount"));
        encrypt(net, "NotMyAccount", false);
        refused("the same on the normal gateway, checked by the real Mojang", net);

        net = new Net(new Socket(InetAddress.getLoopbackAddress(), PORT));
        net.queue(handshake());
        net.queue(hello("NotMyAccount"));
        net.send(new byte[] {3});
        if (Net.id(net.read()) != 1) throw new IllegalStateException("Expected an encryption request");
        refused("skipping the login", net);

        for (int server = 0; server < 2; server++) {
            for (String how : List.of("nothing", "a wrong signature")) {
                net = new Net(new Socket(InetAddress.getLoopbackAddress(), Gateway.PORTS[server]));
                net.queue(handshake());
                net.send(hello("NotMyAccount"));
                ByteBuffer question = ByteBuffer.wrap(net.read());
                if (Net.varInt(question) != 4) throw new IllegalStateException("Server " + Gateway.NAMES[server] + " lets anyone in");
                Net.Out answer = Net.Out.packet(2).varInt(Net.varInt(question)).put(d -> d.writeBoolean(!how.equals("nothing")));
                if (!how.equals("nothing")) {
                    byte[] fake = new Account(uuid("NotMyAccount"), "NotMyAccount", List.of()).vouch("a guess".getBytes(), "127.0.0.1");
                    answer.put(d -> d.write(fake));
                }
                net.send(answer.done());
                refused("straight to server " + Gateway.NAMES[server] + " with " + how, net);
            }
        }
        System.exit(0);
    }

    static void refused(String what, Net net) {
        String result;
        try {
            ByteBuffer b = ByteBuffer.wrap(net.read());
            int id = Net.varInt(b);
            if (id != 0) {
                System.out.println("GOT IN: " + what + " (packet " + id + ")");
                System.exit(1);
            }
            result = Net.string(b);
        } catch (IOException e) {
            result = "disconnected";
        }
        net.close();
        System.out.println("Refused: " + what + " -> " + result);
    }

    static volatile boolean closing;

    static long key(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }

    static void handle(Net net, byte[] p) throws Exception {
        long time = System.nanoTime();
        longestGap = Math.max(longestGap, time - last);
        last = time;
        ByteBuffer b = ByteBuffer.wrap(p);
        int id = Net.varInt(b);
        switch (id) {
            case 48 -> { self = b.getInt(); note("new login"); }
            case 63 -> {
                if (Net.varInt(b) != chatNumber++) note("chat number wrong"); // A real client disconnects.
                String text = text(b);
                if (chatWaiting.removeIf(text::contains)) note("chat messages that came back");
            }
            case 68 -> {
                // Bit 1 means a new player in the list, and with one account that's always the bot itself.
                if ((b.get(b.position()) & 1) != 0 && !text(b).contains(SKIN)) note("own skin missing");
            }
            case 116 -> note("loading screen");
            case 80 -> note("respawn");
            case 32 -> { note("kicked"); System.out.println("KICKED: " + new String(p, 1, Math.min(200, p.length - 1))); }
            case 70 -> {
                int teleport = Net.varInt(b);
                note("snapped back");
                x = b.getDouble(); y = b.getDouble(); z = b.getDouble();
                net.queue(Net.Out.packet(0).varInt(teleport).done());
                if (!placed) net.queue(new byte[] {43});
                net.flush();
                placed = true;
            }
            case 43 -> net.send(Net.Out.packet(27).rest(b).done());
            case 11 -> net.send(Net.Out.packet(10).put(d -> d.writeFloat(64)).done());
            case 44 -> { chunks.add(key(b.getInt(), b.getInt())); chunksGot++; }
            case 37 -> { int cz = b.getInt(), cx = b.getInt(); chunks.remove(key(cx, cz)); }
            case 1 -> { if (!entities.add(Net.varInt(b))) note("entity added twice"); }
            case 75 -> { for (int n = Net.varInt(b); n > 0; n--) entities.remove(Net.varInt(b)); }
            default -> {
                if (MOVES.contains(id)) {
                    int entity = Net.varInt(b);
                    if (entity != self && !entities.contains(entity)) note("update for unknown entity");
                }
            }
        }
    }
}
