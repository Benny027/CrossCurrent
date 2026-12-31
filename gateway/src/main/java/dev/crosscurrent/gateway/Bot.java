package dev.crosscurrent.gateway;

import com.sun.net.httpserver.HttpServer;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;

/**
 * A pretend player that plays by the same rules as the real game, and notes everything a real player would notice.
 *
 * Bots have no real account, so they use a gateway of their own on another port, with a pretend version of Mojang's
 * login server. It's a second gateway in the same cluster, only reachable from this computer, and it only lets in bots.
 */
final class Bot implements AutoCloseable {
    /** Where their gateway is. */
    static int port = 25566;
    static final int STONE = 1, AIR = 0;
    /** The number of the item. */
    static final int COBBLESTONE = 62;
    private static final String SKIN = "pretend-skin";
    /** What the pretend login server knows: who's joining, and with which number. */
    private static final Map<String, String> joining = new ConcurrentHashMap<>();
    private static final Set<Integer> MOVES = Set.of(35, 54, 55, 57, 85, 101, 103, 128, 134);

    static final class Entity {
        final int type;
        final UUID uuid;
        double x, y, z;

        Entity(int type, UUID uuid) {
            this.type = type;
            this.uuid = uuid;
        }
    }

    final String name;
    final Net net;
    /** How often something happened that shouldn't, or should. */
    final Map<String, Integer> seen = new TreeMap<>();
    final Map<Integer, Entity> entities = new HashMap<>();
    /** Everyone in the player list. */
    final Map<UUID, String> list = new HashMap<>();
    final List<String> chat = new ArrayList<>();
    /** Everyone who swung an arm, and everyone who got hurt. */
    final Set<Integer> swung = new HashSet<>(), hurt = new HashSet<>();
    boolean raining;
    /** Item number and count per slot, for the player's own inventory. */
    final Map<Integer, String> inventory = new TreeMap<>();
    /** For many bots at once: they know which chunks they have, but not what's in them. */
    static boolean light;
    private static final int[][] NOTHING = new int[0][];
    private final Map<Long, int[][]> chunks = new HashMap<>();
    double x, y, z;
    private double toX, toY, toZ, speed;
    boolean placed;
    volatile boolean closing, failed;
    /** What it's sitting in, or -1. */
    int vehicle = -1;
    /** Two moves arrive at once, and then nothing for twice as long, like on a bad connection. */
    volatile boolean inPairs;
    int self, chatNumber, sequence, acknowledged, loadedChunks;
    private long last = System.nanoTime();
    /** In milliseconds. */
    long longestSilence, blankTicks;

    static UUID uuid(String name) { return UUID.nameUUIDFromBytes(("Bot:" + name).getBytes(StandardCharsets.UTF_8)); }

    static String text(ByteBuffer b) { return new String(b.array(), b.position(), b.remaining(), StandardCharsets.UTF_8); }

    static void startGateway(int port, Address master, Address storage, ClusterKey key) throws Exception {
        Bot.port = port;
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
        Thread.ofPlatform().daemon().start(() -> {
            try {
                Gateway.run("gateway-bots", new Address("127.0.0.1", port), master, storage, key, "http://127.0.0.1:" + mojang.getAddress().getPort());
            } catch (IOException e) {
                e.printStackTrace();
                System.exit(1);
            }
        });
        Thread.sleep(2500); // Until it knows all workers.
    }

