package dev.crosscurrent.map;

import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import dev.crosscurrent.protocol.Message.LeaseState;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import javax.swing.JPanel;

/** The map: the world from above, a box around every region, and who runs it. */
final class MapView extends JPanel {
    private static final double SMALLEST = 1 / 32.0;
    private static final double BIGGEST = 24;
    private static final long FLASH_MILLIS = 2_500;
    private static final Color BACKGROUND = new Color(0x18191B);
    private static final Color PANEL = new Color(24, 25, 27, 225);
    private static final Color MUTED = new Color(0xB4B8BF);
    private static final Color NOBODY = new Color(0xFF5247);
    private static final int[] WORKERS = {0x4DA3FF, 0xFF9F2E, 0x3DDC84, 0xC77DFF, 0xFFE04A, 0x2ED9D0, 0xFF7AB8, 0xA8D930, 0x9FA8FF, 0xE0A880};

    private final Terrain terrain;
    private final Consumer<String> status;
    private Message.Leases leases;
    private boolean connected;
    private boolean colors = true;
    /** Leases that weren't there a moment ago, and since when. */
    private final Map<Long, Long> fresh = new HashMap<>();
    private final Map<Long, Message.LeaseBox> known = new HashMap<>();
    /** The block in the middle, and how many pixels a block has. */
    private double middleX;
    private double middleZ;
    private double scale = 1;
    private boolean wholeWorld = true;
    private Point mouse;
    private Point dragFrom;

    /** Status gets what's under the mouse. */
    MapView(Terrain terrain, Consumer<String> status) {
        this.terrain = terrain;
        this.status = status;
        setBackground(BACKGROUND);
        setPreferredSize(new Dimension(1100, 760));
        MouseAdapter hand = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                dragFrom = e.getPoint();
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (dragFrom == null) return;
                wholeWorld = false;
                middleX -= (e.getX() - dragFrom.x) / scale;
                middleZ -= (e.getY() - dragFrom.y) / scale;
                dragFrom = e.getPoint();
                moved(e.getPoint());
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                moved(e.getPoint());
            }

            @Override
            public void mouseExited(MouseEvent e) {
                moved(null);
            }

