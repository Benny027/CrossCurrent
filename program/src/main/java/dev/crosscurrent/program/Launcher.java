package dev.crosscurrent.program;

import dev.crosscurrent.core.Region;
import dev.crosscurrent.gateway.Bots;
import dev.crosscurrent.map.LeaseMap;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Makes every machine's folder, and runs those that belong on this computer, each as a program of its own. */
final class Launcher {
    private static final String HELP = """
              stop                    turns everything off
              gui                     opens the GUI. It has flashing lights and a loud alarm, with a switch for both
              leasemap                opens a map of the world, with every region, its lease and who runs it
              bots 4                  lets 4 pretend players fly around, to see the regions follow them. Up to 80
              bots off                sends them away
              /help                   the commands of the master
              worker-a <command>      a command on one server, like: worker-a gamemode creative Steve
              workers <command>       a command on all of them, like: workers op Steve
              stop worker-a           moves its land to the others first, and then turns it off
              start worker-a          turns it on again""";
    private static final int START_TOGETHER = 4;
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
            // It already said that it lost the connection. Everything else, like another key, is worth knowing.
            if (line.contains("Can't connect to ") && line.contains("Connection refused")) return;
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
    private volatile Process map;
    private volatile Process bots;

    private final ClusterSettings settings;

    private Launcher(ClusterSettings settings) {
        this.settings = settings;
        String java = MakeWorld.java();
        // If this program is gone, the others notice and stop too.
        String launcher = "-Dcrosscurrent.launcher=" + ProcessHandle.current().pid();
        part("storage", "Storage ready", java, "-Xmx512M", launcher);
        part("master", "Master ready", java, "-Xmx256M", launcher);
        for (String worker : settings.workers()) {
            add(new Machine(worker, "Joined the cluster", OneWorker.command(worker, settings.memory(), settings.windows(), MakeWorld.JAR.toAbsolutePath().getParent())));
        }
        part("gateway", "Gateway ready", java, "-Xmx512M", launcher);
    }

    private void part(String name, String readyText, String... java) {
        List<String> command = new ArrayList<>(List.of(java));
        command.addAll(List.of("-jar", "crosscurrent.jar", "--nogui"));
        add(new Machine(name, readyText, command));
    }

    private void add(Machine m) {
        if (settings.isHere(m.name)) machines.put(m.name, m);
    }

    /** Those of them that are on this computer. */
    private List<Machine> here(String... names) {
        return Stream.of(names).map(machines::get).filter(Objects::nonNull).toList();
    }

