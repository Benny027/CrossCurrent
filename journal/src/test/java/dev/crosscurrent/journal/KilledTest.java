package dev.crosscurrent.journal;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Kills a real program again and again while it saves and compacts, and checks that nothing it was told is saved is gone. */
class KilledTest {
    private static final int CHUNKS = 40;
    private static final Region AREA = Region.between(Dimension.OVERWORLD, 0, 0, 79, 15);
    @TempDir Path folder;

    @Test
    void nothingThatWasSavedIsLost() throws Exception {
        Random random = new Random(6);
        Map<Integer, Integer> confirmed = new HashMap<>();
        int saves = 0;
        int cutOff = 0;
        for (int round = 0; round < 15; round++) {
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), KilledTest.class.getName(), folder.toString(), "" + (round + 1))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            // Through its handle, because the process itself would also close what it said before that was read.
            CompletableFuture.delayedExecutor(500 + random.nextInt(900), TimeUnit.MILLISECONDS).execute(() -> child.toHandle().destroyForcibly());
            try (BufferedReader out = child.inputReader()) {
                for (String line = out.readLine(); line != null; line = out.readLine()) {
                    if (!line.endsWith(";")) break; // It was killed in the middle of saying it.
                    String[] parts = line.substring(0, line.length() - 1).split(" ");
                    confirmed.merge(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Math::max);
                    saves++;
                }
            }
            assertNotEquals(0, child.waitFor(), "it was killed, it didn't just end");
            try (Journal j = JournalTest.open(folder)) {
                cutOff += j.recovery().cutOff().size();
                for (var e : confirmed.entrySet()) {
                    int found = Integer.parseInt(text(j, e.getKey(), ChunkKey.Kind.BLOCKS));
                    assertTrue(found >= e.getValue(), "round " + round + ": chunk " + e.getKey() + " went back from " + e.getValue() + " to " + found);
                    assertEquals("" + found, text(j, e.getKey(), ChunkKey.Kind.ENTITIES), "saved together");
                    confirmed.put(e.getKey(), found);
                }
            }
        }
        System.out.println("Killed 15 times during " + saves + " saves, " + cutOff + " were cut off in the middle, none lost");
        assertTrue(saves > 1000 && confirmed.size() == CHUNKS);
    }

    private static ChunkKey key(int chunk, ChunkKey.Kind kind) {
        return new ChunkKey(kind, JournalTest.blocks(chunk * 2, chunk % 16).chunk());
    }

    private static String text(Journal j, int chunk, ChunkKey.Kind kind) throws IOException {
        return new String(j.load(key(chunk, kind)).orElseThrow().decompress()).strip();
    }

    /** The program that gets killed. It says "chunk number;" once a save is done. */
    public static void main(String[] args) throws Exception {
        Path folder = Path.of(args[0]);
        Journal j = JournalTest.open(folder);
        long version = Long.parseLong(args[1]);
        if (!j.open(new Lease(version, AREA, "worker")).join()) System.exit(0);
        int[] numbers = new int[CHUNKS];
        for (int c = 0; c < CHUNKS; c++) numbers[c] = j.load(key(c, ChunkKey.Kind.BLOCKS)).isEmpty() ? 0 : Integer.parseInt(text(j, c, ChunkKey.Kind.BLOCKS));
        Thread compactor = new Thread(() -> {
            try {
                while (true) j.compact();
            } catch (IOException e) {
                e.printStackTrace();
                System.exit(0);
            }
        });
        compactor.setDaemon(true);
        compactor.start();
        Random random = new Random();
        while (true) {
            Map<Integer, CompletableFuture<Boolean>> saves = new HashMap<>();
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                int c = random.nextInt(CHUNKS);
                if (saves.containsKey(c)) continue;
                String text = ++numbers[c] + " ".repeat(random.nextInt(20_000));
                ChunkData data = new ChunkData(ChunkData.NONE, text.getBytes()); // Not compressed, so it's big enough to cut in half.
                saves.put(c, j.save(version, Map.of(key(c, ChunkKey.Kind.BLOCKS), Optional.of(data), key(c, ChunkKey.Kind.ENTITIES), Optional.of(data))));
                lines.add(c + " " + numbers[c] + ";");
            }
            for (var s : saves.values()) if (!s.join()) System.exit(0);
            System.out.println(String.join("\n", lines));
            System.out.flush();
        }
    }
}
