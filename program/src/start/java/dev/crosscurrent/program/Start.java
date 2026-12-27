package dev.crosscurrent.program;

import java.awt.GraphicsEnvironment;
import javax.swing.JOptionPane;

/** Says what's wrong if Java is too old. This is the only class that an old Java can read, so it's made for Java 8. */
public final class Start {
    private static final int NEEDED = 21;

    private Start() {}

    public static void main(String[] args) throws Exception {
        String version = System.getProperty("java.specification.version"); // 1.8, and later 9, 10, ...
        if (Integer.parseInt(version.startsWith("1.") ? version.substring(2) : version) >= NEEDED) {
            Class.forName("dev.crosscurrent.program.Main").getMethod("main", String[].class).invoke(null, (Object) args);
            return;
        }
        String text = "CrossCurrent needs Java " + NEEDED + ", but this is Java " + version + ".\n"
                + "Get it from https://adoptium.net/temurin/releases/?version=" + NEEDED + " and try again.";
        System.out.println(text);
        if (args.length == 0 && System.console() == null && !GraphicsEnvironment.isHeadless()) JOptionPane.showMessageDialog(null, text);
        System.exit(1);
    }
}
