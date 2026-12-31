package dev.crosscurrent.gateway;

import dev.crosscurrent.link.ClusterSnapshot;
import dev.crosscurrent.link.Wire;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.SecureConnection;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Checks the whole cluster with pretend players, when it runs with regions=fixed: ./test.sh check [test...] */
final class Tests {
    static final java.nio.file.Path KEY = java.nio.file.Path.of("run/26.3/cluster.key");

    static void startGateway() throws Exception {
        Bot.startGateway(25566, new Address("127.0.0.1", 25600), new Address("127.0.0.1", 25601), ClusterKey.read(KEY));
    }

    static int problems;
    /** Connected the same way as the real GUI. */
    private static SecureConnection gui;
    static volatile ClusterSnapshot cluster;
    static final List<String> log = Collections.synchronizedList(new ArrayList<>());

    interface Test { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        Map<String, Test> tests = new LinkedHashMap<>();
        tests.put("walk", Tests::walk);
        tests.put("together", Tests::together);
        tests.put("nature", Tests::nature);
        tests.put("belongings", Tests::belongings);
        tests.put("riding", Tests::riding);
        tests.put("death", Tests::death);
        tests.put("hands", Tests::hands);
        tests.put("gui", Tests::gui);
        tests.put("moves", Tests::moves);
        tests.put("cuts", Tests::cuts);
        tests.put("follow", Tests::follow);
        tests.put("cutcrash", Tests::cutcrash);
        tests.put("cutrestart", Tests::cutrestart);
        tests.put("crash", Tests::crash);
        tests.put("loss", Tests::loss);
        tests.put("freeze", Tests::freeze);
        tests.put("restarts", Tests::restarts);
        tests.put("cheat", Tests::cheat);
        tests.put("storm", Tests::storm);
        List<String> chosen = args.length == 0 ? List.copyOf(tests.keySet()) : List.of(args);
        watchCluster();
        Tests.startGateway();
        for (String t : chosen) {
            System.out.println("--- " + t);
            try {
                type("/region follow off");
                apart();
                tests.get(t).run();
            } catch (Exception e) {
                e.printStackTrace(System.out);
                check("the test finishes", false);
            }
        }
        System.out.println(problems == 0 ? "Everything is right." : problems + " PROBLEMS");
        System.exit(problems == 0 ? 0 : 1);
    }

    // ---- Tools ----

    static void check(String what, boolean right) {
        System.out.println((right ? "  ok      " : "  PROBLEM ") + what);
        if (!right) problems++;
    }

    /** Waits until it's true. Says how long it took. */
    static long soon(String what, int millis, BooleanSupplier right) throws InterruptedException {
        long start = System.nanoTime();
        while (!right.getAsBoolean()) {
            if ((System.nanoTime() - start) / 1_000_000 > millis) {
                check(what + " (waited " + millis + " ms)", false);
                return -1;
            }
            Thread.sleep(5);
        }
        long took = (System.nanoTime() - start) / 1_000_000;
        check(what + " (after " + took + " ms)", true);
        return took;
    }

    /** Nothing a player would notice. */
    static void smooth(Bot b) {
        for (String bad : List.of("loading screen", "new login", "respawn", "snapped back", "kicked", "entity added twice", "update for unknown entity", "chat number wrong", "skin missing", "sees itself"))
            if (b.count(bad) > 0) check(b.name + ": " + bad + " " + b.count(bad) + " times", false);
        check(b.name + " is still connected, noticed nothing, longest time without any packet " + b.longestSilence + " ms, " + b.blankTicks + " ticks with a hole in the world", !b.failed);
    }

