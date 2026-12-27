package dev.crosscurrent.journal;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.journal.ChunkKey.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalTest {
    private static final Region HOME = Region.between(Dimension.OVERWORLD, -16, -16, 15, 15);
    private static final ChunkKey WEST = blocks(-3, 2);
    private static final ChunkKey EAST = blocks(3, 2);
    @TempDir Path folder;

    static ChunkKey blocks(int x, int z) {
        return new ChunkKey(Kind.BLOCKS, new ChunkPos(Dimension.OVERWORLD, x, z));
    }

    static ChunkData data(String text) {
        return ChunkData.compress(text.getBytes());
    }

    static Map<ChunkKey, Optional<ChunkData>> one(ChunkKey key, String text) {
        return Map.of(key, Optional.of(data(text)));
    }

    static Journal open(Path folder) throws IOException {
        return new Journal(folder.resolve("journal"), WorldFiles.paper(folder, "world"));
    }

    private static String text(Journal journal, ChunkKey key) throws IOException {
        Optional<ChunkData> data = journal.load(key);
        return data.isEmpty() ? null : new String(data.get().decompress());
    }

    @Test
    void savesAreThereAfterOpeningAgain() throws IOException {
        try (Journal j = open(folder)) {
            assertNull(text(j, WEST), "it never makes a chunk by itself");
            assertTrue(j.open(new Lease(1, HOME, "a")).join());
            assertTrue(j.save(1, one(WEST, "first")).join());
            assertTrue(j.save(1, one(WEST, "second")).join());
            assertEquals("second", text(j, WEST));
        }
        try (Journal j = open(folder)) {
            assertEquals(new Journal.Recovery(1, 1, List.of(), 0), j.recovery());
            assertEquals("second", text(j, WEST));
            assertTrue(j.save(1, one(WEST, "third")).join(), "the lease is still good");
            assertEquals("third", text(j, WEST));
        }
    }

    @Test
    void oldLeasesStayShutOutEvenAfterCompactingAndOpeningAgain() throws IOException {
        List<Region> halves = HOME.splitAtX(0);
        try (Journal j = open(folder)) {
            j.open(new Lease(42, HOME, "a")).join();
            j.save(42, one(EAST, "a's last save")).join();
            assertTrue(j.open(new Lease(44, halves.get(1), "b")).join());
            assertEquals("a's last save", text(j, EAST), "the new owner gets it");
        }
        for (int round = 0; round < 3; round++) {
            try (Journal j = open(folder)) {
                assertFalse(j.save(42, one(EAST, "too late")).join());
                assertFalse(j.save(44, one(WEST, "not its half")).join());
                assertFalse(j.open(new Lease(43, HOME, "c")).join());
                assertTrue(j.save(42, one(WEST, "still a's " + round)).join());
                assertTrue(j.save(44, one(EAST, "b's " + round)).join());
                j.compact();
                assertEquals(0, j.waitingChunks());
                assertEquals("b's " + round, text(j, EAST));
                assertEquals("still a's " + round, text(j, WEST));
            }
        }
    }

    @Test
    void aSaveIsKeptCompletelyOrNotAtAll() throws IOException {
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, Map.of(WEST, Optional.of(data("w1")), EAST, Optional.of(data("e1")))).join();
            j.open(new Lease(2, HOME.splitAtX(0).get(1), "b")).join();
            assertFalse(j.save(1, Map.of(WEST, Optional.of(data("w2")), EAST, Optional.of(data("e2")))).join());
            assertEquals("w1", text(j, WEST));
            assertEquals("e1", text(j, EAST));
        }
    }

    @Test
    void sealedMeansNoMoreSaves() throws IOException {
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, one(WEST, "last")).join();
            j.seal(1).join();
            assertFalse(j.save(1, one(WEST, "after")).join());
            j.compact();
        }
        try (Journal j = open(folder)) {
            assertFalse(j.save(1, one(WEST, "after")).join());
            assertFalse(j.open(new Lease(1, HOME, "a")).join());
            assertEquals("last", text(j, WEST));
            assertTrue(j.open(new Lease(2, HOME, "b")).join());
        }
    }

    @Test
    void chunksCanBeTakenOut() throws IOException {
        ChunkKey entities = new ChunkKey(Kind.ENTITIES, WEST.chunk());
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, Map.of(WEST, Optional.of(data("blocks")), entities, Optional.of(data("a cow")))).join();
            j.compact();
            j.save(1, Map.of(entities, Optional.empty())).join();
            assertNull(text(j, entities));
        }
        try (Journal j = open(folder)) {
            assertNull(text(j, entities));
            j.compact();
            assertNull(text(j, entities));
            assertEquals("blocks", text(j, WEST));
        }
    }

    @Test
    void mistakesAreRefusedAndTheJournalGoesOn() throws IOException {
        Journal j = open(folder);
        j.open(new Lease(1, HOME, "a")).join();
        assertThrows(CompletionException.class, () -> j.open(new Lease(1, HOME, "someone else")).join());
        assertThrows(IllegalArgumentException.class, () -> j.save(1,
                one(new ChunkKey(Kind.BLOCKS, new ChunkPos(new Dimension("a:mod"), 0, 0)), "?")));
        assertThrows(IOException.class, () -> open(folder), "two programs can't use it at once");
        assertTrue(j.save(1, one(WEST, "fine")).join());
        j.close();
        assertThrows(CompletionException.class, () -> j.save(1, one(WEST, "closed")).join());
    }

    /** For example a full disk. Everyone who waits has to hear about it, and nothing may look saved. */
    @Test
    void failingToWriteIsNeverSilent() throws IOException {
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, one(WEST, "safe")).join();
        }
        Path inTheWay = folder.resolve("journal").resolve(String.format("%019d.journal", 2));
        Journal j = open(folder);
        Files.createDirectory(inTheWay);
        for (int i = 0; i < 3; i++) {
            CompletionException e = assertThrows(CompletionException.class, () -> j.save(1, one(WEST, "lost")).join());
            assertInstanceOf(IOException.class, e.getCause());
        }
        assertThrows(IOException.class, j::compact);
        assertThrows(IOException.class, j::close);
        Files.delete(inTheWay);
        try (Journal again = open(folder)) {
            assertEquals("safe", text(again, WEST));
            assertTrue(again.save(1, one(WEST, "works again")).join());
        }
    }

    /** A crash can stop a save after any byte, and the end can turn into anything. The save before it is safe. */
    @Test
    void aCutOffSaveOnlyLosesItself() throws IOException {
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, one(WEST, "safe")).join();
        }
        Path file = onlyFile(folder);
        int before = (int) Files.size(file);
        try (Journal j = open(folder)) {
            j.save(1, Map.of(WEST, Optional.of(data("cut off")), EAST, Optional.of(data("cut off")))).join();
        }
        // The second save went into a second file, so put both in one, like without opening it again.
        List<Path> files = files(folder);
        byte[] first = Files.readAllBytes(files.get(0));
        byte[] second = Files.readAllBytes(files.get(1));
        byte[] save = Arrays.copyOfRange(second, entryLength(second, 0), second.length);
        Random random = new Random(5);
        for (int kept = 0; kept <= save.length; kept++) {
            for (boolean garbage : kept % 5 == 0 ? new boolean[] {false, true} : new boolean[] {false}) {
                Path copy = Files.createDirectories(folder.resolve("cut-" + kept + garbage));
                byte[] rest = new byte[garbage ? 1 + random.nextInt(5000) : 0];
                if (kept % 10 == 0) random.nextBytes(rest); // Otherwise zeros, which some disks leave behind.
                Path journal = Files.createDirectories(copy.resolve("journal")).resolve(files.get(0).getFileName());
                Files.write(journal, first);
                Files.write(journal, Arrays.copyOf(save, kept), java.nio.file.StandardOpenOption.APPEND);
                Files.write(journal, rest, java.nio.file.StandardOpenOption.APPEND);
                try (Journal j = open(copy)) {
                    boolean whole = kept == save.length;
                    assertEquals(whole ? "cut off" : "safe", text(j, WEST));
                    assertEquals(whole ? "cut off" : null, text(j, EAST));
                    assertEquals(garbage || kept > 0 && !whole ? 1 : 0, j.recovery().cutOff().size());
                    assertTrue(j.save(1, one(WEST, "goes on")).join());
                }
                try (Journal j = open(copy)) {
                    assertEquals("goes on", text(j, WEST));
                    assertEquals(0, j.recovery().cutOff().size());
                }
            }
        }
        assertTrue(before > 0 && save.length > 50);
    }

    /** A disk can break something long after it was saved. Everything else still has to work. */
    @Test
    void oneDamagedSaveDoesNotTakeTheOthersWithIt() throws IOException {
        try (Journal j = open(folder)) {
            j.open(new Lease(1, HOME, "a")).join();
            j.save(1, one(WEST, "older")).join();
            j.save(1, one(WEST, "gets damaged")).join();
            j.save(1, one(EAST, "after it")).join();
        }
        Path file = onlyFile(folder);
        byte[] bytes = Files.readAllBytes(file);
        int third = entryLength(bytes, 0);
        for (int i = 0; i < 2; i++) third += entryLength(bytes, third);
        bytes[third + entryLength(bytes, third) - 3] ^= 4;
        Files.write(file, bytes);
        try (Journal j = open(folder)) {
            assertEquals(1, j.recovery().damaged());
            assertEquals(List.of(), j.recovery().cutOff());
            assertEquals("older", text(j, WEST));
            assertEquals("after it", text(j, EAST));
            assertTrue(j.save(1, one(WEST, "goes on")).join());
            assertEquals("goes on", text(j, WEST));

            // Damaged while it's running: it says so, and never hands out a broken chunk.
            Path now = files(folder).get(1);
            byte[] broken = Files.readAllBytes(now);
            broken[broken.length - 3] ^= 4;
            Files.write(now, broken);
            assertThrows(IOException.class, () -> j.load(WEST));
            assertThrows(IOException.class, j::compact);
            assertEquals("after it", text(j, EAST));
        }
    }

    /** Copies everything at every step of compacting, and checks that each copy opens with all chunks right. */
    @Test
    void compactingCanStopAnywhere() throws IOException {
        Map<ChunkKey, String> expected = new HashMap<>();
        List<Path> crashes = new ArrayList<>();
        Region wide = Region.between(Dimension.OVERWORLD, -40, -40, 39, 39);
        // Opened again for every round, so there's more than one journal file.
        for (int round = 0; round < 3; round++) {
            try (Journal j = open(folder)) {
                if (round == 0) j.open(new Lease(1, wide, "a")).join();
                if (round == 2) j.open(new Lease(2, wide.splitAtX(3).get(1), "b")).join();
                for (int i = -40; i < 40; i += 4) {
                    ChunkKey key = blocks(i, i);
                    String text = "round " + round + " chunk " + i;
                    if (round == 1 && i % 8 == 0) continue;
                    long version = round < 2 || i < 3 ? 1 : 2;
                    assertTrue(j.save(version, one(key, text)).join());
                    expected.put(key, text);
                }
                if (round == 0) j.compact();
                if (round < 2) continue;
                j.steps = step -> {
                    Path copy = folder.resolve("crash-" + crashes.size() + "-" + step.replace(' ', '-'));
                    copyWorld(folder, copy);
                    crashes.add(copy);
                };
                j.compact();
            }
        }
        assertTrue(crashes.size() >= 8, "frozen, four world files, the checkpoint and two deleted files");
        for (Path crash : crashes) {
            for (int time = 0; time < 2; time++) {
                try (Journal j = open(crash)) {
                    for (var e : expected.entrySet()) assertEquals(e.getValue(), text(j, e.getKey()), crash.toString());
                    assertFalse(j.save(1, one(blocks(20, 20), "stale")).join(), crash.toString());
                    j.compact();
                    for (var e : expected.entrySet()) assertEquals(e.getValue(), text(j, e.getKey()), crash.toString());
                }
            }
        }
    }

    /** Four workers save as fast as they can, someone reads, and it compacts the whole time. */
    @Test
    void savingAndLoadingGoOnWhileCompacting() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        int[] last = new int[4];
        int compacted = 0;
        try (Journal j = open(folder)) {
            List<Thread> threads = new ArrayList<>();
            List<Throwable> problems = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int w = 0; w < 4; w++) {
                int worker = w;
                ChunkKey key = blocks(w * 10, 0);
                j.open(new Lease(w + 1, Region.between(Dimension.OVERWORLD, w * 10, 0, w * 10 + 9, 9), "w" + w)).join();
                threads.add(new Thread(() -> {
                    while (!stop.get()) {
                        assertTrue(j.save(worker + 1, one(key, "" + (last[worker] + 1))).join());
                        last[worker]++;
                    }
                }));
                threads.add(new Thread(() -> {
                    int seen = 0;
                    while (!stop.get()) {
                        try {
                            String text = text(j, key);
                            int now = text == null ? 0 : Integer.parseInt(text);
                            assertTrue(now >= seen, "went back from " + seen + " to " + now);
                            seen = now;
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }));
            }
            for (Thread t : threads) t.setUncaughtExceptionHandler((thread, e) -> problems.add(e));
            threads.forEach(Thread::start);
            long end = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < end) compacted += j.compact().chunks();
            stop.set(true);
            for (Thread t : threads) t.join();
            assertEquals(List.of(), problems);
            for (int w = 0; w < 4; w++) assertEquals("" + last[w], text(j, blocks(w * 10, 0)));
        }
        // How often depends on how busy the computer is. This is only so it didn't do nothing.
        assertTrue(compacted > 0 && last[0] > 1, compacted + " compacted, " + last[0] + " saved");
        try (Journal j = open(folder)) {
            for (int w = 0; w < 4; w++) assertEquals("" + last[w], text(j, blocks(w * 10, 0)));
        }
    }

    @Test
    void manyRegionsAtOnce() throws IOException {
        for (int round = 0; round < 2; round++) {
            try (Journal j = open(folder)) {
                List<CompletableFuture<Boolean>> saves = new ArrayList<>();
                for (int i = 0; i < 300; i++) {
                    saves.add(j.open(new Lease(i + 1, Region.between(Dimension.NETHER, i * 4, 0, i * 4 + 3, 3), "w")));
                }
                for (int again = 0; again < 3; again++) {
                    for (int i = 0; i < 300; i++) saves.add(j.save(i + 1, one(nether(i), round + " " + again + " " + i)));
                }
                for (var s : saves) assertTrue(s.join());
                for (int i = 0; i < 300; i++) assertEquals(round + " 2 " + i, text(j, nether(i)));
            }
        }
    }

    private static ChunkKey nether(int i) {
        return new ChunkKey(Kind.POI, new ChunkPos(Dimension.NETHER, i * 4, 1));
    }

    static List<Path> files(Path folder) throws IOException {
        try (Stream<Path> all = Files.list(folder.resolve("journal"))) {
            return all.filter(f -> f.toString().endsWith(".journal")).sorted().toList();
        }
    }

    private static Path onlyFile(Path folder) throws IOException {
        assertEquals(1, files(folder).size());
        return files(folder).get(0);
    }

    /** The entry at a place in a file, with its length and checksum. */
    private static int entryLength(byte[] file, int at) {
        return 8 + java.nio.ByteBuffer.wrap(file).getInt(at);
    }

    private static void copyWorld(Path from, Path to) {
        try {
            for (String part : List.of("journal", "world")) {
                try (Stream<Path> all = Files.walk(from.resolve(part))) {
                    for (Path p : all.toList()) {
                        Path target = to.resolve(from.relativize(p).toString());
                        if (Files.isDirectory(p)) Files.createDirectories(target);
                        else if (!p.endsWith("lock")) Files.copy(p, target);
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
