package dev.crosscurrent.map;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

class ChunkPictureTest {
    /** Writes Minecraft's format, only as far as a chunk needs it here. */
    private static void write(DataOutputStream out, Object value) throws IOException {
        switch (value) {
            case Byte b -> out.writeByte(b);
            case String s -> out.writeUTF(s);
            case long[] longs -> {
                out.writeInt(longs.length);
                for (long l : longs) out.writeLong(l);
            }
            case List<?> list -> {
                out.writeByte(list.isEmpty() ? 0 : type(list.getFirst()));
                out.writeInt(list.size());
                for (Object o : list) write(out, o);
            }
            case Map<?, ?> map -> {
                for (var e : map.entrySet()) {
                    out.writeByte(type(e.getValue()));
                    out.writeUTF((String) e.getKey());
                    write(out, e.getValue());
                }
                out.writeByte(0);
            }
            default -> throw new IllegalArgumentException(String.valueOf(value));
        }
    }

    private static int type(Object value) {
        return switch (value) {
            case Byte b -> 1;
            case String s -> 8;
            case List<?> l -> 9;
            case Map<?, ?> m -> 10;
            case long[] l -> 12;
            default -> throw new IllegalArgumentException(String.valueOf(value));
        };
    }

    private static byte[] file(Object chunk) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            out.writeByte(10);
            out.writeUTF("");
            write(out, chunk);
        }
        return bytes.toByteArray();
    }

    private static Map<String, Object> section(int y, List<?> palette, long[] data) {
        Map<String, Object> states = new TreeMap<>(Map.of("palette", palette));
        if (data != null) states.put("data", data);
        return Map.of("Y", (byte) y, "block_states", states);
    }

    @Test
    void theHighestBlockCountsAndWaterAndAirAreSeenThrough() throws IOException {
        // All three ways that Minecraft 26 writes a block, and the one before that.
        List<?> palette = List.of(Map.of("", "minecraft:air"), Map.of("id", "minecraft:oak_leaves", "properties", Map.of("distance", "1")),
                Map.of("Name", "minecraft:water"), Map.of("", "minecraft:glass"));
        long[] data = new long[256]; // 4 bits for each block, 16 blocks in a long.
        data[0] = 1L << 4 * 3; // Leaves at x 3, y 0, z 0.
        for (int y = 0; y < 5; y++) data[y * 16] |= 2L << 4 * 5; // Water 5 deep at x 5.
        data[16 * 15 + 1] = 3L << 4 * 7; // Glass at x 7, y 15, z 1.
        ChunkPicture p = ChunkPicture.of((byte) 2, file(Map.of("sections", List.of(section(-1, List.of("minecraft:stone"), null), section(0, palette, data),
                section(1, List.of("minecraft:air"), null)))));
        int stone = Colors.of("minecraft:stone");
        assertEquals(0x707070, stone);
        assertEquals(stone, p.colors()[0]);
        assertEquals(-1, p.heights()[0]);
        assertEquals(Colors.of("oak_leaves"), p.colors()[3]);
        assertEquals(0, p.heights()[3]);
        assertEquals(stone, p.colors()[5]);
        assertEquals(5, p.water()[5]);
        assertEquals(stone, p.colors()[16 + 7]);
        assertNotEquals(p.color(0, (short) -1), p.color(5, (short) -1), "Water over it changes how it looks");
        assertNotEquals(p.color(0, (short) -1), p.color(0, (short) -3), "Hills can be seen");
    }

    @Test
    void sixteenBlocksInAPaletteStillFitInFourBitsAndMoreDont() throws IOException {
        for (int size : new int[] {16, 17}) {
            List<String> palette = new java.util.ArrayList<>(java.util.Collections.nCopies(size, "minecraft:dirt"));
            palette.set(size - 1, "minecraft:snow_block");
            int bits = size == 16 ? 4 : 5;
            int each = 64 / bits;
            long[] data = new long[Math.ceilDiv(4096, each)];
            int number = 15 << 8 | 40; // The top layer.
            data[number / each] = (size - 1L) << number % each * bits;
            ChunkPicture p = ChunkPicture.of((byte) 2, file(Map.of("sections", List.of(section(4, palette, data)))));
            for (int i = 0; i < 256; i++) assertEquals(Colors.of(i == 40 ? "snow_block" : "dirt"), p.colors()[i], size + " " + i);
            assertEquals(79, p.heights()[40]);
        }
    }

    @Test
    void aDamagedChunkIsOnlyAnIOException() {
        assertThrows(IOException.class, () -> ChunkPicture.of((byte) 2, new byte[] {1, 2, 3}));
        assertThrows(IOException.class, () -> ChunkPicture.of((byte) 3, new byte[] {10, 0, 0, 9, 0, 1, 'a', 10, -1, -1, -1, -1}));
        assertThrows(IOException.class, () -> ChunkPicture.of((byte) 2, file(Map.of("sections", "none"))));
        assertThrows(IOException.class, () -> ChunkPicture.of((byte) 9, new byte[0]));
    }
}
