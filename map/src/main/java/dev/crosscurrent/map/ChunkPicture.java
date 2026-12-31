package dev.crosscurrent.map;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** One chunk from above: for each of its 16 by 16 blocks the color of the highest one, how high it is, and how much water is on it. */
record ChunkPicture(int[] colors, short[] heights, byte[] water) {
    private static final int BLOCKS = 256;
    static final short NOTHING = Short.MIN_VALUE;

    /** The bytes the way they are in a region file. */
    static ChunkPicture of(byte compression, byte[] data) throws IOException {
        InputStream bytes = new ByteArrayInputStream(data);
        InputStream open = switch (compression) {
            case 1 -> new GZIPInputStream(bytes);
            case 2 -> new InflaterInputStream(bytes);
            case 3 -> bytes;
            default -> throw new IOException("Unknown compression " + compression);
        };
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(open, 1 << 14))) {
            return of(Nbt.read(in));
        } catch (ClassCastException | IndexOutOfBoundsException e) {
            throw new IOException("Broken chunk", e);
        }
    }

    private record Section(int bottom, int[] palette, boolean[] isWater, long[] data) {}

    @SuppressWarnings("unchecked")
    private static ChunkPicture of(Map<String, Object> chunk) {
        List<Section> sections = ((List<Map<String, Object>>) chunk.getOrDefault("sections", List.of())).stream()
                .filter(s -> s.get("block_states") != null)
                .map(s -> section(((Number) s.get("Y")).intValue(), (Map<String, Object>) s.get("block_states")))
                .filter(s -> Arrays.stream(s.palette).anyMatch(c -> c != Colors.NONE))
                .sorted(Comparator.comparingInt((Section s) -> -s.bottom)).toList();
        int[] colors = new int[BLOCKS];
        short[] heights = new short[BLOCKS];
        byte[] water = new byte[BLOCKS];
        Arrays.fill(heights, NOTHING);
        int left = BLOCKS;
        for (Section s : sections) {
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(s.palette.length - 1));
            int each = 64 / bits;
            long mask = (1L << bits) - 1;
            for (int y = 15; y >= 0 && left > 0; y--) {
                for (int i = 0; i < BLOCKS; i++) {
                    if (heights[i] != NOTHING) continue;
                    int number = y << 8 | i;
                    int block = s.data == null ? 0 : (int) (s.data[number / each] >>> number % each * bits & mask);
                    int color = s.palette[block];
                    if (color == Colors.NONE) continue;
                    if (s.isWater[block]) {
                        if (water[i] < Byte.MAX_VALUE) water[i]++;
                        continue; // What's under it shows through.
                    }
                    colors[i] = color;
                    heights[i] = (short) (s.bottom + y);
                    left--;
                }
            }
        }
        return new ChunkPicture(colors, heights, water);
    }

    private static Section section(int number, Map<String, Object> states) {
        List<?> blocks = (List<?>) states.get("palette");
        int[] palette = new int[blocks.size()];
        boolean[] isWater = new boolean[blocks.size()];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = Colors.of(name(blocks.get(i)));
            isWater[i] = palette[i] == Colors.WATER;
        }
        return new Section(number * 16, palette, isWater, (long[]) states.get("data"));
    }

    /** Minecraft 26 only writes the name of a block that has no properties. Before, it was always the longer way. */
    private static String name(Object block) {
        if (block instanceof String s) return s;
        Map<?, ?> all = (Map<?, ?>) block;
        for (String key : new String[] {"id", "Name", ""}) if (all.get(key) instanceof String s) return s;
        return "";
    }

    /** The color of one block, brighter or darker than the one north of it, so hills can be seen. */
    int color(int i, short north) {
        if (heights[i] == NOTHING) return water[i] > 0 ? shade(Colors.WATER, 0.6) : 0;
        if (water[i] > 0) {
            double deep = Math.min(1, 0.45 + water[i] * 0.04);
            return mix(shade(colors[i], 0.8), shade(Colors.WATER, 0.95 - Math.min(20, water[i]) * 0.018), deep);
        }
        int up = north == NOTHING ? 0 : Math.clamp(heights[i] - north, -3, 3);
        return shade(colors[i], up == 0 ? 0.88 : up > 0 ? 0.94 + up * 0.02 : 0.78 + up * 0.03);
    }

    private static int shade(int color, double light) {
        return mix(0, color, light);
    }

    private static int mix(int a, int b, double share) {
        int all = 0xff;
        for (int shift = 16; shift >= 0; shift -= 8) {
            all = all << 8 | (int) ((a >> shift & 255) * (1 - share) + (b >> shift & 255) * share);
        }
        return all;
    }
}
