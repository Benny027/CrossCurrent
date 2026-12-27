package dev.crosscurrent.secure;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Who wasn't let in. Someone who keeps trying is only mentioned once in a while. */
public final class Refusals {
    private static final long AGAIN_NANOS = 60_000_000_000L;
    private static final int MOST = 100;

    private final Consumer<String> log;
    private final Map<String, Long> said = new HashMap<>();

    public Refusals(Consumer<String> log) {
        this.log = log;
    }

    /** Why is null for someone who just hung up, because Java doesn't say anything then. */
    public synchronized void add(String host, String why) {
        String text = "Refused a connection: " + host + " " + (why == null ? "hung up" : why);
        long now = System.nanoTime();
        said.values().removeIf(at -> now - at > AGAIN_NANOS);
        if (said.size() >= MOST || said.putIfAbsent(text, now) != null) return;
        log.accept(text);
    }
}
