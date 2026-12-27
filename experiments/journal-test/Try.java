import dev.crosscurrent.core.*;
import dev.crosscurrent.journal.*;
import dev.crosscurrent.journal.ChunkKey.Kind;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/** Try the chunk journal by hand. Started by test.sh. */
final class Try {
    private static final int CHUNKS = 100;
    private static final Region AREA = Region.between(Dimension.OVERWORLD, 0, 0, CHUNKS - 1, 0);

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "save" -> save(Path.of("run/kill"));
            case "check" -> check(Path.of("run/kill"));
            case "world" -> world(Path.of(args[1]), Path.of("run/server"));
            default -> throw new IllegalArgumentException(args[0]);
        }
        System.exit(0);
    }

    private static ChunkKey key(int chunk) {
        return new ChunkKey(Kind.BLOCKS, new ChunkPos(Dimension.OVERWORLD, chunk, 0));
    }

    private static int number(Journal j, int chunk) throws IOException {
        Optional<ChunkData> data = j.load(key(chunk));
        return data.isEmpty() ? 0 : Integer.parseInt(new String(data.get().decompress()).strip());
    }

    /** Saves until it's killed. Every confirmed save is written down in confirmed.txt, for check. */
    private static void save(Path folder) throws Exception {
        Files.createDirectories(folder);
        Journal j = new Journal(folder.resolve("journal"), WorldFiles.paper(folder, "world"));
        long version = System.currentTimeMillis();
        j.open(new Lease(version, AREA, "you")).join();
        int[] numbers = new int[CHUNKS];
        for (int c = 0; c < CHUNKS; c++) numbers[c] = number(j, c);
        Thread compactor = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(500);
                    j.compact();
                }
            } catch (IOException | InterruptedException e) {
                e.printStackTrace();
                System.exit(1);
            }
        });
        compactor.setDaemon(true);
        compactor.start();
        System.out.println("Saving nonstop. Kill it whenever you like: Ctrl+C, close the window, or force quit java.");
        long saves = 0;
        try (var confirmed = Files.newBufferedWriter(folder.resolve("confirmed.txt"), StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (long round = 1; ; round++) {
                List<CompletableFuture<Boolean>> done = new ArrayList<>();
                StringBuilder lines = new StringBuilder();
                for (int c = 0; c < CHUNKS; c++) {
                    byte[] text = (++numbers[c] + " ".repeat(8000)).getBytes();
                    done.add(j.save(version, Map.of(key(c), Optional.of(new ChunkData(ChunkData.NONE, text)))));
                    lines.append(c).append(' ').append(numbers[c]).append(";\n");
                }
                for (var d : done) if (!d.join()) throw new IllegalStateException("A save was rejected");
                confirmed.write(lines.toString());
                confirmed.flush();
                saves += CHUNKS;
                if (round % 20 == 0) System.out.print("\r" + saves + " saves confirmed ");
            }
        }
    }

    private static void check(Path folder) throws IOException {
        if (!Files.exists(folder.resolve("confirmed.txt"))) {
            System.out.println("Nothing to check yet. Run ./test.sh save first, and kill it.");
            return;
        }
        Map<Integer, Integer> confirmed = new TreeMap<>();
        long saves = 0;
        for (String line : Files.readAllLines(folder.resolve("confirmed.txt"))) {
            if (!line.endsWith(";")) continue; // Cut off by the kill.
            String[] parts = line.substring(0, line.length() - 1).split(" ");
            confirmed.merge(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Math::max);
            saves++;
        }
        try (Journal j = new Journal(folder.resolve("journal"), WorldFiles.paper(folder, "world"))) {
            int lost = 0;
            for (var e : confirmed.entrySet()) {
                int found = number(j, e.getKey());
                if (found >= e.getValue()) continue;
                lost++;
                System.out.println("LOST: chunk " + e.getKey() + " was saved " + e.getValue() + " times, but save " + found + " is the newest");
            }
            System.out.println(saves + " confirmed saves, " + confirmed.size() + " chunks checked, " + lost + " lost"
                    + (j.recovery().cutOff().isEmpty() ? "" : " (one unfinished save was cut off, which is normal)"));
        }
    }

    /** Puts every chunk of a Paper world through the journal into an empty world. */
    private static void world(Path from, Path to) throws IOException {
        WorldFiles source = WorldFiles.paper(from, "world");
        WorldFiles target = WorldFiles.paper(to, "world");
        Map<Dimension, Path> folders = Map.of(Dimension.OVERWORLD, from.resolve("world"),
                Dimension.NETHER, from.resolve("world_nether/DIM-1"), Dimension.END, from.resolve("world_the_end/DIM1"));
        Map<Kind, String> kinds = Map.of(Kind.BLOCKS, "region", Kind.ENTITIES, "entities", Kind.POI, "poi");
        int same = 0;
        int stale = 0;
        Map<ChunkKey, ChunkData> all = new HashMap<>();
        for (var dimension : folders.entrySet()) {
            for (var kind : kinds.entrySet()) {
                Path folder = dimension.getValue().resolve(kind.getValue());
                if (!Files.isDirectory(folder)) continue;
                List<Path> files;
                try (Stream<Path> list = Files.list(folder)) {
                    files = list.filter(f -> f.toString().endsWith(".mca")).toList();
                }
                for (Path file : files) {
                    String[] name = file.getFileName().toString().split("\\.");
                    for (int i = 0; i < 1024; i++) {
                        ChunkKey key = new ChunkKey(kind.getKey(), new ChunkPos(dimension.getKey(),
                                Integer.parseInt(name[1]) * 32 + i % 32, Integer.parseInt(name[2]) * 32 + i / 32));
                        source.read(key).ifPresent(data -> all.put(key, data));
                    }
                }
            }
        }
        System.out.println("Read " + all.size() + " pieces (blocks, mobs and points of interest) from the original world");
        Optional<ChunkData> wrong = Optional.of(ChunkData.compress(new byte[] {0}));
        try (Journal j = new Journal(to.resolve("journal"), target)) {
            // An old worker that had everything, and then a new one for every 16 x 16 chunks.
            long version = 0;
            for (Dimension d : folders.keySet()) j.open(new Lease(++version, Region.between(d, -100_000, -100_000, 100_000, 100_000), "old")).join();
            Map<Region, Long> owners = new HashMap<>();
            List<CompletableFuture<Boolean>> saves = new ArrayList<>();
            for (var e : all.entrySet()) {
                ChunkPos c = e.getKey().chunk();
                int x = Math.floorDiv(c.x(), 16) * 16;
                int z = Math.floorDiv(c.z(), 16) * 16;
                Region region = Region.between(c.dimension(), x, z, x + 15, z + 15);
                if (!owners.containsKey(region)) {
                    owners.put(region, ++version);
                    j.open(new Lease(version, region, "new")).join();
                }
                saves.add(j.save(owners.get(region), Map.of(e.getKey(), Optional.of(e.getValue()))));
                for (long old = 1; old <= 3; old++) {
                    if (j.save(old, Map.of(e.getKey(), wrong)).join()) throw new IOException("It kept a save from the old worker");
                }
                stale += 3;
            }
            for (var s : saves) if (!s.join()) throw new IOException("A save was rejected");
            j.compact();
            System.out.println("Saved by " + owners.size() + " regions. Rejected " + stale + " wrong saves from the old worker");
        }
        for (var e : all.entrySet()) if (target.read(e.getKey()).filter(e.getValue()::equals).isPresent()) same++;
        System.out.println(same + " of " + all.size() + " are exactly the same in the new world");
        if (same != all.size()) System.exit(1);
    }
}
