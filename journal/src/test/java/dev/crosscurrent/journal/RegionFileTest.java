package dev.crosscurrent.journal;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionFileTest {
    @TempDir Path folder;
    private Path file;

    @BeforeEach
    void setUp() {
        file = folder.resolve("region/r.-1.0.mca");
    }

    private static ChunkPos chunk(int x, int z) {
        return new ChunkPos(Dimension.OVERWORLD, x, z);
    }

    private static ChunkData random(Random random, int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return new ChunkData(ChunkData.ZLIB, bytes);
    }

    @Test
    void missingIsEmptyButDamagedIsNot() throws IOException {
        assertTrue(RegionFile.read(file, chunk(-1, 0)).isEmpty());
        ChunkData data = ChunkData.compress("a chunk".getBytes());
        RegionFile.write(file, Map.of(chunk(-1, 0), Optional.of(data)), 5);
        assertEquals("a chunk", new String(RegionFile.read(file, chunk(-1, 0)).orElseThrow().decompress()));
        assertTrue(RegionFile.read(file, chunk(-2, 0)).isEmpty());

        byte[] all = Files.readAllBytes(file);
        assertEquals(5, ByteBuffer.wrap(all).getInt(4096 + 31 * 4), "when it was saved");
        ByteBuffer.wrap(all).putInt(8192, 1_000_000);
        Files.write(file, all);
        assertThrows(IOException.class, () -> RegionFile.read(file, chunk(-1, 0)));
    }

    /** Many rounds of growing, shrinking and removing chunks, also huge ones. */
    @Test
    void keepsEveryChunkApart() throws IOException {
        Random random = new Random(3);
        Map<ChunkPos, ChunkData> expected = new HashMap<>();
        for (int round = 0; round < 150; round++) {
            Map<ChunkPos, Optional<ChunkData>> changes = new HashMap<>();
            for (int i = random.nextInt(12); i >= 0; i--) {
                int length = random.nextInt(40) == 0 ? 1_040_000 + random.nextInt(20_000) : random.nextInt(30_000);
                changes.put(chunk(-32 + random.nextInt(8), random.nextInt(8)),
                        random.nextInt(5) == 0 ? Optional.empty() : Optional.of(random(random, length)));
            }
            RegionFile.write(file, changes, round);
            changes.forEach((c, d) -> {
                if (d.isPresent()) expected.put(c, d.get());
                else expected.remove(c);
            });
            for (int x = -32; x < -24; x++) {
                for (int z = 0; z < 8; z++) {
                    assertEquals(Optional.ofNullable(expected.get(chunk(x, z))), RegionFile.read(file, chunk(x, z)));
                }
            }
            checkNoOverlap();
        }
        long own = Files.list(file.getParent()).filter(f -> f.toString().endsWith(".mcc")).count();
        assertEquals(expected.values().stream().filter(d -> d.bytes().length + 5 > 255 * 4096).count(), own);
    }

    private void checkNoOverlap() throws IOException {
        byte[] all = Files.readAllBytes(file);
        assertEquals(0, all.length % 4096);
        BitSet used = new BitSet();
        used.set(0, 2);
        for (int i = 0; i < 1024; i++) {
            int place = ByteBuffer.wrap(all).getInt(i * 4);
            for (int s = place >>> 8; s < (place >>> 8) + (place & 0xff); s++) {
                assertFalse(used.get(s), "two chunks in one spot");
                used.set(s);
            }
        }
    }

    /** If it crashes before the list at the start is changed, every old chunk is still there. */
    @Test
    void neverWritesOverTheOldCopy() throws IOException {
        Random random = new Random(4);
        Map<ChunkPos, Optional<ChunkData>> old = new HashMap<>();
        for (int i = 0; i < 30; i++) old.put(chunk(-32 + i, 1), Optional.of(random(random, random.nextInt(20_000))));
        RegionFile.write(file, old, 1);
        byte[] list = java.util.Arrays.copyOf(Files.readAllBytes(file), 8192);

        Map<ChunkPos, Optional<ChunkData>> changed = new HashMap<>();
        for (int i = 0; i < 30; i += 2) changed.put(chunk(-32 + i, 1), Optional.of(random(random, random.nextInt(20_000))));
        RegionFile.write(file, changed, 2);
        byte[] crashed = Files.readAllBytes(file);
        System.arraycopy(list, 0, crashed, 0, 8192);
        Files.write(file, crashed);
        for (var e : old.entrySet()) assertEquals(e.getValue(), RegionFile.read(file, e.getKey()));
    }
}
