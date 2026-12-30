package dev.crosscurrent.program;

import dev.crosscurrent.core.Region;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Scanner;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Gets Paper and lets it make a whole world, with every chunk in the area. What's already there is skipped, so it's
 * fine to run it again, also after it was stopped halfway.
 */
final class MakeWorld {
    /** The worker plugin uses parts of Paper that change between builds, so it's always this one. */
    private static final String PAPER = "https://fill-data.papermc.io/v1/objects/4f241ca112ac83c862ef6ccb06fa9b6f89a2e65a3ca20d0d3e0ab90815683a80/paper-26.3-278.jar";
    private static final String PAPER_SHA256 = "4f241ca112ac83c862ef6ccb06fa9b6f89a2e65a3ca20d0d3e0ab90815683a80";

    static final Path EULA = Path.of("eula.txt");
    static final Path JAR = Path.of("paper", "paper.jar");
    /** In blocks: 16 by 16 chunks is the most that Minecraft loads with one command. */
    private static final int PART = 256;

    /** Where Minecraft 26 keeps the chunks, in the world folder. */
    static final String CHUNKS = "dimensions/minecraft/overworld/region";

    private MakeWorld() {}

    static void make(Settings settings, String seed) throws Exception {
        try (FileChannel lock = FileChannel.open(Path.of("setup.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            // The computer lets go of it when this stops, however it stops.
            if (lock.tryLock() == null) throw new Problem("This is already being set up in another window. Wait until that's done.");
            checkVersion(JAR);
            agree();
            paper();
            world(settings, seed);
        }
    }

    static void paper() throws Exception {
        download();
        unpack();
    }

    /** A folder from an older CrossCurrent has another Paper in it, and a world that this one can't read. */
    static void checkVersion(Path paper) throws IOException, Problem {
        if (!Files.exists(paper)) return;
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // Every Java has it.
        }
        if (HexFormat.of().formatHex(sha.digest(Files.readAllBytes(paper))).equals(PAPER_SHA256)) return;
        throw new Problem("This folder is from another version of CrossCurrent, and this one is for Minecraft 26.3. Your world wasn't changed.\n"
                + "Put this crosscurrent.jar in a new, empty folder, or use this folder with the crosscurrent.jar it was made with.");
    }

    /** Minecraft servers only start once someone has agreed to this. */
    static void agree() throws IOException, Problem {
        if (Files.exists(EULA) && Files.readString(EULA).contains("eula=true")) return;
        System.out.println("This is the first time, so everything has to be set up. That takes a few minutes and about 500 MB.\n"
                + "It downloads Paper 26.3, a Minecraft server (55 MB from papermc.io), which gets the rest from Mojang.\n"
                + "Everything goes in this folder: " + Path.of("").toAbsolutePath() + "\n\n"
                + "To run a Minecraft server, you have to agree to Minecraft's EULA: https://aka.ms/MinecraftEULA");
        System.out.print("Type yes if you agree: ");
        System.out.flush();
        boolean yes = saysYes(new Scanner(System.in));
        Files.writeString(EULA, "# https://aka.ms/MinecraftEULA\neula=" + yes + "\n");
        if (!yes) throw new Problem("\nNothing was downloaded, because a Minecraft server can't run without that. If you agree later, start this again.");
    }

    static boolean saysYes(Scanner in) {
        return in.hasNextLine() && in.nextLine().strip().equalsIgnoreCase("yes");
    }

    private static void download() throws Exception {
        if (Files.exists(JAR)) return;
        System.out.println("Downloading Paper...");
        Files.createDirectories(JAR.getParent());
        Path part = JAR.resolveSibling("paper.jar.part");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build()) {
            HttpResponse<InputStream> answer = http.send(HttpRequest.newBuilder(URI.create(PAPER)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = new DigestInputStream(answer.body(), sha)) {
                if (answer.statusCode() != 200) throw new Problem("Couldn't download Paper, papermc.io answered " + answer.statusCode() + ". Try again later.");
                Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new Problem("Couldn't download Paper. Check your internet connection and try again. (" + e + ")");
        }
        if (!HexFormat.of().formatHex(sha.digest()).equals(PAPER_SHA256)) {
            Files.delete(part);
            throw new Problem("The download of Paper isn't the file it should be, so it was deleted. Try again.");
        }
        Files.move(part, JAR, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Paper gets Minecraft from Mojang and unpacks itself. The plugin is built with the result. */
    private static void unpack() throws Exception {
        Path done = JAR.resolveSibling("unpacked");
        if (Files.exists(done)) return;
        System.out.println("Unpacking Paper...");
        Path log = Path.of("unpack.txt");
        Process paper = new ProcessBuilder(java(), "-DbundlerRepoDir=.", "-Dpaperclip.patchonly=true", "-jar", "paper.jar")
                .directory(JAR.getParent().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (paper.waitFor() != 0) throw new Problem("Paper couldn't unpack itself. " + log + " says why. It needs the internet for this.");
        Files.delete(log);
        Files.createFile(done);
    }

    /** Lets a normal Paper server make every chunk once. Workers never make any, so there's only one version of each. */
    static void world(Settings settings, String seed) throws Exception {
        Path world = settings.world();
        if (Files.exists(world.resolve("level.dat"))) return;
        if (Files.exists(settings.folder().resolve("journal"))) {
            throw new Problem(settings.folder() + " has a journal but no world. To start over with a new world, delete the whole " + settings.folder() + " folder.");
        }
        System.out.println("Making the world...");
        long start = System.nanoTime();
        Region area = settings.area();
        Path folder = settings.folder().resolve("world-maker");
        delete(folder); // From a time it was stopped halfway.
        Files.createDirectories(folder);
        Files.copy(EULA, folder.resolve("eula.txt"));
        Properties server = new Properties();
        // Port 0 means any free one. Nobody has to join.
        server.putAll(Map.of("server-ip", "127.0.0.1", "server-port", "0", "online-mode", "false", "level-seed", seed, "gamemode", "creative",
                "pause-when-empty-seconds", "-1"));
        try (Writer out = Files.newBufferedWriter(folder.resolve("server.properties"))) {
            server.store(out, null);
        }
        Files.writeString(folder.resolve("bukkit.yml"), "settings:\n  allow-end: false\n");

        Path log = Path.of("world-maker.txt");
        Process paper = new ProcessBuilder(java(), "-Xmx1500M", "-DbundlerRepoDir=" + JAR.toAbsolutePath().getParent(), "-jar", JAR.toAbsolutePath().toString(), "--nogui")
                .directory(folder.toFile()).redirectErrorStream(true).start();
        Runtime.getRuntime().addShutdownHook(new Thread(paper::destroyForcibly));
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Thread.ofPlatform().daemon().start(() -> {
            try (BufferedReader in = paper.inputReader(); PrintWriter out = new PrintWriter(Files.newBufferedWriter(log), true)) {
                for (String line; (line = in.readLine()) != null; lines.add(line)) out.println(line);
            } catch (IOException e) {
                lines.add(e.toString());
            }
        });
        PrintWriter console = new PrintWriter(paper.outputWriter(), true);
        waitFor(paper, lines, "Done (", log);
        // It's always a sunny day, so there's something to see. Everyone starts close to x = 0, where the first border is.
        for (String command : List.of("setworldspawn -24 120 8", "gamerule minecraft:respawn_radius 0", "gamerule minecraft:advance_time false",
                "gamerule minecraft:advance_weather false", "time set day")) console.println(command);

        List<int[]> parts = new ArrayList<>();
        for (int x = area.minX() * 16; x <= area.maxX() * 16; x += PART) {
            for (int z = area.minZ() * 16; z <= area.maxZ() * 16; z += PART) {
                parts.add(new int[] {x, z, Math.min(x + PART, area.maxX() * 16 + 16), Math.min(z + PART, area.maxZ() * 16 + 16)});
            }
        }
        int done = 0;
        for (int[] p : parts) {
            String box = p[0] + " " + p[1] + " " + (p[2] - 1) + " " + (p[3] - 1);
            console.println("forceload add " + box);
            while (!loaded(p, paper, console, lines, log)) Thread.sleep(300);
            console.println("forceload remove " + box);
            System.out.println("  " + ++done * 100 / parts.size() + "%");
        }
        console.println("stop");
        if (!paper.waitFor(60, TimeUnit.SECONDS)) throw new Problem("The server that makes the world doesn't stop. " + log + " may say why.");
        int missing = missing(folder.resolve("world"), area);
        if (missing > 0) throw new Problem("The world isn't complete, " + missing + " chunks are missing. Try again.");
        Files.deleteIfExists(folder.resolve("world/session.lock"));
        Files.move(folder.resolve("world"), world, StandardCopyOption.ATOMIC_MOVE);
        delete(folder);
        Files.delete(log);
        System.out.println("Made the world in " + (System.nanoTime() - start) / 1_000_000_000 + " seconds");
    }

    private static boolean loaded(int[] part, Process paper, PrintWriter console, BlockingQueue<String> lines, Path log) throws Exception {
        lines.clear();
        int asked = 0;
        for (int x = part[0]; x < part[2]; x += 16) {
            for (int z = part[1]; z < part[3]; z += 16, asked++) console.println("execute if loaded " + x + " 0 " + z);
        }
        boolean all = true;
        for (int i = 0; i < asked; i++) all &= waitFor(paper, lines, "Test ", log).contains("Test passed");
        return all;
    }

    private static String waitFor(Process paper, BlockingQueue<String> lines, String text, Path log) throws Exception {
        long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        while (System.nanoTime() < end) {
            String line = lines.poll(500, TimeUnit.MILLISECONDS);
            if (line != null && line.contains(text)) return line;
            if (line == null && !paper.isAlive()) break;
        }
        throw new Problem("Couldn't make the world. " + log + " says why.");
    }

    /** How many chunks of the area aren't in the world. Every region file starts with a list of where its chunks are. */
    static int missing(Path world, Region area) throws IOException {
        int missing = 0;
        for (int fileX = area.minX() >> 5; fileX <= area.maxX() >> 5; fileX++) {
            for (int fileZ = area.minZ() >> 5; fileZ <= area.maxZ() >> 5; fileZ++) {
                Path file = world.resolve(CHUNKS).resolve("r." + fileX + "." + fileZ + ".mca");
                byte[] places = new byte[4096];
                if (Files.exists(file)) try (InputStream in = Files.newInputStream(file)) {
                    in.readNBytes(places, 0, places.length);
                }
                for (int i = 0; i < 1024; i++) {
                    int x = (fileX << 5) + (i & 31);
                    int z = (fileZ << 5) + (i >> 5);
                    boolean inside = x >= area.minX() && x <= area.maxX() && z >= area.minZ() && z <= area.maxZ();
                    if (inside && ByteBuffer.wrap(places).getInt(i * 4) == 0) missing++;
                }
            }
        }
        return missing;
    }

    /** The Java this runs with. */
    static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void delete(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
