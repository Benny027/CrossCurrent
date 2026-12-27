import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;

/** A pretend player that flies back and forth over the border and counts everything a real one would notice. */
final class Bot {
    static final Set<Integer> MOVES = Set.of(35, 51, 52, 54, 81, 97, 99, 123, 129);
    static final Map<String, Integer> seen = new TreeMap<>();
    static final Set<Integer> entities = new HashSet<>();
    static final Set<Long> chunks = new HashSet<>();
    static double x, y, z;
    static boolean placed, failed;
    static int self, chunksGot;
    static long last, longestGap, longestBlank;

    static void note(String what) { seen.merge(what, 1, Integer::sum); }

    /** Name, how many crossings, how far to each side. */
    public static void main(String[] args) throws Exception {
        String name = args[0];
        int crossings = Integer.parseInt(args[1]);
        double far = Double.parseDouble(args[2]);
        Net net = new Net(new Socket(InetAddress.getLoopbackAddress(), 25565));
        net.queue(Net.Out.packet(0).varInt(Net.PROTOCOL).string("localhost").put(d -> d.writeShort(25565)).varInt(2).done());
        UUID uuid = Gateway.uuid(name);
        net.send(Net.Out.packet(0).string(name).put(d -> { d.writeLong(uuid.getMostSignificantBits()); d.writeLong(uuid.getLeastSignificantBits()); }).done());
        if (Net.id(net.read()) != 2) throw new IllegalStateException("Login failed");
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
        for (String bad : List.of("loading screen", "new login", "respawn", "snapped back", "kicked", "entity added twice", "update for unknown entity", "ticks with a hole in the world"))
            seen.putIfAbsent(bad, 0);
        System.out.println(name + ": " + crossed + " crossings, ended at x " + x + ", longest time without any packet " + longestGap / 1_000_000 + " ms, chunks received " + chunksGot
                + ", entities now " + entities.size());
        seen.forEach((k, v) -> System.out.println("  " + k + ": " + v));
        System.exit(failed ? 1 : 0);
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
