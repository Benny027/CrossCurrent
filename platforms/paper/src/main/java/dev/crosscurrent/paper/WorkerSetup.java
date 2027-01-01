package dev.crosscurrent.paper;

import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.secure.ClusterKey;
import dev.crosscurrent.secure.SecureConnection;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Runs before Paper reads its own settings and its world, so it can make both right for a worker. That way nobody has
 * to change anything in Paper's files.
 */
public final class WorkerSetup implements PluginBootstrap {
    /** Next to paper.jar, like in the folders of the other machines. */
    static final Path KEY = Path.of(ClusterKey.FILE);
    private static final int WAIT_SECONDS = 30;
    /** So Paper doesn't take a file with only a few settings for one from an old version. */
    private static final int PAPER_CONFIG_VERSION = 31;

    /** The server can't be a worker like this. The text is for whoever runs it. */
    private static final class Stop extends Exception {
        private static final long serialVersionUID = 1;

        Stop(String text) {
            super(text);
        }
    }

    @Override
    public void bootstrap(BootstrapContext context) {
        try {
            setUp(context);
        } catch (Stop | IllegalArgumentException | IOException e) {
            // Going on would mean a server with its own world, and that's worse than none.
            String why = e instanceof Stop || e instanceof IOException && e.getClass() == IOException.class ? e.getMessage() : e instanceof IOException ? e.toString()
                    : "In " + context.getDataDirectory().resolve(WorkerSettings.FILE) + ": " + e.getMessage();
            context.getLogger().error(why);
            System.exit(1);
        }
    }

    private static void setUp(BootstrapContext context) throws IOException, Stop {
        Path folder = context.getDataDirectory();
        Path config = folder.resolve(WorkerSettings.FILE);
        if (!Files.exists(config)) {
            Files.createDirectories(folder);
            try (InputStream template = WorkerSetup.class.getResourceAsStream("/" + WorkerSettings.FILE)) {
                Files.write(config, template.readAllBytes());
            }
        }
        WorkerSettings settings = WorkerSettings.read(folder);
        if (settings == null) {
            String next = "Fill in " + config + ", and copy " + KEY + " from the folder of another machine into this one. Then start this server again.";
            if (agreedToEula()) throw new Stop(next);
            context.getLogger().warn(next);
        }
        // Without it, Paper makes eula.txt, explains it and stops. That's before it makes a world.
        if (!agreedToEula()) return;
        settings.address().checkIsHere("address");
        settings.players().checkIsHere("players");
        ClusterKey key = ClusterKey.read(KEY);

        Properties server = new Properties();
        Path serverFile = Path.of("server.properties");
        if (Files.exists(serverFile)) try (Reader in = Files.newBufferedReader(serverFile)) {
            server.load(in);
        }
        world(Path.of(server.getProperty("level-name", "world")), settings, key, context);

        List<String> changed = new ArrayList<>();
        Map<String, String> right = Map.of(
                "server-ip", settings.players().host(), "server-port", String.valueOf(settings.players().port()),
                // The gateway checks the accounts, and vouches for them with the secret.
                "online-mode", "false", "enforce-secure-profile", "false",
                "network-compression-threshold", "-1", // The gateway does that too.
                "allow-flight", "true", // Someone who's flying when they arrive isn't cheating.
                "pause-when-empty-seconds", "-1"); // Its land has to go on, also for players on other workers.
        if (!server.entrySet().containsAll(right.entrySet())) {
            server.putAll(right);
            try (Writer out = Files.newBufferedWriter(serverFile)) {
                server.store(out, "Minecraft server properties");
            }
            changed.add(serverFile.toString());
        }
        yaml(Path.of("bukkit.yml"), Map.of("settings.allow-end", false, "ticks-per.autosave", 0), changed);
        yaml(Path.of("config", "paper-global.yml"), Map.of(
                "proxies.velocity.enabled", true, "proxies.velocity.online-mode", true, "proxies.velocity.secret", key.forPlayers(),
                // Someone who crosses a border needs all the chunks at once.
                "chunk-loading-basic.player-max-chunk-generate-rate", -1.0, "chunk-loading-basic.player-max-chunk-load-rate", -1.0,
                "chunk-loading-basic.player-max-chunk-send-rate", -1.0,
                "chunk-system.io-threads", Hooks.AT_ONCE), changed); // They wait for the storage most of the time.
        if (!changed.isEmpty()) context.getLogger().info("Set this server up as a worker in {}", String.join(", ", changed));
    }

