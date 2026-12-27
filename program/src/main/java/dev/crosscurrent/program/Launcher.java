package dev.crosscurrent.program;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The whole cluster on one computer: makes every machine's folder, and runs what's in it as a program of its own. */
final class Launcher {
    private static final String HELP = """
              stop                    turns everything off
              gui                     opens the GUI. It has flashing lights and a loud alarm, with a switch for both
              /help                   the commands of the master
              worker-a <command>      a command on one server, like: worker-a gamemode creative Steve
              workers <command>       a command on all of them, like: workers op Steve
              stop worker-a           moves its land to the others first, and then turns it off
              start worker-a          turns it on again""";
    private static final int START_SECONDS = 90;
    private static final int STOP_SECONDS = 60;
    /** After a command, everything a server says for this long is shown, because its answer is in there. */
    private static final long ANSWER_NANOS = 2_000_000_000L;

    /** One program in its own folder. */
    private final class Machine {
        final String name;
        final List<String> command;
        final String readyText;
        Process process;
        PrintWriter console;
        volatile boolean ready;
        volatile boolean stopping;
        volatile long showUntil;

        Machine(String name, String readyText, List<String> command) {
            this.name = name;
            this.readyText = readyText;
            this.command = command;
        }

        boolean isWorker() {
            return name.startsWith("worker-");
        }

        boolean runs() {
            return process != null && process.isAlive();
        }

        synchronized void start() throws IOException {
            if (runs()) return;
            ready = false;
            stopping = false;
            process = new ProcessBuilder(command).directory(Path.of(name).toFile()).redirectErrorStream(true).start();
            console = new PrintWriter(process.outputWriter(StandardCharsets.UTF_8), true);
            Process now = process;
            Thread.ofPlatform().daemon().name("from " + name).start(() -> read(now));
        }

        private void read(Process from) {
            // Paper writes its own logs.
            Path log = Path.of(name, isWorker() ? "logs/start.txt" : "log.txt");
            try {
                Files.createDirectories(log.getParent());
                try (BufferedReader in = from.inputReader(StandardCharsets.UTF_8); PrintWriter out = new PrintWriter(Files.newBufferedWriter(log), true)) {
                    for (String line; (line = in.readLine()) != null; ) {
                        out.println(line);
                        if (line.contains(readyText)) ready = true;
                        if (line.contains("The master turned this worker off")) stopping = true;
                        show(line);
                    }
                }
            } catch (IOException e) {
                say(e.toString());
            }
            if (!allStopping) say((stopping ? "is off." : "stopped by itself. " + log + " says more.") + " To turn it on again, type: start " + name);
        }

        /** Paper says a lot that doesn't matter here. */
        private void show(String line) {
            boolean answer = !allStopping && System.nanoTime() - showUntil < 0;
            if (isWorker() && !answer && !line.contains("[CrossCurrent]") && !line.contains(" ERROR]") && !line.contains(" the game")) return;
            if (line.contains("Loading server plugin") || line.contains("abling CrossCurrent") || line.contains("] Compacted ")) return;
            if (line.contains("Can't connect to port")) return; // It already said that it lost the connection.
            if (line.contains(" runs overworld.")) {
                running++;
                if (!everyoneReady) return;
            }
            say(line.replaceFirst("^\\[[0-9:]+( [A-Z]+)?]:? *", "").replace("[CrossCurrent] ", ""));
        }

        private void say(String text) {
            System.out.println("[" + name + "] " + text);
        }

        void type(String line) {
            if (!runs()) {
                System.out.println(name + " is off");
                return;
            }
            showUntil = System.nanoTime() + ANSWER_NANOS;
            console.println(line);
        }

        void askToStop() {
            stopping = true;
            if (runs()) console.println("stop");
        }

        void waitUntilStopped() throws InterruptedException {
            if (process != null && !process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) say("is still stopping");
        }
    }

    private final Map<String, Machine> machines = new LinkedHashMap<>();
    private volatile boolean allStopping;
    private volatile boolean everyoneReady;
    /** How many regions are loaded somewhere. */
    private volatile int running;
    private volatile Process gui;

    private Launcher(ClusterSettings settings) {
        String java = MakeWorld.java();
        // If this program is gone, the others notice and stop too.
        String launcher = "-Dcrosscurrent.launcher=" + ProcessHandle.current().pid();
        part("storage", "Storage ready", java, "-Xmx512M", launcher);
        part("master", "Master ready", java, "-Xmx256M", launcher);
        for (String worker : settings.workers()) {
            add(new Machine(worker, "Joined the cluster", List.of(java, "-Xmx" + settings.memory(), launcher,
                    "-DbundlerRepoDir=" + MakeWorld.JAR.toAbsolutePath().getParent(), "-jar", "paper.jar", "--nogui")));
        }
        part("gateway", "Gateway ready", java, "-Xmx512M", launcher);
    }

    private void part(String name, String readyText, String... java) {
        List<String> command = new ArrayList<>(List.of(java));
        command.addAll(List.of("-jar", "crosscurrent.jar", "--nogui"));
        add(new Machine(name, readyText, command));
    }

    private void add(Machine m) {
        machines.put(m.name, m);
    }

