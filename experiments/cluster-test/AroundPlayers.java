package dev.crosscurrent.gateway;

import static dev.crosscurrent.gateway.Tests.*;

import dev.crosscurrent.link.ClusterSnapshot;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Checks regions that are made where players are, when the cluster runs with regions=around-players: ./test.sh around [test...] */
final class AroundPlayers {
    private static volatile boolean stop;

    public static void main(String[] args) throws Exception {
        Map<String, Test> tests = new LinkedHashMap<>();
        tests.put("alone", AroundPlayers::alone);
        tests.put("fast", AroundPlayers::fast);
        tests.put("far", AroundPlayers::far);
        tests.put("meet", AroundPlayers::meet);
        tests.put("crash", AroundPlayers::crash);
        tests.put("master", AroundPlayers::master);
        tests.put("storm", AroundPlayers::storm);
        List<String> chosen = args.length == 0 ? List.copyOf(tests.keySet()) : List.of(args);
        watchCluster();
        Tests.startGateway();
        for (String t : chosen) {
            System.out.println("--- " + t);
            try {
                soon("nobody is here, so there are no regions", 45_000, () -> workers().size() >= 2 && all() == 0);
                tests.get(t).run();
            } catch (Exception e) {
                e.printStackTrace(System.out);
                check("the test finishes", false);
            }
        }
        System.out.println(problems == 0 ? "Everything is right." : problems + " PROBLEMS");
        System.exit(problems == 0 ? 0 : 1);
    }

    /** All regions, also those that are changing or have lost their worker. */
    private static int all() {
        ClusterSnapshot s = cluster;
        return s == null ? -1 : s.workers().stream().mapToInt(w -> w.healthy() + w.changing() + w.expired()).sum();
    }

    private static void ready(Bot b) throws Exception {
        b.take(36, 1, 64);
        b.hold(0);
        Thread.sleep(200);
    }

    /** Places a block, and says whether it stayed. */
    private static boolean place(Bot b, int x, int y, int z) throws Exception {
        int number = b.use(x, y, z);
        for (int j = 0; j < 100 && b.acknowledged < number; j++) Thread.sleep(10);
        Thread.sleep(60);
        return b.block(x, y, z) == Bot.STONE;
    }

    /** How long it takes until this player can build here, or -1. */
    private static long untilItWorks(Bot b, int y) throws Exception {
        long start = System.nanoTime();
        int x = (int) Math.floor(b.x), z = (int) Math.floor(b.z);
        while (System.nanoTime() - start < 10_000_000_000L) if (place(b, x, y, z)) return (System.nanoTime() - start) / 1_000_000;
        return -1;
    }

    private static void clean(Bot b, int x, int y, int z) throws Exception {
        b.breakBlock(x, y, z);
        Thread.sleep(40);
    }

