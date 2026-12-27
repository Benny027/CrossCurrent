package dev.crosscurrent.paper;

import java.io.IOException;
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
        worker = new Worker(this, WorkerSettings.read(getDataPath()));
        getServer().getPluginManager().registerEvents(this, this);
        // If crosscurrent.jar started this server and is gone now, nobody could turn it off anymore.
        Long launcher = Long.getLong("crosscurrent.launcher");
        if (launcher != null) ProcessHandle.of(launcher).ifPresentOrElse(p -> p.onExit().thenRun(Bukkit::shutdown), Bukkit::shutdown);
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
