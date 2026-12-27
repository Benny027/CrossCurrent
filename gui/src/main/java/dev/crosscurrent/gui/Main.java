package dev.crosscurrent.gui;

import dev.crosscurrent.link.Startup;
import dev.crosscurrent.link.Wire;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.io.IOException;
import java.io.Reader;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import javax.swing.JOptionPane;

/** Starts the CrossCurrent master GUI. */
public final class Main {
    private static final String SETTINGS = "gui.properties";

    private Main() {}

    public static void main(String[] args) {
        // macOS only (ignored elsewhere): menu at the top of the screen, and the app's name.
        System.setProperty("apple.laf.useScreenMenuBar", "true");
        System.setProperty("apple.awt.application.name", "CrossCurrent");
        System.setProperty("apple.awt.application.appearance", "system");
        // Smooth text on Linux desktops that don't ask for it. Windows and macOS already do.
        if (System.getProperty("os.name").startsWith("Linux")) System.setProperty("awt.useSystemAAFontSettings", "on");

        Startup.open("CrossCurrent Master", () -> {
            Theme.load();
            NetworkSource source;
            try {
                source = source(folder());
            } catch (IOException | IllegalArgumentException e) {
                JOptionPane.showMessageDialog(null, e.getMessage(), "CrossCurrent Master", JOptionPane.ERROR_MESSAGE);
                System.exit(1);
                return;
            }
            source.start();
            new MainWindow(source).setVisible(true);
        });
    }

    /** With a cluster key next to it, it shows that cluster. Without one, it looks for the simulator on this computer. */
    static NetworkSource source(Path folder) throws IOException {
        Path key = folder.resolve(ClusterKey.FILE);
        Address address = new Address("127.0.0.1", Wire.PORT);
        if (!Files.exists(key)) return new NetworkSource(address, null);
        Path file = folder.resolve(SETTINGS);
        if (Files.exists(file)) {
            Properties p = new Properties();
            try (Reader in = Files.newBufferedReader(file)) {
                p.load(in);
            }
            address = Address.parse("In " + file + ": master", p.getProperty("master", address.toString()));
        }
        return new NetworkSource(address, ClusterKey.read(key));
    }

    /** Where this program is. Double-clicking doesn't always start it in its own folder. */
    private static Path folder() {
        try {
            Path here = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(here) ? here.getParent() : Path.of("");
        } catch (URISyntaxException e) {
            return Path.of("");
        }
    }
}
