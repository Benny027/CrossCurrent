package dev.crosscurrent.program;

import static org.junit.jupiter.api.Assertions.*;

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
        assertEquals(read(""), s, "What's missing counts like in a new file");
    }

    @Test
    void mistakesAreExplained() {
        wrong("workers=lots", "workers has to be a number");
        wrong("workers=0", "from 1 to 10");
        wrong("workers=11", "from 1 to 10");
        wrong("worker-memory=lots", "like 1500M or 2G");
        wrong("gamemode=hard", "gamemode can't be hard");
        wrong("players=0.0.0.0:25565", "Nothing between the machines is encrypted yet");
        wrong("area=1 2 3", "area has to be 4 whole numbers");
        wrong("wokers=2", "no setting called wokers");
    }

    @Test
    void everyMachineGetsTheChangedSettings() throws Exception {
        ClusterSettings s = read("players=127.0.0.1:25570\narea=-192 -256 191 255\n");
        Path file = Files.writeString(folder.resolve("crosscurrent.properties"), Settings.text(Map.of("run", "gateway", "storage-folder", ".",
                "players", s.all().getProperty("players"), "area", s.all().getProperty("area"))));
        Settings machine = Settings.read(file);
        assertEquals("[gateway]", machine.run().toString());
        assertEquals(25570, machine.players().port());
        assertEquals(s.world().area(), machine.area());
        assertEquals(12, machine.regionX(), "What isn't given stays like it was");
        assertTrue(Files.readString(file).contains("# "), "The explanations stay in the file");
    }
}
