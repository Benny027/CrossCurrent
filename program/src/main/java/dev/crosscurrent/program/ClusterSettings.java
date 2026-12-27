package dev.crosscurrent.program;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.stream.IntStream;

/** What's in cluster.properties: how the folders of all the machines are made. */
record ClusterSettings(List<String> workers, String memory, String gamemode, String seed, Properties all, Settings world) {
    static final Path FILE = Path.of("cluster.properties");
    /** The ports of the workers are next to each other. */
    private static final int MOST_WORKERS = 10;

    static final String DEFAULT = """
            # The settings of your cluster. Every machine gets its own folder, made with these.
            # A folder that's already there keeps its own settings, so most of these only count the first time.

            # How many Minecraft servers share the world, from 1 to 10. You can add more later.
            workers=2

            # The most memory each of them may use.
            worker-memory=1500M

            # Where players join. Only 127.0.0.1, this computer, works for now, because nothing between the machines is encrypted yet.
            players=127.0.0.1:25565

            # What new players start with: creative or survival.
            gamemode=creative

            # The world: its seed, how big it is in blocks (x and z of one corner, and of the other), and how it's cut
            # into regions. The workers don't make new land yet, so this is everything there is.
            seed=crosscurrent
            area=-384 -256 383 255
            region-size=192 256
            """;

    static ClusterSettings read(Path file) throws IOException, Problem {
        Properties p = Settings.load(file, DEFAULT);
        try {
            int workers = Integer.parseInt(p.getProperty("workers").strip());
            if (workers < 1 || workers > MOST_WORKERS) throw new IllegalArgumentException("workers has to be from 1 to " + MOST_WORKERS);
            String memory = p.getProperty("worker-memory").strip();
            if (!memory.matches("\\d+[MG]")) throw new IllegalArgumentException("worker-memory has to be like 1500M or 2G");
            String gamemode = p.getProperty("gamemode").strip();
            if (!List.of("creative", "survival", "adventure", "spectator").contains(gamemode)) throw new IllegalArgumentException("gamemode can't be " + gamemode);
            Properties machine = new Properties();
            machine.load(new StringReader(Settings.DEFAULT));
            for (String key : List.of("players", "area", "region-size")) machine.setProperty(key, p.getProperty(key).strip());
            machine.setProperty("storage-folder", "storage");
            return new ClusterSettings(IntStream.range(0, workers).mapToObj(i -> "worker-" + (char) ('a' + i)).toList(),
                    memory, gamemode, p.getProperty("seed").strip(), machine, Settings.of(machine));
        } catch (NumberFormatException e) {
            throw new Problem("In " + file + ": workers has to be a number");
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + file + ": " + e.getMessage());
        }
    }
}