    Bot(String name) throws Exception {
        this.name = name;
        Socket socket = new Socket();
        socket.setReceiveBufferSize(1 << 18); // With 99 of them, the Mac would run out of network memory.
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
        net = new Net(socket);
        net.queue(Net.Out.packet(0).varInt(Net.PROTOCOL).string("localhost").put(d -> d.writeShort(port)).varInt(2).done());
        net.send(Net.Out.packet(0).string(name).put(d -> { d.writeLong(uuid(name).getMostSignificantBits()); d.writeLong(uuid(name).getLeastSignificantBits()); }).done());
        encrypt(net, name, true);
        ByteBuffer in = ByteBuffer.wrap(net.read());
        if (Net.varInt(in) != 3) throw new IllegalStateException("Expected compression: " + text(in));
        net.compress();
        in = ByteBuffer.wrap(net.read());
        if (Net.varInt(in) != 2) throw new IllegalStateException("Login failed: " + text(in));
        if (!new UUID(in.getLong(), in.getLong()).equals(uuid(name)) || !Net.string(in).equals(name) || !text(in).contains(SKIN)) throw new IllegalStateException("Logged in as someone else");
        net.queue(new byte[] {3});
        net.send(Net.Out.packet(0).string("en_us").put(d -> d.write(8)).varInt(0).put(d -> { d.write(1); d.write(127); }).varInt(1)
                .put(d -> { d.write(0); d.write(1); }).varInt(0).done());
        for (boolean done = false; !done; ) {
            byte[] p = net.read();
            switch (Net.id(p)) {
                case 15 -> { p[0] = 7; net.send(p); }
                case 4 -> net.send(p);
                case 3 -> { net.send(new byte[] {3}); done = true; }
                case 2 -> throw new IllegalStateException("Kicked: " + text(ByteBuffer.wrap(p)));
                default -> {}
            }
        }
        Thread.ofPlatform().daemon().name(name).start(() -> {
            try {
                while (true) {
                    byte[] p = net.read();
                    synchronized (this) { handle(p); }
                }
            } catch (Exception e) {
                if (closing) return;
                System.out.println(name + " DISCONNECTED: " + e);
                if (e instanceof RuntimeException) e.printStackTrace(System.out);
                failed = true;
            }
        });
        for (int i = 0; !placed; i++) { if (failed || i > 1500) throw new IllegalStateException(name + " didn't get into the world"); Thread.sleep(10); }
        net.send(new byte[] {40, 2}); // flying
        Thread.ofPlatform().daemon().name(name + " ticks").start(this::tick);
        for (int i = 0; loadedChunks < 150 && i < 300; i++) Thread.sleep(20);
        synchronized (this) { seen.clear(); last = System.nanoTime(); longestSilence = 0; blankTicks = 0; }
    }

    /** Answers the gateway's encryption request like a real game does. */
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

    // ---- What it does ----

    private void tick() {
        try {
            long start = System.nanoTime();
            for (long tick = 0; !closing && !failed; tick++) {
                synchronized (this) {
                    if (speed > 0) {
                        double dx = toX - x, dy = toY - y, dz = toZ - z, far = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        double part = far <= speed ? 1 : speed / far;
                        x += dx * part; y += dy * part; z += dz * part;
                        if (part == 1) speed = 0;
                    }
                    if (vehicle < 0) {
                        net.queue(Net.Out.packet(31).put(d -> { d.writeDouble(x); d.writeDouble(y); d.writeDouble(z); d.writeFloat(0); d.writeFloat(0); d.writeByte(0); }).done());
                    } else {
                        net.queue(Net.Out.packet(32).put(d -> { d.writeFloat(0); d.writeFloat(0); d.writeByte(0); }).done());
                        net.queue(Net.Out.packet(34).put(d -> { d.writeDouble(x); d.writeDouble(y); d.writeDouble(z); d.writeFloat(0); d.writeFloat(0); d.writeBoolean(true); }).done());
                    }
                    net.send(new byte[] {13});
                    int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
                    boolean blank = false;
                    for (int i = -5; i <= 5; i++) for (int j = -5; j <= 5; j++) blank |= !chunks.containsKey(key(cx + i, cz + j));
                    if (blank) blankTicks++;
                }
                if (inPairs && tick % 2 == 0) continue;
                Thread.sleep(Math.max(0, (start + (tick + 1) * 50_000_000L - System.nanoTime()) / 1_000_000));
            }
        } catch (IOException | InterruptedException e) {
            // The other thread notices too.
        }
    }

    /** Flies there in a straight line, 10 blocks a second, and waits until it's there. */
    void fly(double x, double y, double z) throws InterruptedException { fly(x, y, z, 0.5); }

