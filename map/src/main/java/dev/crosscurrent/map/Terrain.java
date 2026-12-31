package dev.crosscurrent.map;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/**
 * The world from above. It gets chunks from the storage: first what's in view and wasn't seen yet, and later the same ones
 * again, to see what changed. Only used from Swing's thread.
 */
final class Terrain {
    /** Chunks on each side of one picture. */
    private static final int SIDE = 32;
    private static final int MOST_WAITING = 64;
    /** How often it looks for something to do, and how many known chunks it may ask for again each time. */
    static final int LOOK_MILLIS = 100;
    private static final int AGAIN = 8;
    private static final long NEAR_PLAYERS_AGAIN = 3_000;
    private static final long AGAIN_AFTER = 30_000;
    /** How far from the middle of the view it loads, in chunks. More wouldn't show anything at that size. */
    private static final int FAR = 80;
    private static final int MOST_TILES = 150;

    private static final class Tile {
        final BufferedImage image = new BufferedImage(SIDE * 16, SIDE * 16, BufferedImage.TYPE_INT_ARGB);
        final Chunk[] chunks = new Chunk[SIDE * SIDE];
    }

    private static final class Chunk {
        ChunkPicture picture;
        long checksum;
        long askedAt;
        boolean waiting;
    }

    private final Map<Long, Tile> tiles = new HashMap<>();
    private final Consumer<Runnable> swing;
    private final Runnable changed;
    private int waiting;

    /** Swing runs something on its own thread, and changed is called when there's something new to draw. */
    Terrain(Consumer<Runnable> swing, Runnable changed) {
        this.swing = swing;
        this.changed = changed;
    }

    private static long key(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }

    private Tile tile(int chunkX, int chunkZ) {
        return tiles.get(key(Math.floorDiv(chunkX, SIDE), Math.floorDiv(chunkZ, SIDE)));
    }

    private Chunk chunk(int x, int z) {
        Tile t = tile(x, z);
        return t == null ? null : t.chunks[Math.floorMod(z, SIDE) * SIDE + Math.floorMod(x, SIDE)];
    }

    /** View is in blocks. Players say where things probably change. */
    void look(Link storage, Region area, Rectangle view, List<Message.Online> players, long now) {
        if (storage == null || !storage.isOpen() || waiting >= MOST_WAITING) return;
        int middleX = (int) Math.floor(view.getCenterX()) >> 4;
        int middleZ = (int) Math.floor(view.getCenterY()) >> 4;
        int minX = Math.max(area.minX(), Math.max(view.x >> 4, middleX - FAR));
        int maxX = Math.min(area.maxX(), Math.min(view.x + view.width >> 4, middleX + FAR));
        int minZ = Math.max(area.minZ(), Math.max(view.y >> 4, middleZ - FAR));
        int maxZ = Math.min(area.maxZ(), Math.min(view.y + view.height >> 4, middleZ + FAR));
        Set<Long> nearPlayers = new HashSet<>();
        for (Message.Online p : players) {
            for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) nearPlayers.add(key((p.x() >> 4) + dx, (p.z() >> 4) + dz));
        }
        List<int[]> fresh = new ArrayList<>();
        List<int[]> again = new ArrayList<>();
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                Chunk c = chunk(x, z);
                if (c == null) {
                    fresh.add(new int[] {x, z});
                } else if (!c.waiting) {
                    boolean near = nearPlayers.contains(key(x, z));
                    if (now - c.askedAt > (near ? NEAR_PLAYERS_AGAIN : AGAIN_AFTER)) again.add(new int[] {x, z, near ? 0 : 1});
                }
            }
        }
        fresh.sort(Comparator.comparingInt(c -> Math.max(Math.abs(c[0] - middleX), Math.abs(c[1] - middleZ))));
        again.sort(Comparator.<int[]>comparingInt(c -> c[2]).thenComparingLong(c -> chunk(c[0], c[1]).askedAt));
        for (int[] c : fresh) {
            if (waiting >= MOST_WAITING) return;
            ask(storage, c[0], c[1], now);
        }
        for (int[] c : again.subList(0, Math.min(AGAIN, again.size()))) {
            if (waiting >= MOST_WAITING) return;
            ask(storage, c[0], c[1], now);
        }
        forgetFar(middleX, middleZ);
    }

    private void ask(Link storage, int x, int z, long now) {
        Tile t = tiles.computeIfAbsent(key(Math.floorDiv(x, SIDE), Math.floorDiv(z, SIDE)), k -> new Tile());
        int slot = Math.floorMod(z, SIDE) * SIDE + Math.floorMod(x, SIDE);
        if (t.chunks[slot] == null) t.chunks[slot] = new Chunk();
        Chunk c = t.chunks[slot];
        c.waiting = true;
        c.askedAt = now;
        waiting++;
        long before = c.checksum;
        storage.ask(new Message.LoadChunk(Message.Kind.BLOCKS, new ChunkPos(Dimension.OVERWORLD, x, z))).thenApplyAsync(answer -> {
            Message.Loaded l = (Message.Loaded) answer;
            CRC32C crc = new CRC32C();
            crc.update(l.data());
            long checksum = crc.getValue() << 32 | l.data().length;
            if (!l.found() || checksum == before) return new Chunk();
            Chunk next = new Chunk();
            try {
                next.picture = ChunkPicture.of(l.compression(), l.data());
            } catch (java.io.IOException e) {
                System.err.println("Can't show chunk " + x + ", " + z + ": " + e.getMessage());
            }
            next.checksum = checksum;
            return next;
        }).whenComplete((next, error) -> swing.accept(() -> {
            waiting--;
            c.waiting = false;
            if (error != null) {
                if (c.picture == null) t.chunks[slot] = null; // Never seen, so it's asked for again right away.
            } else if (next.picture != null) {
                c.picture = next.picture;
                c.checksum = next.checksum;
                draw(x, z);
                draw(x, z + 1); // Its first row looks at how high this one is.
                changed.run();
            }
        }));
    }

    private void draw(int x, int z) {
        Chunk c = chunk(x, z);
        if (c == null || c.picture == null) return;
        Chunk north = chunk(x, z - 1);
        int[] pixels = new int[256];
        for (int i = 0; i < 256; i++) {
            short above = i >= 16 ? c.picture.heights()[i - 16] : north == null || north.picture == null ? ChunkPicture.NOTHING : north.picture.heights()[i + 240];
            pixels[i] = c.picture.color(i, above);
        }
        tile(x, z).image.setRGB(Math.floorMod(x, SIDE) * 16, Math.floorMod(z, SIDE) * 16, 16, 16, pixels, 0, 16);
    }

    private void forgetFar(int middleX, int middleZ) {
        while (tiles.size() > MOST_TILES) {
            tiles.remove(tiles.keySet().stream().max(Comparator.comparingLong(k ->
                    Math.max(Math.abs((k >> 32) * SIDE - middleX), Math.abs((long) (int) (long) k * SIDE - middleZ)))).orElseThrow());
        }
    }

    /** G is in blocks. */
    void paint(Graphics2D g, Rectangle view) {
        int size = SIDE * 16;
        tiles.forEach((k, t) -> {
            int x = (int) (k >> 32) * size;
            int z = (int) (long) k * size;
            if (view.intersects(x, z, size, size)) g.drawImage(t.image, x, z, null);
        });
    }

    int seen() {
        return (int) tiles.values().stream().flatMap(t -> Arrays.stream(t.chunks)).filter(c -> c != null && c.picture != null).count();
    }
}
