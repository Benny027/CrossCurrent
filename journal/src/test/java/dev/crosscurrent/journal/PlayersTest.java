package dev.crosscurrent.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Message.Spot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlayersTest {
    @TempDir
    Path folder;

    private static final UUID ANN = new UUID(1, 2);
    private static final UUID BOB = new UUID(3, 4);

    private static Spot at(double x) {
        return new Spot(Dimension.OVERWORLD, x, 64, 0.5, 90, 0);
    }

    private static Players open(Path folder) throws Exception {
        return new Players(folder.resolve("world"), folder.resolve("journal"));
    }

    private static void copy(Path from, Path to) throws Exception {
        try (var all = Files.walk(from)) {
            for (Path p : all.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target);
            }
        }
    }

    @Test
    void everyConfirmedSaveIsThereAfterACrash() throws Exception {
        Path crashed = folder.resolve("crashed");
        try (Players p = open(folder.resolve("a"))) {
            long ann = p.claim(ANN), bob = p.claim(BOB);
            assertTrue(p.save(ANN, ann, at(1), new byte[] {1}).get());
            p.writeFiles();
            assertTrue(p.save(ANN, ann, at(2), new byte[] {2, 2}).get());
            assertTrue(p.save(BOB, bob, at(3), new byte[] {3}).get());
            assertArrayEquals(new byte[] {2, 2}, p.load(ANN).data());
            copy(folder.resolve("a"), crashed); // Like the disk is when the power goes off now.
        }
        try (Players p = open(crashed)) {
            assertArrayEquals(new byte[] {2, 2}, p.load(ANN).data());
            assertEquals(at(2), p.load(ANN).spot());
            assertArrayEquals(new byte[] {3}, p.load(BOB).data());
            assertArrayEquals(new byte[] {2, 2}, Files.readAllBytes(crashed.resolve("world/players/data/" + ANN + ".dat")));
        }
    }

    @Test
    void cutOffAnywhereOnlyLosesTheEnd() throws Exception {
        List<Integer> ends = new ArrayList<>();
        byte[] log;
        Path file = folder.resolve("a/journal/players/1.log");
        try (Players p = open(folder.resolve("a"))) {
            long turn = p.claim(ANN);
            for (int i = 1; i <= 3; i++) {
                assertTrue(p.save(ANN, turn, at(i), new byte[] {(byte) i, 9, 9}).get());
                ends.add((int) Files.size(file));
            }
            log = Files.readAllBytes(file);
        }
        for (int cut = 0; cut <= log.length; cut++) {
            Path f = folder.resolve("cut" + cut);
            Files.createDirectories(f.resolve("journal/players"));
            Files.write(f.resolve("journal/players/1.log"), java.util.Arrays.copyOf(log, cut));
            int whole = 0;
            for (int end : ends) if (end <= cut) whole++;
            try (Players p = open(f)) {
                assertEquals(whole > 0, p.load(ANN).found());
                if (whole > 0) assertArrayEquals(new byte[] {(byte) whole, 9, 9}, p.load(ANN).data());
            }
        }
    }

    @Test
    void manyAtOnceWhileTheFilesAreWritten() throws Exception {
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 100; i++) all.add(new UUID(7, i));
        try (Players p = open(folder)) {
            long[] turns = all.stream().mapToLong(p::claim).toArray();
            for (int round = 1; round <= 10; round++) {
                List<CompletableFuture<Boolean>> saves = new ArrayList<>();
                for (int i = 0; i < all.size(); i++) saves.add(p.save(all.get(i), turns[i], at(round), new byte[] {(byte) round, (byte) i}));
                if (round % 4 == 0) p.writeFiles();
                for (var s : saves) assertTrue(s.get());
            }
            long later = p.claim(all.get(5));
            assertFalse(p.save(all.get(5), turns[5], at(0), new byte[] {0}).get());
            assertTrue(p.save(all.get(5), later, at(11), new byte[] {11, 5}).get());
        }
        try (var logs = Files.list(folder.resolve("journal/players"))) {
            for (Path l : logs.toList()) assertEquals(0, Files.size(l), "Everything is in the files after closing");
        }
        for (int i = 0; i < all.size(); i++) {
            assertArrayEquals(new byte[] {(byte) (i == 5 ? 11 : 10), (byte) i}, Files.readAllBytes(folder.resolve("world/players/data/" + all.get(i) + ".dat")));
        }
    }
}
