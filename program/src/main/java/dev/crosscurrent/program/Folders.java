package dev.crosscurrent.program;

import dev.crosscurrent.secure.ClusterKey;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A folder for every machine, with everything in it that the machine needs. What's in there already stays, except for
 * CrossCurrent's own jars, the cluster key, and what cluster.properties says about where everything is.
 */
final class Folders {
    private static final String PLUGIN = "crosscurrent-worker.jar";
    private static final String GUI = "crosscurrent-gui.jar";
    static final Path GUI_JAR = Path.of("gui", GUI);
    private static final Path KEY = Path.of(ClusterKey.FILE);

    private Folders() {}

    /** Returns the machines that had other settings before, so copies on other computers are old now. */
    static Set<String> make(ClusterSettings settings) throws Exception {
        MakeWorld.paper();
        if (!Files.exists(KEY)) ClusterKey.random().write(KEY);
        ClusterKey key = ClusterKey.read(KEY);
        Set<String> changed = new TreeSet<>();
        for (String name : List.of("master", "storage", "gateway")) if (machine(name, key, settings)) changed.add(name);
        for (String name : settings.workers()) if (worker(name, key, settings)) changed.add(name);
        inside(GUI, GUI_JAR);
        key(key, GUI_JAR.getParent());
        lines(GUI_JAR.resolveSibling("gui.properties"), "# Where the master is. This folder also works on another computer in your home network.\n", "=", Map.of("master", settings.gui().toString()));
        MakeWorld.world(settings.world(), settings.seed());
        return changed;
    }

    /** One that only needs crosscurrent.jar. Its settings say which part it is. */
    private static boolean machine(String name, ClusterKey key, ClusterSettings settings) throws IOException, Problem {
        Path folder = Files.createDirectories(Path.of(name));
        Path file = folder.resolve(Main.SETTINGS);
        boolean made = !Files.exists(file);
        if (made) {
            Properties p = settings.all();
            Files.writeString(file, Settings.text(Map.of("run", name, "storage-folder", ".", "area", p.getProperty("area"), "region-size", p.getProperty("region-size"))));
            System.out.println("Made the folder " + name);
        }
        update(Files.readAllBytes(ownJar()), folder.resolve("crosscurrent.jar"));
        boolean changed = key(key, folder);
        changed |= Settings.change(file, "=", Map.of("master", settings.master().toString(), "storage", settings.storage().toString(),
                "players", settings.players().toString(), "gui", settings.gui().toString(), "regions", settings.all().getProperty("regions")));
        return changed && !made;
    }

    private static boolean worker(String name, ClusterKey key, ClusterSettings settings) throws IOException, Problem {
        Path folder = Path.of(name);
        Path plugins = Files.createDirectories(folder.resolve("plugins"));
        Path paper = folder.resolve("paper.jar");
        if (!Files.exists(paper)) {
            Path part = folder.resolve("paper.jar.part");
            Files.copy(MakeWorld.JAR, part, StandardCopyOption.REPLACE_EXISTING);
            Files.move(part, paper, StandardCopyOption.ATOMIC_MOVE);
        }
        plugin(folder);
        update(Files.readAllBytes(ownJar()), folder.resolve("crosscurrent.jar"));
        if (!Files.exists(folder.resolve(MakeWorld.EULA))) Files.copy(MakeWorld.EULA, folder.resolve(MakeWorld.EULA));
        if (!Files.exists(folder.resolve("server.properties"))) {
            Files.writeString(folder.resolve("server.properties"), "motd=CrossCurrent " + name + "\ngamemode=" + settings.gamemode()
                    + "\nspawn-protection=0\nview-distance=8\nsimulation-distance=6\nmax-players=100\n");
        }
        Path config = plugins.resolve("CrossCurrent").resolve("config.yml");
        boolean made = !Files.exists(config);
        if (made) System.out.println("Made the folder " + name);
        Files.createDirectories(config.getParent());
        boolean changed = key(key, folder);
        changed |= lines(folder.resolve(Main.SETTINGS), OneWorker.DEFAULT, "=", Map.of("memory", settings.memory(), "window", settings.windows() ? "yes" : "no"));
        changed |= lines(config, """
                # This server as one worker of CrossCurrent. The addresses come from cluster.properties, so change them there.
                """, ": ", new TreeMap<>(Map.of("name", name, "address", settings.worker(name).toString(), "players", settings.workerPlayers(name).toString(),
                "master", settings.master().toString(), "storage", settings.storage().toString())));
        return changed && !made;
    }

    /** For the folder of a worker. */
    static void plugin(Path folder) throws IOException, Problem {
        inside(PLUGIN, Files.createDirectories(folder.resolve("plugins")).resolve(PLUGIN));
    }

    private static boolean lines(Path file, String start, String between, Map<String, String> lines) throws IOException {
        if (!Files.exists(file)) Files.writeString(file, start);
        return Settings.change(file, between, lines);
    }

    private static boolean key(ClusterKey key, Path folder) throws IOException {
        Path file = folder.resolve(ClusterKey.FILE);
        if (Files.exists(file) && Files.mismatch(file, KEY) == -1) return false;
        key.write(file);
        return true;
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
}
