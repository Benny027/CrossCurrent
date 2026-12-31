package dev.crosscurrent.gateway;

import dev.crosscurrent.link.*;
import dev.crosscurrent.secure.*;
import java.io.*;
import java.util.*;
import java.util.stream.*;

/**
 * Many pretend players, to see if the land follows them: ./test.sh crowd [players] [seconds for each part]
 * They fly around everywhere, then all go to one place, build there, walk around together, and leave.
 */
final class Crowd {
    private static volatile ClusterSnapshot cluster;
    private static final List<Bot> bots = Collections.synchronizedList(new ArrayList<>());
    private static final long START = System.nanoTime();
    /** Where everyone goes, and how far around it, in blocks. */
    private static volatile double x, z, around = 10_000;
    private static volatile boolean building;
    private static volatile boolean stop;
    /** How many regions there are when nobody is here. */
    private static final int LEFT = "fixed".equals(System.getenv("REGIONS")) ? 8 : 0;

    public static void main(String[] args) throws Exception {
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 99, seconds = args.length > 1 ? Integer.parseInt(args[1]) : 90;
        Bot.light = true;
        gui = SecureConnection.connect(new Address("127.0.0.1", Wire.PORT), ClusterKey.read(Tests.KEY), SecureConnection.GUI);
        DataInputStream in = new DataInputStream(new BufferedInputStream(gui.in()));
        if (in.readInt() != Wire.HEADER) throw new IOException("The master and this test are different versions");
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (true) {
                    ClusterSnapshot s = Wire.read(in);
                    for (var l : s.newLog()) listed.add(l.text());
                    if (cluster != null) for (var l : s.newLog()) if (l.text().matches(".*(Cut|Put|Moved|lost|Lost|Didn't|Gave).*")) say("   " + l.text().substring(l.text().indexOf(']') + 2));
                    cluster = s;
                }
            } catch (IOException e) {
                say("The master is gone");
                System.exit(1);
            }
        });
        Tests.startGateway();
        Thread.ofPlatform().daemon().start(Crowd::watch);

        say("--- joining");
        while (bots.size() < players && !stop) {
            int number = bots.size() + 1;
            try {
                Bot b = new Bot("Bot" + number);
                bots.add(b);
                Thread.ofPlatform().daemon().start(() -> live(b, number));
            } catch (Exception e) {
                say("Couldn't join: " + e.getMessage());
                Thread.sleep(2000);
            }
            Thread.sleep(300);
        }
        Thread.sleep(5000);
        int stuck = 0;
        for (Bot b : List.copyOf(bots)) synchronized (b) { if (b.y < 120) stuck++; }
        if (stuck > 0) say("PROBLEM: " + stuck + " of them are stuck");
        if (args.length > 2 && args[2].equals("switch")) {
            allAtOnce();
            System.exit(0);
        }
        part("everywhere", seconds);
        x = 100; z = 60; around = 45;
        part("all in one place", seconds * 2);
        mobs(true);
        building = true;
        part("building there", seconds);
        building = false;
        mobs(false);
        say("--- walking around together");
        for (int[] to : new int[][] {{100, -150}, {-150, -150}, {-150, 150}, {100, 150}}) {
            for (int i = 0; i < seconds / 2 && !stop; i++) {
                x += Math.clamp(to[0] - x, -6, 6);
                z += Math.clamp(to[1] - z, -6, 6);
                Thread.sleep(1000);
            }
        }
        report("walking around together");
        say("--- everyone leaves");
        for (Bot b : List.copyOf(bots)) b.close();
        for (int i = 0; i < 240; i++) {
            Thread.sleep(1000);
            if (regions() == LEFT) break;
        }
        say(regions() == LEFT ? "All land is " + (LEFT == 0 ? "given back" : "whole again") : "PROBLEM: there are still " + regions() + " regions");
        System.exit(0);
    }

    /** Only the hardest moment: everyone stands in one region, and all of it moves to another worker. */
    private static void allAtOnce() throws Exception {
        x = 100; z = 60; around = 45;
        part("gathering", 45);
        if (MOBS > 0) mobs(true);
        for (int i = 0; i < 3; i++) {
            Map<String, Integer> has = new TreeMap<>();
            cluster.players().forEach(p -> has.merge(p.worker(), 1, Integer::sum));
            String most = Collections.max(has.entrySet(), Map.Entry.comparingByValue()).getKey();
            String to = workers().stream().map(ClusterSnapshot.Worker::name).filter(n -> !n.equals(most)).findFirst().orElseThrow();
            say("Moving everyone from " + most + " to " + to);
            long start = System.nanoTime();
            new DataOutputStream(gui.out()).writeUTF("/region move overworld.0.0 " + to);
            int here = 0;
            for (int n = 0; n < 250 && here < bots.size() * 95 / 100; n++) {
                Thread.sleep(100);
                here = (int) cluster.players().stream().filter(p -> p.worker().equals(to)).count();
            }
            say(here + " of them are on " + to + " after " + (System.nanoTime() - start) / 1_000_000 + " ms");
            part("all at once", 12);
        }
        if (MOBS > 0) mobs(false);
        Thread.sleep(1000);
    }

    private static void live(Bot b, int number) {
        Random r = new Random(number);
        double y = 125 + number % 8 * 4;
        try {
            b.fly(b.x, y, b.z); // Up first, or it gets stuck in a hill.
            Thread.ofPlatform().daemon().start(() -> overIt(b));
            while (!b.failed && !b.closing) {
                b.fly(Math.clamp(x + (r.nextDouble() * 2 - 1) * Math.min(around, 360), -360, 360), y, Math.clamp(z + (r.nextDouble() * 2 - 1) * Math.min(around, 240), -240, 240));
                if (around < 1000) Thread.sleep(r.nextInt(6000)); // In a crowd, people stop now and then.
                if (!building || number % 3 != 0) continue;
                b.take(36, 1, 64);
                b.hold(0);
                for (int i = 0; i < 10; i++) {
                    b.use((int) Math.floor(b.x) + i % 3 - 1, (int) y - 2, (int) Math.floor(b.z) + i / 3 - 1);
                    Thread.sleep(200);
                }
            }
        } catch (Exception e) {
            // It left.
        }
    }

    /** Players alone don't cost much. A farm full of villagers in the middle of everyone does. */
    private static void mobs(boolean there) throws Exception {
        if (!there) {
            for (var w : workers()) Tests.run(w.name(), "kill @e[tag=crowd]");
            return;
        }
        listed.clear();
        new DataOutputStream(gui.out()).writeUTF("/region list");
        Thread.sleep(1500);
        Map<int[], String> land = new HashMap<>();
        for (String l : List.copyOf(listed)) {
            var m = LAND.matcher(l);
            if (m.find()) land.put(new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))}, m.group(5));
        }
        int asked = 0;
        for (int i = 0; i < MOBS; i++) {
            int mx = 100 - 40 + i * 37 % 80, mz = 60 - 40 + i * 53 % 80;
            String owner = land.entrySet().stream().filter(e -> { int[] l = e.getKey(); return mx >= l[0] && mx <= l[2] && mz >= l[1] && mz <= l[3]; }).map(Map.Entry::getValue).findFirst().orElse(null);
            if (owner != null) {
                Tests.run(owner, "summon villager " + mx + " 124 " + mz + " {Tags:[\"crowd\"],PersistenceRequired:1b,active_effects:[{id:\"minecraft:slow_falling\",duration:1200}]}");
                asked++;
            }
        }
        say("Asked for " + asked + " villagers");
    }

    private static final java.util.regex.Pattern LAND = java.util.regex.Pattern.compile("blocks (-?\\d+), (-?\\d+) to (-?\\d+), (-?\\d+), .* ms, (\\S+), v");
    private static final List<String> listed = Collections.synchronizedList(new ArrayList<>());
    private static SecureConnection gui;
    private static final int MOBS = Integer.getInteger("mobs", 600);

    /** When something is in the way, it goes up a bit. */
    private static void overIt(Bot b) {
        int before = 0;
        try {
            while (!b.failed && !b.closing) {
                Thread.sleep(1000);
                int snapped;
                synchronized (b) { snapped = b.seen.getOrDefault("snapped back", 0); }
                if (snapped > before + 10) b.fly(b.x, b.y + 3, b.z);
                before = snapped;
            }
        } catch (InterruptedException e) {
            // It left.
        }
    }

    private static int regions() {
        ClusterSnapshot s = cluster;
        return s == null ? 0 : s.workers().stream().mapToInt(w -> w.healthy() + w.changing()).sum();
    }

    private static List<ClusterSnapshot.Worker> workers() {
        ClusterSnapshot s = cluster;
        return s == null ? List.of() : s.workers().stream().filter(ClusterSnapshot.Worker::online).toList();
    }

    private static final List<Double> lowest = Collections.synchronizedList(new ArrayList<>());

    /** Every second. Stops before this computer gets too slow for anything else. */
    private static void watch() {
        for (int slow = 0, i = 0; ; i++) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            double tps = workers().stream().mapToDouble(ClusterSnapshot.Worker::tps).min().orElse(20);
            lowest.add(tps);
            if (i % 10 == 0) say(workers().stream().map(w -> String.format("%s %.1f TPS %.0f ms %d players %d regions", w.name(), w.tps(), w.mspt(), w.players(), w.healthy() + w.changing())).collect(Collectors.joining(" | ")));
            slow = tps < 8 ? slow + 1 : 0;
            if (slow == 30) { say("Too much for this computer"); stop = true; }
        }
    }

    private static void part(String name, int seconds) throws InterruptedException {
        say("--- " + name);
        lowest.clear();
        for (int i = 0; i < seconds && !stop; i++) Thread.sleep(1000);
        report(name);
    }

    private static void report(String name) {
        long silence = 0, holes = 0, gone = 0;
        Map<String, Integer> seen = new TreeMap<>();
        for (Bot b : List.copyOf(bots)) {
            synchronized (b) {
                b.seen.forEach((k, v) -> seen.merge(k, v, Integer::sum));
                b.seen.clear();
                silence = Math.max(silence, b.longestSilence);
                b.longestSilence = 0;
                holes += b.blankTicks;
                b.blankTicks = 0;
                if (b.failed) gone++;
            }
        }
        List<Double> all = List.copyOf(lowest);
        List<Double> end = all.subList(all.size() / 2, all.size());
        say(String.format("== %s: lowest TPS %.1f, in the second half %.1f on average, %d regions, %d disconnected, longest silence %d ms, ticks with a hole %d, noticed %s", name,
                all.stream().mapToDouble(d -> d).min().orElse(0), end.stream().mapToDouble(d -> d).average().orElse(0), regions(), gone, silence, holes, seen));
        lowest.clear();
    }

    private static void say(String text) {
        System.out.printf("%4ds %s%n", (System.nanoTime() - START) / 1_000_000_000, text);
    }
}