    /** Doesn't return, except when it can't start. */
    static void run() throws Exception {
        FileChannel lock = FileChannel.open(Path.of("cluster.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        // The computer lets go of it when this stops, however it stops.
        if (lock.tryLock() == null) throw new Problem("CrossCurrent already runs in this folder. Look for its window.");
        MakeWorld.checkVersion(MakeWorld.JAR);
        MakeWorld.agree();
        if (Files.exists(ClusterSettings.FILE)) ClusterSettings.addNew(ClusterSettings.FILE);
        else Files.writeString(ClusterSettings.FILE, ClusterSettings.DEFAULT);
        ClusterSettings settings = ClusterSettings.read(ClusterSettings.FILE);
        Set<String> changed = Folders.make(settings);
        checkPorts(settings);
        new Launcher(settings).start(changed);
    }

    /** If the last run was cut off, its programs need a moment to notice. */
    private static void checkPorts(ClusterSettings settings) throws Exception {
        List<Address> ports = new ArrayList<>();
        if (settings.isHere("master")) ports.addAll(List.of(settings.master(), settings.gui()));
        if (settings.isHere("storage")) ports.add(settings.storage());
        for (String worker : settings.workers()) if (settings.isHere(worker)) ports.addAll(List.of(settings.worker(worker), settings.workerPlayers(worker)));
        if (settings.isHere("gateway")) ports.add(settings.players());
        for (Address at : ports) {
            for (int tries = 0; isTaken(at); tries++) {
                if (tries == 0) System.out.println("Port " + at.port() + " is still used. Waiting for a moment...");
                if (tries == 20) {
                    throw new Problem("Port " + at.port() + " is used by another program, maybe another Minecraft server. Close it, or change "
                            + (at.equals(settings.players()) ? "players" : "first-port") + " in " + ClusterSettings.FILE + ".");
                }
                Thread.sleep(1_000);
            }
        }
    }

    /** Listening there would sometimes work anyway, but then nobody knows which of the two players get. */
    private static boolean isTaken(Address at) {
        for (String here : new String[] {at.host(), "127.0.0.1", "::1"}) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(here, at.port()), 300);
                return true;
            } catch (IOException e) {
                // Nobody's there.
            }
        }
        return false;
    }

    private void start(Set<String> changed) throws Exception {
        for (var other : settings.elsewhere().entrySet()) {
            System.out.println("\n" + other.getKey() + " belongs on " + other.getValue() + ". Start it there: copy the folder " + other.getKey()
                    + " to that computer, and run java -jar crosscurrent.jar in it."
                    + (changed.contains(other.getKey()) ? " If you copied it before, copy it again, because its settings changed." : ""));
        }
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopAll));
        System.out.println("Starting " + String.join(", ", machines.keySet()) + "...");
        startAndWait(here("storage", "master"));
        List<Machine> workers = here(settings.workers().toArray(new String[0]));
        warnIfTooMany(workers.size());
        // A few at a time, because starting is the most work.
        for (int i = 0; i < workers.size(); i += START_TOGETHER) startAndWait(workers.subList(i, Math.min(workers.size(), i + START_TOGETHER)));
        startAndWait(here("gateway"));
        listenToTyping();
        if (workers.isEmpty()) System.out.println("Waiting for a worker on another computer...");
        // After a restart the master waits until the old leases are over. Without a worker here, that depends on the others.
        int regions = settings.isHere("master") ? regions() : 0;
        for (int i = 0; running < regions && (workers.isEmpty() || i < START_SECONDS * 5); i++) Thread.sleep(200);
        everyoneReady = true;
        Address players = settings.players();
        System.out.println("\nReady. Join " + (players.isOnlyThisComputer() ? "localhost" : players.host()) + (players.port() == 25565 ? "" : ":" + players.port())
                + " with Minecraft 26.3. Type help for the commands, or stop to turn it off.\n"
                + "To let someone in, type: workers whitelist add TheirName");
        Thread.currentThread().join();
    }

    /** It still starts them, because only the user knows what they want. */
    private void warnIfTooMany(int here) throws IOException, Problem {
        int regions = settings.isHere("master") ? regions() : 0;
        if (regions > 0 && settings.workers().size() > regions) {
            System.out.println("There are " + settings.workers().size() + " workers, but the world only has " + regions
                    + " regions. Each region runs on one worker, so some will have nothing to do.");
        }
        String memory = settings.memory();
        long each = Long.parseLong(memory.substring(0, memory.length() - 1)) * (memory.endsWith("G") ? 1024 : 1);
        long computer = ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize() >> 20;
        if (here * each > computer) {
            System.out.println("The " + here + " workers here may use " + here * each / 1024 + " GB of memory together, but this computer only has "
                    + computer / 1024 + " GB. It could become very slow. Lower worker-memory, or put some on other computers.");
        }
    }

    /** How many regions are always there. None if they're made around players. */
    private static int regions() throws IOException, Problem {
        return Settings.read(Path.of("master").resolve(Main.SETTINGS)).regions().size();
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
        if (map != null) map.destroy();
        if (bots != null) bots.destroy();
        try {
            stop(here("gateway"));
            stop(machines.values().stream().filter(Machine::isWorker).toList());
            stop(here("master"));
            stop(here("storage"));
            System.out.println(settings.elsewhere().isEmpty() ? "Everything is off"
                    : "Everything here is off. " + String.join(", ", settings.elsewhere().keySet()) + " can stay on, and will connect again when you start this.");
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
        String name = words.length > 1 ? words[1] : "";
        Machine named = machines.get(name);
        Machine master = machines.get("master");
        if (line.equals("stop")) {
            System.exit(0);
        } else if ((line.startsWith("/") || words[0].equals("stop") && name.startsWith("worker-")) && master == null) {
            System.out.println("Type that where the master is, on " + settings.elsewhere().get("master"));
        } else if (line.startsWith("/")) {
            master.type(line);
        } else if (line.equals("gui")) {
            if (gui != null && gui.isAlive()) {
                System.out.println("The GUI is open already");
                return;
            }
            System.out.println("Opening the GUI...");
            gui = new ProcessBuilder(MakeWorld.java(), "-jar", Folders.GUI_JAR.toString()).redirectErrorStream(true)
                    .redirectOutput(Path.of("gui", "log.txt").toFile()).start();
        } else if (line.equals("leasemap")) {
            if (map != null && map.isAlive()) {
                System.out.println("The lease map is open already");
                return;
            }
            System.out.println("Opening the lease map...");
            map = new ProcessBuilder(MakeWorld.java(), "-Xmx512M", "-cp", Path.of("master", "crosscurrent.jar").toString(), LeaseMap.class.getName(),
                    settings.master().toString(), settings.storage().toString(), ClusterKey.FILE).redirectErrorStream(true)
                    .redirectOutput(Path.of("gui", "leasemap-log.txt").toFile()).start();
        } else if (words[0].equals("bots")) {
            bots(name);
        } else if (words[0].equals("start") && named != null) {
            if (named.runs()) System.out.println(named.name + " is on already");
            else named.start();
        } else if (words[0].equals("stop") && settings.workers().contains(name)) {
            master.type("/machine shutdown " + name); // It waits until the players and the land are somewhere else.
        } else if (words[0].equals("stop") && named != null) {
            named.askToStop();
        } else if (words[0].matches("start|stop") && settings.elsewhere().containsKey(name)) {
            System.out.println(name + " is on " + settings.elsewhere().get(name) + ", so do that there");
        } else if (words[0].equals("workers") && words.length > 1) {
            for (Machine m : machines.values()) if (m.isWorker()) m.type(words[1]);
            for (var other : settings.elsewhere().entrySet()) if (other.getKey().startsWith("worker-")) System.out.println(other.getKey() + " is on " + other.getValue() + ", so type it there too");
        } else if (machines.containsKey(words[0]) && words.length > 1) {
            machines.get(words[0]).type(words[1]);
        } else if (settings.elsewhere().containsKey(words[0]) && words.length > 1) {
            System.out.println(words[0] + " is on " + settings.elsewhere().get(words[0]) + ", so type it there");
        } else {
            System.out.println(HELP);
        }
    }

    /** A program of their own, so they can't slow down or crash anything else here. It reads how many there should be. */
    private void bots(String text) throws IOException {
        int count = text.equals("off") ? 0 : text.matches("\\d{1,3}") ? Integer.parseInt(text) : -1;
        if (count < 0 || count > Bots.MOST) {
            System.out.println("Type how many, up to " + Bots.MOST + ", like: bots 4. To send them away, type: bots off");
            return;
        }
        if (bots == null || !bots.isAlive()) {
            if (count == 0) {
                System.out.println("There are no bots");
                return;
            }
            Region area = settings.world().area();
            bots = new ProcessBuilder(MakeWorld.java(), "-Xmx1G", "-cp", Path.of("master", "crosscurrent.jar").toString(), Bots.class.getName(),
                    String.valueOf(settings.botsPort()), settings.master().toString(), settings.storage().toString(), ClusterKey.FILE,
                    String.valueOf(area.minX() * 16), String.valueOf(area.minZ() * 16), String.valueOf(area.maxX() * 16 + 15), String.valueOf(area.maxZ() * 16 + 15))
                    .redirectErrorStream(true).start();
            Process now = bots;
            Thread.ofPlatform().daemon().name("from the bots").start(() -> readBots(now));
        }
        PrintWriter to = new PrintWriter(bots.outputWriter(StandardCharsets.UTF_8), true);
        to.println(count);
    }

    /** Their gateway says a lot, so only what they say themselves is shown. */
    private void readBots(Process from) {
        try (BufferedReader in = from.inputReader(StandardCharsets.UTF_8); PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of("gateway", "bots-log.txt")), true)) {
            for (String line; (line = in.readLine()) != null; ) {
                out.println(line);
                if (line.startsWith(Bots.SAYS)) System.out.println(line);
            }
        } catch (IOException e) {
            if (!allStopping) System.out.println(Bots.SAYS + e);
        }
    }
}