    /** Doesn't return, except when it can't start. */
    static void run() throws Exception {
        FileChannel lock = FileChannel.open(Path.of("cluster.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        // The computer lets go of it when this stops, however it stops.
        if (lock.tryLock() == null) throw new Problem("CrossCurrent already runs in this folder. Look for its window.");
        MakeWorld.agree();
        if (!Files.exists(ClusterSettings.FILE)) Files.writeString(ClusterSettings.FILE, ClusterSettings.DEFAULT);
        ClusterSettings settings = ClusterSettings.read(ClusterSettings.FILE);
        Folders.make(settings);
        checkPorts(settings);
        new Launcher(settings).start(settings);
    }

    /** If the last run was cut off, its programs need a moment to notice. */
    private static void checkPorts(ClusterSettings settings) throws Exception {
        for (var port : Folders.ports(settings)) {
            for (int tries = 0; isTaken(port.getKey()); tries++) {
                if (tries == 0) System.out.println("Port " + port.getKey() + " is still used. Waiting for a moment...");
                if (tries == 20) {
                    throw new Problem("Port " + port.getKey() + " is used by another program, maybe another Minecraft server. Close it, or change "
                            + port.getValue() + ".");
                }
                Thread.sleep(1_000);
            }
        }
    }

    /** Listening there would sometimes work anyway, but then nobody knows which of the two players get. */
    private static boolean isTaken(int port) {
        for (String here : new String[] {"127.0.0.1", "::1"}) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(here, port), 300);
                return true;
            } catch (IOException e) {
                // Nobody's there.
            }
        }
        return false;
    }

    private void start(ClusterSettings settings) throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopAll));
        System.out.println("Starting " + String.join(", ", machines.keySet()) + "...");
        startAndWait(List.of(machines.get("storage"), machines.get("master")));
        startAndWait(settings.workers().stream().map(machines::get).toList());
        startAndWait(List.of(machines.get("gateway")));
        // After a restart the master waits until the old leases are over.
        int regions = regions();
        for (int i = 0; i < START_SECONDS * 5 && running < regions; i++) Thread.sleep(200);
        everyoneReady = true;
        int port = Settings.read(Path.of("gateway").resolve(Main.SETTINGS)).players().port();
        System.out.println("\nReady. Join localhost" + (port == 25565 ? "" : ":" + port) + " with Minecraft 1.21.11. Type help for the commands, or stop to turn it off.");
        listenToTyping();
        Thread.currentThread().join();
    }

    private static int regions() throws IOException, Problem {
        Settings s = Settings.read(Path.of("master").resolve(Main.SETTINGS));
        return Math.ceilDiv((int) s.area().sizeX(), s.regionX()) * Math.ceilDiv((int) s.area().sizeZ(), s.regionZ());
    }

    private void startAndWait(List<Machine> some) throws Exception {
        for (Machine m : some) m.start();
        for (Machine m : some) {
            for (int i = 0; !m.ready; i++) {
                if (!m.runs()) throw new Problem(m.name + " couldn't start. The last thing it said is above, and the rest is in its folder.");
                if (i > START_SECONDS * 10) throw new Problem(m.name + " takes too long to start. Its folder has a log.");
                Thread.sleep(100);
            }
        }
    }

    /** Workers save everything before they stop, so the storage goes last. */
    private void stopAll() {
        allStopping = true;
        System.out.println("Stopping...");
        if (gui != null) gui.destroy(); // Without the master it would sound the alarm.
        try {
            stop(List.of(machines.get("gateway")));
            stop(machines.values().stream().filter(Machine::isWorker).toList());
            stop(List.of(machines.get("master")));
            stop(List.of(machines.get("storage")));
            System.out.println("Everything is off");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void stop(List<Machine> some) throws InterruptedException {
        some.forEach(Machine::askToStop);
        for (Machine m : some) m.waitUntilStopped();
    }

    // ---- What someone types ----

    private void listenToTyping() {
        Thread.ofPlatform().daemon().name("typing").start(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (!line.isBlank()) command(line.strip());
                }
            } catch (IOException e) {
                // Nobody can type here then. Everything else goes on.
            }
        });
    }

    private void command(String line) throws IOException {
        String[] words = line.split(" +", 2);
        Machine named = machines.get(words.length > 1 ? words[1] : "");
        if (line.equals("stop")) {
            System.exit(0);
        } else if (line.startsWith("/")) {
            machines.get("master").type(line);
        } else if (line.equals("gui")) {
            if (gui != null && gui.isAlive()) {
                System.out.println("The GUI is open already");
                return;
            }
            System.out.println("Opening the GUI...");
            gui = new ProcessBuilder(MakeWorld.java(), "-jar", Folders.GUI_JAR.toString()).redirectErrorStream(true)
                    .redirectOutput(Path.of("gui", "log.txt").toFile()).start();
        } else if (words[0].equals("start") && named != null) {
            if (named.runs()) System.out.println(named.name + " is on already");
            else named.start();
        } else if (words[0].equals("stop") && named != null) {
            // The master waits until its players and land are somewhere else.
            if (named.isWorker()) machines.get("master").type("/machine shutdown " + named.name);
            else named.askToStop();
        } else if (words[0].equals("workers") && words.length > 1) {
            for (Machine m : machines.values()) if (m.isWorker()) m.type(words[1]);
        } else if (machines.containsKey(words[0]) && words.length > 1) {
            machines.get(words[0]).type(words[1]);
        } else {
            System.out.println(HELP);
        }
    }
}
