package dev.crosscurrent.program;

import dev.crosscurrent.secure.ClusterKey;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Runs only the worker in this folder, for example on another computer. It's Paper, and looks and works like it. */
final class OneWorker {
    static final String DEFAULT = """
            # This folder is a worker: a Paper server that runs a part of the world. Its addresses are in
            # plugins/CrossCurrent/config.yml. Restart it after changing something.
            run=worker

            # The most memory it may use.
            memory=1500M

            # Whether it opens Paper's own window: yes or no. Closing that window turns it off.
            window=no
            """;
    private static final int STOP_SECONDS = 60;

    private OneWorker() {}

    static void checkMemory(String setting, String memory) {
        if (!memory.matches("\\d+[MG]")) throw new IllegalArgumentException(setting + " has to be like 1500M or 2G");
    }

    /** Libraries is where Paper finds what it unpacked, or null if that's in its own folder. */
    static List<String> command(String name, String memory, boolean window, Path libraries) {
        List<String> command = new ArrayList<>(List.of(MakeWorld.java(), "-Xmx" + memory, "-Dcrosscurrent.launcher=" + ProcessHandle.current().pid(),
                "-Dcrosscurrent.window=" + window, "-Dapple.awt.application.name=" + name)); // Only a Mac shows this, in the Dock.
        if (libraries != null) command.add("-DbundlerRepoDir=" + libraries.toAbsolutePath());
        command.addAll(List.of("-jar", "paper.jar"));
        if (!window) command.add("--nogui");
        return command;
    }

    /** Doesn't return before the server is off. */
    static void run(Path file) throws IOException, InterruptedException, Problem {
        Properties p = Settings.load(file, DEFAULT);
        String memory = p.getProperty("memory").strip();
        boolean window;
        try {
            checkMemory("memory", memory);
            window = Settings.yes(p, "window");
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + file + ": " + e.getMessage());
        }
        for (String needed : List.of("paper.jar", ClusterKey.FILE)) {
            if (!Files.exists(Path.of(needed))) throw new Problem("There's no " + needed + " in this folder. Copy the whole folder of this worker again.");
        }
        MakeWorld.checkVersion(Path.of("paper.jar"));
        Folders.plugin(Path.of("")); // So a new crosscurrent.jar is all it takes to update this folder.
        System.out.println("Starting this worker. The first time, Paper gets the rest of Minecraft from Mojang.");
        Process paper = new ProcessBuilder(command("worker", memory, window, null)).redirectErrorStream(true).start();
        PrintWriter console = new PrintWriter(paper.outputWriter(StandardCharsets.UTF_8), true);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            console.println("stop");
            try {
                paper.waitFor(STOP_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        Thread.ofPlatform().daemon().name("typing").start(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) console.println(line);
            } catch (IOException e) {
                // Nobody can type here then. Everything else goes on.
            }
        });
        try (BufferedReader out = paper.inputReader(StandardCharsets.UTF_8)) {
            for (String line; (line = out.readLine()) != null; ) System.out.println(line);
        }
        paper.waitFor();
        System.out.println("This worker is off");
    }
}
