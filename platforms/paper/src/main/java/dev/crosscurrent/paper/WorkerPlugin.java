package dev.crosscurrent.paper;

import dev.crosscurrent.protocol.Links;
import dev.crosscurrent.secure.ClusterKey;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import java.awt.EventQueue;
import java.awt.Frame;
import java.io.IOException;
import java.io.UncheckedIOException;
import net.kyori.adventure.key.Key;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Makes a Paper server into one worker. WorkerSetup ran before this, so the settings are filled in and right. */
public final class WorkerPlugin extends JavaPlugin implements Listener {
    private Worker worker;

    @Override
    public void onEnable() {
        WorkerSettings settings = WorkerSettings.read(getDataPath());
        ClusterKey key;
        try {
            key = ClusterKey.read(WorkerSetup.KEY);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // It was fine a moment ago.
        }
        Links.log = getLogger()::warning;
        worker = new Worker(this, settings, key);
        // Before Paper opens its port, so nobody can ever talk to it without the key.
        ChannelInitializeListenerHolder.addListener(Key.key("crosscurrent", "secure"), new SecurePlayers(key, getLogger())::protect);
        getServer().getPluginManager().registerEvents(this, this);
        // If crosscurrent.jar started this server and is gone now, nobody could turn it off anymore.
        Long launcher = Long.getLong("crosscurrent.launcher");
        if (launcher != null) ProcessHandle.of(launcher).ifPresentOrElse(p -> p.onExit().thenRun(Bukkit::shutdown), Bukkit::shutdown);
        // Paper calls every window "Minecraft server", so nobody could tell them apart.
        if (Boolean.getBoolean("crosscurrent.window")) {
            EventQueue.invokeLater(() -> {
                for (Frame window : Frame.getFrames()) window.setTitle("CrossCurrent " + settings.name());
            });
        }
    }

    @EventHandler
    public void on(WorldInitEvent e) {
        ServerLevel level = ((CraftWorld) e.getWorld()).getHandle();
        if (level.dimension() != Level.OVERWORLD) return;
        try {
            worker.start(level);
        } catch (IOException | ReflectiveOperationException | InterruptedException | RuntimeException ex) {
            // Going on would mean a server with its own world, and that's worse than none.
            getLogger().log(java.util.logging.Level.SEVERE, "This worker can't start", ex);
            Runtime.getRuntime().halt(1);
        }
    }

    @EventHandler
    public void on(ServerLoadEvent e) throws IOException {
        if (e.getType() == ServerLoadEvent.LoadType.STARTUP) worker.join();
    }

    @Override
    public void onDisable() {
        if (worker != null) worker.close();
    }
}
