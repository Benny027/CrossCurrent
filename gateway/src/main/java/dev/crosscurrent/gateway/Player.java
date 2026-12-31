package dev.crosscurrent.gateway;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.SecureConnection;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One player's connection, and the one to the worker that runs them.
 *
 * <p>When the player goes to another worker, the gateway joins it in the background with everything the player's
 * game would send, and keeps what it answers. The worker says when it has taken over, and then the player's game
 * gets all of it in one step, without a loading screen. The same happens if the player's worker crashes.
 *
 * <p>The numbers of the packets are those of Minecraft 26.3.
 */
final class Player {
    private enum State { HANDSHAKE, STATUS, LOGIN, CONFIG, PLAY }

    private static final String MARKER = "crosscurrent:go";
    /** How long joining a worker may take. */
    private static final long JOIN_MILLIS = 15_000;
    /** After this, the first chunks are enough. */
    private static final long CHUNKS_MILLIS = 3_000;
    private static final int KEEP_ALIVE_MILLIS = 5_000;
    private static final int SILENCE_MILLIS = 30_000;
    /** How long to look for another worker after a crash. */
    private static final long RECOVER_MILLIS = 60_000;

    /** A connection to a worker. */
    private static final class Backend {
        final Message.Worker worker;
        final Net net;
        final long joinedAt = now();
        /** The player's own entity number there. */
        int self = -1;
        final List<byte[]> waiting = new ArrayList<>();
        final List<Integer> registries = new ArrayList<>();
        int viewDistance = 8;
        int chunks;
        boolean placed;
        boolean inBundle;
        /** The old worker knows that this one is ready. */
        boolean announced;
        /** The worker is done with the player, so when the connection ends nothing is wrong. */
        boolean over;

        Backend(Message.Worker worker, ClusterKey key) throws IOException {
            this.worker = worker;
            net = new Net(SecureConnection.connect(new Address(worker.host(), worker.gamePort()), key, SecureConnection.PLAYERS));
        }

        String name() {
            return worker.name();
        }
    }

    private final Gateway gateway;
    private final Net client;
    /** For everything below. Not synchronized: see Net. */
    private final ReentrantLock lock = new ReentrantLock();
    private final byte[] challenge = new byte[4];
    private State state = State.HANDSHAKE;
    private boolean closed;
    private boolean kicked;
    private Account account;
    private String name;
    private byte[] handshake;
    private byte[] hello;

    /** Null while the player's worker is gone and there's no other one yet. Volatile for lostWorker(). */
    private volatile Backend now;
    private volatile Backend next;
    /** Where the player was before there was no worker. */
    private Backend gone;
    /** Joining the next worker, also before there's a connection. */
    private boolean moving;
    private long lostAt;

    // What the player's game said, for the next worker.
    private byte[] information;
    private byte[] brand;
    private byte[] knownPacks;
    private byte[] input;
    private boolean sprinting;
    private volatile double x;
    private double y;
    private volatile double z;
    private float yaw;
    private float pitch;
    /** What the player did after the old worker stopped and before the new one started. */
    private final ArrayDeque<byte[]> missed = new ArrayDeque<>();

    // What the player's game knows, so it can be taken away again.
    private int clientSelf = -1;
    private int chatNumber;
    private final Seen seen = new Seen();
    /** Who said "you are here", for everything the player's game didn't answer yet. It answers in the same order. */
    private final ArrayDeque<Backend> teleports = new ArrayDeque<>();
    private final Set<Integer> entities = new HashSet<>();
    private final Set<UUID> bossBars = new HashSet<>();
    private final Set<String> objectives = new HashSet<>();
    private final Set<String> teams = new HashSet<>();
    private volatile int ping;

