package dev.crosscurrent.paper;

import dev.crosscurrent.protocol.Address;
import java.nio.file.Path;
import org.bukkit.configuration.file.YamlConfiguration;

/** What's in config.yml. */
record WorkerSettings(String name, String secret, Address address, Address players, Address master, Address storage) {
    static final String FILE = "config.yml";

    /** Null if nobody has filled it in yet. */
    static WorkerSettings read(Path folder) {
        YamlConfiguration c = YamlConfiguration.loadConfiguration(folder.resolve(FILE).toFile());
        String name = c.getString("name", "").strip();
        String secret = c.getString("secret", "").strip();
        if (name.isEmpty() && secret.isEmpty()) return null;
        if (!name.matches("[a-z0-9-]+")) throw new IllegalArgumentException("name can only have small letters, numbers and dashes, like worker-a");
        if (secret.length() < 32) throw new IllegalArgumentException("secret has to be the whole text from forwarding.txt");
        return new WorkerSettings(name, secret, address(c, "address"), address(c, "players"), address(c, "master"), address(c, "storage"));
    }

    private static Address address(YamlConfiguration c, String key) {
        return Address.parse(key, c.getString(key, ""));
    }
}
