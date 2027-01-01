package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HeldLeasesTest {
    private static final Region ALL = Region.between(Dimension.OVERWORLD, 0, 0, 15, 15);
    private final HeldLeases a = new HeldLeases("a", LeaseSettings.DEFAULT);

    private void change(Change c) {
        assertTrue(a.prepare(c, c.executeAt() - 500));
        a.committed(c);
    }

    @Test
    void theHalfThatStaysNeverStops() {
        a.granted(new Lease(1, ALL, "a"), 0);
        Lease stays = new Lease(2, ALL.splitAtX(8).get(0), "a");
        change(new Change(4, List.of(new Lease(1, ALL, "a")), List.of(stays, new Lease(3, ALL.splitAtX(8).get(1), "b")), 1_000));
        assertEquals(List.of(new Lease(1, ALL, "a")), a.running(999));
        assertEquals(List.of(stays), a.running(1_000));
        assertEquals(Set.of(1L), a.follows(2));
        assertEquals(Set.of(), a.follows(1));
    }

    @Test
    void piecesOfOneWorkerJoinWithoutABreak() {
        List<Region> halves = ALL.splitAtZ(8);
        Lease north = new Lease(1, halves.get(0), "a"), south = new Lease(2, halves.get(1), "a"), both = new Lease(3, ALL, "a");
        a.granted(north, 0);
        a.granted(south, 0);
        change(new Change(4, List.of(north, south), List.of(both), 1_000));
        assertEquals(List.of(both), a.running(1_000));
        assertEquals(Set.of(1L, 2L), a.follows(3));
    }

    /** Someone else ran a part of it until now, so it waits, and everything has to be loaded. */
    @Test
    void landFromSomeoneElseIsntTakenForItsOwn() {
        List<Region> halves = ALL.splitAtZ(8);
        Lease north = new Lease(1, halves.get(0), "a");
        a.granted(north, 0);
        change(new Change(4, List.of(north, new Lease(2, halves.get(1), "b")), List.of(new Lease(3, ALL, "a")), 1_000));
        assertTrue(a.running(1_000).isEmpty());
        assertFalse(a.running(1_000 + LeaseSettings.DEFAULT.margin()).isEmpty());
        assertEquals(Set.of(), a.follows(3));
    }

    /** It stops its old land earlier and starts new land later, but its own land never stands still. */
    @Test
    void whoDoesntKnowTheTimeWellStaysAwayLonger() {
        List<Region> halves = ALL.splitAtX(8);
        a.granted(new Lease(1, ALL, "a"), 0);
        Lease stays = new Lease(2, halves.get(0), "a");
        Change cut = new Change(4, List.of(new Lease(1, ALL, "a")), List.of(stays, new Lease(3, halves.get(1), "b")), 1_000);
        assertTrue(a.prepare(cut, 500, 80));
        a.committed(cut, 80);
        assertEquals(List.of(new Lease(1, ALL, "a")), a.running(919));
        assertEquals(List.of(stays), a.running(920));

        HeldLeases b = new HeldLeases("b", LeaseSettings.DEFAULT);
        assertTrue(b.prepare(cut, 500, 80));
        b.committed(cut, 80);
        assertEquals(List.of(), b.running(1_179));
        assertEquals(1, b.running(1_180).size());
    }
}
