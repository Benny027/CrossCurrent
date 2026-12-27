import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * THROWAWAY TEST, not the real gateway. Moves a player between two normal Paper servers without the
 * client noticing. West of x = 0 belongs to server a, east of it to server b.
 *
 * Players need a real Minecraft account. Only the gateway checks it, and then vouches for the player to every
 * server they're moved to. The servers take players from nobody else.
 *
 * It joins the new server in the background while the old one keeps running the player. When the new
 * one has sent its chunks, everything goes over in one step.
 */
final class Gateway {
    static final int BORDER = 0;
    static final int PAST = 4; // blocks past the border before switching
    static final String[] NAMES = {"a", "b"};
    static final int[] PORTS = {25571, 25572};

    public static void main(String[] args) throws IOException {
        listen(25565, Account.MOJANG);
    }

    /** The bot uses its own port and a pretend session server. The normal port only ever asks Mojang. */
    static void listen(int port, String sessionServer) throws IOException {
        ServerSocket listener = new ServerSocket(port, 5, InetAddress.getLoopbackAddress());
        byte[] secret = Files.readString(Path.of("run/forwarding.txt")).strip().getBytes(StandardCharsets.UTF_8);
        System.out.println("Gateway ready: localhost:" + port);
        while (true) {
            Socket socket = listener.accept();
            Thread.ofVirtual().start(() -> {
                try { new Gateway(new Net(socket), sessionServer, secret).fromClient(); } catch (IOException e) { /* It left. */ }
            });
        }
    }

    enum State { HANDSHAKE, STATUS, LOGIN, CONFIG, PLAY }

    /** One connection to a server. */
    final class Backend {
        final int which;
        final Net net;
        int self = -1;
        final List<byte[]> waiting = new ArrayList<>();
        final List<Integer> registries = new ArrayList<>();
        int chunks;
        boolean inBundle;
        boolean placed;
        long joinedAt;

        Backend(int which) throws IOException {
            this.which = which;
            this.net = new Net(new Socket(InetAddress.getLoopbackAddress(), PORTS[which]));
        }

        int swap(int id) { return id == self ? clientSelf : id == clientSelf ? self : id; }
    }

    private final Net client;
    private final String sessionServer;
    private final byte[] secret;
    private final byte[] challenge = new byte[16];
    private Account account;
    private int chatNumber;
    private State state = State.HANDSHAKE;
    private Backend now;
    private Backend next;
    private boolean switching;
    private String name;
    private byte[] handshake, hello, information, brand, knownPacks, lastMove, input;
    private boolean sprinting;
    private int clientSelf = -1;
    private double x, y, z;
    private float yaw, pitch;
    private final Set<Integer> entities = new HashSet<>();
    private long startedAt;
    private boolean closed;

    private Gateway(Net client, String sessionServer, byte[] secret) {
        this.client = client;
        this.sessionServer = sessionServer;
        this.secret = secret;
        new java.security.SecureRandom().nextBytes(challenge);
    }

    // ---- From the player ----

    private void fromClient() throws IOException {
        try {
            while (true) {
                byte[] p = client.read();
                synchronized (this) { handleClient(p); }
            }
        } finally {
            synchronized (this) {
                closed = true;
                client.close();
                if (now != null) now.net.close();
                if (next != null) next.net.close();
            }
        }
    }

    private void handleClient(byte[] p) throws IOException {
        int id = Net.id(p);
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        switch (state) {
            case HANDSHAKE -> {
                handshake = p;
                Net.varInt(b); Net.string(b); b.getShort();
                state = Net.varInt(b) == 1 ? State.STATUS : State.LOGIN;
                if (state == State.STATUS) connect(0);
                return;
            }
            case LOGIN -> {
                if (id == 0) {
                    hello = p;
                    name = Net.string(b);
                    // "Encrypt this connection, and tell Mojang that you're joining."
                    client.send(Net.Out.packet(1).string("").bytes(Account.KEYS.getPublic().getEncoded()).bytes(challenge).put(d -> d.write(1)).done());
                    return;
                }
                if (id == 1) {
                    logIn(b);
                    return;
                }
                if (id != 3 || now == null) throw new IOException("Unexpected login packet " + id);
                state = State.CONFIG;
            }
            case CONFIG -> {
                if (id == 0) information = p;
                if (id == 2 && brand == null) brand = p;
                if (id == 7) knownPacks = p;
                if (id == 3) { state = State.PLAY; keepClientAlive(); }
            }
            case PLAY -> {
                // The client signs its chat for one server only. Without this the next one couldn't check it.
                if (id == 9) return;
                if (id == 27) return; // The gateway answers the servers' keep-alives itself.
                if (id == 13) information = p;
                if (id == 42) input = p;
                if (id == 41) {
                    ByteBuffer c = b.duplicate();
                    Net.varInt(c);
                    int action = Net.varInt(c);
                    if (action == 1) sprinting = true;
                    if (action == 2) sprinting = false;
                }
                if (id == 25 || id == 36 || id == 41) p = Net.Out.packet(id).varInt(now.swap(Net.varInt(b))).rest(b).done();
                if (id >= 29 && id <= 31) {
                    if (id != 31) { x = b.getDouble(); y = b.getDouble(); z = b.getDouble(); }
                    if (id != 29) { yaw = b.getFloat(); pitch = b.getFloat(); }
                    // The new server follows along until the switch, so the player doesn't snap back.
                    if (next != null && next.placed) next.net.send(p);
                    int owner = x < BORDER ? 0 : 1;
                    if (!switching && owner != now.which && Math.abs(x - BORDER) > PAST) startSwitch(owner);
                }
            }
            default -> {}
        }
        now.net.send(p);
    }