    private static boolean agreedToEula() throws IOException {
        Path file = Path.of("eula.txt");
        return Boolean.getBoolean("com.mojang.eula.agree") || Files.exists(file) && Files.readString(file).contains("eula=true");
    }

    /** The seed, the start and the rules have to be the same on every worker. The chunks come from the storage later. */
    private static void world(Path folder, WorkerSettings settings, ClusterKey key, BootstrapContext context) throws IOException, Stop {
        Message.World world = ask(settings, key, context);
        Path id = folder.resolve("crosscurrent.id");
        if (Files.exists(id) && Files.readString(id).strip().equals(world.id().toString())) return;
        // The second one is from before Minecraft 26.
        for (Path chunks : List.of(folder.resolve("dimensions/minecraft/overworld/region"), folder.resolve("region"))) {
            if (!Files.isDirectory(chunks)) continue;
            try (Stream<Path> files = Files.list(chunks)) {
                if (files.findAny().isEmpty()) continue;
                throw new Stop("This server has its own world in " + folder + ". A worker doesn't need one, so nothing was changed. "
                        + "Use a new, empty folder for it. To use that world, copy it into the storage instead.");
            }
        }
        for (Message.WorldFile f : world.files()) {
            Path file = folder.resolve(f.path()).normalize();
            if (!file.startsWith(folder.normalize())) throw new IOException("The storage sent a file for outside of the world: " + f.path());
            Files.createDirectories(file.getParent());
            Files.write(file, f.data());
        }
        Files.writeString(id, world.id().toString()); // Last, because it says that the other one is right.
    }

    private static Message.World ask(WorkerSettings settings, ClusterKey key, BootstrapContext context) throws Stop {
        String problem = "";
        boolean refused = false;
        for (int second = 0; second < WAIT_SECONDS; second++) {
            try {
                SecureConnection storage = SecureConnection.connect(settings.storage(), key, SecureConnection.MACHINES);
                try (Link link = Link.open(storage, Links.me("setup", settings.name() + "-setup"), (l, m) -> {}).start()) {
                    return (Message.World) link.ask(new Message.LoadWorld()).get(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                problem = String.valueOf(e.getMessage());
                // Once could also mean that the storage was just stopping.
                if (refused && e instanceof SecureConnection.Refused) throw new Stop("Can't join the storage at " + settings.storage() + ". " + problem + ".");
                refused = e instanceof SecureConnection.Refused;
            }
            if (second == 0) context.getLogger().info("Waiting for the storage at {}", settings.storage());
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                break;
            }
        }
        throw new Stop("Can't reach the storage at " + settings.storage() + " (" + problem + "). Start it first. If it runs, check the address, and whether a firewall blocks it.");
    }

    private static void yaml(Path file, Map<String, Object> right, List<String> changed) throws IOException {
        YamlConfiguration c = YamlConfiguration.loadConfiguration(file.toFile());
        if (right.entrySet().stream().allMatch(e -> e.getValue().equals(c.get(e.getKey())))) return;
        if (!Files.exists(file) && file.endsWith("paper-global.yml")) c.set("_version", PAPER_CONFIG_VERSION);
        right.forEach(c::set);
        writePrivately(file, c.saveToString()); // One of them has the secret in it.
        changed.add(file.toString());
    }

    private static void writePrivately(Path file, String text) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        if (!Files.exists(file)) Files.createFile(file);
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, text);
    }
}
