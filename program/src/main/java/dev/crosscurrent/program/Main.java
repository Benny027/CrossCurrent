package dev.crosscurrent.program;

import dev.crosscurrent.gateway.Gateway;
import dev.crosscurrent.journal.JournalServer;
import dev.crosscurrent.master.Master;
import dev.crosscurrent.secure.ClusterKey;
import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.BindException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Everything in one jar. In an empty folder it makes the folders of all machines and runs them, and in one of those
 * folders it's only that machine.
 */
public final class Main {
    private static final String HELP = """
            java -jar crosscurrent.jar             makes a folder for every machine, and runs all of them
                                                   in the folder of one machine: runs only that one
            java -jar crosscurrent.jar --nogui     never opens a window
            java -jar crosscurrent.jar <parts>     only these, in this folder: master, storage, gateway
            java -jar crosscurrent.jar make-world  only gets Paper, and makes a world in this folder""";
    static final Path SETTINGS = Path.of("crosscurrent.properties");
    private static final Path KEY = Path.of(ClusterKey.FILE);
    /** So it can never start itself again and again. */
    private static final String IN_FOLDER = "crosscurrent.in-folder";

    private Main() {}

    public static void main(String[] args) throws Exception {
        List<String> words = Stream.of(args).filter(a -> !a.equals("--nogui") && !a.equals("nogui")).toList();
        boolean window = words.isEmpty() && args.length == 0 && !hasTerminal() && !GraphicsEnvironment.isHeadless();
        if (window) {
            Path folder = Folders.ownJar().toRealPath().getParent();
            if (!folder.equals(Path.of("").toRealPath()) && !Boolean.getBoolean(IN_FOLDER)) {
                // Double-clicking doesn't always start it in its own folder, and Java can't go there by itself.
                new ProcessBuilder(MakeWorld.java(), "-D" + IN_FOLDER + "=true", "-jar", Folders.ownJar().toString()).directory(folder.toFile())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                return;
            }
            Window.open("CrossCurrent - " + folder.getFileName());
        }
        try {
            boolean makeWorld = words.equals(List.of("make-world"));
            if (!makeWorld && !Settings.PARTS.containsAll(words)) throw new Problem(HELP);
            if (words.isEmpty() && !Files.exists(SETTINGS)) {
                Launcher.run();
                return;
            }
            if (words.isEmpty() && Files.readAllLines(SETTINGS).contains("run=worker")) {
                OneWorker.run(SETTINGS);
                if (!window) System.exit(0);
                System.out.println("\nYou can close this window now.");
                return;
            }
            if (!Files.exists(SETTINGS)) {
                Files.writeString(SETTINGS, Settings.DEFAULT);
                System.out.println("Made " + SETTINGS + " with the settings");
            }
            Settings settings = Settings.read(SETTINGS);
            if (makeWorld) MakeWorld.make(settings, "crosscurrent");
            else run(settings, words.isEmpty() ? settings.run() : new TreeSet<>(words));
        } catch (Problem e) {
            System.out.println(e.getMessage());
            if (window) System.out.println("\nYou can close this window now.");
            else System.exit(1);
        }
    }

    private static boolean hasTerminal() {
        Console console = System.console();
        if (console == null) return false;
        try {
            return (boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (ReflectiveOperationException e) {
            return true; // Before Java 22, there only was a console if there was a terminal.
        }
    }

    private static void run(Settings settings, Set<String> parts) throws IOException, Problem {
        stopWithLauncher();
        // Someone who runs everything from one folder doesn't have one yet. Otherwise a new one would be the wrong one.
        if (!Files.exists(KEY) && settings.run().equals(Settings.PARTS)) ClusterKey.random().write(KEY);
        ClusterKey key;
        try {
            key = ClusterKey.read(KEY);
            if (parts.contains("master")) {
                settings.master().checkIsHere("master");
                settings.gui().checkIsHere("gui");
            }
            if (parts.contains("storage")) settings.storage().checkIsHere("storage");
            if (parts.contains("gateway")) settings.players().checkIsHere("players");
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + SETTINGS + ": " + e.getMessage());
        } catch (IOException e) {
            throw new Problem(e.getMessage());
        }
        if (parts.contains("storage")) checkWorld(settings);
        Master master = null;
        if (parts.contains("master")) {
            try {
                master = new Master(Path.of("master.state"), settings.area(), Master.cut(settings.area(), settings.regionX(), settings.regionZ()),
                        settings.master(), settings.gui(), key);
            } catch (BindException e) {
                throw taken("master or gui", settings.master().port() + " or " + settings.gui().port());
            }
        }
        if (parts.contains("storage")) {
            try {
                JournalServer storage = new JournalServer(settings.folder().resolve("journal"), settings.folder(), "storage", settings.storage(), key);
                Runtime.getRuntime().addShutdownHook(new Thread(storage::finish));
                storage.reportTo(settings.master());
                System.out.println("Storage ready on port " + storage.port());
            } catch (BindException e) {
                throw taken("storage", settings.storage().port());
            }
        }
        listenToTyping(master);
        try {
            if (parts.contains("gateway")) Gateway.run(settings.players(), settings.master(), settings.storage(), key);
            Thread.currentThread().join(); // The work happens on other threads.
        } catch (BindException e) {
            throw taken("players", settings.players().port());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Problem taken(String setting, Object port) {
        return new Problem("Port " + port + " is already used by another program. Close it, or change " + setting + " in " + SETTINGS + ".");
    }

    private static void checkWorld(Settings settings) throws IOException, Problem {
        if (!Files.exists(settings.world().resolve("level.dat"))) {
            throw new Problem("There's no world in " + settings.world() + " yet. Make one with: java -jar crosscurrent.jar make-world\n"
                    + "Or copy your own Minecraft 26.3 world there, so that " + settings.world().resolve("level.dat") + " exists.");
        }
        if (!Files.isDirectory(settings.world().resolve(MakeWorld.CHUNKS)) && Files.isDirectory(settings.world().resolve("region"))) {
            throw new Problem("The world in " + settings.world() + " is from an older Minecraft, and this is for 26.3. Nothing was changed.\n"
                    + "Use a new, empty folder to start with a new world, or open this one with the older CrossCurrent.");
        }
        int missing = MakeWorld.missing(settings.world(), settings.area());
        if (missing > 0) {
            System.out.println("Careful: " + missing + " of the " + settings.area().chunks() + " chunks in the area aren't in the world. They stay empty, "
                    + "because the workers don't make new land yet.");
        }
    }

    /** If the program that started this one is gone, nobody could turn it off anymore. */
    private static void stopWithLauncher() {
        Long launcher = Long.getLong("crosscurrent.launcher");
        if (launcher != null) ProcessHandle.of(launcher).ifPresentOrElse(p -> p.onExit().thenRun(() -> System.exit(0)), () -> System.exit(0));
    }

    /** What someone types here. The master's commands also work in the GUI. */
    private static void listenToTyping(Master master) {
        Thread.ofPlatform().daemon().name("typing").start(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.isBlank()) continue;
                    if (line.strip().equals("stop")) System.exit(0);
                    if (master != null && line.startsWith("/")) master.execute(line);
                    else System.out.println(master == null ? "Type stop to turn this off" : "Type /help for the commands, or stop to turn this off");
                }
            } catch (IOException e) {
                // Nobody can type here then. Everything else goes on.
            }
        });
    }
}
