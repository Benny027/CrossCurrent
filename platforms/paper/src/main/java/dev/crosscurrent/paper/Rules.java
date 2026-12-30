package dev.crosscurrent.paper;

import com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent;
import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.List;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;

/** What may happen where. Land undoes every change that isn't allowed, but it's nicer if it never starts. */
final class Rules implements Listener {
    private final Worker worker;
    private final Land land;

    Rules(Worker worker, Land land) {
        this.worker = worker;
        this.land = land;
    }

    private boolean runs(Location at) {
        return land.runs(net.minecraft.world.level.ChunkPos.pack(at.getBlockX() >> 4, at.getBlockZ() >> 4));
    }

    private boolean runs(Block block) {
        return land.runs(net.minecraft.world.level.ChunkPos.pack(block.getX() >> 4, block.getZ() >> 4));
    }

    /** Someone else runs it, and is there to be asked. */
    private boolean canAsk(Block block) {
        LandChunk c = land.chunk(net.minecraft.world.level.ChunkPos.pack(block.getX() >> 4, block.getZ() >> 4));
        return c != null && !c.running && c.synced && c.owner != null && worker.peer(c.owner) != null;
    }

    private boolean mayChange(Block block) {
        return runs(block) || canAsk(block);
    }

    private static net.minecraft.world.entity.Entity handle(Entity entity) {
        return ((CraftEntity) entity).getHandle();
    }

    /** It really is here, and not only shown here. */
    private boolean isOurs(Entity entity) {
        if (worker.mobs().isPuppet(handle(entity))) return false;
        return entity instanceof Player || runs(entity.getLocation());
    }

    private static void tell(Player player, String text) {
        player.sendActionBar(Component.text(text));
    }

    // ---- Paper's own clockwork ----

    @EventHandler
    void on(ServerTickStartEvent e) {
        worker.tickStart();
    }