    /** The speed is in blocks for each tick. */
    void fly(double x, double y, double z, double speed) throws InterruptedException {
        head(x, y, z, speed);
        while (flies() && !failed) Thread.sleep(20);
    }

    /** The same, but doesn't wait. */
    synchronized void head(double x, double y, double z, double speed) { toX = x; toY = y; toZ = z; this.speed = speed; }

    synchronized boolean flies() { return speed > 0; }

    synchronized void say(String message) throws IOException {
        byte[] signature = new byte[256];
        new SecureRandom().nextBytes(signature);
        net.send(Net.Out.packet(9).string(message).put(d -> {
            d.writeLong(System.currentTimeMillis());
            d.writeLong(1);
            d.writeBoolean(true);
            d.write(signature);
        }).varInt(0).put(d -> d.write(new byte[4])).done());
    }

    /** Takes a stack out of the creative menu. */
    synchronized void take(int slot, int item, int count) throws IOException {
        net.send(Net.Out.packet(57).put(d -> d.writeShort(slot)).varInt(count).varInt(item).varInt(0).varInt(0).done());
    }

    synchronized void hold(int slot) throws IOException {
        net.send(Net.Out.packet(54).put(d -> d.writeShort(slot)).done());
    }

    private static long pack(int x, int y, int z) { return (x & 0x3ffffffL) << 38 | (z & 0x3ffffffL) << 12 | y & 0xfffL; }

    /** Uses whatever is in the hand on this block. With a block in the hand, on air, that puts it there. */
    synchronized int use(int x, int y, int z) throws IOException {
        net.send(Net.Out.packet(66).varInt(0).put(d -> d.writeLong(pack(x, y, z))).varInt(1).put(d -> { d.writeFloat(0.5f); d.writeFloat(0.5f); d.writeFloat(0.5f); d.writeBoolean(false); d.writeBoolean(false); })
                .varInt(++sequence).done());
        return sequence;
    }

    synchronized int breakBlock(int x, int y, int z) throws IOException {
        net.send(Net.Out.packet(41).varInt(0).put(d -> { d.writeLong(pack(x, y, z)); d.write(1); }).varInt(++sequence).done());
        return sequence;
    }

    /** Swings the arm, without hitting anything. */
    synchronized void punch() throws IOException { net.send(new byte[] {46}); }

    /** Hits it. */
    synchronized void attack(int entity) throws IOException {
        net.send(Net.Out.packet(1).varInt(entity).done());
    }

    @Override
    public void close() {
        closing = true;
        net.close();
    }

    // ---- What it sees ----

    /** The number of the block that this player sees there, or -1. */
    synchronized int block(int x, int y, int z) {
        int[][] chunk = chunks.get(key(x >> 4, z >> 4));
        return chunk == null ? -1 : chunk[(y + 64) >> 4][(y & 15) << 8 | (z & 15) << 4 | x & 15];
    }

    synchronized int count(String what) { return seen.getOrDefault(what, 0); }

    synchronized boolean heard(String text) { return chat.stream().anyMatch(c -> c.contains(text)); }

    synchronized List<Entity> near(double range) {
        return entities.values().stream().filter(e -> Math.hypot(e.x - x, e.z - z) < range).toList();
    }

    private void note(String what) { seen.merge(what, 1, Integer::sum); }

    static long key(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }

