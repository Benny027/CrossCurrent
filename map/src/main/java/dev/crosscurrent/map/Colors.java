package dev.crosscurrent.map;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** The color that every block has on a map in the game. Blocks without one, like glass and air, can be seen through. */
final class Colors {
    static final int NONE = -1;
    static final int WATER = 0x4040ff;
    private static final Map<String, Integer> BLOCKS = new HashMap<>();

    static {
        // Each line is a color, and the blocks that have it.
        try (BufferedReader in = new BufferedReader(new InputStreamReader(Colors.class.getResourceAsStream("colors.txt"), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                String[] words = line.split(" ");
                for (int i = 1; i < words.length; i++) BLOCKS.put(words[i], Integer.parseInt(words[0], 16));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Colors() {}

    static int of(String block) {
        return BLOCKS.getOrDefault(block.startsWith("minecraft:") ? block.substring(10) : block, NONE);
    }
}
