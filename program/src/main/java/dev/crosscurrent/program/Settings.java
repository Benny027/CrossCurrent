package dev.crosscurrent.program;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.LeaseSettings;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.master.Master;
import dev.crosscurrent.secure.Address;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What's in crosscurrent.properties, the settings of one machine.
 *
 * @param area in chunks, like everything inside CrossCurrent. The file has blocks, because that's what people see.
 */
record Settings(Set<String> run, Address master, Address storage, Address players, Address gui, Path folder, Region area, boolean fixed, int regionX, int regionZ) {
    static final Set<String> PARTS = Set.of("master", "storage", "gateway");

    /** What a new file looks like, and what counts for everything that's missing in one. */
    static final String DEFAULT = """
            # The settings of this machine. Restart it after changing something.

            # Which parts run here: master, storage and gateway. All three can run in one program.
            run=master storage gateway

            # Where the parts are. A part that runs here listens there, and the others look for it there. It can be
            # 127.0.0.1, which is this computer, or an address in your home network. If crosscurrent.jar made this folder,
            # change addresses in cluster.properties instead, because it writes them here again.
            master=127.0.0.1:25600
            storage=127.0.0.1:25601

            # Where players join, and where the GUI connects.
            players=127.0.0.1:25565
            gui=127.0.0.1:25590

            # The folder of the storage. The world is in "world" in there, and what isn't in it yet in "journal".
            storage-folder=storage

            # The land that players can go to, in blocks: x and z of one corner, and of the other.
            # The world has to have all of it already, because the workers don't make new land yet.
            area=-384 -256 383 255

            # around-players: the master makes a region where players are, lets it grow ahead of them, and ends it when nobody
            # is there anymore. fixed: it cuts the whole area into regions, and all of it always runs somewhere.
            # To go back to fixed, turn everything off and delete master.state. That doesn't delete anything you built.
            regions=around-players

            # With fixed regions, how big they are, in blocks (x and z).
            # To change this or the area, turn everything off and delete master.state. That doesn't delete anything you built.
            region-size=192 256
            """;

    static Settings read(Path file) throws IOException, Problem {
        try {
            return of(load(file, DEFAULT));
        } catch (IllegalArgumentException e) {
            throw new Problem("In " + file + ": " + e.getMessage());
        }
    }

    static boolean yes(Properties p, String key) {
        String value = p.getProperty(key).strip();
        if (!value.equals("yes") && !value.equals("no")) throw new IllegalArgumentException(key + " has to be yes or no");
        return value.equals("yes");
    }

    /** Changes these lines and nothing else. Returns false if they were like that already. */
    static boolean change(Path file, String between, Map<String, String> values) throws IOException {
        String old = Files.readString(file);
        String text = old;
        for (var e : values.entrySet()) {
            String line = e.getKey() + between + e.getValue();
            Matcher now = Pattern.compile("(?m)^" + e.getKey() + "\\s*[=:].*$").matcher(text);
            text = now.find() ? now.replaceFirst(Matcher.quoteReplacement(line)) : text + line + "\n";
        }
        if (text.equals(old)) return false;
        Files.writeString(file, text);
        return true;
    }

    /** What's missing in the file is like in the default. */
    static Properties load(Path file, String defaults) throws IOException, Problem {
        Properties p = new Properties();
        p.load(new StringReader(defaults));
        Properties known = (Properties) p.clone();
        try (Reader in = Files.newBufferedReader(file)) {
            p.load(in);
        } catch (IllegalArgumentException e) {
            throw new Problem(file + " can't be read: " + e.getMessage());
        }
        for (String key : p.stringPropertyNames()) if (!known.containsKey(key)) throw new Problem("There's no setting called " + key + " in " + file);
        return p;
    }

    static Settings of(Properties p) {
        Set<String> run = new TreeSet<>(Arrays.asList(p.getProperty("run").strip().split("[ ,]+")));
        if (!PARTS.containsAll(run)) throw new IllegalArgumentException("run can only be master, storage and gateway");
        int[] a = numbers(p, "area", 4);
        int[] size = numbers(p, "region-size", 2);
        String regions = p.getProperty("regions").strip();
        if (!regions.equals("around-players") && !regions.equals("fixed")) throw new IllegalArgumentException("regions has to be around-players or fixed");
        Region area = new Region(Dimension.OVERWORLD, a[0] >> 4, a[1] >> 4, a[2] >> 4, a[3] >> 4);
        if (a[0] % 16 != 0 || a[1] % 16 != 0 || (a[2] + 1) % 16 != 0 || (a[3] + 1) % 16 != 0) {
            throw new IllegalArgumentException("area has to be made of whole chunks. The nearest is " + area.minX() * 16 + " " + area.minZ() * 16 + " "
                    + (area.maxX() * 16 + 15) + " " + (area.maxZ() * 16 + 15));
        }
        int least = LeaseSettings.DEFAULT.smallestSide() * 16;
        if (size[0] % 16 != 0 || size[1] % 16 != 0 || size[0] < least || size[1] < least) {
            throw new IllegalArgumentException("region-size has to be two multiples of 16, and at least " + least);
        }
        return new Settings(run, address(p, "master"), address(p, "storage"), address(p, "players"), address(p, "gui"),
                Path.of(p.getProperty("storage-folder").strip()), area, regions.equals("fixed"), size[0] / 16, size[1] / 16);
    }

    /** A new file, with these values instead of the default ones. */
    static String text(Map<String, String> values) {
        String text = DEFAULT;
        for (var e : values.entrySet()) text = text.replaceFirst("(?m)^" + e.getKey() + "=.*$", Matcher.quoteReplacement(e.getKey() + "=" + e.getValue()));
        return text;
    }

    private static Address address(Properties p, String key) {
        return Address.parse(key, p.getProperty(key).strip());
    }

    private static int[] numbers(Properties p, String key, int count) {
        String[] words = p.getProperty(key).strip().split("[ ,]+");
        try {
            if (words.length == count) return Arrays.stream(words).mapToInt(Integer::parseInt).toArray();
        } catch (NumberFormatException e) {
            // Said below.
        }
        throw new IllegalArgumentException(key + " has to be " + count + " whole numbers");
    }

    /** Those that are always there. */
    List<Region> regions() {
        return fixed ? Master.cut(area, regionX, regionZ) : List.of();
    }

    Path world() {
        return folder.resolve("world");
    }
}
