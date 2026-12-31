package dev.crosscurrent.map;

import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.secure.Address;
import dev.crosscurrent.secure.ClusterKey;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** A window with a map of who runs which land. It only looks, and can't change anything. */
public final class LeaseMap {
    private static final int ASK_MILLIS = 500;
    /** What it calls itself to the other machines. */
    private static final String ROLE = "map";

    private volatile Link master;
    private volatile Link storage;
    /** What has to happen on Swing's thread. */
    private final MapView view;
    private boolean asking;

    private LeaseMap(Address masterAt, Address storageAt, ClusterKey key, MapView view) {
        this.view = view;
        Link.Handler quiet = (link, message) -> {};
        Links.keepConnected(masterAt, key, () -> Links.me(ROLE, "leasemap"), quiet, link -> master = link, () -> true);
        Links.keepConnected(storageAt, key, () -> Links.me(ROLE, "leasemap"), quiet, link -> storage = link, () -> true);
        new Timer(ASK_MILLIS, e -> ask()).start();
        new Timer(Terrain.LOOK_MILLIS, e -> view.look(storage, now())).start();
    }

    static long now() {
        return System.nanoTime() / 1_000_000;
    }

    private void ask() {
        Link link = master;
        if (link == null || !link.isOpen()) {
            view.lostMaster();
            return;
        }
        if (asking) return;
        asking = true;
        link.ask(new Message.AskLeases()).whenComplete((answer, error) -> SwingUtilities.invokeLater(() -> {
            asking = false;
            if (answer instanceof Message.Leases l) view.show(l, now());
            else view.lostMaster();
        }));
    }

    /** Where the master and the storage are, and the file with the cluster key. */
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("Type leasemap where CrossCurrent runs, and it opens this");
            System.exit(1);
        }
        System.setProperty("apple.awt.application.name", "CrossCurrent Lease Map");
        System.setProperty("apple.awt.application.appearance", "NSAppearanceNameDarkAqua");
        Address master = Address.parse("master", args[0]);
        Address storage = Address.parse("storage", args[1]);
        ClusterKey key = ClusterKey.read(Path.of(args[2]));
        SwingUtilities.invokeLater(() -> open(master, storage, key));
    }

    private static void open(Address master, Address storage, ClusterKey key) {
        Color background = new Color(0x232528);
        JLabel where = new JLabel(" ");
        where.setForeground(Color.WHITE);
        MapView[] view = new MapView[1];
        Terrain terrain = new Terrain(SwingUtilities::invokeLater, () -> view[0].repaint());
        view[0] = new MapView(terrain, where::setText);

        JButton all = new JButton("Whole world");
        all.addActionListener(e -> view[0].showWholeWorld());
        JCheckBox colors = new JCheckBox("Color the regions", true);
        colors.setForeground(Color.WHITE);
        colors.setOpaque(false);
        colors.addActionListener(e -> view[0].showColors(colors.isSelected()));
        JLabel help = new JLabel("Drag to move, scroll to zoom");
        help.setForeground(new Color(0xB4B8BF));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 6));
        left.setOpaque(false);
        left.add(all);
        left.add(colors);
        left.add(help);
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBackground(background);
        bar.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 16));
        bar.add(left, BorderLayout.WEST);
        bar.add(where, BorderLayout.EAST);

        JFrame window = new JFrame("CrossCurrent Lease Map");
        window.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        window.add(view[0], BorderLayout.CENTER);
        window.add(bar, BorderLayout.SOUTH);
        window.pack();
        window.setLocationByPlatform(true);
        window.setVisible(true);
        new LeaseMap(master, storage, key, view[0]);
    }
}