    /** The connection is encrypted now. Lets the player in only if Mojang says that it's really them. */
    private void logIn(ByteBuffer b) throws IOException {
        if (hello == null || account != null) throw new IOException("Unexpected key");
        byte[] key = Account.decrypt(Net.bytes(b));
        if (!Arrays.equals(Account.decrypt(Net.bytes(b)), challenge)) throw new IOException("Bad encryption");
        client.encrypt(key);
        long start = System.nanoTime();
        Optional<Account> found;
        try {
            found = Account.check(sessionServer, name, key);
        } catch (IOException e) {
            System.out.println("Can't check " + name + ": " + e);
            refuse("Can't reach Mojang's login servers. Try again in a moment.");
            return;
        }
        if (found.isEmpty()) {
            System.out.println("Refused " + name + ": Mojang doesn't know this login");
            refuse("Failed to verify your Minecraft account.");
            return;
        }
        account = found.get();
        name = account.name();
        System.out.println(name + ": account checked in " + (System.nanoTime() - start) / 1_000_000 + " ms, "
                + (account.properties().isEmpty() ? "no skin" : "with skin"));
        hello = Net.Out.packet(0).string(name).put(d -> {
            d.writeLong(account.uuid().getMostSignificantBits());
            d.writeLong(account.uuid().getLeastSignificantBits());
        }).done();
        client.send(Net.Out.packet(3).varInt(Net.COMPRESS_FROM).done()); // "Compress everything from here on."
        client.compress();
        connect(newest());
        now.net.send(hello);
    }

    private void refuse(String why) throws IOException {
        client.send(Net.Out.packet(0).string("{\"text\":\"" + why + "\"}").done());
        throw new IOException(why);
    }

    /** The server asks who this is. Only the gateway can answer that, not the player. */
    private byte[] introduce(byte[] question) {
        ByteBuffer b = ByteBuffer.wrap(question);
        Net.varInt(b);
        int number = Net.varInt(b);
        boolean known = Net.string(b).equals("velocity:player_info");
        Net.Out answer = Net.Out.packet(2).varInt(number).put(d -> d.writeBoolean(known));
        return known ? answer.put(d -> d.write(account.vouch(secret, client.address()))).done() : answer.done();
    }

    private void connect(int which) throws IOException {
        now = new Backend(which);
        now.net.send(handshake);
        Backend mine = now;
        Thread.ofVirtual().start(() -> fromServer(mine));
    }

    // ---- From the servers ----

    private void fromServer(Backend from) {
        try {
            while (true) {
                byte[] p = from.net.read();
                synchronized (this) {
                    if (from == now) toClient(from, p, true);
                    else if (from == next) prepare(from, p);
                    else return;
                }
            }
        } catch (IOException e) {
            synchronized (this) {
                if (from == now && !closed && account != null) System.out.println(name + ": lost server " + NAMES[from.which]);
                if (from == now) client.close();
                if (from == next) { System.out.println(name + ": switch failed, stays"); next = null; switching = false; }
            }
        }
    }

    private void toClient(Backend from, byte[] p, boolean flush) throws IOException {
        int id = Net.id(p);
        if (state == State.LOGIN && id == 4) { from.net.send(introduce(p)); return; }
        if (state == State.CONFIG && (id == 7 || id == 12)) from.registries.add(Arrays.hashCode(p));
        if (state == State.PLAY) {
            if (id == 43) { from.net.send(alive(27, p)); return; }
            if (id == 0) from.inBundle = !from.inBundle;
            if (id == 48) from.self = clientSelf = ByteBuffer.wrap(p, 1, 4).getInt();
            p = translate(from, id, p);
        }
        client.queue(p);
        if (flush) client.flush();
        if (from == now && !from.inBundle && next != null && ready(next)) finishSwitch();
    }

