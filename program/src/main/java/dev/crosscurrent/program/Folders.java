package dev.crosscurrent.program;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * A folder for every machine, with everything in it that the machine needs. What's in there already stays, except for
 * CrossCurrent's own jars: those are always as new as the one that's running.
 */
final class Folders {
    private static final int FIRST_WORKER_PORT = 25_611;
    private static final int FIRST_PLAYER_PORT = 25_621;
    private static final String PLUGIN = "crosscurrent-worker.jar";
    private static final String GUI = "crosscurrent-gui.jar";
    static final Path GUI_JAR = Path.of("gui", GUI);

    private Folders() {}

    static void make(ClusterSettings settings) throws Exception {
        MakeWorld.paper();
        machine("master", settings);
        machine("storage", settings);
        machine("gateway", settings);
        inside(GUI, GUI_JAR);
        String secret = Main.secret(Path.of("gateway"));
        for (int i = 0; i < settings.workers().size(); i++) worker(settings.workers().get(i), i, secret, settings);
        MakeWorld.world(settings.world(), settings.seed());
    }

    /** One that only needs crosscurrent.jar. Its settings say which part it is. */
    private static void machine(String name, ClusterSettings settings) throws IOException, Problem {
        Path folder = Files.createDirectories(Path.of(name));
        Path file = folder.resolve(Main.SETTINGS);
        if (!Files.exists(file)) {
            Properties p = settings.all();
            Files.writeString(file, Settings.text(Map.of("run", name, "storage-folder", ".", "players", p.getProperty("players"),
                    "area", p.getProperty("area"), "region-size", p.getProperty("region-size"))));
            System.out.println("Made the folder " + name);
        }
        update(Files.readAllBytes(ownJar()), folder.resolve("crosscurrent.jar"));
    }

    private static void worker(String name, int number, String secret, ClusterSettings settings) throws IOException, Problem {
        Path folder = Path.of(name);
        Path plugins = Files.createDirectories(folder.resolve("plugins"));
        Path paper = folder.resolve("paper.jar");
        if (!Files.exists(paper)) {
            Path part = folder.resolve("paper.jar.part");
            Files.copy(MakeWorld.JAR, part, StandardCopyOption.REPLACE_EXISTING);
            Files.move(part, paper, StandardCopyOption.ATOMIC_MOVE);
        }
        inside(PLUGIN, plugins.resolve(PLUGIN));
        if (!Files.exists(folder.resolve(MakeWorld.EULA))) Files.copy(MakeWorld.EULA, folder.resolve(MakeWorld.EULA));
        if (!Files.exists(folder.resolve("server.properties"))) {
            Files.writeString(folder.resolve("server.properties"), "motd=CrossCurrent " + name + "\ngamemode=" + settings.gamemode()
                    + "\nspawn-protection=0\nview-distance=8\nsimulation-distance=6\nmax-players=100\n");
        }
        Path config = plugins.resolve("CrossCurrent").resolve("config.yml");
        if (!Files.exists(config)) {
            Files.createDirectories(config.getParent());
            Main.writePrivately(config, """
                    # This server as one worker of CrossCurrent. Restart it after changing something.
                    name: %s

                    # The same text as in gateway/forwarding.txt. Keep it to yourself, because whoever has it can join as anyone.
                    secret: '%s'

                    # Where the other machines reach this worker, and where the gateway sends players.
                    address: 127.0.0.1:%d
                    players: 127.0.0.1:%d

                    # Where the master and the storage are.
                    master: 127.0.0.1:25600
                    storage: 127.0.0.1:25601
                    """.formatted(name, secret, FIRST_WORKER_PORT + number, FIRST_PLAYER_PORT + number));
            System.out.println("Made the folder " + name);
        }
    }

    /** The plugin and the GUI are inside this jar, so there's only one to download. */
    private static void inside(String name, Path to) throws IOException, Problem {
        try (InputStream in = Folders.class.getResourceAsStream("/machines/" + name)) {
            if (in == null) throw new Problem("This jar was built without " + name + ". Build it with: ./gradlew jars");
            Files.createDirectories(to.getParent());
            update(in.readAllBytes(), to);
        }
    }

    private static void update(byte[] now, Path file) throws IOException {
        if (Files.exists(file) && Arrays.equals(Files.readAllBytes(file), now)) return;
        Path next = file.resolveSibling(file.getFileName() + ".new");
        Files.write(next, now);
        Files.move(next, file, StandardCopyOption.REPLACE_EXISTING);
    }

    static Path ownJar() throws Problem {
        try {
            Path jar = Path.of(Folders.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(jar)) return jar;
        } catch (URISyntaxException e) {
            // Said below.
        }
        throw new Problem("This only works from crosscurrent.jar");
    }

    /** Every port that the machines listen on, with the file that says so. */
    static List<Map.Entry<Integer, String>> ports(ClusterSettings settings) throws IOException, Problem {
        List<Map.Entry<Integer, String>> ports = new ArrayList<>();
        for (String name : List.of("master", "storage", "gateway")) {
            Path file = Path.of(name).resolve(Main.SETTINGS);
            Settings s = Settings.read(file);
            switch (name) {
                case "master" -> {
                    ports.add(Map.entry(s.master().port(), "master in " + file));
                    ports.add(Map.entry(s.gui().port(), "gui in " + file));
                }
                case "storage" -> ports.add(Map.entry(s.storage().port(), "storage in " + file));
                default -> ports.add(Map.entry(s.players().port(), "players in " + file));
            }
        }
        for (String name : settings.workers()) {
            Path file = Path.of(name, "plugins", "CrossCurrent", "config.yml");
            for (String line : Files.readAllLines(file)) {
                if (line.matches("(address|players): *\\S+:\\d+ *")) {
                    ports.add(Map.entry(Integer.parseInt(line.substring(line.lastIndexOf(':') + 1).strip()), line.substring(0, line.indexOf(':')) + " in " + file));
                }
            }
        }
        return ports;
    }
}