            @Override
            public void mouseWheelMoved(MouseWheelEvent e) {
                zoom(Math.pow(1.12, -e.getPreciseWheelRotation()), e.getPoint());
                moved(e.getPoint());
            }
        };
        addMouseListener(hand);
        addMouseMotionListener(hand);
        addMouseWheelListener(hand);
    }

    // ---- What's shown ----

    void show(Message.Leases now, long time) {
        boolean first = leases == null;
        for (Message.LeaseBox b : now.boxes()) if (known.put(b.lease().version(), b) == null && !first) fresh.put(b.lease().version(), time);
        known.keySet().removeIf(v -> now.boxes().stream().noneMatch(b -> b.lease().version() == v));
        fresh.values().removeIf(since -> time - since > FLASH_MILLIS);
        leases = now;
        connected = true;
        moved(mouse);
    }

    void lostMaster() {
        connected = false;
        repaint();
    }

    void look(Link storage, long now) {
        if (leases != null && getWidth() > 0) terrain.look(storage, leases.area(), view(), leases.players(), now);
    }

    void showColors(boolean on) {
        colors = on;
        repaint();
    }

    void showWholeWorld() {
        wholeWorld = true;
        repaint();
    }

    /** Whatever is at this point stays there. */
    void zoom(double by, Point at) {
        Point2D before = block(at);
        scale = Math.clamp(scale * by, SMALLEST, BIGGEST);
        Point2D after = block(at);
        middleX += before.getX() - after.getX();
        middleZ += before.getY() - after.getY();
        wholeWorld = false;
        repaint();
    }

    private void moved(Point to) {
        mouse = to;
        if (to == null) {
            status.accept(" ");
        } else {
            Point2D at = block(to);
            status.accept(String.format(Locale.ROOT, "x %d, z %d", (int) Math.floor(at.getX()), (int) Math.floor(at.getY())));
        }
        repaint();
    }

    // ---- From pixels to blocks and back ----

    Point2D block(Point p) {
        return new Point2D.Double(middleX + (p.x - getWidth() / 2.0) / scale, middleZ + (p.y - getHeight() / 2.0) / scale);
    }

    private Rectangle view() {
        return new Rectangle2D.Double(middleX - getWidth() / 2.0 / scale, middleZ - getHeight() / 2.0 / scale, getWidth() / scale, getHeight() / scale).getBounds();
    }

    private Rectangle2D pixels(Region r) {
        return new Rectangle2D.Double(getWidth() / 2.0 + (r.minX() * 16.0 - middleX) * scale, getHeight() / 2.0 + (r.minZ() * 16.0 - middleZ) * scale,
                r.sizeX() * 16 * scale, r.sizeZ() * 16 * scale);
    }

    private void fit(Region area) {
        middleX = (area.minX() + area.maxX() + 1) * 8.0;
        middleZ = (area.minZ() + area.maxZ() + 1) * 8.0;
        scale = Math.clamp(Math.min((getWidth() - 40) / (area.sizeX() * 16.0), (getHeight() - 40) / (area.sizeZ() * 16.0)), SMALLEST, BIGGEST);
    }

    // ---- Drawing ----

    @Override
    protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        Graphics2D g = (Graphics2D) graphics.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        if (leases == null) {
            message(g, "Waiting for the master...");
            g.dispose();
            return;
        }
        if (wholeWorld) fit(leases.area());
        AffineTransform normal = g.getTransform();
        g.translate(getWidth() / 2.0, getHeight() / 2.0);
        g.scale(scale, scale);
        g.translate(-middleX, -middleZ);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, scale < 1 ? RenderingHints.VALUE_INTERPOLATION_BILINEAR : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        terrain.paint(g, view());
        g.setTransform(normal);

        Map<String, Color> owners = owners();
        Message.LeaseBox under = under();
        for (Message.LeaseBox b : leases.boxes()) if (b != under) box(g, b, owners, false);
        if (under != null) box(g, under, owners, true); // Last, so its border is on top.
        for (Message.LeaseBox b : leases.boxes()) label(g, b);
        for (Message.Online p : leases.players()) player(g, p);
        list(g, owners);
        if (under != null) details(g, under);
        if (!connected) message(g, "No connection to the master. This is how it was before.");
        else if (leases.boxes().isEmpty() && leases.players().isEmpty()) message(g, "Nobody is playing, so no land has a lease");
        g.dispose();
    }

    private Map<String, Color> owners() {
        List<String> names = new ArrayList<>(leases.owners().stream().map(Message.Owner::worker).toList());
        for (Message.LeaseBox b : leases.boxes()) if (!names.contains(b.lease().worker())) names.add(b.lease().worker());
        names.sort(Comparator.comparingInt(String::length).thenComparing(n -> n));
        Map<String, Color> colors = new TreeMap<>(Comparator.comparingInt(String::length).thenComparing(n -> n));
        for (int i = 0; i < names.size(); i++) {
            // After the ones that are easy to tell apart, each next one is as far from the others as it can be.
            colors.put(names.get(i), i < WORKERS.length ? new Color(WORKERS[i]) : Color.getHSBColor(i * 0.618034f, 0.6f, 1));
        }
        return colors;
    }

    private Message.LeaseBox under() {
        if (mouse == null || leases == null) return null;
        Point2D at = block(mouse);
        int x = (int) Math.floor(at.getX()) >> 4;
        int z = (int) Math.floor(at.getY()) >> 4;
        for (Message.LeaseBox b : leases.boxes()) {
            Region r = b.lease().region();
            if (x >= r.minX() && x <= r.maxX() && z >= r.minZ() && z <= r.maxZ()) return b;
        }
        return null;
    }

    private void box(Graphics2D g, Message.LeaseBox b, Map<String, Color> owners, boolean under) {
        Rectangle2D at = pixels(b.lease().region());
        if (!at.intersects(0, 0, getWidth(), getHeight())) return;
        boolean nobody = b.state() == LeaseState.NOBODY || gone(b);
        Color color = nobody ? NOBODY : owners.get(b.lease().worker());
        Long since = fresh.get(b.lease().version());
        double flash = since == null ? 0 : Math.max(0, 1 - (System.nanoTime() / 1_000_000 - since) / (double) FLASH_MILLIS);
        if (colors || nobody || flash > 0) {
            int strong = (int) ((nobody ? 95 : colors ? under ? 80 : 55 : 0) + flash * 110);
            g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), Math.min(230, strong)));
            g.fill(at);
        }
        // Inside its own land, so the borders of two neighbors are next to each other and not on top.
        float width = under ? 4 : 2.5f;
        Rectangle2D inside = new Rectangle2D.Double(at.getX() + width / 2, at.getY() + width / 2, Math.max(1, at.getWidth() - width), Math.max(1, at.getHeight() - width));
        g.setColor(color);
        g.setStroke(b.state() == LeaseState.RUNS && !gone(b) ? new BasicStroke(width) : new BasicStroke(width, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10, new float[] {9, 6}, 0));
        g.draw(inside);
    }

    private void label(Graphics2D g, Message.LeaseBox b) {
        Rectangle2D at = pixels(b.lease().region()).createIntersection(new Rectangle(0, 0, getWidth(), getHeight()));
        List<String> lines = List.of("Lease " + b.lease().version(), owner(b), work(b));
        Font big = font(Font.BOLD, 17);
        Font small = font(Font.PLAIN, 13);
        int wide = Math.max(g.getFontMetrics(big).stringWidth(lines.get(0)), Math.max(g.getFontMetrics(small).stringWidth(lines.get(1)), g.getFontMetrics(small).stringWidth(lines.get(2))));
        if (at.getWidth() < wide + 24 || at.getHeight() < 84) { // Only what fits.
            Font tiny = font(Font.PLAIN, 11);
            String number = String.valueOf(b.lease().version());
            // The last numbers are the ones that differ. The panel on the left has all of them.
            if (at.getWidth() < g.getFontMetrics(tiny).stringWidth(number) + 12) number = "\u2026" + number.substring(Math.max(0, number.length() - 4));
            String who = b.state() == LeaseState.NOBODY ? "nobody" : b.lease().worker();
            if (at.getWidth() < g.getFontMetrics(tiny).stringWidth(number) + 8 || at.getHeight() < 20) return;
            boolean both = at.getHeight() >= 36 && at.getWidth() >= g.getFontMetrics(tiny).stringWidth(who) + 8;
            text(g, number, tiny, Color.WHITE, at.getCenterX(), at.getCenterY() + (both ? -2 : 4));
            if (both) text(g, who, tiny, Color.WHITE, at.getCenterX(), at.getCenterY() + 12);
            return;
        }
        double y = at.getCenterY() - 14;
        text(g, lines.get(0), big, Color.WHITE, at.getCenterX(), y);
        text(g, lines.get(1), small, Color.WHITE, at.getCenterX(), y + 20);
        text(g, lines.get(2), small, Color.WHITE, at.getCenterX(), y + 38);
    }

    /** The worker is gone, but its lease isn't over yet. Until then, nobody else may have the land. */
    private boolean gone(Message.LeaseBox b) {
        return b.state() != LeaseState.NOBODY && leases.owners().stream().noneMatch(o -> o.online() && o.worker().equals(b.lease().worker()));
    }

    private String owner(Message.LeaseBox b) {
        if (gone(b)) return b.lease().worker() + " is gone";
        return switch (b.state()) {
            case RUNS -> b.lease().worker();
            case LOADING -> b.lease().worker() + " is loading it";
            case CHANGING -> b.lease().worker() + ", changing now";
            case NOBODY -> "nobody, " + b.lease().worker() + " lost it";
        };
    }

    private static String work(Message.LeaseBox b) {
        return String.format(Locale.ROOT, "%.1f ms, %s", b.millis(), players(b.players()));
    }

    private static String players(int count) {
        return count + (count == 1 ? " player" : " players");
    }

    /** Centered, with a dark edge so it can be read on snow too. */
    private static void text(Graphics2D g, String text, Font font, Color color, double x, double y) {
        g.setFont(font);
        float left = (float) (x - g.getFontMetrics().stringWidth(text) / 2.0);
        g.setColor(new Color(0, 0, 0, 170));
        for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) if (dx != 0 || dy != 0) g.drawString(text, left + dx, (float) y + dy);
        g.setColor(color);
        g.drawString(text, left, (float) y);
    }

    private void player(Graphics2D g, Message.Online p) {
        double x = getWidth() / 2.0 + (p.x() + 0.5 - middleX) * scale;
        double y = getHeight() / 2.0 + (p.z() + 0.5 - middleZ) * scale;
        if (x < -50 || y < -50 || x > getWidth() + 50 || y > getHeight() + 50) return;
        int size = 9;
        g.setColor(Color.BLACK);
        g.fillOval((int) Math.round(x) - size / 2 - 2, (int) Math.round(y) - size / 2 - 2, size + 4, size + 4);
        g.setColor(Color.WHITE);
        g.fillOval((int) Math.round(x) - size / 2, (int) Math.round(y) - size / 2, size, size);
        // In a crowd, the names would only cover each other.
        long close = leases.players().stream().filter(o -> Math.abs(o.x() - p.x()) * scale < 60 && Math.abs(o.z() - p.z()) * scale < 14).count();
        if (close <= 2) text(g, p.name(), font(Font.BOLD, 12), Color.WHITE, x, y - 10);
    }

    // ---- The panels ----

    private void list(Graphics2D g, Map<String, Color> owners) {
        Font bold = font(Font.BOLD, 13);
        Font small = font(Font.PLAIN, 12);
        int row = 36;
        int most = Math.max(1, (getHeight() - 60) / row);
        List<Map.Entry<String, Color>> shown = owners.entrySet().stream().limit(owners.size() > most ? most - 1 : most).toList();
        int height = 14 + row * shown.size() + (shown.size() < owners.size() ? 22 : 0);
        int width = 230;
        int x = getWidth() - width - 12;
        int y = 12;
        g.setColor(PANEL);
        g.fillRoundRect(x, y, width, height, 12, 12);
        y += 22;
        for (var e : shown) {
            Message.Owner o = leases.owners().stream().filter(w -> w.worker().equals(e.getKey())).findFirst().orElse(null);
            boolean on = o != null && o.online();
            List<Message.LeaseBox> has = leases.boxes().stream().filter(b -> b.state() != LeaseState.NOBODY && b.lease().worker().equals(e.getKey())).toList();
            g.setColor(on ? e.getValue() : new Color(0x5A5E64));
            g.fillRoundRect(x + 12, y - 10, 12, 12, 4, 4);
            g.setFont(bold);
            g.setColor(on ? Color.WHITE : MUTED);
            g.drawString(e.getKey(), x + 32, y);
            g.setFont(small);
            g.setColor(MUTED);
            g.drawString(on ? String.format(Locale.ROOT, "%d %s, %.1f ms, %.1f TPS", has.size(), has.size() == 1 ? "region" : "regions", o.load(), o.tps()) : "off", x + 32, y + 15);
            y += row;
        }
        if (shown.size() < owners.size()) {
            g.setFont(small);
            g.setColor(MUTED);
            g.drawString("and " + (owners.size() - shown.size()) + " more", x + 32, y - 4);
        }
    }

    private void details(Graphics2D g, Message.LeaseBox b) {
        Lease l = b.lease();
        Region r = l.region();
        List<String> lines = List.of("Lease " + l.version(), owner(b), "overworld." + r.minX() + "." + r.minZ(),
                "Blocks " + r.minX() * 16 + ", " + r.minZ() * 16 + " to " + (r.maxX() * 16 + 15) + ", " + (r.maxZ() * 16 + 15),
                r.sizeX() + " x " + r.sizeZ() + " chunks", work(b));
        Font bold = font(Font.BOLD, 15);
        Font small = font(Font.PLAIN, 13);
        FontMetrics m = g.getFontMetrics(small);
        int width = Math.max(g.getFontMetrics(bold).stringWidth(lines.getFirst()), lines.stream().mapToInt(m::stringWidth).max().orElse(0)) + 28;
        int height = 20 + lines.size() * 19;
        g.setColor(PANEL);
        g.fillRoundRect(12, 12, width, height, 12, 12);
        for (int i = 0; i < lines.size(); i++) {
            g.setFont(i == 0 ? bold : small);
            g.setColor(i < 2 ? Color.WHITE : MUTED);
            g.drawString(lines.get(i), 26, 34 + i * 19);
        }
    }

    private void message(Graphics2D g, String text) {
        Font font = font(Font.BOLD, 15);
        int width = g.getFontMetrics(font).stringWidth(text) + 36;
        int x = (getWidth() - width) / 2;
        int y = getHeight() - 64;
        g.setColor(PANEL);
        g.fillRoundRect(x, y, width, 40, 12, 12);
        text(g, text, font, connected || leases == null ? Color.WHITE : NOBODY, getWidth() / 2.0, y + 25);
    }

    private static Font font(int style, int size) {
        return new Font(Font.SANS_SERIF, style, size);
    }
}