    /** The server's keep-alive, turned into the answer to it. */
    private static byte[] alive(int answer, byte[] p) {
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        return Net.Out.packet(answer).rest(b).done();
    }

    /** The client only ever knows the entity number it got from the first server. */
    private byte[] translate(Backend from, int id, byte[] p) {
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        Net.Out out = Net.Out.packet(id);
        switch (id) {
            case 1, 2, 5, 35, 41, 51, 52, 53, 54, 66, 76, 81, 91, 97, 99, 100, 123, 129, 130, 133 -> {
                int entity = from.swap(Net.varInt(b));
                if (id == 1) entities.add(entity);
                return out.varInt(entity).rest(b).done();
            }
            case 25 -> { // damage: who, what kind, and who did it (plus one, 0 is nobody)
                out.varInt(from.swap(Net.varInt(b))).varInt(Net.varInt(b));
                for (int i = 0; i < 2; i++) out.varInt(from.swap(Net.varInt(b) - 1) + 1);
                return out.rest(b).done();
            }
            case 63 -> { // Chat messages are numbered. The new server starts at 0 again, but the client goes on counting.
                Net.varInt(b);
                return out.varInt(chatNumber++).rest(b).done();
            }
            case 34 -> { int entity = from.swap(b.getInt()); return out.put(d -> d.writeInt(entity)).rest(b).done(); }
            case 98 -> {
                int one = from.swap(b.getInt()), two = from.swap(b.getInt());
                return out.put(d -> { d.writeInt(one); d.writeInt(two); }).done();
            }
            case 122 -> { return out.varInt(from.swap(Net.varInt(b))).varInt(from.swap(Net.varInt(b))).rest(b).done(); }
            case 75, 105 -> {
                if (id == 105) out.varInt(from.swap(Net.varInt(b)));
                int count = Net.varInt(b);
                out.varInt(count);
                for (int i = 0; i < count; i++) {
                    int entity = from.swap(Net.varInt(b));
                    if (id == 75) entities.remove(entity);
                    out.varInt(entity);
                }
                return out.done();
            }
            default -> { return p; }
        }
    }

    // ---- Switching ----

    private void startSwitch(int to) {
        switching = true;
        startedAt = System.nanoTime();
        int from = now.which;
        Thread.ofVirtual().start(() -> {
            try {
                // The real servers hand the player over directly. Here it goes through Paper's own save file.
                Path file = Path.of(account.uuid() + ".dat");
                Path old = data(from).resolve(file);
                Rcon.run(from, "save-all");
                Files.copy(old, data(to).resolve(file), StandardCopyOption.REPLACE_EXISTING);
                synchronized (this) {
                    if (closed) return;
                    next = new Backend(to);
                    next.joinedAt = System.nanoTime();
                    next.net.queue(handshake);
                    next.net.send(hello);
                }
                login(next);
                fromServer(next);
            } catch (IOException | RuntimeException e) {
                System.out.println(name + ": switch failed: " + e);
                synchronized (this) { if (next != null) next.net.close(); next = null; switching = false; }
            }
        });
    }

    /** Logs in to the new server the way the client did, and hides all of it. */
    private void login(Backend to) throws IOException {
        while (true) {
            byte[] p = to.net.read();
            int id = Net.id(p);
            if (id == 2) break;
            if (id == 4) { to.net.send(introduce(p)); continue; }
            throw new IOException("Unexpected login packet " + id);
        }
        to.net.queue(new byte[] {3});
        if (brand != null) to.net.queue(brand);
        ByteBuffer info = ByteBuffer.wrap(information);
        Net.varInt(info);
        to.net.send(Net.Out.packet(0).rest(info).done());
        while (true) {
            byte[] p = to.net.read();
            switch (Net.id(p)) {
                case 14 -> to.net.send(knownPacks);
                // Not the tags (13): they come in a random order, even from identical servers.
                case 7, 12 -> to.registries.add(Arrays.hashCode(p));
                case 4 -> to.net.send(alive(4, p));
                case 2 -> throw new IOException("Kicked while joining");
                case 3 -> { to.net.send(new byte[] {3}); return; }
                default -> {}
            }
        }
    }