    Player(Gateway gateway, Net client) {
        this.gateway = gateway;
        this.client = client;
        new SecureRandom().nextBytes(challenge);
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    private interface Task {
        void run() throws IOException;
    }

    /** Whatever goes wrong with the player's own connection ends it, and nothing else. */
    private void locked(Task task) {
        lock.lock();
        try {
            if (!closed) task.run();
        } catch (IOException e) {
            client.close();
        } catch (RuntimeException e) {
            e.printStackTrace();
            client.close();
        } finally {
            lock.unlock();
        }
    }

    private void log(String text) {
        System.out.println(name + ": " + text);
    }

    // ---- For the cluster ----

    Message.Online online() {
        return new Message.Online(account.uuid(), account.name(), ping, 0, 0);
    }

    /** The worker they're on, or null. Not exact, because it can change at any moment. */
    String worker() {
        Backend b = next != null ? next : now;
        return b == null ? null : b.name();
    }

    /** In blocks, along the longer side. */
    double distance(double toX, double toZ) {
        return Math.max(Math.abs(x - toX), Math.abs(z - toZ));
    }

    /** The player crossed a border. */
    void move(String from, String to) {
        locked(() -> {
            if (now == null || !now.name().equals(from)) return;
            Optional<Message.Worker> worker = gateway.cluster.worker(to);
            if (moving || state != State.PLAY || worker.isEmpty()) {
                gateway.cluster.send(from, new Message.MoveFailed(account.uuid()));
                return;
            }
            join(worker.get());
        });
    }

    /** The old worker can't let the player go now after all. */
    void staysAt(String worker) {
        locked(() -> {
            if (now == null || next == null || !next.announced || !now.name().equals(worker)) return;
            Backend failed = next;
            forgetNext();
            failed.net.close();
        });
    }

    void lostWorker(String worker) {
        // Without the lock, because whoever has it could be waiting for exactly this connection.
        Backend b = now;
        if (b != null && b.name().equals(worker)) b.net.close();
    }

    void takeOffList(UUID id) {
        locked(() -> {
            if (state == State.PLAY) client.send(Net.Out.packet(70).varInt(1).put(d -> { d.writeLong(id.getMostSignificantBits()); d.writeLong(id.getLeastSignificantBits()); }).done());
        });
    }

    void kick(String why) {
        locked(() -> {
            // While logging in it's JSON, and later it's Minecraft's own format: here one piece of text.
            if (state == State.LOGIN) client.send(Net.Out.packet(0).string("{\"text\":" + Json.write(why) + "}").done());
            else client.send(Net.Out.packet(state == State.CONFIG ? 2 : 32).put(d -> { d.write(8); d.writeUTF(why); }).done());
            log("kicked: " + why);
            client.close();
        });
    }

    // ---- From the player ----

    void run() throws IOException {
        client.silence(SILENCE_MILLIS);
        try {
            while (true) {
                byte[] p = client.read();
                if (state == State.LOGIN) { // Asks Mojang, so it can't hold the lock.
                    logIn(p);
                    continue;
                }
                lock.lock();
                try {
                    fromClient(p);
                } finally {
                    lock.unlock();
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Broken packet", e);
        } finally {
            client.close();
            lock.lock();
            try {
                closed = true;
                if (now != null) now.net.close();
                if (next != null) next.net.close();
            } finally {
                lock.unlock();
            }
            if (account != null) {
                gateway.cluster.left(account.uuid(), this);
                log("left");
            }
        }
    }

    private void fromClient(byte[] p) throws IOException {
        int id = Net.id(p);
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        switch (state) {
            case HANDSHAKE -> {
                int protocol = Net.varInt(b);
                Net.string(b);
                b.getShort();
                state = Net.varInt(b) == 1 ? State.STATUS : State.LOGIN;
                handshake = p;
                if (state == State.LOGIN && protocol != Net.PROTOCOL) kick("This server needs Minecraft 26.3");
            }
            case STATUS -> {
                if (id == 0) {
                    client.send(Net.Out.packet(0).string("{\"version\":{\"name\":\"26.3\",\"protocol\":" + Net.PROTOCOL + "},\"players\":{\"max\":100,\"online\":"
                            + gateway.cluster.online() + "},\"description\":{\"text\":\"CrossCurrent\"}}").done());
                } else {
                    client.send(p); // Measures the ping.
                }
            }
            case CONFIG -> {
                if (id == 0) information = p;
                if (id == 2 && brand == null) brand = p;
                if (id == 7) knownPacks = p;
                if (id == 3) {
                    state = State.PLAY;
                    keepAlive();
                }
                if (now != null) now.net.send(p);
            }
            case PLAY -> play(id, b, p);
            default -> throw new IOException("Unexpected packet");
        }
    }

    private void play(int id, ByteBuffer b, byte[] p) throws IOException {
        switch (id) {
            case 10 -> { return; } // The player's game signs its chat for one server only, and the next one couldn't check it.
            case 28 -> {
                ping = (int) Math.max(0, now() - b.getLong());
                return; // The gateway answers the workers itself.
            }
            case 14 -> information = p;
            case 43 -> input = p;
            case 42 -> {
                ByteBuffer c = b.duplicate();
                Net.varInt(c);
                int action = Net.varInt(c);
                if (action == 1) sprinting = true;
                if (action == 2) sprinting = false;
            }
            case 0 -> { // "I'm where you said." That's also a move.
                Net.varInt(b);
                x = b.getDouble();
                y = b.getDouble();
                z = b.getDouble();
                yaw = b.getFloat();
                pitch = b.getFloat();
                if (next != null && next.placed) {
                    try {
                        moveTo(next, x, y, z, yaw, pitch);
                    } catch (IOException e) {
                        next.net.close();
                    }
                }
                // Workers count on their own. If the old one asked, the new one would think it's an answer to something else.
                Backend asked = teleports.poll();
                if (asked != null && asked != now) return;
            }
            // "My tick is over." Without these, the next worker would think that the player moves too often.
            case 13 -> {
                if (next != null && next.placed) quietly(next, p);
            }
            case 30, 31, 32 -> {
                if (id != 32) {
                    x = b.getDouble();
                    y = b.getDouble();
                    z = b.getDouble();
                }
                if (id != 30) {
                    yaw = b.getFloat();
                    pitch = b.getFloat();
                }
                // The new worker follows along until it takes over, so the player doesn't snap back.
                if (next != null && next.placed) quietly(next, p);
            }
            case 34 -> { // In a boat, on a horse and so on, only that moves.
                x = b.getDouble();
                y = b.getDouble();
                z = b.getDouble();
            }
            default -> {}
        }
        if (now != null && !now.over) {
            quietly(now, swapped(now, id, p));
        } else if (id != 0 && id != 11 && id != 13 && (id < 30 || id > 34) && missed.size() < 200) {
            missed.add(p);
        }
    }

    /** If the worker is gone, the thread that reads from it finds out. That's no reason to close the player's connection. */
    private static void quietly(Backend to, byte[] p) {
        try {
            to.net.send(p);
        } catch (IOException e) {
            to.net.close();
        }
    }

    private byte[] swapped(Backend to, int id, byte[] p) {
        if (id != 1 && id != 26 && id != 37 && id != 42 && id != 63) return p;
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        if (id == 63) { // who to spectate (plus one, 0 is nobody)
            return Net.Out.packet(id).varInt(swap(to, Net.varInt(b) - 1) + 1).done();
        }
        return Net.Out.packet(id).varInt(swap(to, Net.varInt(b))).rest(b).done();
    }

    // ---- Logging in ----

    private void logIn(byte[] p) throws IOException {
        int id = Net.id(p);
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        if (id == 0 && name == null) {
            name = Net.string(b);
            // "Encrypt this connection, and tell Mojang that you're joining."
            client.send(Net.Out.packet(1).string("").bytes(Account.KEYS.getPublic().getEncoded()).bytes(challenge).put(d -> d.write(1)).done());
        } else if (id == 1 && name != null && account == null) {
            check(b);
        } else if (id == 3 && account != null) {
            lock.lock();
            try {
                state = State.CONFIG;
                if (now != null) now.net.send(p);
            } finally {
                lock.unlock();
            }
        } else {
            throw new IOException("Unexpected login packet " + id);
        }
    }

    /** The connection is encrypted now. Lets the player in only if Mojang says that it's really them. */
    private void check(ByteBuffer b) throws IOException {
        byte[] key = Account.decrypt(Net.bytes(b));
        if (key.length != 16 || !Arrays.equals(Account.decrypt(Net.bytes(b)), challenge)) throw new IOException("Bad encryption");
        client.encrypt(key);
        Optional<Account> found;
        try {
            found = Account.check(gateway.sessionServer, name, key);
        } catch (IOException e) {
            System.out.println("Can't ask Mojang: " + e);
            kick("Can't reach Mojang's login servers. Try again in a moment.");
            return;
        }
        if (found.isEmpty()) {
            kick("Failed to verify your Minecraft account.");
            return;
        }
        name = found.get().name();
        account = found.get();
        hello = Net.Out.packet(0).string(name).put(d -> {
            d.writeLong(account.uuid().getMostSignificantBits());
            d.writeLong(account.uuid().getLeastSignificantBits());
        }).done();
        client.send(Net.Out.packet(3).varInt(Net.COMPRESS_FROM).done()); // "Compress everything from here on."
        client.compress();
        try {
            gateway.cluster.joined(account.uuid(), this);
            Optional<Message.Spot> spot = gateway.cluster.lastSpot(account.uuid());
            Message.Worker worker = gateway.cluster.workerAt(spot.map(Message.Spot::x).orElse(0.0), spot.map(Message.Spot::z).orElse(0.0), this)
                    .orElseThrow(() -> new IOException("There's no worker"));
            Backend first = new Backend(worker, gateway.key);
            lock.lock();
            try {
                now = first;
                first.net.queue(handshake);
                first.net.send(hello);
            } finally {
                lock.unlock();
            }
            log("joined " + first.name());
            Thread.ofVirtual().start(() -> listen(first));
        } catch (IOException e) {
            log("can't join: " + e.getMessage());
            kick("The server isn't ready yet. Try again in a moment.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The worker asks who this is. Only the gateway can answer that, not the player. */
    private byte[] introduce(byte[] question) {
        ByteBuffer b = ByteBuffer.wrap(question);
        Net.varInt(b);
        int number = Net.varInt(b);
        boolean known = Net.string(b).equals("velocity:player_info");
        Net.Out answer = Net.Out.packet(2).varInt(number).put(d -> d.writeBoolean(known));
        return known ? answer.put(d -> d.write(account.vouch(gateway.secret, client.address()))).done() : answer.done();
    }

    // ---- From the workers ----

    private void listen(Backend from) {
        try {
            while (true) {
                byte[] p = from.net.read();
                lock.lock();
                try {
                    if (closed) return;
                    if (from == now) fromWorker(from, p);
                    else if (from == next) prepare(from, p);
                    else return; // The player isn't there anymore.
                } finally {
                    lock.unlock();
                }
            }
        } catch (IOException | RuntimeException e) {
            if (e instanceof RuntimeException) e.printStackTrace();
            from.net.close();
            lost(from);
        }
    }

    private void fromWorker(Backend from, byte[] p) throws IOException {
        int id = Net.id(p);
        if (state == State.LOGIN && id == 4) {
            from.net.send(introduce(p));
            return;
        }
        if (state == State.PLAY && id == 32) {
            from.over = true;
            client.flush(); // What came just before this.
            // It handed the player over, or it's turning off. Either way there's another worker for them.
            if (next != null && next.announced) return;
            if (new String(p, StandardCharsets.UTF_8).contains("Server closed")) throw new IOException("Turned off");
            kicked = true;
            gateway.cluster.later(500, client::close); // Their game closes it too, once it has read why.
        }
        try {
            toClient(from, p);
            if (!from.net.hasMore()) client.flush(); // Small ones that come together go out together. That's much less work.
        } catch (IOException e) {
            client.close(); // That's the player's connection, not the worker's.
        }
    }

    private void toClient(Backend from, byte[] p) throws IOException {
        int id = Net.id(p);
        if (state == State.CONFIG && (id == 7 || id == 13)) from.registries.add(Arrays.hashCode(p));
        if (state == State.PLAY) {
            if (id == 45) {
                quietly(from, alive(28, p)); // It may have handed the player over and closed since.
                return;
            }
            if (id == 50) {
                login(from, p);
                clientSelf = from.self;
                seen.viewDistance(from.viewDistance);
                p[p.length - 2] = 1; // "Accounts are checked here." The worker doesn't know that, because the gateway does it.
            }
            if (id == 73) teleports.add(from);
            p = translate(from, id, p);
            seen.sent(id, p);
        }
        client.queue(p);
    }

    /** The worker's keep-alive, turned into the answer to it. */
    private static byte[] alive(int answer, byte[] p) {
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        return Net.Out.packet(answer).rest(b).done();
    }

    private static void login(Backend from, byte[] p) {
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        from.self = b.getInt();
        b.get(); // hardcore
        for (int worlds = Net.varInt(b); worlds > 0; worlds--) Net.string(b);
        Net.varInt(b); // most players
        from.viewDistance = Net.varInt(b);
    }

    /** The player's game only ever knows the entity number it got from the first worker. */
    private int swap(Backend at, int id) {
        return id == at.self ? clientSelf : id == clientSelf ? at.self : id;
    }

    private byte[] translate(Backend from, int id, byte[] p) {
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        Net.Out out = Net.Out.packet(id);
        switch (id) {
            case 1, 2, 5, 35, 43, 54, 55, 56, 57, 69, 79, 85, 95, 101, 103, 104, 123, 128, 134, 135, 138 -> {
                int entity = swap(from, Net.varInt(b));
                if (id == 1) entities.add(entity);
                return out.varInt(entity).rest(b).done();
            }
            case 25 -> { // damage: who, what kind, and who did it (plus one, 0 is nobody)
                out.varInt(swap(from, Net.varInt(b))).varInt(Net.varInt(b));
                for (int i = 0; i < 2; i++) out.varInt(swap(from, Net.varInt(b) - 1) + 1);
                return out.rest(b).done();
            }
            case 66 -> { // Chat messages are numbered. The new worker starts at 0 again, but the player's game goes on counting.
                Net.varInt(b);
                return out.varInt(chatNumber++).rest(b).done();
            }
            case 34 -> {
                int entity = swap(from, b.getInt());
                return out.put(d -> d.writeInt(entity)).rest(b).done();
            }
            case 102 -> {
                int one = swap(from, b.getInt());
                int two = swap(from, b.getInt());
                return out.put(d -> { d.writeInt(one); d.writeInt(two); }).done();
            }
            case 127 -> {
                return out.varInt(swap(from, Net.varInt(b))).varInt(swap(from, Net.varInt(b))).rest(b).done();
            }
            case 78, 109 -> {
                if (id == 109) out.varInt(swap(from, Net.varInt(b)));
                int count = Net.varInt(b);
                out.varInt(count);
                for (int i = 0; i < count; i++) {
                    int entity = swap(from, Net.varInt(b));
                    if (id == 78) entities.remove(entity);
                    out.varInt(entity);
                }
                return out.done();
            }
            case 9 -> {
                UUID bar = new UUID(b.getLong(), b.getLong());
                keep(bossBars, bar, Net.varInt(b));
                return p;
            }
            case 108 -> {
                keep(objectives, Net.string(b), b.get());
                return p;
            }
            case 111 -> {
                keep(teams, Net.string(b), b.get());
                return p;
            }
            default -> { return p; }
        }
    }

    /** For things that Minecraft adds with action 0 and removes with action 1. */
    private static <T> void keep(Set<T> known, T thing, int action) {
        if (action == 0) known.add(thing);
        if (action == 1) known.remove(thing);
    }

    // ---- Moving to another worker ----

    /** Goes on in the background. If it fails, lost() decides what's next. */
    private void join(Message.Worker worker) {
        moving = true;
        Thread.ofVirtual().start(() -> {
            Backend b;
            try {
                b = new Backend(worker, gateway.key);
            } catch (IOException e) {
                failed(worker.name(), e);
                return;
            }
            lock.lock();
            try {
                if (closed) {
                    b.net.close();
                    return;
                }
                next = b;
            } finally {
                lock.unlock();
            }
            gateway.cluster.later(JOIN_MILLIS, () -> locked(() -> {
                if (next == b) b.net.close(); // Whoever reads from it notices.
            }));
            try {
                hide(b);
            } catch (IOException | RuntimeException e) {
                b.net.close();
                lost(b);
                return;
            }
            listen(b);
        });
    }

    /** Logs in to the new worker the way the player's game did, without the player seeing any of it. */
    private void hide(Backend to) throws IOException {
        to.net.queue(handshake);
        to.net.send(hello);
        while (true) {
            byte[] p = to.net.read();
            int id = Net.id(p);
            if (id == 2) break;
            if (id != 4) throw new IOException("Unexpected login packet " + id);
            to.net.send(introduce(p));
        }
        to.net.queue(new byte[] {3});
        lock.lock();
        try {
            if (brand != null) to.net.queue(brand);
            ByteBuffer info = ByteBuffer.wrap(information);
            Net.varInt(info);
            to.net.send(Net.Out.packet(0).rest(info).done());
        } finally {
            lock.unlock();
        }
        while (true) {
            byte[] p = to.net.read();
            switch (Net.id(p)) {
                case 15 -> to.net.send(knownPacks);
                // Not the tags (14): they come in a random order, even from identical servers.
                case 7, 13 -> to.registries.add(Arrays.hashCode(p));
                case 4 -> to.net.send(alive(4, p));
                case 2 -> throw new IOException("Kicked while joining");
                case 3 -> {
                    to.net.send(new byte[] {3});
                    return;
                }
                default -> {}
            }
        }
    }

    private void prepare(Backend from, byte[] p) throws IOException {
        int id = Net.id(p);
        ByteBuffer b = ByteBuffer.wrap(p);
        Net.varInt(b);
        switch (id) {
            case 50 -> login(from, p);
            case 45 -> from.net.send(alive(28, p));
            case 73 -> { // "You are here." The player already is, so only the gateway answers, and always agrees.
                int number = Net.varInt(b);
                double toX = b.getDouble();
                double toY = b.getDouble();
                double toZ = b.getDouble();
                b.position(b.position() + 24); // speed
                float toYaw = b.getFloat();
                float toPitch = b.getFloat();
                from.net.queue(Net.Out.packet(0).varInt(number).put(d -> place(d, toX, toY, toZ, toYaw, toPitch)).done());
                if (!from.placed) from.net.queue(new byte[] {44});
                moveTo(from, toX, toY, toZ, toYaw, toPitch);
                from.placed = true;
            }
            case 11 -> from.net.send(Net.Out.packet(11).put(d -> d.writeFloat(64)).done());
            case 32 -> throw new IOException("Kicked");
            // Chunk batches, "start loading", respawn, and chat, which the old worker still shows.
            case 12, 33, 39, 66, 84, 124 -> {}
            case 24 -> {
                if (Net.string(b).equals(MARKER)) {
                    takeOver(from);
                    return;
                }
                from.waiting.add(p);
            }
            default -> {
                if (id == 0) from.inBundle = !from.inBundle;
                if (id == 46) {
                    from.chunks++;
                    if (!seen.has(p)) client.compressEarly(p); // Otherwise the switch would have to wait for all of it.
                }
                from.waiting.add(p);
            }
        }
        if (!from.announced && isReady(from)) announce(from);
    }

    private boolean isReady(Backend b) {
        if (!b.placed) return false;
        ByteBuffer info = ByteBuffer.wrap(information);
        Net.varInt(info);
        Net.string(info);
        int distance = Math.max(2, Math.min(info.get(), b.viewDistance));
        int most = (2 * distance + 1) * (2 * distance + 1);
        return b.chunks >= most * 2 / 3 || b.chunks >= 9 && now() - b.joinedAt > CHUNKS_MILLIS;
    }

    /** The new worker has everything, so the old one can let go. If there's no old one, the new one can start. */
    private void announce(Backend ready) {
        ready.announced = true;
        if (now != null) gateway.cluster.send(now.name(), new Message.MoveReady(account.uuid()));
        else gateway.cluster.send(ready.name(), new Message.StartPlayer(account.uuid()));
    }

    /** The worker runs the player from here on. Everything it sent so far goes to the player in one step. */
    private void takeOver(Backend to) throws IOException {
        long start = System.nanoTime();
        int same = 0;
        Backend old = now;
        Backend last = old == null ? gone : old;
        now = to;
        gone = null;
        next = null;
        moving = false;
        try {
            entities.remove(clientSelf);
            Net.Out remove = Net.Out.packet(78).varInt(entities.size());
            entities.forEach(remove::varInt);
            client.queue(new byte[] {0}); // A bundle: the player's game applies all of it in one tick.
            client.queue(remove.done());
            // Anything the old worker didn't get to anymore: show what's really there.
            client.queue(Net.Out.packet(4).varInt(Integer.MAX_VALUE).done());
            for (UUID bar : bossBars) client.queue(Net.Out.packet(9).put(d -> { d.writeLong(bar.getMostSignificantBits()); d.writeLong(bar.getLeastSignificantBits()); }).varInt(1).done());
            for (String o : objectives) client.queue(Net.Out.packet(108).string(o).put(d -> d.write(1)).done());
            for (String t : teams) client.queue(Net.Out.packet(111).string(t).put(d -> d.write(1)).done());
            client.queue(new byte[] {0});
            entities.clear();
            bossBars.clear();
            objectives.clear();
            teams.clear();
            seen.viewDistance(to.viewDistance);
            for (byte[] p : to.waiting) {
                if (Net.id(p) == 46 && seen.has(p)) {
                    client.forgetEarly(p);
                    same++;
                } else {
                    toClient(to, p);
                }
            }
            client.flush();
        } catch (IOException e) {
            client.close();
            return;
        }
        if (sprinting) to.net.queue(Net.Out.packet(42).varInt(to.self).varInt(1).varInt(0).done());
        if (input != null) to.net.queue(input);
        moveTo(to, x, y, z, yaw, pitch);
        for (byte[] p : missed) to.net.queue(swapped(to, Net.id(p), p));
        to.net.flush();
        missed.clear();
        if (old != null) old.net.close();
        boolean alike = last.registries.isEmpty() || last.registries.equals(to.registries);
        System.out.printf("%s: %s -> %s at %.1f, %.1f, joined in %d ms, switched in %.1f ms, %d chunks, %d of them new%s%n", name, last.name(), to.name(),
                x, z, now() - to.joinedAt, (System.nanoTime() - start) / 1e6, to.chunks, to.chunks - same,
                alike ? "" : ", but the workers have DIFFERENT settings");
        to.waiting.clear();
        seen.nothingWaits();
    }

    private void forgetNext() {
        for (byte[] p : next.waiting) client.forgetEarly(p);
        seen.nothingWaits();
        next = null;
        moving = false;
    }

    /** A connection to a worker ended. */
    private void lost(Backend from) {
        locked(() -> {
            if (from == next) {
                forgetNext();
                failed(from.name(), new IOException("It ended"));
            } else if (from == now) {
                if (kicked) return;
                if (state != State.PLAY) {
                    client.close();
                    return;
                }
                if (next == null || !next.announced) log("lost " + from.name());
                now = null;
                gone = from;
                lostAt = now();
                Backend b = next;
                if (b == null) {
                    if (!moving) recover();
                } else if (b.announced) {
                    // Usually "go" is already on its way. If the old worker crashed just now, it isn't.
                    gateway.cluster.later(1_500, () -> locked(() -> {
                        if (next == b) gateway.cluster.send(b.name(), new Message.StartPlayer(account.uuid()));
                    }));
                }
            }
        });
    }

    private void failed(String worker, Exception why) {
        locked(() -> {
            moving = false;
            log("couldn't join " + worker + ": " + why.getMessage());
            if (now != null) gateway.cluster.send(now.name(), new Message.MoveFailed(account.uuid()));
            else recover();
        });
    }

    /** The player's worker is gone. Their game just waits while another worker gets ready. */
    private void recover() {
        if (now() - lostAt > RECOVER_MILLIS) {
            kick("The part of the server you were on crashed, and nothing could take over.");
            return;
        }
        gateway.cluster.later(300, () -> locked(() -> {
            if (now != null || moving) return;
            Optional<Message.Worker> worker = gateway.cluster.workerAt(x, z, this);
            if (worker.isEmpty()) {
                recover();
                return;
            }
            gateway.cluster.send(worker.get().name(), new Message.RecoverPlayer(account.uuid(), new Message.Spot(Dimension.OVERWORLD, x, y, z, yaw, pitch)));
            join(worker.get());
        }));
    }

    /** A move that the player's game didn't send itself. Workers only allow one in each tick, so it gets its own. */
    private static void moveTo(Backend to, double x, double y, double z, float yaw, float pitch) throws IOException {
        to.net.queue(new byte[] {13});
        to.net.queue(Net.Out.packet(31).put(d -> {
            place(d, x, y, z, yaw, pitch);
            d.writeByte(0);
        }).done());
        to.net.send(new byte[] {13});
    }

    private static void place(DataOutputStream d, double x, double y, double z, float yaw, float pitch) throws IOException {
        d.writeDouble(x);
        d.writeDouble(y);
        d.writeDouble(z);
        d.writeFloat(yaw);
        d.writeFloat(pitch);
    }

    private void keepAlive() {
        gateway.cluster.later(1_000, new Runnable() {
            @Override
            public void run() {
                locked(() -> {
                    client.send(Net.Out.packet(45).put(d -> d.writeLong(now())).done());
                    gateway.cluster.later(KEEP_ALIVE_MILLIS, this);
                });
            }
        });
    }
}
