package dev.crosscurrent.program;

import static org.junit.jupiter.api.Assertions.*;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Region;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Scanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsTest {
    @TempDir Path folder;

    private Settings read(String text) throws Exception {
        return Settings.read(Files.writeString(folder.resolve("crosscurrent.properties"), text));
    }

    private void wrong(String text, String why) {
        String said = assertThrows(Problem.class, () -> read(text)).getMessage();
        assertTrue(said.contains(why), said);
    }

    @Test
    void aNewFileWorks() throws Exception {
        Settings s = read(Settings.DEFAULT);
        assertEquals(Settings.PARTS, s.run());
        assertEquals(Region.between(Dimension.OVERWORLD, -24, -16, 23, 15), s.area());
        assertEquals(List.of(), s.regions(), "They're made where players are");
        assertEquals(8, read("regions=fixed").regions().size());
        assertEquals(12, s.regionX());
        assertEquals(16, s.regionZ());
        assertEquals(25600, s.master().port());
        assertEquals(Path.of("storage", "world"), s.world());
    }

    @Test
    void whatIsMissingCountsLikeInANewFile() throws Exception {
        Settings s = read("run=gateway\nplayers = localhost:25570\n");
        assertEquals("[gateway]", s.run().toString());
        assertEquals("127.0.0.1:25570", s.players().toString());
        assertEquals("127.0.0.1:25601", s.storage().toString());
    }

    @Test
    void itSaysWhatIsWrong() {
        wrong("run=master worker", "run can only be");
        wrong("master=8.8.8.8:25600", "The internet isn't allowed yet");
        wrong("storage=0.0.0.0:25601", "can only be 127.0.0.1");
        wrong("storage=25601", "like 127.0.0.1:25600");
        wrong("storage=127.0.0.1:70000", "like 127.0.0.1:25600");
        wrong("area=0 0 100 100", "The nearest is 0 0 111 111");
        wrong("area=0 0 255", "4 whole numbers");
        wrong("area=255 0 0 255", "lower one");
        wrong("region-size=100 256", "multiples of 16");
        wrong("region-size=32 256", "at least 64");
        wrong("regions=some", "around-players or fixed");
        wrong("regionsize=192 256", "no setting called regionsize");
    }

    @Test
    void missingChunksAreCounted() throws Exception {
        Region area = Region.between(Dimension.OVERWORLD, -2, 0, 1, 0);
        assertEquals(4, MakeWorld.missing(folder, area));
        ByteBuffer places = ByteBuffer.allocate(8192);
        places.putInt(4 * 31, 0x201); // Chunk -1, 0 is the last one of the first row in r.-1.0.
        Files.createDirectories(folder.resolve(MakeWorld.CHUNKS));
        Files.write(folder.resolve(MakeWorld.CHUNKS).resolve("r.-1.0.mca"), places.array());
        assertEquals(3, MakeWorld.missing(folder, area));
    }

    @Test
    void onlyYesIsYes() {
        assertTrue(MakeWorld.saysYes(new Scanner(" YES \n")));
        for (String no : new String[] {"y\n", "no\n", "\n", ""}) assertFalse(MakeWorld.saysYes(new Scanner(no)));
    }
}