    private void handle(byte[] p) throws Exception {
        long time = System.nanoTime();
        longestSilence = Math.max(longestSilence, (time - last) / 1_000_000);
        last = time;
        ByteBuffer b = ByteBuffer.wrap(p);
        int id = Net.varInt(b);
        switch (id) {
            case 50 -> { self = b.getInt(); note("new login"); }
            case 66 -> {
                if (Net.varInt(b) != chatNumber++) note("chat number wrong"); // The real game disconnects.
                { if (!light) chat.add(text(b)); }
            }
            case 124, 33 -> { if (!light) chat.add(text(b)); }
            case 71 -> list(b);
            case 70 -> { for (int n = Net.varInt(b); n > 0; n--) list.remove(new UUID(b.getLong(), b.getLong())); }
            case 123 -> swung.add(Net.varInt(b));
            case 25 -> hurt.add(Net.varInt(b));
            case 39 -> { if (b.get() == 7) raining = b.getFloat() > 0; } // How strong the rain is. Paper mixes up the messages for start and stop.
            case 120 -> note("loading screen");
            case 84 -> { note("respawn"); chunks.clear(); entities.clear(); vehicle = -1; }
            case 32 -> { note("kicked"); System.out.println(name + " KICKED: " + text(b)); }
            case 73 -> {
                int teleport = Net.varInt(b);
                note("snapped back");
                double nx = b.getDouble(), ny = b.getDouble(), nz = b.getDouble();
                b.position(b.position() + 24);
                float yaw = b.getFloat(), pitch = b.getFloat();
                int relative = b.getInt();
                x = (relative & 1) != 0 ? x + nx : nx; y = (relative & 2) != 0 ? y + ny : ny; z = (relative & 4) != 0 ? z + nz : nz;
                net.queue(Net.Out.packet(0).varInt(teleport).put(d -> { d.writeDouble(x); d.writeDouble(y); d.writeDouble(z); d.writeFloat(yaw); d.writeFloat(pitch); }).done());
                if (!placed) net.queue(new byte[] {44});
                net.flush();
                placed = true;
            }
            case 45 -> net.send(Net.Out.packet(28).rest(b).done());
            case 11 -> net.send(Net.Out.packet(11).put(d -> d.writeFloat(64)).done());
            case 4 -> {
                int number = Net.varInt(b);
                // At a switch the gateway says this for everything at once. The new worker's own answer comes after that.
                if (number != Integer.MAX_VALUE) acknowledged = Math.max(acknowledged, number);
            }
            case 46 -> { chunks.put(key(b.getInt(), b.getInt()), light ? NOTHING : sections(b)); loadedChunks++; }
            case 38 -> { int cz = b.getInt(), cx = b.getInt(); chunks.remove(key(cx, cz)); }
            case 8 -> { long at = b.getLong(); change((int) (at >> 38), (int) (at << 52 >> 52), (int) (at << 26 >> 38), Net.varInt(b)); }
            case 86 -> {
                long at = b.getLong();
                int sx = (int) (at >> 42), sy = (int) (at << 44 >> 44), sz = (int) (at << 22 >> 42);
                for (int n = Net.varInt(b); n > 0; n--) {
                    int one = Net.varInt(b);
                    change(sx * 16 + (one >> 8 & 15), sy * 16 + (one & 15), sz * 16 + (one >> 4 & 15), one >>> 12);
                }
            }
            case 18 -> { // container contents
                if (Net.varInt(b) != 0) return;
                Net.varInt(b);
                inventory.clear();
                int n = Net.varInt(b);
                for (int i = 0; i < n; i++) {
                    int count = Net.varInt(b);
                    if (count == 0) continue;
                    int item = Net.varInt(b);
                    int added = Net.varInt(b), removed = Net.varInt(b);
                    inventory.put(i, item + " x" + count);
                    if (added != 0 || removed != 0) return; // Can't read what comes after.
                }
            }
            case 1 -> {
                int entity = Net.varInt(b);
                UUID uuid = new UUID(b.getLong(), b.getLong());
                Entity e = new Entity(Net.varInt(b), uuid);
                e.x = b.getDouble(); e.y = b.getDouble(); e.z = b.getDouble();
                if (entities.put(entity, e) != null) note("entity added twice");
                if (entity == self) note("sees itself");
            }
            case 78 -> {
                for (int n = Net.varInt(b); n > 0; n--) {
                    int gone = Net.varInt(b);
                    entities.remove(gone);
                    if (gone == vehicle) vehicle = -1;
                }
            }
            case 109 -> {
                int what = Net.varInt(b);
                boolean me = false;
                for (int n = Net.varInt(b); n > 0; n--) me |= Net.varInt(b) == self;
                if (me && vehicle != what) {
                    vehicle = what;
                    note("got in");
                    Entity e = entities.get(what);
                    if (e != null) { x = e.x; y = e.y; z = e.z; }
                } else if (!me && vehicle == what) {
                    vehicle = -1;
                }
            }
            case 58 -> { note("vehicle snapped back"); x = b.getDouble(); y = b.getDouble(); z = b.getDouble(); }
            case 106 -> { if (b.getFloat() <= 0) { note("died"); net.send(new byte[] {12, 0}); } }
            default -> {
                if (!MOVES.contains(id)) return;
                int number = Net.varInt(b);
                Entity e = entities.get(number);
                if (e == null) { if (number != self) note("update for unknown entity"); return; }
                if (id == 35 || id == 128) { // The first one can have several steps. Then the last is where it is.
                    boolean several = id == 35 && Net.varInt(b) == 1;
                    for (int i = several ? Net.varInt(b) : 1; i > 0; i--) {
                        e.x = b.getDouble(); e.y = b.getDouble(); e.z = b.getDouble();
                        if (several) Net.varInt(b);
                    }
                }
                if (id == 54 || id == 55) {
                    int steps = Net.varInt(b) >>> 1; // The lowest bit is something else.
                    for (int i = 0; i < Math.max(1, steps); i++) {
                        if (steps > 0) Net.varInt(b);
                        e.x += b.getShort() / 4096.0; e.y += b.getShort() / 4096.0; e.z += b.getShort() / 4096.0;
                    }
                }
            }
        }
    }

