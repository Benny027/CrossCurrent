package dev.crosscurrent.gateway;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The chunks that a player's game has, exactly the way they were sent. When the player goes to another worker, only
 * those that are different have to be sent again. As soon as anything in a chunk changes, it doesn't count anymore.
 */
final class Seen {
    private final Map<Long, byte[]> chunks = new HashMap<>();
    /** Chunks that wait for a switch, so they're only looked at once. */
    private final Map<byte[], byte[]> waiting = new IdentityHashMap<>();
    private int viewDistance;

    /** How far the player can see. The game throws chunks away when this changes. */
    void viewDistance(int now) {
        if (now != viewDistance) chunks.clear();
        viewDistance = now;
    }

    /** Everything that's sent to the player, in that order. */
    void sent(int id, byte[] packet) {
        ByteBuffer b = ByteBuffer.wrap(packet);
        Net.varInt(b);
        switch (id) {
            case 46 -> {
                int x = b.getInt();
                int z = b.getInt();
                // The game only has room for a square of chunks. One that's this far away could be in the same place.
                int room = 2 * (Math.max(2, viewDistance) + 3) + 1;
                chunks.keySet().removeIf(k -> Math.max(Math.abs((int) (k >> 32) - x), Math.abs((int) (long) k - z)) >= room);
                byte[] ready = waiting.remove(packet);
                chunks.put(key(x, z), ready != null ? ready : hash(packet));
            }
            case 97 -> viewDistance(Net.varInt(b));
            case 38 -> { // forget: z comes first
                int z = b.getInt();
                chunks.remove(key(b.getInt(), z));
            }
            case 6, 8, 37 -> { // one block, or what's in it
                long at = b.getLong();
                chunks.remove(key((int) (at >> 38) >> 4, (int) (at << 26 >> 38) >> 4));
            }
            case 7 -> { // Pistons: the player's game moves the blocks by itself, also into the next chunk.
                long at = b.getLong();
                int x = (int) (at >> 38) >> 4;
                int z = (int) (at << 26 >> 38) >> 4;
                for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++) chunks.remove(key(x + i, z + j));
            }
            case 86 -> { // several blocks
                long at = b.getLong();
                chunks.remove(key((int) (at >> 42), (int) (at << 22 >> 42)));
            }
            case 49 -> { // light
                int x = Net.varInt(b);
                chunks.remove(key(x, Net.varInt(b)));
            }
            case 13, 50, 84, 120 -> chunks.clear(); // biomes, and everything that starts with an empty world
            default -> {}
        }
    }

    boolean has(byte[] chunk) {
        ByteBuffer b = ByteBuffer.wrap(chunk);
        Net.varInt(b);
        byte[] known = chunks.get(key(b.getInt(), b.getInt()));
        return known != null && Arrays.equals(known, waiting.computeIfAbsent(chunk, Seen::hash));
    }

    /** The switch is done, or it won't happen. */
    void nothingWaits() {
        waiting.clear();
    }

    private static long key(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }

    /** Of everything in the chunk. The height maps at the start come in another order from every worker, so they're sorted. */
    private static byte[] hash(byte[] packet) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            ByteBuffer b = ByteBuffer.wrap(packet);
            Net.varInt(b);
            b.position(b.position() + 8); // where it is
            Map<Integer, ByteBuffer> heights = new TreeMap<>();
            for (int left = Net.varInt(b); left > 0; left--) {
                int start = b.position();
                int kind = Net.varInt(b);
                int longs = Net.varInt(b);
                b.position(b.position() + longs * 8);
                heights.put(kind, ByteBuffer.wrap(packet, start, b.position() - start));
            }
            heights.values().forEach(hash::update);
            hash.update(b);
            return hash.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // Every Java has it.
        }
    }
}
