package dev.crosscurrent.program;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClusterSettingsTest {
    @TempDir Path folder;

    private ClusterSettings read(String text) throws Exception {
        return ClusterSettings.read(Files.writeString(folder.resolve("cluster.properties"), text));
    }

    private void wrong(String text, String why) {
        String said = assertThrows(Problem.class, () -> read(text)).getMessage();
        assertTrue(said.contains(why), said);
    }

    @Test
    void aNewFileWorks() throws Exception {
        ClusterSettings s = read(ClusterSettings.DEFAULT);
        assertEquals(List.of("worker-a", "worker-b"), s.workers());
        assertEquals(Path.of("storage", "world"), s.world().world());
        assertFalse(s.windows());
        assertTrue(read("worker-windows=yes").windows());
        assertEquals(read(""), s, "What's missing counts like in a new file");
    }

    @Test
    void thereCanBeManyWorkers() throws Exception {
        ClusterSettings s = read("workers=1000");
        assertEquals(List.of("worker-a", "worker-z", "worker-aa", "worker-ab", "worker-ba"),
                List.of(s.workers().get(0), s.workers().get(25), s.workers().get(26), s.workers().get(27), s.workers().get(52)));
        java.util.Set<Object> ports = new java.util.HashSet<>(List.of(s.gui(), s.master(), s.storage()));
        for (String w : s.workers()) assertTrue(ports.add(s.worker(w)) && ports.add(s.workerPlayers(w)), w);
        assertEquals(2003, ports.size());
        assertEquals("127.0.0.1:25620", s.worker("worker-j").toString(), "The first ten stay where they always were");
        assertEquals("127.0.0.1:25631", s.worker("worker-k").toString());
    }

    @Test
    void mistakesAreExplained() {
        wrong("workers=lots", "workers has to be a number");
        wrong("workers=0", "at least 1");
        wrong("workers=30000", "enough ports");
        wrong("worker-memory=lots", "like 1500M or 2G");
        wrong("worker-windows=maybe", "worker-windows has to be yes or no");
        wrong("gamemode=hard", "gamemode can't be hard");
        wrong("players=0.0.0.0:25565", "The internet isn't allowed yet");
        wrong("address=8.8.8.8", "The internet isn't allowed yet");
        wrong("address=10.255.255.254", "that isn't this computer");
        wrong("elsewhere=worker-b=192.168.1.21", "address has to be this computer's address");
        wrong("elsewhere=worker-b", "like worker-b=192.168.1.21");
        wrong("elsewhere=worker-x=192.168.1.21", "there's only master, storage, gateway, worker-a, worker-b");
        wrong("elsewhere=worker-b=127.0.0.1", "is on this computer");
        wrong("elsewhere=worker-b=example.com", "home network");
        wrong("first-port=80", "from 1024 to 65000");
        wrong("area=1 2 3", "area has to be 4 whole numbers");
        wrong("wokers=2", "no setting called wokers");
    }

    @Test
    void everyMachineGetsTheChangedSettings() throws Exception {
        ClusterSettings s = read("players=127.0.0.1:25570\narea=-192 -256 191 255\n");
        Path file = Files.writeString(folder.resolve("crosscurrent.properties"), Settings.text(Map.of("run", "gateway", "storage-folder", ".",
                "area", s.all().getProperty("area"))));
        assertTrue(Settings.change(file, "=", Map.of("players", s.players().toString())));
        assertFalse(Settings.change(file, "=", Map.of("players", s.players().toString())), "It's right already");
        Settings machine = Settings.read(file);
        assertEquals("[gateway]", machine.run().toString());
        assertEquals(25570, machine.players().port());
        assertEquals(s.world().area(), machine.area());
        assertEquals(12, machine.regionX(), "What isn't given stays like it was");
        assertTrue(Files.readString(file).contains("# "), "The explanations stay in the file");
    }

    @Test
    void everyMachineKnowsWhereTheOthersAre() throws Exception {
        String here = NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses).filter(InetAddress::isSiteLocalAddress)
                .map(InetAddress::getHostAddress).findFirst().orElse(null);
        assumeTrue(here != null, "This computer isn't in a network");
        ClusterSettings s = read("workers=3\naddress=" + here + "\nelsewhere=worker-b=10.99.0.2, storage=10.99.0.3\n");
        assertTrue(s.isHere("worker-a"));
        assertFalse(s.isHere("worker-b"));
        assertEquals(here + ":25600", s.master().toString());
        assertEquals(here + ":25590", s.gui().toString());
        assertEquals("10.99.0.3:25601", s.storage().toString());
        assertEquals("10.99.0.2:25612", s.worker("worker-b").toString());
        assertEquals("10.99.0.2:25622", s.workerPlayers("worker-b").toString());
        assertEquals(here + ":25613", s.worker("worker-c").toString());
        wrong("address=" + here + "\nelsewhere=worker-b=" + here, "that's this computer");
        wrong("address=" + here + "\nelsewhere=gateway=10.99.0.4", "players has to be 10.99.0.4:25565");
        assertEquals("10.99.0.4:25565", read("address=" + here + "\nelsewhere=gateway=10.99.0.4\nplayers=10.99.0.4:25565").players().toString());
    }

    @Test
    void anOldFileGetsTheNewSettings() throws Exception {
        Path file = Files.writeString(folder.resolve("old.properties"), "# Mine\nworkers=4\nplayers=127.0.0.1:25570\nseed=mine\narea=-192 -256 191 255\nregion-size=192 256\n");
        ClusterSettings.addNew(file);
        String text = Files.readString(file);
        assertTrue(text.startsWith("# Mine\nworkers=4\n"));
        assertTrue(text.contains("\nelsewhere=\n") && text.contains("\naddress=127.0.0.1\n"));
        assertEquals(1, text.split("workers=", -1).length - 1);
        assertEquals("mine", ClusterSettings.read(file).seed());
        ClusterSettings.addNew(file);
        assertEquals(text, Files.readString(file), "Only once");
    }
}