    /** One player: one region, that ends after they leave, and has everything when they come back. */
    private static void alone() throws Exception {
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z);
            ready(ann);
            ann.fly(40, 130, 40);
            long took = untilItWorks(ann, 128);
            check("Ann can build after " + took + " ms", took >= 0 && took < 1_000);
            check("there's one region: " + all(), all() == 1);
            smooth(ann);
        }
        soon("it ends when nobody is there", 25_000, () -> all() == 0);
        try (Bot ann = new Bot("Ann")) {
            long took = untilItWorks(ann, 127);
            check("she can build " + took + " ms after joining again", took >= 0 && took < 3_000);
            check("what she built is still there", ann.block(40, 128, 40) == Bot.STONE);
            clean(ann, 40, 128, 40);
            clean(ann, 40, 127, 40);
            Thread.sleep(500);
            check("and she can break it", ann.block(40, 128, 40) == Bot.AIR && ann.block(40, 127, 40) == Bot.AIR);
            smooth(ann);
        }
    }

    /** Over the whole world as fast as an elytra, and faster, building all the time. There always has to be land already. */
    private static void fast() throws Exception {
        List<int[]> built = new ArrayList<>();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 140, ann.z);
            ann.fly(-360, 140, 0, 1.5);
            ready(ann);
            double[] speeds = {1.7, 3};
            for (int s = 0; s < speeds.length; s++) {
                int from = s % 2 == 0 ? -360 : 360, refused = 0, tried = 0, y = 137 - s;
                Thread flight = Thread.ofPlatform().start(() -> {});
                double speed = speeds[s];
                flight = Thread.ofPlatform().start(() -> { try { ann.fly(-from, 140, from / 3.0, speed); } catch (InterruptedException e) { } });
                while (flight.isAlive()) {
                    int x = (int) Math.floor(ann.x), z = (int) Math.floor(ann.z);
                    tried++;
                    if (place(ann, x, y, z)) built.add(new int[] {x, y, z});
                    else refused++;
                    Thread.sleep(150);
                }
                check("at " + Math.round(speed * 20) + " blocks a second: " + tried + " blocks placed, " + refused + " refused", refused == 0);
            }
            System.out.println("          " + all() + " regions right after that");
            soon("and then it's one again", 30_000, () -> all() == 1);
            // Land that was given up in the meantime has to come back with everything on it.
            ann.fly(-360, 140, -120, 1.7);
            int[] missing = {0};
            for (int s = speeds.length - 1; s >= 0; s--) {
                int y = 137 - s;
                List<int[]> line = built.stream().filter(b -> b[1] == y).sorted(Comparator.comparingInt(b -> b[0])).toList();
                for (int[] b : line) {
                    ann.fly(b[0], 140, b[2], 2);
                    for (int i = 0; i < 40 && ann.block(b[0], y, b[2]) != Bot.STONE; i++) Thread.sleep(50);
                    if (ann.block(b[0], y, b[2]) != Bot.STONE) missing[0]++;
                    clean(ann, b[0], y, b[2]);
                }
                ann.fly(-360, 140, -120, 2.5);
            }
            check(built.size() + " blocks were still there later, " + missing[0] + " missing", missing[0] == 0);
            smooth(ann);
        }
    }

    /** Two far away from each other, and a teleport to where nobody is. */
    private static void far() throws Exception {
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            ann.fly(ann.x, 130, ann.z); bob.fly(bob.x, 130, bob.z);
            ready(ann); ready(bob);
            ann.fly(-300, 130, -200, 1.5);
            bob.fly(300, 130, 200, 1.5);
            soon("they get a worker each", 30_000, () -> !workerOf("Ann").equals(workerOf("Bob")) && all() == 2);
            for (int[] to : new int[][] {{300, -200}, {-300, 200}}) {
                run(workerOf("Ann"), "tp Ann " + to[0] + " 130 " + to[1]);
                for (int i = 0; i < 100 && Math.hypot(ann.x - to[0], ann.z - to[1]) > 5; i++) Thread.sleep(20);
                check("Ann is there", Math.hypot(ann.x - to[0], ann.z - to[1]) < 5);
                int x = (int) Math.floor(ann.x), z = (int) Math.floor(ann.z);
                long took = untilItWorks(ann, 128);
                check("after a teleport she can build in " + took + " ms", took >= 0 && took < 2_500);
                clean(ann, x, 128, z);
            }
            soon("where she was, nobody has a lease", 30_000, () -> all() == 2);
        }
    }

    /** Not only who's near, because there can be animals on the ground below. */
    private static boolean seesOnce(Bot who, Bot other) {
        return who.near(20).stream().filter(e -> Math.abs(e.x - other.x) < 0.2 && Math.abs(e.y - other.y) < 0.2 && Math.abs(e.z - other.z) < 0.2).count() == 1;
    }

    private static List<String> around(Bot b) {
        return b.near(20).stream().map(e -> String.format("type %d at %.1f %.1f %.1f", e.type, e.x, e.y, e.z)).toList();
    }

    /** They come together, and build on each other's side. */
    private static void meet() throws Exception {
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            ann.fly(ann.x, 130, ann.z); bob.fly(bob.x, 130, bob.z);
            ann.fly(-300, 130, 8, 1.5); bob.fly(300, 130, 8, 1.5);
            ready(ann); ready(bob);
            soon("they're on different workers", 30_000, () -> !workerOf("Ann").equals(workerOf("Bob")) && all() == 2);
            Thread a = Thread.ofPlatform().start(() -> { try { ann.fly(-1.5, 130, 8.5, 1.5); } catch (InterruptedException e) { } });
            bob.fly(1.5, 130, 8.5, 1.5);
            a.join();
            Thread.sleep(1_000);
            check("Ann sees Bob, and Bob sees Ann: " + workerOf("Ann") + " and " + workerOf("Bob") + ", with " + around(ann) + " and " + around(bob), seesOnce(ann, bob) && seesOnce(bob, ann));
            int refused = 0, different = 0;
            for (int i = 0; i < 18; i++) {
                if (!place(ann, i % 3, 128 + i / 9, 7 + i / 3 % 3)) refused++;
                if (!place(bob, -1 - i % 3, 128 + i / 9, 7 + i / 3 % 3)) refused++;
            }
            Thread.sleep(1_500);
            for (int x = -3; x <= 2; x++) for (int y = 128; y < 130; y++) for (int z = 7; z < 10; z++) if (ann.block(x, y, z) != bob.block(x, y, z)) different++;
            check("they built together: " + refused + " refused, " + different + " that they see differently", refused == 0 && different == 0);
            for (int x = -3; x <= 2; x++) for (int y = 128; y < 130; y++) for (int z = 7; z < 10; z++) if (ann.block(x, y, z) == Bot.STONE) clean(ann, x, y, z);
            smooth(ann); smooth(bob);
            bob.close();
            soon("Bob left, and there's one region again", 45_000, () -> all() == 1);
            smooth(ann);
        }
    }

    /** The worker crashes while someone builds. */
    private static void crash() throws Exception {
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z);
            ann.fly(200, 130, 100, 1.5);
            ready(ann);
            for (int i = 0; i < 5; i++) check("block " + i, place(ann, 198 + i, 127, 100));
            Thread.sleep(1_500);
            String had = workerOf("Ann");
            part("kill", had);
            soon("another worker has Ann and the land", 25_000, () -> !workerOf("Ann").isEmpty() && !workerOf("Ann").equals(had) && all() == 1);
            long took = untilItWorks(ann, 126);
            check("she can build again after " + took + " ms", took >= 0);
            int there = 0;
            for (int i = 0; i < 5; i++) if (ann.block(198 + i, 127, 100) == Bot.STONE) there++;
            check("all 5 blocks are still there: " + there, there == 5);
            part("start", had);
            soon(had + " is back, and doesn't need any land", 30_000, () -> workers().contains(had) && all() == 1);
            for (int i = 0; i < 5; i++) clean(ann, 198 + i, 127, 100);
            clean(ann, 200, 126, 100);
            smooth(ann);
        }
    }

    /** Without a master nothing new can be made, but what runs goes on. */
    private static void master() throws Exception {
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z);
            ready(ann);
            ann.fly(-100, 130, 100, 1.5);
            check("Ann can build", untilItWorks(ann, 127) >= 0);
            clean(ann, -100, 127, 100);
            part("kill", "master");
            Thread.sleep(1_000);
            check("also without a master", place(ann, -101, 127, 100));
            clean(ann, -101, 127, 100);
            part("start", "master");
            for (int i = 0; i < 50; i++) { try { watchCluster(); break; } catch (IOException e) { Thread.sleep(100); } }
            soon("everyone is back", 10_000, () -> workers().size() >= 2 && all() == 1);
            ann.fly(-250, 130, 100, 1.5);
            check("and new land is made", place(ann, -250, 127, 100));
            clean(ann, -250, 127, 100);
            soon("the rest ends", 25_000, () -> all() == 1);
            smooth(ann);
        }
    }

    private static final class Built {
        final long placed;
        volatile long gone;
        Built(long placed) { this.placed = placed; }
    }

    /** Players all over the world who build, while workers crash. SEED=8 makes it another storm. */
    private static void storm() throws Exception {
        int seed = Integer.parseInt(System.getenv().getOrDefault("SEED", "7"));
        Random random = new Random(seed);
        Map<List<Integer>, Built> built = new ConcurrentHashMap<>();
        List<Bot> bots = new ArrayList<>();
        for (int i = 1; i <= 6; i++) { bots.add(new Bot("Storm" + i)); Thread.sleep(200); }
        stop = false;
        int[] refused = new int[1];
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < bots.size(); i++) {
            Bot b = bots.get(i);
            int y = 250 + i * 6; // Higher than every mountain.
            Random r = new Random(seed * 100L + i);
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    // Not by flying, because there could be something above.
                    while (workerOf(b.name).isEmpty()) Thread.sleep(50);
                    run(workerOf(b.name), "execute as " + b.name + " at @s run tp @s ~ " + (y + 2) + " ~");
                    Thread.sleep(1_000);
                    ready(b);
                    while (!stop && !b.failed) {
                        b.fly(Math.clamp(b.x + r.nextInt(120) - 60, -370, 370), y + 2, Math.clamp(b.z + r.nextInt(120) - 60, -245, 245), 1.2);
                        List<Integer> at = List.of((int) Math.floor(b.x), y, (int) Math.floor(b.z));
                        long placed = System.nanoTime();
                        if (built.containsKey(at)) continue;
                        if (place(b, at.get(0), y, at.get(2))) built.put(at, new Built(placed));
                        else synchronized (refused) { refused[0]++; }
                    }
                } catch (Exception e) {
                    e.printStackTrace(System.out);
                }
            }));
        }
        List<Long> crashes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Thread.sleep(5_000 + random.nextInt(3_000));
            String victim = workers().get(random.nextInt(workers().size()));
            part("kill", victim);
            crashes.add(System.nanoTime());
            Thread.sleep(random.nextInt(5_000));
            part("start", victim);
            soon(victim + " is back, and all land has someone", 40_000, () -> workers().contains(victim) && cluster.workers().stream().mapToInt(ClusterSnapshot.Worker::expired).sum() == 0);
        }
        stop = true;
        for (Thread t : threads) t.join();
        Thread.sleep(2_000);
        int lately = 0, missing = 0;
        // Everyone looks at a part, by flying there. That's also the only way to have it loaded.
        List<List<Integer>> places = new ArrayList<>(built.keySet());
        places.sort(Comparator.<List<Integer>>comparingInt(p -> Math.floorDiv(p.get(0), 90)).thenComparingInt(p -> p.get(2)));
        List<Thread> looking = new ArrayList<>();
        Set<List<Integer>> lost = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < bots.size(); i++) {
            Bot b = bots.get(i);
            List<List<Integer>> mine = places.subList(places.size() * i / bots.size(), places.size() * (i + 1) / bots.size());
            looking.add(Thread.ofPlatform().start(() -> {
                try {
                    b.fly(b.x, 300, b.z, 2); // Above everything that was built. Each has their own layer, so nothing is above them.
                    for (List<Integer> p : mine) {
                        b.fly(p.get(0), 300, p.get(2), 2);
                        for (int n = 0; n < 60 && b.block(p.get(0), p.get(1), p.get(2)) != Bot.STONE; n++) Thread.sleep(50);
                        if (b.block(p.get(0), p.get(1), p.get(2)) != Bot.STONE) lost.add(p);
                    }
                } catch (Exception e) {
                    e.printStackTrace(System.out);
                }
            }));
        }
        for (Thread t : looking) t.join();
        for (List<Integer> p : lost) {
            long placed = built.get(p).placed;
            if (crashes.stream().anyMatch(c -> c > placed && c - placed < 1_300_000_000L)) lately++;
            else {
                missing++;
                System.out.println("          MISSING " + p + ", placed " + crashes.stream().map(c -> (placed - c) / 1_000_000 + " ms").toList() + " after the crashes");
            }
        }
        for (Bot b : bots) smoothAfterCrashes(b);
        for (String w : workers()) {
            for (List<Integer> p : places) run(w, "setblock " + p.get(0) + " " + p.get(1) + " " + p.get(2) + " minecraft:air");
        }
        check(built.size() + " blocks built by 6 players during 3 crashes, " + refused[0] + " refused, " + lately + " from the last second before a crash were lost, " + missing + " others", missing == 0);
        for (Bot b : bots) b.close();
    }

    private static void smoothAfterCrashes(Bot b) {
        // Nobody runs them for a second after a crash. If they fly fast, that's too far for Minecraft.
        int back = Objects.requireNonNullElse(b.seen.remove("snapped back"), 0) - 1; // Not the teleport at the start.
        if (back > 0) System.out.println("          " + b.name + " was put back " + back + " times");
        check(b.name + " wasn't put back more than twice for each crash", back <= 6);
        smooth(b);
    }
}