    private void change(int x, int y, int z, int state) {
        if (light) return;
        int[][] chunk = chunks.get(key(x >> 4, z >> 4));
        if (chunk != null) chunk[(y + 64) >> 4][(y & 15) << 8 | (z & 15) << 4 | x & 15] = state;
    }

    private void list(ByteBuffer b) {
        int actions = b.get();
        for (int n = Net.varInt(b); n > 0; n--) {
            UUID id = new UUID(b.getLong(), b.getLong());
            if ((actions & 1) != 0) {
                String who = Net.string(b);
                list.put(id, who);
                boolean skin = false;
                for (int i = Net.varInt(b); i > 0; i--) { Net.string(b); skin |= Net.string(b).equals(SKIN); if (b.get() != 0) Net.string(b); }
                if (!skin) note("skin missing");
            }
            if ((actions & 2) != 0 && b.get() != 0) { b.getLong(); b.getLong(); b.getLong(); Net.bytes(b); Net.bytes(b); }
            if ((actions & 4) != 0) Net.varInt(b);
            if ((actions & 8) != 0) b.get();
            if ((actions & 16) != 0) Net.varInt(b);
            if ((actions & 32) != 0 && b.get() != 0) return; // Can't read what comes after.
            if ((actions & 64) != 0) b.get();
            if ((actions & 128) != 0) Net.varInt(b);
        }
    }

    /** All blocks of a chunk, 24 sections of 4096. */
    private static int[][] sections(ByteBuffer b) {
        for (int maps = Net.varInt(b); maps > 0; maps--) { Net.varInt(b); int longs = Net.varInt(b); b.position(b.position() + longs * 8); }
        Net.varInt(b);
        int[][] all = new int[24][];
        for (int s = 0; s < 24; s++) {
            b.getInt(); // two counts
            all[s] = values(b, 4096, 4, 8);
            values(b, 64, 1, 3);
        }
        return all;
    }

    private static int[] values(ByteBuffer b, int size, int least, int mostWithPalette) {
        int bits = b.get();
        int[] values = new int[size];
        if (bits == 0) { Arrays.fill(values, Net.varInt(b)); return values; }
        int[] palette = null;
        if (bits <= mostWithPalette) {
            bits = Math.max(bits, least);
            palette = new int[Net.varInt(b)];
            for (int i = 0; i < palette.length; i++) palette[i] = Net.varInt(b);
        }
        int each = 64 / bits;
        long mask = (1L << bits) - 1, word = 0;
        for (int i = 0; i < size; i++) {
            if (i % each == 0) word = b.getLong();
            int v = (int) (word >>> (i % each * bits) & mask);
            values[i] = palette == null ? v : palette[v];
        }
        return values;
    }
}
