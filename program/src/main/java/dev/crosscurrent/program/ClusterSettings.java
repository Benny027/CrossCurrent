package dev.crosscurrent.program;

import dev.crosscurrent.secure.Address;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.IntStream;

/**
 * What's in cluster.properties: which machines there are, where they are, and how their folders are made.
 *
 * @param address this computer
 * @param elsewhere the machines that are on other computers, with the address of that computer
 */
record ClusterSettings(List<String> workers, String memory, boolean windows, String gamemode, String seed, Address players, String address,
        Map<String, String> elsewhere, int firstPort, Properties all, Settings world) {
    static final Path FILE = Path.of("cluster.properties");
    // Counted from first-port.
    private static final int GUI_PORT = 0;
    private static final int MASTER_PORT = 10;
    private static final int STORAGE_PORT = 11;
    private static final int BOTS_PORT = 12;
    private static final int WORKER_PORT = 21;
    private static final int PLAYER_PORT = 31;
    /** This many workers have their ports in those two groups. All later ones have two behind each other after that. */
    private static final int GROUP = 10;
    private static final int LATER_PORTS = 41;
    private static final int BIGGEST_PORT = 65_535;

    static final String DEFAULT = """
            # The settings of your cluster. Every machine gets its own folder, made with these.

            # How many Minecraft servers share the world. You can add more later. Each one needs at least one region of the
            # world to have something to do, and its own memory.
            workers=2

            # The most memory each of them may use.
            worker-memory=1500M

            # Whether each of them opens Paper's own window, with its console and players: yes or no.
            # Closing such a window turns that server off.
            worker-windows=no

            # Where players join. 127.0.0.1 means only from this computer. With this computer's address in your home
            # network, like 192.168.1.20:25565, others in that network can join too.
            players=127.0.0.1:25565

            # To run machines on other computers or VMs, this has to be this computer's address in your home network, like
            # 192.168.1.20. With 127.0.0.1, everything is on this computer.
            address=127.0.0.1

            # Which machines are on other computers, and the addresses of those computers. For example:
            # elsewhere=worker-b=192.168.1.21, worker-c=192.168.1.22
            # Their folders are made here. Copy each one to its computer, and run crosscurrent.jar in it.
            elsewhere=

            # The machines use the ports from this one to 40 higher between them, and two more for each worker after the
            # tenth. Only change it if another program needs one.
            first-port=25590

            # around-players: the master makes a region where players are, lets it grow ahead of them, and ends it when nobody
            # is there anymore. fixed: it cuts the whole area into regions, and all of it always runs somewhere.
            # To go back to fixed, turn everything off and delete master.state. That doesn't delete anything you built.
            regions=around-players

            # What new players start with: creative or survival. This and everything below only counts the first time.
            gamemode=creative

            # The world: its seed, how big it is in blocks (x and z of one corner, and of the other), and how
            # big fixed regions are. The workers don't make new land yet, so this is everything there is.
            seed=crosscurrent
            area=-384 -256 383 255
            region-size=192 256
            """;

    static ClusterSettings read(Path file) throws IOException, Problem {
        Properties p = Settings.load(file, DEFAULT);
        try {
            int workers = number(p, "workers");
            if (workers < 1) throw new IllegalArgumentException("workers has to be at least 1");
            String memory = p.getProperty("worker-memory").strip();
            OneWorker.checkMemory("worker-memory", memory);
            boolean windows = Settings.yes(p, "worker-windows");
            String gamemode = p.getProperty("gamemode").strip();
            if (!List.of("creative", "survival", "adventure", "spectator").contains(gamemode)) throw new IllegalArgumentException("gamemode can't be " + gamemode);
            int firstPort = number(p, "first-port");
            if (firstPort < 1024 || firstPort > 65_000) throw new IllegalArgumentException("first-port has to be from 1024 to 65000");
            if (workers > GROUP && firstPort + LATER_PORTS + 2L * (workers - GROUP) - 1 > BIGGEST_PORT) {
                throw new IllegalArgumentException("a computer doesn't have enough ports for " + workers + " workers");
            }
            List<String> names = IntStream.range(0, workers).mapToObj(ClusterSettings::name).toList();

            Address players = Address.parse("players", p.getProperty("players"));
            String address = Address.host("address", p.getProperty("address"));
            Map<String, String> elsewhere = elsewhere(p.getProperty("elsewhere"), names);
            if (!elsewhere.isEmpty() && new Address(address, 0).isOnlyThisComputer()) {
                throw new IllegalArgumentException("address has to be this computer's address in your home network, so the machines on other computers can reach it. "
                        + Address.ofThisComputer());
            }
            if (elsewhere.containsValue(address)) throw new IllegalArgumentException("elsewhere has " + address + ", but that's this computer");
            new Address(address, 0).checkIsHere("address");
            String gateway = elsewhere.get("gateway");
            if (gateway == null) players.checkIsHere("players");
            else if (!players.host().equals(gateway)) throw new IllegalArgumentException("players has to be " + gateway + ":" + players.port() + ", because the gateway is there");

            Properties machine = new Properties();
            machine.load(new StringReader(Settings.DEFAULT));
            for (String key : List.of("players", "area", "regions", "region-size")) machine.setProperty(key, p.getProperty(key).strip());
            return new ClusterSettings(names, memory, windows, gamemode, p.getProperty("seed").strip(), players, address, elsewhere, firstPort, machine, Settings.of(machine));
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + file + ": " + e.getMessage());
        }
    }

    /** From worker-a to worker-z, and then worker-aa, worker-ab and so on. */
    private static String name(int index) {
        StringBuilder letters = new StringBuilder();
        for (int i = index + 1; i > 0; i = (i - 1) / 26) letters.insert(0, (char) ('a' + (i - 1) % 26));
        return "worker-" + letters;
    }

    private static int number(Properties p, String key) {
        try {
            return Integer.parseInt(p.getProperty(key).strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " has to be a number");
        }
    }

    private static Map<String, String> elsewhere(String text, List<String> workers) {
        Map<String, String> found = new TreeMap<>();
        for (String one : text.strip().split("[ ,]+")) {
            if (one.isEmpty()) continue;
            String[] parts = one.split("=", 2);
            if (parts.length < 2) throw new IllegalArgumentException("elsewhere has to be like worker-b=192.168.1.21, and not \"" + one + "\"");
            if (!workers.contains(parts[0]) && !Settings.PARTS.contains(parts[0])) {
                throw new IllegalArgumentException("elsewhere has " + parts[0] + ", but there's only master, storage, gateway, " + String.join(", ", workers));
            }
            String host = Address.host(parts[0], parts[1]);
            if (new Address(host, 0).isOnlyThisComputer()) throw new IllegalArgumentException(parts[0] + " is on this computer, so it doesn't belong in elsewhere");
            if (found.put(parts[0], host) != null) throw new IllegalArgumentException("elsewhere has " + parts[0] + " twice");
        }
        return found;
    }

    boolean isHere(String machine) {
        return !elsewhere.containsKey(machine);
    }

    private Address at(String machine, int port) {
        return new Address(elsewhere.getOrDefault(machine, address), firstPort + port);
    }

    Address master() {
        return at("master", MASTER_PORT);
    }

    Address gui() {
        return at("master", GUI_PORT);
    }

    Address storage() {
        return at("storage", STORAGE_PORT);
    }

    /** Only for the pretend players, and only on this computer. */
    int botsPort() {
        return firstPort + BOTS_PORT;
    }

    /** Where the other machines reach a worker. */
    Address worker(String name) {
        int i = workers.indexOf(name);
        return at(name, i < GROUP ? WORKER_PORT + i : LATER_PORTS + 2 * (i - GROUP));
    }

    /** Where the gateway sends its players. */
    Address workerPlayers(String name) {
        int i = workers.indexOf(name);
        return at(name, i < GROUP ? PLAYER_PORT + i : LATER_PORTS + 2 * (i - GROUP) + 1);
    }

    /** A file from an older version gets the settings that are new, so people can see that they exist. */
    static void addNew(Path file) throws IOException {
        String now = Files.readString(file);
        List<String> missing = new ArrayList<>();
        for (String part : DEFAULT.split("\n\n")) {
            List<String> keys = part.lines().filter(l -> !l.startsWith("#")).map(l -> l.substring(0, l.indexOf('='))).toList();
            if (!keys.isEmpty() && keys.stream().noneMatch(k -> now.lines().anyMatch(l -> l.strip().matches(k + "\\s*[=:].*")))) missing.add(part.strip());
        }
        if (!missing.isEmpty()) Files.writeString(file, "\n" + String.join("\n\n", missing) + "\n", StandardOpenOption.APPEND);
    }
}
