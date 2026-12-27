package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.LeaseTable.Placement;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LeaseTableTest {
    private static final Region HOME = Region.between(Dimension.OVERWORLD, 0, 0, 15, 15);
    private final LeaseTable table = new LeaseTable(LeaseSettings.DEFAULT, 42);

    @Test
    void renewingKeepsTheVersion() {
        Lease lease = table.grant(HOME, "a", 0);
        for (long now = 3000; now < 60_000; now += 3000) {
            assertEquals(Set.of(42L), table.renew("a", List.of(42L), now));
            assertTrue(table.advance(now).expired().isEmpty());
        }
        assertEquals(List.of(lease), table.leases());
    }

    @Test
    void eachLeaseExpiresOnItsOwn() {
        Lease first = table.grant(HOME, "a", 0);
        Lease second = table.grant(Region.between(Dimension.NETHER, 0, 0, 15, 15), "a", 0);
        assertFalse(table.anyEndsBy(10_099));
        assertTrue(table.anyEndsBy(10_100));
        table.renew("a", List.of(second.version()), 5000);
        assertEquals(List.of(first), table.advance(10_100).expired());
        assertFalse(table.anyEndsBy(15_099)); // The first one ended already, so it no longer counts.
        assertTrue(table.renew("a", List.of(first.version()), 10_101).isEmpty());
        assertTrue(table.ownerOf(new ChunkPos(Dimension.OVERWORLD, 3, 3)).isEmpty());

        Lease next = table.reassign(first.version(), "b", 10_200);
        assertTrue(next.version() > second.version());
        assertEquals(Optional.of(next), table.ownerOf(new ChunkPos(Dimension.OVERWORLD, 3, 3)));
    }

    @Test
    void nobodyElseCanRenewOrTakeALease() {
        table.grant(HOME, "a", 0);
        assertTrue(table.renew("b", List.of(42L), 1).isEmpty());
        assertThrows(IllegalStateException.class, () -> table.reassign(42, "b", 1));
        assertThrows(IllegalArgumentException.class, () -> table.grant(Region.between(Dimension.OVERWORLD, 15, 15, 20, 20), "b", 1));
    }

    @Test
    void splitHappensAllAtOnceWhenDue() {
        Lease old = table.grant(HOME, "a", 0);
        List<Region> halves = HOME.splitAtX(8);
        Change change = table.schedule(List.of(42L),
                List.of(new Placement(halves.get(0), "a"), new Placement(halves.get(1), "b")), 2000, 0);
        assertTrue(table.confirm(change.id(), "a", 500).isEmpty());
        assertEquals(Optional.of(change), table.confirm(change.id(), "b", 600));
        assertFalse(table.cancel(change.id()), "committed");

        table.advance(1999);
        assertEquals(List.of(old), table.leases());
        assertEquals(List.of(change), table.advance(2000).executed());
        assertEquals(change.starts(), table.leases());
    }

    @Test
    void cancelledWhenSomeoneIsNotReady() {
        Lease old = table.grant(HOME, "a", 0);
        Change change = table.schedule(List.of(42L), List.of(new Placement(HOME, "b")), 2000, 0);
        table.confirm(change.id(), "a", 500);
        assertTrue(table.confirm(change.id(), "b", 2000).isEmpty(), "too late");
        assertEquals(List.of(change), table.advance(2000).cancelled());
        assertEquals(List.of(old), table.leases());
        // It can be tried again.
        table.schedule(List.of(42L), List.of(new Placement(HOME, "b")), 4000, 2000);
    }

    @Test
    void lostWorkerCancelsItsChangesAndKeepsItsLandUntilItMustHaveStopped() {
        Lease old = table.grant(HOME, "a", 0);
        Change change = table.schedule(List.of(42L), List.of(new Placement(HOME, "b")), 2000, 0);
        assertEquals(List.of(change), table.workerLost("a"));
        assertThrows(IllegalStateException.class, () -> table.reassign(42, "c", 100), "It may still run it");
        assertEquals(List.of(old), table.advance(10_100).expired());
        assertEquals("c", table.reassign(42, "c", 10_100).worker());
    }

    @Test
    void refusesGapsOverlapsSliversAndTwoChangesAtOnce() {
        table.grant(HOME, "a", 0);
        List<Region> halves = HOME.splitAtX(8);
        refuse(new Placement(halves.get(0), "a"));
        refuse(new Placement(HOME, "a"), new Placement(halves.get(1), "b"));
        refuse(new Placement(Region.between(Dimension.OVERWORLD, 0, 0, 15, 16), "a"));
        refuse(new Placement(HOME.splitAtX(2).get(0), "a"), new Placement(HOME.splitAtX(2).get(1), "b"));
        table.schedule(List.of(42L), List.of(new Placement(HOME, "b")), 2000, 0);
        assertThrows(IllegalStateException.class,
                () -> table.schedule(List.of(42L), List.of(new Placement(HOME, "c")), 2000, 0));
    }

    private void refuse(Placement... to) {
        assertThrows(IllegalArgumentException.class, () -> table.schedule(List.of(42L), List.of(to), 2000, 0));
    }
}
