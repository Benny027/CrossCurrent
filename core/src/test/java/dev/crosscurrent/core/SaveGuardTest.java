package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SaveGuardTest {
    private static final Region HOME = Region.between(Dimension.OVERWORLD, 0, 0, 15, 15);
    private static final ChunkPos WEST = new ChunkPos(Dimension.OVERWORLD, 2, 2);
    private static final ChunkPos EAST = new ChunkPos(Dimension.OVERWORLD, 12, 2);
    private final SaveGuard guard = new SaveGuard();

    @Test
    void frozenWorkerCannotSaveOverTheNewOwner() {
        Lease old = new Lease(42, HOME, "a");
        assertTrue(guard.open(old));
        assertTrue(guard.accepts(42, WEST));
        assertTrue(guard.open(new Lease(43, HOME, "b")));
        assertFalse(guard.accepts(42, WEST));
        assertTrue(guard.accepts(43, WEST));
        assertFalse(guard.open(old), "it can't come back either");
    }

    @Test
    void oldOwnerCanFinishItsHalfUntilTheNewOneOpensIt() {
        List<Region> halves = HOME.splitAtX(8);
        guard.open(new Lease(42, HOME, "a"));
        guard.open(new Lease(43, halves.get(0), "a"));
        assertFalse(guard.accepts(42, WEST));
        assertTrue(guard.accepts(42, EAST));
        assertFalse(guard.isSealed(halves.get(1)));
        guard.seal(42);
        assertTrue(guard.isSealed(halves.get(1)));
        assertFalse(guard.accepts(42, EAST));
        guard.open(new Lease(44, halves.get(1), "b"));
        assertTrue(guard.accepts(44, EAST));
        assertFalse(guard.accepts(44, WEST), "not its region");
    }

    @Test
    void askingTwiceIsFineButASealedLeaseStaysClosed() {
        Lease lease = new Lease(42, HOME, "a");
        assertTrue(guard.open(lease));
        assertTrue(guard.open(lease));
        guard.seal(42);
        assertFalse(guard.open(lease));
        assertFalse(guard.accepts(42, WEST));
    }
}