    static void watchCluster() throws IOException {
        gui = SecureConnection.connect(new Address("127.0.0.1", Wire.PORT), ClusterKey.read(Tests.KEY), SecureConnection.GUI);
        DataInputStream in = new DataInputStream(new BufferedInputStream(gui.in()));
        if (in.readInt() != Wire.HEADER) throw new IOException("The master and this test are different versions");
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (true) {
                    ClusterSnapshot s = Wire.read(in);
                    s.newLog().forEach(l -> log.add(l.text()));
                    cluster = s;
                }
            } catch (IOException e) {
                cluster = null;
            }
        });
    }

    static void type(String command) throws IOException {
        new DataOutputStream(gui.out()).writeUTF(command);
    }

    static String workerOf(String player) {
        ClusterSnapshot s = cluster;
        return s == null ? "" : s.players().stream().filter(p -> p.name().equals(player)).map(ClusterSnapshot.Player::worker).findFirst().orElse("");
    }

    /** The worker that runs a region right now, or "nobody". */
    static String owner(String region) throws Exception {
        int before = log.size();
        type("/region info overworld." + region);
        for (int i = 0; i < 300; i++) {
            for (String l : List.copyOf(log).subList(before, log.size())) {
                if (!l.contains("overworld." + region + ": blocks")) continue;
                String[] parts = l.split(", ");
                return parts[parts.length - 2];
            }
            Thread.sleep(10);
        }
        throw new IOException("The master doesn't answer");
    }

    static String west() throws Exception { return owner("-12.0"); }

    static String east() throws Exception { return owner("0.0"); }

    static int regions(String worker) {
        ClusterSnapshot s = cluster;
        return s == null ? 0 : s.workers().stream().filter(w -> w.name().equals(worker)).mapToInt(ClusterSnapshot.Worker::healthy).sum();
    }

    static List<String> workers() {
        ClusterSnapshot s = cluster;
        return s == null ? List.of() : s.workers().stream().filter(ClusterSnapshot.Worker::online).map(ClusterSnapshot.Worker::name).toList();
    }

    static boolean logged(int from, String text) {
        return List.copyOf(log).subList(from, log.size()).stream().anyMatch(l -> l.contains(text));
    }

    /** Types a command into a worker's console and gives back the line with one of these texts. */
    static String ask(String worker, String command, String... expected) throws Exception {
        Path out = Path.of("run/26.3", worker + ".txt");
        long before = Files.size(out);
        run(worker, command);
        for (int i = 0; i < 250; i++) {
            byte[] all = Files.readAllBytes(out);
            for (String line : new String(all, (int) before, all.length - (int) before).split("\n")) for (String e : expected) if (line.contains(e)) return line;
            Thread.sleep(20);
        }
        return "no answer";
    }

    static void run(String worker, String command) throws Exception {
        String pid = Files.readString(Path.of("run/26.3", worker + ".pid")).strip();
        if (!ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false)) throw new IOException(worker + " isn't running"); // Writing would never return.
        Files.writeString(Path.of("run/26.3", worker + ".in"), command + "\n");
    }

    /** Makes sure that the land on both sides of x = 0 belongs to different workers. */
    static void apart() throws Exception {
        for (int i = 0; i < 5 && (west().equals(east()) || west().equals("nobody") || east().equals("nobody")); i++) {
            Thread.sleep(3000); // Something could still be moving.
            if (workers().size() < 2) continue;
            // Giving everything to one worker and then half to the other cuts the world down the middle.
            String one = workers().get(i % 2);
            type("/workers drain " + one);
            for (int n = 0; n < 100 && regions(one) > 0; n++) Thread.sleep(100);
            type("/workers resume " + one);
            for (int n = 0; n < 100 && regions(one) != 4; n++) Thread.sleep(100);
            Thread.sleep(500);
        }
        check("the border at x = 0 is between " + west() + " and " + east(), !west().equals(east()));
    }

    static boolean isBlock(String worker, int x, int y, int z, String block) throws Exception {
        return ask(worker, "execute if block " + x + " " + y + " " + z + " minecraft:" + block, "Test passed", "Test failed").contains("passed");
    }

    static boolean soonBlock(String worker, int x, int y, int z, String block) throws Exception {
        for (int i = 0; i < 25; i++) { if (isBlock(worker, x, y, z, block)) return true; Thread.sleep(100); }
        return false;
    }

    static void part(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("./test.sh"));
        command.addAll(List.of(args));
        int code = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (code != 0) throw new IOException(command + " failed");
    }

    // ---- The tests ----

    /** Back and forth over the border. */
    private static void walk() throws Exception {
        String west = west(), east = east();
        try (Bot a = new Bot("Walker")) {
            a.fly(a.x, 150, a.z);
            a.fly(-15, 150, 8);
            soon(west + " runs the player", 3000, () -> workerOf("Walker").equals(west));
            for (int i = 0; i < 2; i++) {
                a.fly(15, 150, 8);
                soon(east + " runs the player", 3000, () -> workerOf("Walker").equals(east));
                a.fly(-15, 150, 8);
                soon(west + " runs the player", 3000, () -> workerOf("Walker").equals(west));
                int times = i + 1;
                soon("the chat said both, each time", 2000, () -> { synchronized (a) {
                    return List.of(west, east).stream().allMatch(w -> a.chat.stream().filter(c -> c.contains("You're on " + w + " now")).count() >= times);
                } });
            }
            smooth(a);
        }
    }

    /** Two players on two workers, next to each other. */
    private static void together() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(-15, 130, 8.5);
            bob.fly(bob.x, 130, bob.z); bob.fly(15, 130, 8.5);
            soon("they're on different workers", 4000, () -> workerOf("Ann").equals(west) && workerOf("Bob").equals(east));
            ann.fly(-1.5, 130, 8.5);
            bob.fly(1.5, 130, 8.5);
            check("still on different workers", workerOf("Ann").equals(west) && workerOf("Bob").equals(east));
            check("both are in both player lists", ann.list.values().containsAll(List.of("Ann", "Bob")) && bob.list.values().containsAll(List.of("Ann", "Bob")));
            soon("Ann sees Bob", 2000, () -> ann.near(5).size() == 1 && Math.abs(ann.near(5).getFirst().x - 1.5) < 0.1);
            soon("Bob sees Ann", 2000, () -> bob.near(5).size() == 1 && Math.abs(bob.near(5).getFirst().x + 1.5) < 0.1);
            ann.say("hello from the west"); bob.say("hello from the east");
            soon("Bob hears Ann", 2000, () -> bob.heard("hello from the west"));
            soon("Ann hears Bob", 2000, () -> ann.heard("hello from the east"));
            ann.take(36, 1, 64); ann.hold(0);
            bob.take(36, 1, 64); bob.hold(0);
            Thread.sleep(200);

            ann.use(-3, 130, 8);
            soon("Bob sees what Ann builds on her side", 2000, () -> bob.block(-3, 130, 8) == Bot.STONE);
            bob.use(3, 130, 8);
            soon("Ann sees what Bob builds on his side", 2000, () -> ann.block(3, 130, 8) == Bot.STONE);
            ann.use(1, 131, 9);
            soon("Bob sees what Ann builds on his side", 2000, () -> bob.block(1, 131, 9) == Bot.STONE);
            check("both workers have it", soonBlock(east, 1, 131, 9, "stone") && soonBlock(west, 1, 131, 9, "stone"));
            ann.breakBlock(3, 130, 8);
            soon("Bob sees that Ann breaks his block", 2000, () -> bob.block(3, 130, 8) == Bot.AIR);
            bob.breakBlock(-3, 130, 8);
            soon("Ann sees that Bob breaks her block", 2000, () -> ann.block(-3, 130, 8) == Bot.AIR);
            // Both want the same place at the same time. Whatever happens, everyone has to agree about it.
            bob.take(37, Bot.COBBLESTONE, 64); bob.hold(1); // something else than stone
            Thread.sleep(200);
            for (int y = 130; y < 134; y++) { ann.use(0, y, 7); bob.use(0, y, 7); Thread.sleep(50); }
            Thread.sleep(700);
            boolean agree = true;
            for (int y = 130; y < 134; y++) agree &= ann.block(0, y, 7) == bob.block(0, y, 7) && ann.block(0, y, 7) > 0;
            check("they agree who was first", agree);
            for (int y = 130; y < 134; y++) ann.breakBlock(0, y, 7);
            ann.breakBlock(1, 131, 9);
            Thread.sleep(500);
            check("everything is cleaned up", ann.block(0, 130, 7) == 0 && bob.block(0, 133, 7) == 0 && bob.block(1, 131, 9) == 0);
            smooth(ann); smooth(bob);
        }
    }

    /** Things that go over the border by themselves. */
    private static void nature() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 125, ann.z); ann.fly(-8, 125, 8.5);
            soon(west + " runs the player", 3000, () -> workerOf("Ann").equals(west));
            Thread.sleep(1500);
            run(west, "fill -8 119 4 8 119 12 minecraft:stone");
            check("a command that builds on both sides", soonBlock(east, 8, 119, 12, "stone") && soonBlock(west, -8, 119, 4, "stone") && ann.block(5, 119, 8) == Bot.STONE);

            // Between two walls, or it would only run to the closest edge.
            run(west, "fill -8 120 7 8 120 7 minecraft:stone"); run(west, "fill -8 120 9 8 120 9 minecraft:stone");
            Thread.sleep(300);
            run(west, "setblock -2 120 8 minecraft:water");
            check("water flows over the border", soonBlock(east, 2, 120, 8, "water"));
            soon("and the player sees it", 1000, () -> ann.block(2, 120, 8) > 0);
            run(west, "setblock -2 120 8 minecraft:air");
            Thread.sleep(4000);
            check("and it dries up again", isBlock(east, 2, 120, 8, "air") && isBlock(west, -1, 120, 8, "air") && isBlock(east, 0, 120, 8, "air") && ann.block(2, 120, 8) == 0);

            run(west, "fill -4 120 6 3 120 6 minecraft:redstone_wire");
            Thread.sleep(500);
            run(west, "setblock -5 120 6 minecraft:redstone_block");
            check("redstone goes over the border", soonBlock(east, 3, 120, 6, "redstone_wire[power=8]"));
            run(west, "setblock -5 120 6 minecraft:air");
            check("and turns off again", soonBlock(east, 3, 120, 6, "redstone_wire[power=0]"));

            run(west, "fill -8 120 4 8 120 12 minecraft:air");
            Thread.sleep(300);
            run(west, "fill -8 119 4 8 119 12 minecraft:packed_ice");
            Thread.sleep(300);
            for (int i = 0; i < 10; i++) run(west, "summon minecraft:item -1.5 120.2 " + (5.5 + i * 0.7) + " {Tags:[\"thrown\"],PickupDelay:32767,Item:{id:\"minecraft:diamond\",count:" + (i + 1) + "},Motion:[0.4,0.1,0.0]}");
            run(west, "summon minecraft:pig -2.5 120 8.5 {Tags:[\"pig\"],Motion:[0.7,0.2,0.0]}");
            Thread.sleep(3000);
            String items = ask(east, "execute if entity @e[tag=thrown,x=0,dx=30,y=100,dy=40,z=-20,dz=60]", "Test passed", "Test failed");
            check("ten thrown items are on the other side: " + items.replaceAll(".*INFO]: ", ""), items.contains("Count: 10"));
            check("the player sees them once", ann.near(60).stream().map(e -> e.uuid).distinct().count() == ann.near(60).size() && ann.near(60).size() >= 11);
            String pig = ask(east, "execute if entity @e[tag=pig]", "Test passed", "Test failed");
            check("there's one pig: " + pig.replaceAll(".*INFO]: ", ""), pig.contains("Count: 1"));
            run(east, "kill @e[tag=thrown]"); run(east, "kill @e[tag=pig]"); run(west, "kill @e[tag=pig]");
            Thread.sleep(1500);
            check("when the other side removes them, they're gone here too", ask(west, "execute if entity @e[tag=thrown]", "Test passed", "Test failed").contains("failed") && ask(west, "execute if entity @e[tag=pig]", "Test passed", "Test failed").contains("failed"));
            run(west, "fill -8 119 4 8 120 12 minecraft:air");
            run(west, "kill @e[type=item]"); run(east, "kill @e[type=item]");
            Thread.sleep(500);
            smooth(ann);
        }
    }

    /** What a player has goes with them. */
    private static void belongings() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(-8, 130, 8.5);
            soon(west + " runs the player", 3000, () -> workerOf("Ann").equals(west));
            run(west, "clear Ann");
            Thread.sleep(300);
            ann.take(36, 1, 37); ann.take(40, Bot.COBBLESTONE, 5);
            run(west, "experience set Ann 12 levels"); run(west, "effect give Ann minecraft:night_vision 600 0"); run(west, "attribute Ann minecraft:scale base set 0.9");
            Thread.sleep(200);
            ann.fly(8, 130, 8.5);
            soon(east + " runs the player", 3000, () -> workerOf("Ann").equals(east));
            Thread.sleep(300);
            check("blocks in the inventory", ask(east, "clear Ann minecraft:stone 0", "matching", "No items").contains("Found 37 "));
            check("the player's game shows them", ann.inventory.getOrDefault(36, "").equals("1 x37") && ann.inventory.getOrDefault(40, "").equals(Bot.COBBLESTONE + " x5"));
            check("experience", ask(east, "experience query Ann levels", "experience levels").contains("12 "));
            check("effects", ask(east, "execute if entity @a[name=Ann,nbt={active_effects:[{id:\"minecraft:night_vision\"}]}]", "Test passed", "Test failed").contains("passed"));
            check("attributes", ask(east, "attribute Ann minecraft:scale base get", "is 0").contains("0.9"));
            run(east, "attribute Ann minecraft:scale base set 1"); run(east, "effect clear Ann");
            run(east, "gamemode survival Ann");
            Thread.sleep(200);
            run(east, "gamemode creative Ann");
            Thread.sleep(300);
            smooth(ann);
        }
        Thread.sleep(700);
        try (Bot ann = new Bot("Ann")) {
            check("after leaving and coming back, on the same worker", ann.x > 0 && ask(east, "clear Ann minecraft:stone 0", "matching", "No items").contains("Found 37 "));
            run(east, "clear Ann");
            Thread.sleep(200);
        }
    }

    /** In a boat over the border, and back. */
    private static void riding() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 121, ann.z); ann.fly(-8, 121, 8.5);
            soon(west + " runs the player", 3000, () -> workerOf("Ann").equals(west));
            Thread.sleep(500);
            run(west, "fill -12 119 4 12 119 12 minecraft:packed_ice");
            Thread.sleep(500);
            run(west, "summon minecraft:oak_boat -8 120 8.5 {Tags:[\"boat\"]}");
            Thread.sleep(500);
            run(west, "ride Ann mount @e[tag=boat,limit=1]");
            soon("Ann sits in the boat", 2000, () -> ann.vehicle >= 0);
            Thread.sleep(300);
            for (int i = 0; i < 4; i++) {
                String to = i % 2 == 0 ? east : west, other = i % 2 == 0 ? west : east;
                ann.inPairs = i >= 2;
                ann.fly(i % 2 == 0 ? 9 : -9, ann.y, 8.5);
                soon(to + " runs the player", 3000, () -> workerOf("Ann").equals(to));
                Thread.sleep(700);
                check("still in the boat", ann.vehicle >= 0 && ask(to, "execute as Ann on vehicle if entity @s[tag=boat]", "Test passed", "Test failed").contains("passed"));
                check("there's one boat", ask(to, "execute if entity @e[tag=boat]", "Test passed", "Test failed").contains("Count: 1") && ask(other, "execute if entity @e[tag=boat]", "Test passed", "Test failed").contains("Count: 1"));
            }
            ann.inPairs = false;
            check("the boat snapped back " + ann.count("vehicle snapped back") + " times", ann.count("vehicle snapped back") == 0);
            run(west, "ride Ann dismount");
            Thread.sleep(300);
            run(west, "kill @e[tag=boat]"); run(west, "fill -12 119 4 12 119 12 minecraft:air");
            Thread.sleep(500);
            check("a removed boat is gone on both sides", ask(east, "execute if entity @e[tag=boat]", "Test passed", "Test failed").contains("failed"));
        }
    }

    private static void death() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(12, 130, 8.5);
            soon(east + " runs the player", 3000, () -> workerOf("Ann").equals(east));
            run(east, "kill Ann");
            soon("Ann dies and comes back at the start", 4000, () -> ann.count("respawn") == 1 && ann.x < 0);
            soon("which belongs to " + west, 5000, () -> workerOf("Ann").equals(west));
            Thread.sleep(500);
            check("still connected", !ann.failed);
            ann.fly(ann.x, 130, ann.z);
            ann.fly(8, 130, 8.5);
            soon("and can cross the border again", 3000, () -> workerOf("Ann").equals(east));
            check("still connected", !ann.failed);
        }
    }

    /** Swinging an arm and hitting things over the border. Time and weather are the same on both sides. */
    private static void hands() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(-8, 130, 8.5); ann.fly(-1.5, 130, 8.5); // Players only move 3 blocks past the border.
            bob.fly(bob.x, 130, bob.z); bob.fly(5, 130, 8.5);
            soon("they're on different workers", 4000, () -> workerOf("Ann").equals(west) && workerOf("Bob").equals(east));
            soon("Bob sees Ann", 2000, () -> bob.entities.values().stream().anyMatch(e -> Math.abs(e.x + 1.5) < 0.1));
            for (int i = 0; i < 2; i++) {
                synchronized (bob) { bob.swung.clear(); }
                ann.punch();
                soon("Bob sees Ann swing her arm", 2000, () -> bob.swung.size() == 1 && Math.abs(bob.entities.get(bob.swung.iterator().next()).x + 1.5) < 0.1);
                Thread.sleep(500);
            }
            run(east, "summon minecraft:cow 1.2 130 8.5 {NoAI:1b,NoGravity:1b,Tags:[\"target\"]}");
            soon("Ann sees a cow on the other side", 2000, () -> ann.entities.values().stream().anyMatch(e -> Math.abs(e.x - 1.2) < 0.1));
            int cow = ann.entities.entrySet().stream().filter(e -> Math.abs(e.getValue().x - 1.2) < 0.1).findFirst().orElseThrow().getKey();
            ann.attack(cow);
            soon("both see that she hits it", 2000, () -> ann.hurt.contains(cow) && bob.hurt.contains(cow));
            check("it's hurt", ask(east, "execute if entity @e[tag=target,nbt={Health:10.0f}]", "Test passed", "Test failed").contains("failed")
                    && ask(east, "execute if entity @e[tag=target]", "Test passed", "Test failed").contains("Count: 1"));
            run(east, "kill @e[tag=target]"); run(east, "kill @e[type=item]");

            for (String from : List.of(west, east)) {
                String other = from.equals(west) ? east : west, time = from.equals(west) ? "14000" : "1000";
                run(from, "time set " + time);
                Thread.sleep(1500);
                String there = ask(other, "time query time", "time is", "time:", time);
                check("the time that's set on " + from + " is the same on " + other + ": " + there.replaceAll(".*INFO]: ", ""), there.contains(time));
                run(from, "weather rain");
                soon("rain on " + from + " is seen on both sides", 3000, () -> ann.raining && bob.raining);
                run(from, "weather clear");
                soon("and so is the sun", 3000, () -> !ann.raining && !bob.raining);
            }
            smooth(ann); smooth(bob);
        }
    }

    /** Every one of these has to be refused. */
    private static void cheat() throws Exception {
        Net net = new Net(new Socket(InetAddress.getLoopbackAddress(), Bot.port));
        hello(net);
        Bot.encrypt(net, "NotMyAccount", false);
        refused("someone else's name, without their account", net);

        net = new Net(new Socket(InetAddress.getLoopbackAddress(), Bot.port));
        hello(net);
        net.send(new byte[] {3});
        if (Net.id(net.read()) != 1) throw new IllegalStateException("Expected an encryption request");
        refused("skipping the login", net);

        ClusterKey key = ClusterKey.read(Tests.KEY);
        for (int port : List.of(25590, 25600, 25601, 25611, 25612, 25621, 25622)) {
            net = new Net(new Socket(InetAddress.getLoopbackAddress(), port));
            hello(net);
            net.send(new byte[64]); // Together that's enough for something that expects a key.
            refused("port " + port + " without a key", net);
            Address at = new Address("127.0.0.1", port);
            check("port " + port + " refuses another key", !opens(at, ClusterKey.random(), port == 25590 ? SecureConnection.GUI : port > 25620 ? SecureConnection.PLAYERS : SecureConnection.MACHINES));
            check("port " + port + " refuses the right key for something else", !opens(at, key, port > 25620 ? SecureConnection.MACHINES : SecureConnection.PLAYERS));
        }

        for (int port : List.of(25621, 25622)) {
            for (byte[] secret : new byte[][] {null, "a guess that's long enough to be one".getBytes()}) {
                net = new Net(SecureConnection.connect(new Address("127.0.0.1", port), key, SecureConnection.PLAYERS));
                hello(net);
                ByteBuffer question = ByteBuffer.wrap(net.read());
                if (Net.varInt(question) != 4) { check("the worker on port " + port + " asks who it is", false); continue; }
                Net.Out answer = Net.Out.packet(2).varInt(Net.varInt(question)).put(d -> d.writeBoolean(secret != null));
                if (secret != null) answer.put(d -> d.write(new Account(Bot.uuid("NotMyAccount"), "NotMyAccount", List.of()).vouch(secret, "127.0.0.1")));
                net.send(answer.done());
                refused("straight to the worker on port " + port + (secret == null ? "" : " with a wrong signature"), net);
            }
        }
    }

    private static boolean opens(Address at, ClusterKey key, String use) {
        try (SecureConnection c = SecureConnection.connect(at, key, use)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void hello(Net net) throws IOException {
        net.queue(Net.Out.packet(0).varInt(Net.PROTOCOL).string("localhost").put(d -> d.writeShort(25565)).varInt(2).done());
        UUID id = Bot.uuid("NotMyAccount");
        net.send(Net.Out.packet(0).string("NotMyAccount").put(d -> { d.writeLong(id.getMostSignificantBits()); d.writeLong(id.getLeastSignificantBits()); }).done());
    }

    private static void refused(String what, Net net) {
        String result;
        try {
            ByteBuffer b = ByteBuffer.wrap(net.read());
            int id = Net.varInt(b);
            if (id != 0) { check("refused: " + what, false); return; }
            result = Net.string(b);
        } catch (IOException e) {
            result = "disconnected";
        }
        net.close();
        check("refused: " + what + " (" + result + ")", true);
    }

    /** A block that a player saw appear: when it was placed, and when the same player saw it go away again (or 0). */
    private static final class Built {
        final Bot by;
        final long placed;
        volatile long gone;

        Built(Bot by, long placed) {
            this.by = by;
            this.placed = placed;
        }
    }

    /** Several players who fly around and build, while workers crash at random. SEED=8 makes it another storm. */
    private static void storm() throws Exception {
        int seed = Integer.parseInt(System.getenv().getOrDefault("SEED", "7"));
        Random random = new Random(seed);
        String[] names = {"Storm1", "Storm2", "Storm3", "Storm4", "Storm5", "Storm6"};
        Map<List<Integer>, Built> built = new java.util.concurrent.ConcurrentHashMap<>();
        List<Bot> bots = new ArrayList<>();
        for (String n : names) { bots.add(new Bot(n)); Thread.sleep(200); }
        stop = false;
        List<Thread> threads = new ArrayList<>();
        int refused[] = new int[1];
        for (int i = 0; i < bots.size(); i++) {
            Bot b = bots.get(i);
            int number = i;
            Random r = new Random(seed * 100L + i);
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    b.fly(b.x, 135 + number * 6, b.z);
                    b.take(36, 1, 64); b.hold(0);
                    while (!stop && !b.failed) {
                        b.fly(r.nextInt(80) - 40, 135 + number * 6, r.nextInt(80) - 40);
                        int x = (int) Math.floor(b.x), y = 133 + number * 6, z = (int) Math.floor(b.z);
                        if (built.containsKey(List.of(x, y, z))) continue;
                        long placed = System.nanoTime();
                        b.use(x, y, z);
                        Thread.sleep(150);
                        if (b.block(x, y, z) == Bot.STONE) built.put(List.of(x, y, z), new Built(b, placed));
                        else synchronized (refused) { refused[0]++; }
                    }
                } catch (Exception e) {
                    e.printStackTrace(System.out);
                }
            }));
        }
        Thread watcher = Thread.ofPlatform().daemon().start(() -> {
            while (true) {
                built.forEach((at, how) -> {
                    int seen = how.by.block(at.get(0), at.get(1), at.get(2));
                    if (how.gone == 0 && seen >= 0 && seen != Bot.STONE) how.gone = System.nanoTime();
                });
                try { Thread.sleep(10); } catch (InterruptedException e) { return; }
            }
        });
        List<Long> crashes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Thread.sleep(5000 + random.nextInt(3000));
            String victim = workers().get(random.nextInt(workers().size()));
            long before = System.nanoTime();
            part("kill", victim);
            crashes.add(System.nanoTime());
            System.out.printf("          crash %d took %d ms%n", i + 1, (crashes.getLast() - before) / 1_000_000);
            Thread.sleep(random.nextInt(5000)); // Often it's back before the master gives up on it.
            part("start", victim);
            soon("both workers have land", 30000, () -> workers().size() == 2 && regions(workers().get(0)) == 4 && regions(workers().get(1)) == 4);
        }
        stop = true;
        for (Thread t : threads) t.join();
        Thread.sleep(2500);
        Map<String, String> owners = new HashMap<>();
        for (String r : List.of("-12.-16", "-12.0", "0.-16", "0.0")) owners.put(r, owner(r));
        int missing = 0, young = 0;
        for (var e : built.entrySet()) {
            int x = e.getKey().get(0), y = e.getKey().get(1), z = e.getKey().get(2);
            if (isBlock(owners.get((x < 0 ? "-12." : "0.") + (z < 0 ? "-16" : "0")), x, y, z, "stone")) continue;
            Built how = e.getValue();
            boolean lately = crashes.stream().anyMatch(c -> c > how.placed && c - how.placed < 1_300_000_000L);
            if (lately) young++; else missing++;
            System.out.println("          " + (lately ? "lost " : "MISSING ") + e.getKey() + ", placed " + crashes.stream().map(c -> (how.placed - c) / 1_000_000 + " ms").toList()
                    + " after the crashes, " + (how.gone == 0 ? "never seen going away" : "seen for " + (how.gone - how.placed) / 1_000_000 + " ms"));
        }
        check(built.size() + " blocks built by 6 players during 3 crashes, " + refused[0] + " refused, " + young + " from the last second before a crash were lost, " + missing + " others", missing == 0);
        watcher.interrupt();
        int different = 0;
        for (Bot b : bots) for (var e : built.keySet()) {
            int seen = b.block(e.get(0), e.get(1), e.get(2));
            if (seen >= 0 && Math.abs(e.get(0) - b.x) < 100 && Math.abs(e.get(2) - b.z) < 100 && (seen == Bot.STONE) != isBlock(owners.get((e.get(0) < 0 ? "-12." : "0.") + (e.get(2) < 0 ? "-16" : "0")), e.get(0), e.get(1), e.get(2), "stone")) different++;
        }
        check("players see " + different + " blocks differently from what's there", different == 0);
        for (Bot b : bots) { smooth(b); b.close(); }
        for (int y = 133; y < 170; y += 6) for (String w : workers()) run(w, "fill -48 " + y + " -48 48 " + y + " 48 minecraft:air");
    }

    private static volatile boolean stop;

    /** Everything that the GUI shows and can do. */
    private static void gui() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(-8, 130, 8.5);
            soon("the GUI shows the player on " + west, 3000, () -> workerOf("Ann").equals(west));
            ClusterSnapshot s = cluster;
            check("it shows all machines: " + s.machines().stream().map(m -> m.name() + (m.online() ? "" : " (offline)")).toList(),
                    s.machines().stream().filter(ClusterSnapshot.Machine::online).map(ClusterSnapshot.Machine::name).toList().containsAll(List.of("master", "storage", "gateway", west, east)));
            check("both workers are at 20 TPS: " + s.workers().stream().map(w -> String.format("%.1f", w.tps())).toList(), s.workers().stream().filter(ClusterSnapshot.Worker::online).allMatch(w -> w.tps() > 19));
            ann.take(36, 1, 64); ann.hold(0);
            Thread.sleep(200);
            ann.use(-8, 132, 8);
            soon("the player builds something", 1000, () -> ann.block(-8, 132, 8) == Bot.STONE);
            type("/region move overworld.-12.0 " + east);
            soon("/region move gives the land to " + east, 6000, () -> regions(east) == 5 && regions(west) == 3);
            soon("the player goes with it", 5000, () -> workerOf("Ann").equals(east));
            check("with what was built just before", soonBlock(east, -8, 132, 8, "stone") && ann.block(-8, 132, 8) == Bot.STONE);
            type("/workers drain " + west);
            soon("/workers drain empties " + west, 20000, () -> regions(west) == 0 && regions(east) == 8);
            type("/workers resume " + west);
            soon("/workers resume gives it half again", 20000, () -> regions(west) == 4 && regions(east) == 4);
            ann.breakBlock(-8, 132, 8);
            Thread.sleep(300);
            check("the block can still be broken", ann.block(-8, 132, 8) == Bot.AIR);
            type("/machine shutdown " + west);
            soon("/machine shutdown turns " + west + " off", 25000, () -> !workers().contains(west));
            soon(east + " runs everything", 3000, () -> regions(east) == 8);
            smooth(ann);
            part("start", west);
            soon("it comes back and gets half", 30000, () -> regions(west) == 4 && regions(east) == 4);
            smooth(ann);
        }
    }

    /** Builds without a pause while the land moves back and forth. Nothing may get lost. */
    private static void moves() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(-8, 130, 8.5);
            soon("the player is on " + west, 3000, () -> workerOf("Ann").equals(west));
            ann.take(36, 1, 64); ann.hold(0);
            Thread.sleep(200);
            int from = log.size();
            Set<Integer> refused = new TreeSet<>();
            for (int i = 0; i < 160; i++) {
                if (i % 40 == 5) type("/region move overworld.-12.0 " + (i % 80 == 5 ? east : west));
                int x = -10 + i % 5, y = 126 + i / 25, z = 6 + i / 5 % 5;
                int number = ann.use(x, y, z);
                for (int j = 0; j < 100 && ann.acknowledged < number; j++) Thread.sleep(10);
                Thread.sleep(30);
                if (ann.block(x, y, z) != Bot.STONE) refused.add(i);
            }
            Thread.sleep(1500);
            long moves = List.copyOf(log).subList(from, log.size()).stream().filter(l -> l.contains("runs overworld.-12.0")).count();
            check("the land moved " + moves + " times meanwhile", moves >= 3);
            String now = west();
            int missing = 0, wrong = 0;
            for (int i = 0; i < 160; i++) {
                int x = -10 + i % 5, y = 126 + i / 25, z = 6 + i / 5 % 5;
                boolean there = isBlock(now, x, y, z, "stone");
                if (there != (ann.block(x, y, z) == Bot.STONE)) wrong++;
                if (!there && !refused.contains(i)) missing++;
            }
            check("160 blocks placed, " + refused.size() + " refused while the land was moving, " + missing + " lost, " + wrong + " that the player sees differently", missing == 0 && wrong == 0);
            run(now, "fill -10 126 6 -6 133 10 minecraft:air");
            Thread.sleep(1000);
            smooth(ann);
        }
        soon("it's balanced again", 20000, () -> regions(west) == 4 && regions(east) == 4);
    }

    /** The corner of the half that goes away, in blocks. The master says where it cut. */
    private static int[] cut(String region, String to) throws Exception {
        int from = log.size();
        type("/region split " + region + " " + to);
        soon(region + " is cut in two", 6000, () -> logged(from, "Cut " + region + " in two"));
        String line = List.copyOf(log).subList(from, log.size()).stream().filter(l -> l.contains("Cut " + region + " in two")).findFirst().orElseThrow();
        String[] name = line.replaceAll(".*in two: (\\S+) .*", "$1").split("\\.");
        soon(to + " runs its half", 6000, () -> logged(from, to + " runs overworld." + name[1] + "." + name[2]));
        return new int[] {Integer.parseInt(name[1]) * 16, Integer.parseInt(name[2]) * 16};
    }

    /** Someone who builds a wall, and remembers what was refused. */
    private static int build(Bot bot, int x, int z, int first, int count) throws Exception {
        int refused = 0;
        for (int i = first; i < first + count; i++) {
            int number = bot.use(x + i % 5, 126 + i / 25, z + i / 5 % 5);
            for (int j = 0; j < 100 && bot.acknowledged < number; j++) Thread.sleep(10);
            Thread.sleep(50);
            if (bot.block(x + i % 5, 126 + i / 25, z + i / 5 % 5) != Bot.STONE) refused++;
        }
        return refused;
    }

    private static int count(String worker, int x, int z, int blocks) throws Exception {
        int there = 0;
        for (int i = 0; i < blocks; i++) if (isBlock(worker, x + i % 5, 126 + i / 25, z + i / 5 % 5, "stone")) there++;
        return there;
    }

    /** A region is cut while people are building in it, also with a crash in the middle, and put together again. */
    /** Nobody types anything: the land follows the players by itself. */
    private static void follow() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            ann.fly(ann.x, 130, ann.z); ann.fly(20, 130, 20);
            bob.fly(bob.x, 130, bob.z); bob.fly(170, 130, 20); bob.fly(170, 130, 230);
            soon("both are on " + east, 5000, () -> workerOf("Ann").equals(east) && workerOf("Bob").equals(east));
            type("/region follow on");
            soon("the region is cut between them, and each has their own worker", 40000, () -> regions(west) + regions(east) == 9 && !workerOf("Ann").equals(workerOf("Bob")));
            bob.fly(170, 130, 30); bob.fly(24, 130, 24);
            soon("Bob is with Ann again", 5000, () -> workerOf("Ann").equals(workerOf("Bob")));
            soon("and the land is in one piece", 60000, () -> regions(west) + regions(east) == 8);
            Thread.sleep(12000);
            check("nobody gets a border between two who stand together", regions(west) + regions(east) == 8 && workerOf("Ann").equals(workerOf("Bob")));
            smooth(ann); smooth(bob);
        } finally {
            type("/region follow off");
        }
        soon("it's balanced again", 60000, () -> regions(west) == 4 && regions(east) == 4);
    }

    private static void cuts() throws Exception {
        String west = west(), east = east();
        try (Bot ann = new Bot("Ann"); Bot bob = new Bot("Bob")) {
            // At opposite corners of the same region, so wherever it's cut, they're not in the same half.
            ann.fly(ann.x, 130, ann.z); ann.fly(20, 130, 20);
            bob.fly(bob.x, 130, bob.z); bob.fly(170, 130, 20); bob.fly(170, 130, 230);
            soon("both are on " + east, 5000, () -> workerOf("Ann").equals(east) && workerOf("Bob").equals(east));
            for (Bot b : List.of(ann, bob)) { b.take(36, 1, 64); b.take(37, 1, 64); b.take(38, 1, 64); b.hold(0); }
            Thread.sleep(500);
            java.util.concurrent.CompletableFuture<int[]> building = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return new int[] {build(ann, 18, 18, 0, 100), 0}; } catch (Exception e) { throw new IllegalStateException(e); }
            });
            java.util.concurrent.CompletableFuture<int[]> building2 = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return new int[] {build(bob, 168, 228, 0, 100), 0}; } catch (Exception e) { throw new IllegalStateException(e); }
            });
            Thread.sleep(1000);
            int[] corner = cut("overworld.0.0", west);
            int stays = building.get()[0], goes = building2.get()[0];
            soon("Bob is on " + west + " now, and Ann still on " + east, 5000, () -> workerOf("Bob").equals(west) && workerOf("Ann").equals(east));
            check("cut at " + corner[0] + ", " + corner[1] + ": in the half that stayed " + stays + " of 100 blocks were refused, in the other one " + goes, stays == 0 && goes < 60);
            check("nothing was lost", count(east, 18, 18, 100) == 100 - stays && count(west, 168, 228, 100) == 100 - goes);

            int from = log.size();
            type("/region join overworld.0.0");
            soon("it's in one piece again", 15000, () -> logged(from, "Put overworld.0.0 together again"));
            soon("on one worker", 5000, () -> regions(west) + regions(east) == 8 && workerOf("Ann").equals(workerOf("Bob")));
            String now = workerOf("Ann");
            check("still nothing lost", count(now, 18, 18, 100) == 100 - stays && count(now, 168, 228, 100) == 100 - goes);
            run(now, "fill 18 126 18 22 129 22 minecraft:air"); run(now, "fill 168 126 228 172 129 232 minecraft:air");
            Thread.sleep(500);
            smooth(ann); smooth(bob);
        }
        soon("it's balanced again", 60000, () -> regions(west) == 4 && regions(east) == 4);
    }

    /** Both sides of a cut crash in the middle of it, one after the other. */
    private static void cutcrash() throws Exception {
        String west = west(), east = east();
        for (int round = 0; round < 4; round++) {
            String has = owner("0.0"), gets = has.equals(west) ? east : west;
            try (Bot ann = new Bot("Ann")) {
                ann.fly(ann.x, 130, ann.z); ann.fly(20, 130, 20);
                soon("Ann is on " + has, 5000, () -> workerOf("Ann").equals(has));
                ann.take(36, 1, 64); ann.hold(0);
                Thread.sleep(300);
                int refused = build(ann, 18, 18, 0, 25);
                Thread.sleep(2500); // So these are saved for sure.
                String victim = round % 2 == 0 ? has : gets, other = victim.equals(has) ? gets : has;
                type("/region split overworld.0.0 " + gets);
                Thread.sleep(700 + round * 300L); // Before, at and after the moment when it's cut.
                part("kill", victim);
                int from = log.size();
                soon("Ann goes on at " + other, 25000, () -> workerOf("Ann").equals(other));
                soon("someone runs all of the land", 25000, () -> regions(victim) == 0 && logged(from, "lost it"));
                Thread.sleep(3000);
                int there = count(other, 18, 18, 25);
                check("a crash of " + (victim.equals(has) ? "the old owner" : "the new owner") + ", " + (700 + round * 300) + " ms after the command: " + there + " of 25 blocks are still there, " + refused + " were refused",
                        refused == 0 && there == 25);
                run(other, "fill 18 126 18 22 129 22 minecraft:air");
                Thread.sleep(1500);
                part("start", victim);
            }
            int from = log.size();
            type("/region join overworld.0.0");
            // If the crash came before the cut, there's nothing to put together.
            soon("everything is whole and balanced again", 90000, () -> (logged(from, "Put overworld.0.0 together again") || logged(from, "isn't cut"))
                    && regions(west) == 4 && regions(east) == 4);
            Thread.sleep(2500);
        }
    }

    /** The master or the storage crashes in the middle of a cut, while someone is building there. */
    private static void cutrestart() throws Exception {
        String west = west(), east = east();
        for (int round = 0; round < 6; round++) {
            String victim = round % 2 == 0 ? "master" : "storage";
            long delay = 400 + round / 2 * 500; // Before anyone agreed, around the moment of the cut, and just after it.
            String has = owner("0.0"), gets = has.equals(west) ? east : west;
            try (Bot ann = new Bot("Ann")) {
                ann.fly(ann.x, 130, ann.z); ann.fly(20, 130, 20);
                soon("Ann is on " + has, 5000, () -> workerOf("Ann").equals(has));
                for (int i = 0; i < 3; i++) ann.take(36 + i, 1, 64);
                ann.hold(0);
                Thread.sleep(300);
                java.util.concurrent.CompletableFuture<Integer> building = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try { return build(ann, 18, 18, 0, 64); } catch (Exception e) { throw new IllegalStateException(e); }
                });
                Thread.sleep(500);
                type("/region split overworld.0.0 " + gets);
                Thread.sleep(delay);
                part("kill", victim);
                Thread.sleep(1000);
                part("start", victim);
                if (victim.equals("master")) {
                    cluster = null;
                    for (int i = 0; i < 50; i++) { try { watchCluster(); break; } catch (IOException e) { Thread.sleep(100); } }
                }
                int refused = building.get();
                soon("both workers are there", 20000, () -> workers().size() == 2 && regions(west) + regions(east) >= 8);
                Thread.sleep(3000); // Everything is saved, and whatever was cut runs.
                int more = build(ann, 18, 18, 64, 25);
                int there = count(owner("0.0"), 18, 18, 64);
                check("the " + victim + " crashed " + delay + " ms after the command: " + there + " of " + (64 - refused) + " blocks are there, " + refused
                        + " were refused, and afterwards " + more + " of 25", there == 64 - refused && more == 0 && !ann.failed);
                run(owner("0.0"), "fill 18 126 18 22 130 22 minecraft:air");
                Thread.sleep(500);
            }
            int from = log.size();
            type("/region join overworld.0.0");
            soon("everything is whole and balanced again", 90000, () -> (logged(from, "Put overworld.0.0 together again") || logged(from, "isn't cut"))
                    && regions(west) == 4 && regions(east) == 4);
            Thread.sleep(2500);
        }
    }

    /** kill -9 on the worker that runs the player. */
    private static void crash() throws Exception {
        String west = west(), east = east();
        try (Bot bob = new Bot("Bob"); Bot ann = new Bot("Ann")) {
            bob.fly(bob.x, 130, bob.z); bob.fly(8, 130, 8.5);
            ann.fly(ann.x, 130, ann.z); ann.fly(-12, 130, 8.5);
            soon("Bob is on " + east + ", Ann on " + west, 4000, () -> workerOf("Bob").equals(east) && workerOf("Ann").equals(west));
            bob.take(36, 1, 64); bob.take(37, Bot.COBBLESTONE, 7); bob.hold(0);
            Thread.sleep(200);
            bob.use(8, 132, 8);
            run(east, "setblock 8 126 12 minecraft:chest{Items:[{Slot:0b,id:\"minecraft:diamond\",count:3}]}");
            run(east, "summon minecraft:armor_stand 10.5 126 12.5 {NoGravity:1b,Tags:[\"kept\"]}");
            Thread.sleep(6000); // Mobs are saved every 5 seconds.
            synchronized (bob) { bob.longestSilence = 0; }
            int from = log.size();
            part("kill", east);
            long start = System.nanoTime();
            soon("Bob goes on at " + west, 8000, () -> workerOf("Bob").equals(west));
            check("Bob still sees the block", bob.block(8, 132, 8) == Bot.STONE);
            Thread.sleep(300);
            bob.use(8, 133, 8);
            Thread.sleep(700);
            if (owner("0.0").equals("nobody") || !logged(from, west + " runs overworld.0.0"))
                check("nothing can be built where nobody runs the land", bob.block(8, 133, 8) == Bot.AIR && !isBlock(west, 8, 133, 8, "stone"));
            else check("the land was still without an owner", false);
            int f = from;
            soon("the master gives the land to " + west, 20000, () -> logged(f, west + " runs overworld.0.0"));
            System.out.println("          that's " + (System.nanoTime() - start) / 1_000_000 + " ms after the crash");
            bob.use(8, 133, 8);
            soon("now it can be built on", 2000, () -> bob.block(8, 133, 8) == Bot.STONE);
            check("the block from before the crash is there", isBlock(west, 8, 132, 8, "stone"));
            check("and the new one", isBlock(west, 8, 133, 8, "stone"));
            check("what's in the chest", ask(west, "data get block 8 126 12 Items", "minecraft:diamond", "Found no", "not a block").contains("count: 3"));
            check("the armor stand, once", ask(west, "execute if entity @e[tag=kept]", "Test passed", "Test failed").contains("Count: 1"));
            check("Bob's things too", ask(west, "clear Bob minecraft:diorite 0", "matching", "No items").length() > 0 && bob.inventory.getOrDefault(37, "").equals(Bot.COBBLESTONE + " x7"));
            smooth(bob); smooth(ann);
            part("start", east);
            soon(east + " comes back and gets half", 30000, () -> regions(west) == 4 && regions(east) == 4);
            String now = east();
            check("what was built is there on " + now, soonBlock(now, 8, 132, 8, "stone") && soonBlock(now, 8, 133, 8, "stone"));
            check("and the chest", ask(now, "data get block 8 126 12 Items", "minecraft:diamond", "Found no", "not a block").contains("count: 3"));
            run(now, "setblock 8 126 12 minecraft:air"); run(now, "kill @e[tag=kept]"); run(now, "kill @e[type=item]");
            bob.breakBlock(8, 132, 8); bob.breakBlock(8, 133, 8);
            Thread.sleep(500);
            check("and can be taken away", bob.block(8, 132, 8) == Bot.AIR && bob.block(8, 133, 8) == Bot.AIR);
            smooth(bob); smooth(ann);
        }
    }

    /** How much a crash loses when someone builds without a pause. */
    private static void loss() throws Exception {
        String west = west(), east = east();
        try (Bot bob = new Bot("Bob")) {
            bob.fly(bob.x, 130, bob.z); bob.fly(8.5, 131, 8.5);
            soon("Bob is on " + east, 4000, () -> workerOf("Bob").equals(east));
            bob.take(36, 1, 64); bob.hold(0);
            Thread.sleep(300);
            long[] placed = new long[125];
            int count = 0;
            for (; count < 75; count++) {
                int i = count;
                bob.use(6 + i % 5, 128 + i / 25, 6 + i / 5 % 5);
                soonQuiet(1000, () -> bob.block(6 + i % 5, 128 + i / 25, 6 + i / 5 % 5) == Bot.STONE);
                placed[i] = System.nanoTime();
                if (bob.block(6 + i % 5, 128 + i / 25, 6 + i / 5 % 5) != Bot.STONE) throw new IllegalStateException("Block " + i + " can't be placed");
                Thread.sleep(50); // Paper ignores players who are faster than about 8 blocks in 300 ms.
            }
            int from = log.size();
            part("kill", east);
            long crash = System.nanoTime();
            soon("the land moves to " + west, 20000, () -> logged(from, west + " runs overworld.0.0"));
            int lost = 0;
            long oldest = 0;
            for (int i = 0; i < count; i++) {
                if (isBlock(west, 6 + i % 5, 128 + i / 25, 6 + i / 5 % 5, "stone")) continue;
                lost++;
                oldest = Math.max(oldest, (crash - placed[i]) / 1_000_000);
            }
            check("of " + count + " blocks " + lost + " were lost, the oldest was " + oldest + " ms old", oldest < 1500);
            Thread.sleep(200);
            boolean same = true;
            for (int i = 0; i < count; i++) same &= (bob.block(6 + i % 5, 128 + i / 25, 6 + i / 5 % 5) == Bot.STONE) == isBlock(west, 6 + i % 5, 128 + i / 25, 6 + i / 5 % 5, "stone");
            check("Bob sees exactly what's there", same);
            run(west, "fill 6 126 6 10 131 10 minecraft:air");
            Thread.sleep(500);
            smooth(bob);
            part("start", east);
            soon(east + " comes back", 30000, () -> regions(west) == 4 && regions(east) == 4);
        }
    }

    private static void soonQuiet(int millis, BooleanSupplier right) throws InterruptedException {
        for (int i = 0; i < millis / 5 && !right.getAsBoolean(); i++) Thread.sleep(5);
    }

    /** A worker that stops answering for a while, and then goes on as if nothing happened. That's worse than a crash. */
    private static void freeze() throws Exception {
        String west = west(), east = east();
        try (Bot bob = new Bot("Bob")) {
            bob.fly(bob.x, 130, bob.z); bob.fly(8, 130, 8.5);
            soon("Bob is on " + east, 4000, () -> workerOf("Bob").equals(east));
            bob.take(36, 1, 64); bob.hold(0);
            Thread.sleep(200);
            bob.use(8, 134, 8);
            Thread.sleep(2000);
            int from = log.size();
            String pid = Files.readString(Path.of("run/26.3", east + ".pid")).strip();
            new ProcessBuilder("kill", "-STOP", pid).start().waitFor();
            try {
                soon("Bob goes on at " + west, 20000, () -> workerOf("Bob").equals(west) && logged(from, "Lost the connection to " + east));
                soon("the master gives the land to " + west, 20000, () -> logged(from, west + " runs overworld.0.0"));
                Thread.sleep(300);
                bob.breakBlock(8, 134, 8);
                bob.use(8, 135, 8);
                soon("Bob builds there", 2000, () -> bob.block(8, 135, 8) == Bot.STONE && bob.block(8, 134, 8) == Bot.AIR);
                Thread.sleep(1500);
            } finally {
                new ProcessBuilder("kill", "-CONT", pid).start().waitFor();
            }
            soon(east + " wakes up and is in the cluster again", 20000, () -> regions(west) == 4 && regions(east) == 4);
            String now = east();
            check("what Bob did in the meantime is still there on " + now, soonBlock(now, 8, 135, 8, "stone") && isBlock(now, 8, 134, 8, "air"));
            bob.breakBlock(8, 135, 8);
            Thread.sleep(500);
            smooth(bob);
        }
    }

    /** The master and the storage can be away for a moment without anyone noticing. */
    private static void restarts() throws Exception {
        String west = west(), east = east();
        try (Bot bob = new Bot("Bob")) {
            bob.fly(bob.x, 130, bob.z); bob.fly(8, 130, 8.5);
            soon("Bob is on " + east, 4000, () -> workerOf("Bob").equals(east));
            bob.take(36, 1, 64); bob.hold(0);
            Thread.sleep(200);
            part("kill", "master");
            Thread.sleep(2000);
            bob.use(8, 136, 8);
            soon("Bob can build without a master", 1000, () -> bob.block(8, 136, 8) == Bot.STONE);
            part("start", "master");
            for (int i = 0; i < 50; i++) { try { watchCluster(); break; } catch (IOException e) { Thread.sleep(100); } }
            Thread.sleep(3000);
            check("everyone still has their land", east().equals(east) && west().equals(west));
            soon("nothing moved", 5000, () -> regions(west) == 4 && regions(east) == 4);
            part("kill", "storage");
            bob.use(8, 137, 8);
            soon("Bob can build without the storage", 1000, () -> bob.block(8, 137, 8) == Bot.STONE);
            Thread.sleep(2000);
            part("start", "storage");
            Thread.sleep(1500);
            type("/region move overworld.0.0 " + west);
            soon("the land moves to " + west, 8000, () -> regions(west) == 5);
            check("with what was built while the storage was away", soonBlock(west, 8, 136, 8, "stone") && soonBlock(west, 8, 137, 8, "stone"));
            soon("it's balanced again", 20000, () -> regions(west) == 4 && regions(east) == 4);
            bob.breakBlock(8, 136, 8); bob.breakBlock(8, 137, 8);
            Thread.sleep(500);
            smooth(bob);
        }
    }
}
