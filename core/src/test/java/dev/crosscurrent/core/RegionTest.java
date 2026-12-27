package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RegionTest {
    private static Region region(int x1, int z1, int x2, int z2) {
        return Region.between(Dimension.OVERWORLD, x1, z1, x2, z2);
    }

    @Test
    void blocksBelowZeroAreInTheRightChunk() {
        assertEquals(new ChunkPos(Dimension.OVERWORLD, -1, 0), ChunkPos.ofBlock(Dimension.OVERWORLD, -1, 15));
        assertEquals(new ChunkPos(Dimension.OVERWORLD, -2, 1), ChunkPos.ofBlock(Dimension.OVERWORLD, -17, 16));
    }

    @Test
    void anyTwoCornersWorkAndBothAreInside() {
        Region r = region(25, -4, 10, 3);
        assertEquals(region(10, 3, 25, -4), r);
        assertEquals(16 * 8, r.chunks());
        assertTrue(r.contains(new ChunkPos(Dimension.OVERWORLD, 10, -4)));
        assertTrue(r.contains(new ChunkPos(Dimension.OVERWORLD, 25, 3)));
        assertFalse(r.contains(new ChunkPos(Dimension.OVERWORLD, 26, 3)));
        assertFalse(r.contains(new ChunkPos(Dimension.NETHER, 10, -4)));
    }

    @Test
    void splitPartsMergeBack() {
        Region r = region(-8, -8, 7, 7);
        for (List<Region> parts : List.of(r.splitAtX(0), r.splitAtZ(-3))) {
            assertFalse(parts.get(0).overlaps(parts.get(1)));
            assertEquals(Optional.of(r), parts.get(0).merge(parts.get(1)));
            assertEquals(Optional.of(r), parts.get(1).merge(parts.get(0)));
        }
        assertThrows(IllegalArgumentException.class, () -> r.splitAtX(-8));
        assertThrows(IllegalArgumentException.class, () -> r.splitAtX(8));
    }

    @Test
    void onlyMergesIntoARectangle() {
        Region r = region(0, 0, 7, 7);
        assertTrue(r.merge(region(8, 0, 15, 8)).isEmpty(), "different height");
        assertTrue(r.merge(region(9, 0, 15, 7)).isEmpty(), "a gap between them");
        assertTrue(r.merge(region(8, 8, 15, 15)).isEmpty(), "only the corners touch");
        assertTrue(r.merge(region(4, 0, 15, 7)).isEmpty(), "overlapping");
        assertTrue(r.merge(Region.between(Dimension.NETHER, 8, 0, 15, 7)).isEmpty(), "another dimension");
    }

    @Test
    void withoutLeavesExactlyTheOtherChunks() {
        Random random = new Random(1);
        for (int i = 0; i < 2000; i++) {
            Region a = region(random.nextInt(8), random.nextInt(8), random.nextInt(8), random.nextInt(8));
            Region b = region(random.nextInt(8), random.nextInt(8), random.nextInt(8), random.nextInt(8));
            List<Region> left = a.without(b);
            for (int x = 0; x < 8; x++) {
                for (int z = 0; z < 8; z++) {
                    ChunkPos chunk = new ChunkPos(Dimension.OVERWORLD, x, z);
                    long times = left.stream().filter(r -> r.contains(chunk)).count();
                    assertEquals(a.contains(chunk) && !b.contains(chunk) ? 1 : 0, times);
                }
            }
        }
    }
}
