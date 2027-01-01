package dev.crosscurrent.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SharedClockTest {
    private final SharedClock clock = new SharedClock();

    @Test
    void theMachinesOwnClockDoesntMatter() {
        assertFalse(clock.isKnown());
        assertFalse(clock.isExact(0));
        clock.measured(1_000, 1_004, 5_000_000); // Here it's 1970, and the answer took 4 ms.
        assertTrue(clock.isExact(1_004));
        assertEquals(5_000_002, clock.now(1_004));
        assertEquals(5_001_002, clock.now(2_004));
    }

    @Test
    void aSlowAnswerDoesntMakeItWorse() {
        clock.measured(1_000, 1_002, 5_000_001);
        clock.measured(2_000, 2_300, 5_001_290); // Most of the way was one way, so its middle is 139 ms off.
        assertEquals(5_001_300, clock.now(2_300));
        assertTrue(clock.isExact(2_300));
    }

    @Test
    void onlySlowAnswersArentExactEnough() {
        for (int i = 0; i < 100; i++) clock.measured(i * 1_000, i * 1_000 + 80, 5_000_040 + i * 1_000);
        assertTrue(clock.isKnown());
        assertFalse(clock.isExact(99_080));
        assertTrue(clock.isGoodEnough(99_080)); // But land can move, with a bit more waiting.
        assertEquals(41 - 25, clock.extraAt(99_080), 2);
    }

    /** The clock stands still instead of going back, and then it's ahead for a moment. */
    @Test
    void beingAheadCountsToo() {
        clock.measured(0, 300, 5_000_000);
        long before = clock.now(300);
        clock.measured(301, 303, 5_000_100);
        assertEquals(before, clock.now(303));
        assertEquals(before - 5_000_101 + 2 - 25, clock.extraAt(303), 1);
    }

    /** Like real Wi-Fi: usually fine, but one in four messages is held up. Asking five times a second is what makes it work. */
    @Test
    void wifiIsExactEnoughIfItAsksOften() {
        Random random = new Random(3);
        long exact = 0, all = 0;
        for (double real = 0, next = 0; real < 600_000; real = next) {
            double there = wifi(random), back = wifi(random);
            clock.measured((long) real, (long) (real + there + back), 5_000_000 + (long) (real + there));
            next = real + Math.max(200, there + back);
            if (real < 5_000) continue;
            all++;
            if (clock.isExact((long) next)) exact++;
        }
        assertTrue(exact > all * 0.999, exact + " of " + all);
    }

    private static double wifi(Random random) {
        return random.nextDouble(5, 25) + (random.nextInt(4) == 0 ? random.nextDouble(40, 200) : 0);
    }

    @Test
    void withoutAnswersItGetsLessExact() {
        clock.measured(0, 2, 5_000_001);
        assertTrue(clock.isExact(40_000));
        assertFalse(clock.isExact(60_000));
    }

    /** What the error says is always true, whatever the network does and even if the counter here runs a bit fast. */
    @Test
    void theErrorIsNeverTooSmall() {
        Random random = new Random(7);
        for (int run = 0; run < 50; run++) {
            SharedClock c = new SharedClock();
            double speed = 1 + (random.nextDouble() - 0.5) * 0.0008;
            long start = random.nextInt(1_000_000);
            long last = 0;
            for (double real = 0; real < 200_000; real += 1_000) {
                double there = random.nextDouble() * random.nextInt(60);
                double back = random.nextDouble() * random.nextInt(60);
                c.measured(start + (long) (real * speed), start + (long) ((real + there + back) * speed), 9_000_000 + (long) (real + there));
                for (double later = there + back; later < 1_000; later += 200) {
                    long here = start + (long) ((real + later) * speed);
                    long truth = 9_000_000 + (long) (real + later);
                    assertTrue(Math.abs(c.at(here) - truth) <= c.errorAt(here) + 1, "At " + real);
                    long now = c.now(here);
                    assertTrue(now >= last, "It went back");
                    last = now;
                }
            }
        }
    }

    /** A paused VM doesn't count, so afterwards its leases have to be over right away. */
    @Test
    void afterAPauseTheLeasesAreOver() {
        HeldLeases held = new HeldLeases("a", LeaseSettings.DEFAULT);
        Region region = new Region(Dimension.OVERWORLD, 0, 0, 11, 15);
        clock.measured(0, 2, 5_000_001);
        held.granted(new Lease(1, region, "a"), clock.now(2));
        assertEquals(1, held.running(clock.now(1_000)).size());
        assertEquals(0, clock.measured(1_100, 1_102, 5_061_101)); // Paused for a minute.
        assertEquals(List.of(), held.running(clock.now(1_102)));
        assertEquals(List.of(), held.toRenew(clock.now(1_102)));
    }

    /** Otherwise the worker would think that it may keep the land for an hour longer. */
    @Test
    void whenTheMastersClockGoesBackTheLeasesStillEndInTime() {
        HeldLeases held = new HeldLeases("a", LeaseSettings.DEFAULT);
        Region region = new Region(Dimension.OVERWORLD, 0, 0, 11, 15);
        clock.measured(0, 2, 5_000_001);
        held.granted(new Lease(1, region, "a"), clock.now(2));
        clock.now(1_000);
        long back = clock.measured(1_000, 1_002, 5_001_001 - 3_600_000);
        assertEquals(3_600_000, back, 5);
        held.clockWentBack(back);
        assertEquals(1, held.running(clock.now(1_002)).size());
        assertEquals(1, held.running(clock.now(9_900)).size());
        assertEquals(List.of(), held.running(clock.now(10_050)));
    }

    @Test
    void aSmallStepBackIsHidden() {
        clock.measured(0, 40, 5_000_035);
        long before = clock.now(1_000);
        assertEquals(0, clock.measured(1_000, 1_002, 5_000_990));
        assertEquals(before, clock.now(1_002));
        assertTrue(clock.now(1_100) > before);
    }
}