    private void prepare(Backend from, byte[] p) throws IOException {
        int id = Net.id(p);
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        switch (id) {
            case 48 -> from.self = b.getInt();
            case 43 -> from.net.send(alive(27, p));
            case 70 -> { // "You are here." The client already is, so only the gateway answers.
                from.net.queue(Net.Out.packet(0).varInt(Net.varInt(b)).done());
                from.net.queue(new byte[] {43});
                from.net.send(position());
                from.placed = true;
            }
            case 11 -> from.net.send(Net.Out.packet(10).put(d -> d.writeFloat(64)).done());
            case 32 -> throw new IOException("Kicked");
            case 12, 38, 80, 119 -> {} // chunk batches, "start loading", respawn, "joined the game"
            default -> {
                if (id == 0) from.inBundle = !from.inBundle;
                if (id == 44) {
                    from.chunks++;
                    client.compressEarly(p); // Otherwise the switch would have to wait for all of it.
                }
                from.waiting.add(p);
            }
        }
    }

    /** Ready with 200 of the 17 x 17 = 289 chunks (the corners aren't sent). */
    private boolean ready(Backend b) { return b.placed && b.chunks >= 200 && !b.inBundle; }

    private void finishSwitch() throws IOException {
        long start = System.nanoTime();
        long sent = client.sent;
        Backend old = now;
        now = next;
        next = null;
        entities.remove(clientSelf);
        Net.Out remove = Net.Out.packet(75).varInt(entities.size());
        entities.forEach(remove::varInt);
        client.queue(new byte[] {0}); // A bundle: the client applies all of it in one tick.
        client.queue(remove.done());
        int gone = entities.size();
        entities.clear();
        client.queue(new byte[] {0});
        for (byte[] p : now.waiting) toClient(now, p, false);
        client.flush();
        if (sprinting) now.net.queue(Net.Out.packet(41).varInt(now.self).varInt(1).varInt(0).done());
        if (input != null) now.net.queue(input);
        now.net.send(position());
        old.net.close();
        switching = false;
        long end = System.nanoTime();
        System.out.printf("%s: %s -> %s at x %.1f | save+copy %d ms, join+chunks %d ms, switch %.1f ms | %d packets, %d chunks, %.1f MB | "
                + "entities out %d, in %d | own number %d, client keeps %d | registries %s%n",
                name, NAMES[old.which], NAMES[now.which], x, (now.joinedAt - startedAt) / 1_000_000, (start - now.joinedAt) / 1_000_000,
                (end - start) / 1e6, now.waiting.size(), now.chunks, (client.sent - sent) / 1e6, gone, entities.size(), now.self, clientSelf,
                old.registries.equals(now.registries) ? "same" : "DIFFERENT");
        now.waiting.clear();
    }

    private byte[] position() {
        return Net.Out.packet(30).put(d -> {
            d.writeDouble(x); d.writeDouble(y); d.writeDouble(z); d.writeFloat(yaw); d.writeFloat(pitch); d.writeByte(0);
        }).done();
    }

    private void keepClientAlive() {
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Thread.sleep(10_000);
                    synchronized (this) {
                        if (closed) return;
                        client.send(Net.Out.packet(43).put(d -> d.writeLong(System.nanoTime())).done());
                    }
                }
            } catch (IOException | InterruptedException e) { /* It left. */ }
        });
    }

    static Path data(int which) { return Path.of("run", NAMES[which], "world", "playerdata"); }

    /** The server the player was on last. */
    private int newest() throws IOException {
        Path a = data(0).resolve(account.uuid() + ".dat"), b = data(1).resolve(account.uuid() + ".dat");
        if (!Files.exists(b)) return 0;
        return !Files.exists(a) || Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a)) > 0 ? 1 : 0;
    }

    /** Runs a command on a server. */
    static final class Rcon {
        static String run(int which, String command) throws IOException {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), 25581 + which)) {
                ask(s, 3, Files.readString(Path.of("run/rcon.txt")).strip());
                return ask(s, 2, command);
            }
        }

        private static String ask(Socket s, int kind, String text) throws IOException {
            byte[] t = text.getBytes(StandardCharsets.UTF_8);
            ByteBuffer b = ByteBuffer.allocate(t.length + 14).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.putInt(t.length + 10).putInt(1).putInt(kind).put(t).putShort((short) 0);
            s.getOutputStream().write(b.array());
            int length = ByteBuffer.wrap(s.getInputStream().readNBytes(4)).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            byte[] answer = s.getInputStream().readNBytes(length);
            return new String(answer, 8, length - 10, StandardCharsets.UTF_8);
        }
    }
}
