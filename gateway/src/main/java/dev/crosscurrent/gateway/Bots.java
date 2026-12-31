package dev.crosscurrent.gateway;

import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

/**
 * Pretend players that fly around at random, so people can watch the land follow them. The launcher starts this when
 * someone types "bots 4", and writes here how many there should be. When the launcher is gone, they are too.
 */
public final class Bots {
    /** A worker lets in 100 players, and real ones need some room. */
    public static final int MOST = 80;
    /** What's in front of everything that people should see. */
    public static final String SAYS = "[bots] ";
    /** They stay this far away from the end of the world, in blocks. */
    private static final int EDGE = 24;
    /** Above most mountains. */
    private static final double LOWEST = 125;
    private static final double HIGHEST = 300;

    private static volatile int wanted;
    private static int minX;
    private static int minZ;
    private static int maxX;
    private static int maxZ;

    private Bots() {}

    /** The port for their gateway, the master, the storage, the key file, and two corners of the world in blocks. */
    public static void main(String[] args) throws Exception {
        minX = Integer.parseInt(args[4]) + EDGE;
        minZ = Integer.parseInt(args[5]) + EDGE;
        maxX = Integer.parseInt(args[6]) - EDGE;
        maxZ = Integer.parseInt(args[7]) - EDGE;
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        wanted = Integer.parseInt(in.readLine().strip());
        Thread.ofPlatform().daemon().name("how many").start(() -> {
            try {
                for (String line; (line = in.readLine()) != null; ) wanted = Integer.parseInt(line.strip());
            } catch (Exception e) {
                // The launcher is gone.
            }
            System.exit(0);
        });
        Bot.light = true;
        say("Joining...");
        Bot.startGateway(Integer.parseInt(args[0]), Address.parse("master", args[1]), Address.parse("storage", args[2]), ClusterKey.read(Path.of(args[3])));
        keepThemComing();
    }

    /** Lets them in one by one, sends away those that are too many, and replaces those that lost their connection. */
    private static void keepThemComing() throws InterruptedException {
        Deque<Bot> bots = new ArrayDeque<>();
        boolean[] taken = new boolean[MOST + 1];
        int said = -1;
        String problem = null;
        while (true) {
            bots.removeIf(b -> {
                if (b.failed) leave(b, taken);
                return b.failed;
            });
            int now = wanted;
            while (bots.size() > now) leave(bots.removeLast(), taken);
            if (bots.size() < now) {
                int number = 1;
                while (taken[number]) number++;
                try {
                    Bot b = new Bot("Bot" + number);
                    taken[number] = true;
                    bots.addLast(b);
                    int seed = number;
                    Thread.ofPlatform().daemon().name("Bot" + number + " flies").start(() -> fly(b, new Random(System.nanoTime() + seed)));
                    problem = null;
                } catch (Exception e) {
                    String why = String.valueOf(e.getMessage());
                    if (!why.equals(problem)) say("Couldn't join, but keeps trying: " + why + (why.contains("whitelist") ? ". To let them in, type: workers whitelist off" : ""));
                    problem = why;
                    Thread.sleep(3_000);
                }
            }
            if (bots.size() == now && said != now) {
                say(now == 0 ? "All gone" : now + (now == 1 ? " is" : " are") + " flying around. To watch the regions, type: leasemap");
                said = now;
            } else if (now != said) {
                said = -1;
            }
            Thread.sleep(300);
        }
    }

    private static void leave(Bot b, boolean[] taken) {
        b.close();
        taken[Integer.parseInt(b.name.substring(3))] = false;
    }

    /** To one random place after another, each time at another speed, with a short rest now and then. */
    private static void fly(Bot b, Random random) {
        double height = LOWEST + random.nextInt(25);
        try {
            b.fly(b.x, height, b.z); // Up first, or it gets stuck in a hill.
            while (!b.failed && !b.closing) {
                double x = random.nextDouble(minX, maxX);
                double z = random.nextDouble(minZ, maxZ);
                double speed = random.nextDouble(0.25, 0.6); // 5 to 12 blocks a second
                b.head(x, height, z, speed);
                int before = b.count("snapped back");
                while (b.flies() && !b.failed && !b.closing) {
                    Thread.sleep(1_000);
                    int snapped = b.count("snapped back");
                    if (snapped > before + 5 && height < HIGHEST) { // Something is in the way.
                        height += 5;
                        b.fly(b.x, height, b.z);
                        b.head(x, height, z, speed);
                    }
                    before = snapped;
                }
                if (random.nextInt(3) == 0) Thread.sleep(random.nextInt(5_000));
            }
        } catch (InterruptedException e) {
            // It left.
        }
    }

    private static void say(String text) {
        System.out.println(SAYS + text);
    }
}
