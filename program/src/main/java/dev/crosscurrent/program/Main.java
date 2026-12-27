package dev.crosscurrent.program;

import dev.crosscurrent.gateway.Gateway;
import dev.crosscurrent.journal.JournalServer;
import dev.crosscurrent.master.Master;
import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.BindException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HexFormat;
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
    private static final String SECRET = "forwarding.txt";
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
        // Also if the gateway isn't started yet, because the workers need it before that.
        if (settings.run().contains("gateway")) secret(Path.of(""));
        if (parts.contains("storage")) checkWorld(settings);
        Master master = null;
        if (parts.contains("master")) {
            try {
                master = new Master(Path.of("master.state"), settings.area(), Master.cut(settings.area(), settings.regionX(), settings.regionZ()),
                        settings.master().port(), settings.gui().port());
            } catch (BindException e) {
                throw taken("master or gui", settings.master().port() + " or " + settings.gui().port());
            }
        }
        if (parts.contains("storage")) {
            try {
                JournalServer storage = new JournalServer(settings.folder().resolve("journal"), settings.folder(), "storage", settings.storage().port());
                Runtime.getRuntime().addShutdownHook(new Thread(storage::finish));
                storage.reportTo(settings.master());
                System.out.println("Storage ready on port " + storage.port());
            } catch (BindException e) {
                throw taken("storage", settings.storage().port());
            }
        }
        listenToTyping(master);
        try {
            if (parts.contains("gateway")) Gateway.run(settings.players(), settings.master(), settings.storage(), secret(Path.of("")));
            Thread.currentThread().join(); // The work happens on other threads.
        } catch (BindException e) {
            throw taken("players", settings.players().port());
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + SECRET + ": " + e.getMessage());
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
                    + "Or copy your own Minecraft 1.21.11 world there, so that " + settings.world().resolve("level.dat") + " exists.");
        }
        int missing = MakeWorld.missing(settings.world(), settings.area());
        if (missing > 0) {
            System.out.println("Careful: " + missing + " of the " + settings.area().chunks() + " chunks in the area aren't in the world. They stay empty, "
                    + "because the workers don't make new land yet.");
        }
    }

    /** With this, the gateway proves to the workers that it checked a player's account. */
    static String secret(Path folder) throws IOException {
        Path file = folder.resolve(SECRET);
        if (!Files.exists(file)) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            writePrivately(file, HexFormat.of().formatHex(random) + "\n");
        }
        return Files.readString(file).strip();
    }

    static void writePrivately(Path file, String text) throws IOException {
        if (!Files.exists(file)) Files.createFile(file);
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, text);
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
