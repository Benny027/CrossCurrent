package dev.crosscurrent.journal;

import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Message.PlayerData;
import dev.crosscurrent.protocol.Message.Spot;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Player data, in the same files as a normal Paper server. A small file next to each one says where the player is,
 * so the gateway knows which worker to use without reading Minecraft's format.
 */
final class Players {
    private static final Spot UNKNOWN = new Spot(Dimension.OVERWORLD, 0, 0, 0, 0, 0);

    private final Path data;
    private final Path spots;
    private final Map<UUID, Long> turns = new HashMap<>();

    Players(Path world, Path journal) throws IOException {
        data = Files.createDirectories(world.resolve("playerdata"));
        spots = Files.createDirectories(journal.resolve("spots"));
    }

    synchronized PlayerData load(UUID player) throws IOException {
        try {
            return new PlayerData(true, spot(player), Files.readAllBytes(data.resolve(player + ".dat")));
        } catch (NoSuchFileException e) {
            return new PlayerData(false, UNKNOWN, new byte[0]);
        }
    }

    private Spot spot(UUID player) throws IOException {
        try {
            String[] parts = Files.readString(spots.resolve(player.toString())).strip().split(" ");
            return new Spot(new Dimension(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                    Float.parseFloat(parts[4]), Float.parseFloat(parts[5]));
        } catch (NoSuchFileException | IndexOutOfBoundsException | NumberFormatException e) {
            return UNKNOWN; // From an older world. The worker finds out, and moves the player if it has to.
        }
    }

    /** From now on only this turn may save the player. Based on the clock, so it's higher than before a restart too. */
    synchronized long claim(UUID player) {
        long turn = Math.max(System.currentTimeMillis(), turns.getOrDefault(player, 0L) + 1);
        turns.put(player, turn);
        return turn;
    }

    /** False if another worker has claimed the player since. */
    synchronized boolean save(UUID player, long turn, Spot s, byte[] bytes) throws IOException {
        if (turn < turns.getOrDefault(player, 0L)) return false;
        turns.put(player, turn);
        Disk.replace(data.resolve(player + ".dat"), ByteBuffer.wrap(bytes));
        String spot = s.dimension().id() + " " + s.x() + " " + s.y() + " " + s.z() + " " + s.yaw() + " " + s.pitch();
        Disk.replace(spots.resolve(player.toString()), ByteBuffer.wrap(spot.getBytes(StandardCharsets.UTF_8)));
        return true;
    }
}
