package dev.crosscurrent.program;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import javax.swing.BorderFactory;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;

/**
 * For when someone double-clicks the jar, so there's no terminal. It shows what the program says, and gives it what's
 * typed. The rest of the program doesn't notice the difference.
 */
final class Window {
    private static final int MOST_TEXT = 200_000;
    private static final Color BACKGROUND = new Color(0x15181E);
    private static final Color TEXT = new Color(0xE6E9EF);
    private static final Color QUIET = new Color(0x9AA3B2);
    private static final Font FONT = new Font(Font.MONOSPACED, Font.PLAIN, 13);

    private final JTextArea said = new JTextArea();
    private final JTextField typed = new JTextField();
    private final PipedOutputStream typing = new PipedOutputStream();

    private Window() throws IOException {
        System.setIn(new PipedInputStream(typing, 1 << 16));
        PrintStream out = new PrintStream(new Shown(), true, StandardCharsets.UTF_8);
        System.setOut(out);
        System.setErr(out);
    }

    /** From now on System.out goes to a window, and System.in comes from there. */
    static void open(String title) throws Exception {
        System.setProperty("apple.awt.application.name", "CrossCurrent");
        Window window = new Window();
        SwingUtilities.invokeAndWait(() -> {
            JFrame frame = new JFrame(title);
            frame.setContentPane(window.content());
            frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            frame.addWindowListener(new WindowAdapter() {
                @Override
                public void windowOpened(WindowEvent e) {
                    window.typed.requestFocusInWindow();
                }

                @Override
                public void windowClosing(WindowEvent e) {
                    // It stays open until everything is off, so nobody turns the computer off too early.
                    Thread.ofPlatform().start(() -> System.exit(0));
                }
            });
            frame.pack();
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
        });
    }

    JPanel content() {
        said.setEditable(false);
        said.setLineWrap(true);
        said.setWrapStyleWord(true);
        said.setFont(FONT);
        said.setBackground(BACKGROUND);
        said.setForeground(TEXT);
        said.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        said.getAccessibleContext().setAccessibleName("What CrossCurrent says");
        JScrollPane scroll = new JScrollPane(said);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setPreferredSize(new Dimension(860, 480));

        JLabel prompt = new JLabel("Type here:");
        prompt.setForeground(QUIET);
        prompt.setLabelFor(typed);
        typed.setFont(FONT);
        typed.setBackground(BACKGROUND);
        typed.setForeground(TEXT);
        typed.setCaretColor(TEXT);
        typed.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(QUIET), BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        typed.addActionListener(e -> send());
        JPanel bottom = new JPanel(new BorderLayout(10, 0));
        bottom.setBackground(BACKGROUND);
        bottom.setBorder(BorderFactory.createEmptyBorder(8, 12, 12, 12));
        bottom.add(prompt, BorderLayout.WEST);
        bottom.add(typed, BorderLayout.CENTER);

        JPanel all = new JPanel(new BorderLayout());
        all.add(scroll, BorderLayout.CENTER);
        all.add(bottom, BorderLayout.SOUTH);
        return all;
    }

    private void send() {
        String line = typed.getText() + "\n";
        typed.setText("");
        show("> " + line);
        try {
            typing.write(line.getBytes(StandardCharsets.UTF_8));
            typing.flush();
        } catch (IOException e) {
            show("Nobody is listening to that anymore\n");
        }
    }

    private void show(String text) {
        SwingUtilities.invokeLater(() -> {
            said.append(text);
            int tooMuch = said.getDocument().getLength() - MOST_TEXT;
            if (tooMuch > 0) said.replaceRange("", 0, tooMuch);
            said.setCaretPosition(said.getDocument().getLength());
        });
    }

    /** PrintStream gives it whole pieces of text, so a letter is never cut in half. */
    private final class Shown extends OutputStream {
        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int from, int length) {
            show(new String(bytes, from, length, StandardCharsets.UTF_8));
        }
    }
}
