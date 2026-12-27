package dev.crosscurrent.paper;

import java.io.IOException;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Makes a Paper server into one worker. The start command says which one:
 * -Dcrosscurrent.name=worker-a -Dcrosscurrent.port=25611
 */
public final class WorkerPlugin extends JavaPlugin implements Listener {
    private Worker worker;

    @Override
    public void onEnable() {
        String name = System.getProperty("crosscurrent.name");
        if (name == null) throw new IllegalStateException("Start the server with -Dcrosscurrent.name=<name> -Dcrosscurrent.port=<port>");
        worker = new Worker(this, name, Integer.getInteger("crosscurrent.port"), Integer.getInteger("crosscurrent.storage", 25601), Integer.getInteger("crosscurrent.master", 25600));
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void on(WorldInitEvent e) {
        if (e.getWorld().getEnvironment() != World.Environment.NORMAL || !e.getWorld().getName().equals("world")) return;
        try {
            worker.start(((CraftWorld) e.getWorld()).getHandle());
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