    @EventHandler
    void on(ServerTickEndEvent e) {
        worker.tickEnd();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(ChunkLoadEvent e) {
        if (worker.isLevel(e.getWorld())) land.loaded((net.minecraft.world.level.chunk.LevelChunk) ((CraftChunk) e.getChunk()).getHandle(net.minecraft.world.level.chunk.status.ChunkStatus.FULL));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void on(ChunkUnloadEvent e) {
        if (worker.isLevel(e.getWorld())) land.unloaded((net.minecraft.world.level.chunk.LevelChunk) ((CraftChunk) e.getChunk()).getHandle(net.minecraft.world.level.chunk.status.ChunkStatus.FULL));
    }

    // ---- Blocks ----

    private void check(Cancellable e, Player player, Block block, boolean special) {
        if (runs(block)) return;
        if (!canAsk(block)) {
            e.setCancelled(true);
            tell(player, "Nobody runs this land right now");
        } else if (special) {
            e.setCancelled(true);
            tell(player, "Step across the border to do that");
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockBreakEvent e) {
        check(e, e.getPlayer(), e.getBlock(), e.getBlock().getState(false) instanceof TileState);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockPlaceEvent e) {
        check(e, e.getPlayer(), e.getBlock(), e.getBlock().getState(false) instanceof TileState);
        if (e instanceof BlockMultiPlaceEvent multi) for (BlockState s : multi.getReplacedBlockStates()) check(e, e.getPlayer(), s.getBlock(), false);
    }

    @SuppressWarnings("deprecation") // isInteractable: it can be wrong for a few blocks, but nothing replaces it.
    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerInteractEvent e) {
        Block block = e.getClickedBlock();
        if (block == null || runs(block)) return;
        if (e.getAction() == Action.PHYSICAL || !canAsk(block)) {
            e.setUseInteractedBlock(Event.Result.DENY);
            e.setUseItemInHand(Event.Result.DENY);
            if (e.getAction() == Action.RIGHT_CLICK_BLOCK) tell(e.getPlayer(), "Nobody runs this land right now");
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || !block.getType().isInteractable()) return;
        if (Tag.DOORS.isTagged(block.getType()) || Tag.TRAPDOORS.isTagged(block.getType()) || Tag.FENCE_GATES.isTagged(block.getType())) return;
        e.setUseInteractedBlock(Event.Result.DENY);
        if (e.getItem() == null) tell(e.getPlayer(), "Step across the border to use that");
    }

    private void bucket(PlayerBucketEvent e) {
        check(e, e.getPlayer(), e.getBlock(), false);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerBucketEmptyEvent e) {
        bucket(e);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerBucketFillEvent e) {
        bucket(e);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(SignChangeEvent e) {
        if (!runs(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockFromToEvent e) {
        if (!mayChange(e.getToBlock())) e.setCancelled(true);
    }

    /** A moving block is half here and half there for a moment, and that can't be split between two workers. */
    private boolean stays(List<Block> blocks, Block piston, org.bukkit.block.BlockFace way) {
        return runs(piston.getRelative(way)) && blocks.stream().allMatch(b -> runs(b) && runs(b.getRelative(way)));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockPistonExtendEvent e) {
        if (!stays(e.getBlocks(), e.getBlock(), e.getDirection())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockPistonRetractEvent e) {
        if (!stays(e.getBlocks(), e.getBlock(), e.getDirection())) e.setCancelled(true);
    }

    private void explode(List<Block> blocks) {
        blocks.removeIf(b -> !runs(b) && (!canAsk(b) || b.getState(false) instanceof TileState));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(EntityExplodeEvent e) {
        explode(e.blockList());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(BlockExplodeEvent e) {
        explode(e.blockList());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(InventoryMoveItemEvent e) {
        Location from = e.getSource().getLocation();
        Location to = e.getDestination().getLocation();
        if (from != null && !runs(from) || to != null && !runs(to)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(InventoryOpenEvent e) {
        Location at = e.getInventory().getLocation();
        if (at != null && !runs(at)) e.setCancelled(true);
    }

    // ---- Mobs, items and players ----

    @EventHandler(priority = EventPriority.LOWEST)
    void on(InventoryPickupItemEvent e) {
        if (!isOurs(e.getItem())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(EntityPickupItemEvent e) {
        if (!isOurs(e.getItem()) || isWaiting(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerPickupExperienceEvent e) {
        if (!isOurs(e.getExperienceOrb()) || isWaiting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerPickupArrowEvent e) {
        if (!isOurs(e.getArrow()) || isWaiting(e.getPlayer())) e.setCancelled(true);
    }

    private boolean isWaiting(Entity entity) {
        return entity instanceof Player p && worker.people().isWaiting((net.minecraft.server.level.ServerPlayer) handle(p));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(EntityDamageEvent e) {
        if (isWaiting(e.getEntity())) e.setCancelled(true);
        if (isOurs(e.getEntity())) return;
        e.setCancelled(true);
        if (!(e instanceof EntityDamageByEntityEvent by)) return;
        Entity attacker = by.getDamager() instanceof Projectile p && p.getShooter() instanceof Entity shooter ? shooter : by.getDamager();
        if (!isOurs(by.getDamager()) || !worker.mobs().isPuppet(handle(e.getEntity()))) return;
        worker.mobs().hit(handle(e.getEntity()), handle(attacker), e.getDamage());
        if (by.getDamager() instanceof Projectile p) p.remove();
    }

    private void entity(Cancellable e, Entity entity) {
        if (!isOurs(entity)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerInteractEntityEvent e) {
        entity(e, e.getRightClicked());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerInteractAtEntityEvent e) {
        entity(e, e.getRightClicked());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerArmorStandManipulateEvent e) {
        entity(e, e.getRightClicked());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(HangingBreakEvent e) {
        entity(e, e.getEntity());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(VehicleDamageEvent e) {
        entity(e, e.getVehicle());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(VehicleEnterEvent e) {
        if (e.getEntered() instanceof Player) entity(e, e.getVehicle());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(EntityTargetEvent e) {
        if (isWaiting(e.getTarget())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(CreatureSpawnEvent e) {
        if (e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL && !runs(e.getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerMoveEvent e) {
        if (e instanceof PlayerTeleportEvent || !e.hasChangedBlock()) return;
        if (!land.exists(e.getTo().getBlockX(), e.getTo().getBlockZ())) {
            e.setCancelled(true);
            tell(e.getPlayer(), "This is the end of the world for now");
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerTeleportEvent e) {
        if (!land.exists(e.getTo().getBlockX(), e.getTo().getBlockZ())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(PlayerPortalEvent e) {
        e.setCancelled(true);
        tell(e.getPlayer(), "Other dimensions aren't part of this test");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    void on(EntityPortalEvent e) {
        e.setCancelled(true);
    }

    // ---- What everyone should hear ----

    @EventHandler(priority = EventPriority.HIGHEST)
    void on(org.bukkit.event.player.AsyncPlayerPreLoginEvent e) {
        if (e.getLoginResult() == org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED) worker.people().prepare(e);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    void on(PlayerJoinEvent e) {
        worker.people().joined(e);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    void on(PlayerQuitEvent e) {
        worker.people().quit(e);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void on(AsyncChatEvent e) {
        Component text = e.renderer().render(e.getPlayer(), e.getPlayer().displayName(), e.message(), Audience.empty());
        worker.main(() -> worker.people().tellOthers(text));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void on(PlayerDeathEvent e) {
        if (e.deathMessage() != null) worker.people().tellOthers(e.deathMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void on(PlayerAdvancementDoneEvent e) {
        if (e.message() != null) worker.people().tellOthers(e.message());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void on(org.bukkit.event.world.TimeSkipEvent e) {
        if (worker.isLevel(e.getWorld())) worker.later(1, worker::tellTime);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void on(org.bukkit.event.weather.WeatherChangeEvent e) {
        if (worker.isLevel(e.getWorld())) worker.later(1, worker::tellTime);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void on(org.bukkit.event.weather.ThunderChangeEvent e) {
        if (worker.isLevel(e.getWorld())) worker.later(1, worker::tellTime);
    }
}
