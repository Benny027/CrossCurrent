package dev.crosscurrent.paper;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Multimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import org.bukkit.Location;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Players: where their data is, and how they move from one worker to the next without noticing. */
final class People {
    /** How far past the border a player gets before moving, so walking along it doesn't switch all the time. */
    private static final int PAST = 3;
    private static final int MOVE_TICKS = 20 * 15;
    /**
     * When land moves, everyone on it has to go to another worker. All at once, each of them would have to wait for all the
     * others. The ones who go later can go on playing here meanwhile.
     */
    private static final int MOST_MOVES = Integer.getInteger("crosscurrent.moves", 8);

    /** Someone who comes over from another worker, or from one that crashed. */
    private record Arrival(CompoundTag tag, boolean last, Message.Spot spot, long tick) {}

    private record Move(String to, long tick) {}

    private final Worker worker;
    private final Land land;
    private final Store store;
    private final ServerLevel level;
    private final MinecraftServer server;

    private final Map<UUID, Arrival> arrivals = new HashMap<>();
    /** From the storage. Empty for someone new. */
    private record Loaded(long turn, Optional<CompoundTag> tag) {}

    /** What was loaded for someone who's joining right now. Paper asks twice. */
    private final Map<UUID, Loaded> joining = new HashMap<>();
    /** They're here already, but their old worker still runs them. */
    private final Set<UUID> waiting = new HashSet<>();
    private final Map<UUID, Move> moving = new HashMap<>();
    private final Set<UUID> gone = new HashSet<>();
    /** Whoever claimed a player last may save it. */
    private final Map<UUID, Long> turns = new HashMap<>();

    private final Map<String, List<Message.Profile>> others = new HashMap<>();
    private Set<UUID> shown = new HashSet<>();
    private boolean listChanged;
    private long tick;

    People(Worker worker, Land land, Store store, ServerLevel level) throws ReflectiveOperationException {
        this.worker = worker;
        this.land = land;
        this.store = store;
        this.level = level;
        this.server = level.getServer();
        PlayerDataStorage files = new Files(server.storageSource);
        Hooks.field(net.minecraft.server.players.PlayerList.class, "playerIo").set(server.getPlayerList(), files);
        Hooks.field(MinecraftServer.class, "playerDataStorage").set(server, files);
    }

    /** Instead of Paper's player files. */
    private final class Files extends PlayerDataStorage {
        Files(LevelStorageSource.LevelStorageAccess access) {
            super(access, server.getFixerUpper());
        }

        @Override
        public Optional<CompoundTag> load(NameAndId who) {
            return People.this.load(who.id());
        }

        @Override
        public void save(Player player) {
            if (player instanceof ServerPlayer p) People.this.save(p);
        }
    }

    boolean isWaiting(ServerPlayer p) {
        return waiting.contains(p.getUUID());
    }

    private List<ServerPlayer> here() {
        return level.players().stream().filter(p -> !waiting.contains(p.getUUID()) && !gone.contains(p.getUUID())).toList();
    }

    List<Message.Online> online() {
        return here().stream().map(p -> new Message.Online(p.getUUID(), p.getGameProfile().name(), p.connection.latency(), p.getBlockX(), p.getBlockZ())).toList();
    }

    /** Whether someone is where nobody runs the land. */
    boolean someoneNeedsLand() {
        for (ServerPlayer p : level.players()) {
            if (waiting.contains(p.getUUID()) || gone.contains(p.getUUID()) || !land.exists(p.getBlockX(), p.getBlockZ())) continue;
            ChunkPos at = new ChunkPos(Dimension.OVERWORLD, p.chunkPosition().x(), p.chunkPosition().z());
            if (land.leaseOf(at) == null && land.ownerOf(at) == null) return true;
        }
        return false;
    }

    // ---- Loading and saving ----

    private Optional<CompoundTag> load(UUID id) {
        Arrival arrival = arrivals.get(id);
        if (arrival != null && arrival.tag() != null) return Optional.of(arrival.tag().copy());
        Loaded l = joining.get(id);
        // Joining with nothing would delete everything the player has.
        if (l == null) throw new IllegalStateException("The data of a player who's joining is missing");
        turns.put(id, l.turn());
        Optional<CompoundTag> tag = l.tag().map(CompoundTag::copy);
        return arrival != null && arrival.spot() != null ? Optional.of(at(tag.orElseGet(CompoundTag::new), arrival.spot())) : tag;
    }

    /** Before someone joins, on a thread of their own, so the server doesn't have to wait for the storage. */
    void prepare(AsyncPlayerPreLoginEvent event) {
        UUID id = event.getUniqueId();
        try {
            CompletableFuture<Boolean> brought = new CompletableFuture<>();
            worker.main(() -> brought.complete(arrivals.containsKey(id) && arrivals.get(id).tag() != null));
            if (brought.get(10, TimeUnit.SECONDS)) return; // Their old worker still runs them, and sent everything.
            // Claimed first, so nobody can save something newer after it was read.
            long turn = ((Message.Claimed) store.ask(new Message.ClaimPlayer(id)).get(5, TimeUnit.SECONDS)).turn();
            Message.PlayerData data = (Message.PlayerData) store.ask(new Message.LoadPlayer(id)).get(5, TimeUnit.SECONDS);
            Loaded l = new Loaded(turn, data.found() ? Optional.of(NbtIo.readCompressed(new ByteArrayInputStream(data.data()), NbtAccounter.unlimitedHeap())) : Optional.empty());
            CompletableFuture<Void> kept = new CompletableFuture<>();
            worker.main(() -> {
                joining.put(id, l);
                kept.complete(null);
            });
            kept.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            worker.log("Couldn't load " + event.getName() + ": " + e);
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Your player data can't be loaded right now. Try again in a moment."));
        }
    }

    private static CompoundTag at(CompoundTag tag, Message.Spot spot) {
        ListTag pos = new ListTag();
        for (double d : new double[] {spot.x(), spot.y(), spot.z()}) pos.add(DoubleTag.valueOf(d));
        ListTag look = new ListTag();
        look.add(FloatTag.valueOf(spot.yaw()));
        look.add(FloatTag.valueOf(spot.pitch()));
        tag.put("Pos", pos);
        tag.put("Rotation", look);
        return tag;
    }

    private static Message.Spot spot(ServerPlayer p) {
        return new Message.Spot(Dimension.OVERWORLD, p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
    }

    private CompoundTag write(ServerPlayer p) {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        p.saveWithoutId(out);
        CompoundTag tag = out.buildResult();
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        return tag;
    }

    private void save(ServerPlayer p) {
        Long turn = turns.get(p.getUUID());
        if (turn == null || waiting.contains(p.getUUID()) || gone.contains(p.getUUID())) return;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            NbtIo.writeCompressed(write(p), bytes);
        } catch (IOException e) {
            throw new IllegalStateException(e); // It only writes to memory.
        }
        store.ask(new Message.SavePlayer(p.getUUID(), turn, spot(p), bytes.toByteArray()));
    }

    /** Everyone once a second, but not all in the same tick. */
    private void saveSome() {
        for (ServerPlayer p : here()) if (Math.floorMod(tick + p.getId(), 20) == 0) save(p);
    }

    void saveEveryone() {
        for (ServerPlayer p : here()) save(p);
    }

    // ---- Moving to another worker ----

    void tickEnd() {
        tick++;
        arrivals.values().removeIf(a -> tick - a.tick() > MOVE_TICKS * 2);
        for (ServerPlayer p : here()) {
            if (p.containerMenu != p.inventoryMenu) closeIfElsewhere(p, null);
            Move m = moving.get(p.getUUID());
            if (m != null && tick - m.tick() > MOVE_TICKS) moving.remove(p.getUUID());
            else if (m == null && p.isAlive()) moveIfAway(p);
        }
        saveSome();
        if (listChanged) showList();
    }

    private void moveIfAway(ServerPlayer p) {
        ChunkPos at = new ChunkPos(Dimension.OVERWORLD, p.chunkPosition().x(), p.chunkPosition().z());
        if (land.leaseOf(at) != null || land.distance(p.getX(), p.getZ(), PAST) < PAST) return;
        String to = land.ownerOf(at);
        Link peer = to == null ? null : worker.peer(to);
        if (peer == null) return; // Nobody runs that land, so the player stays with us, and can only look.
        // Counted for each worker, so one that doesn't answer only holds up those who go there.
        if (moving.values().stream().filter(m -> to.equals(m.to())).count() >= MOST_MOVES) return;
        moving.put(p.getUUID(), new Move(to, tick));
        CompoundTag tag = write(p);
        // These would exist twice until the move is done.
        tag.remove("RootVehicle");
        tag.remove("ender_pearls");
        peer.send(new Message.TakePlayer(p.getUUID(), spot(p), Store.write(tag), false));
        worker.tellGateways(new Message.Move(p.getUUID(), to));
    }

    /** The gateway has joined the new worker for the player. From here on the player is theirs. */
    void moveReady(UUID id) {
        ServerPlayer p = server.getPlayerList().getPlayer(id);
        Move m = moving.remove(id);
        Link peer = m == null || m.to() == null ? null : worker.peer(m.to());
        if (p == null || peer == null || !p.isAlive()) {
            worker.tellGateways(new Message.MoveFailed(id));
            return;
        }
        p.closeContainer(); // What's on the cursor goes back into the inventory.
        peer.send(new Message.TakePlayer(id, spot(p), Store.write(write(p)), true));
        gone.add(id);
        turns.remove(id);
        p.connection.disconnect(net.minecraft.network.chat.Component.literal("Moved to " + m.to()), PlayerKickEvent.Cause.PLUGIN);
    }

    void moveFailed(UUID id) {
        if (moving.containsKey(id)) moving.put(id, new Move(null, tick - MOVE_TICKS + 20)); // Tries again in a second.
    }

    void take(Message.TakePlayer m) {
        CompoundTag tag = Store.read(m.data());
        ServerPlayer p = server.getPlayerList().getPlayer(m.player());
        if (m.last() && p != null && waiting.contains(m.player())) start(p, tag);
        else if (p == null || !m.last()) arrivals.put(m.player(), new Arrival(tag, m.last(), null, tick));
    }

    /** The gateway lost the player's worker, and brings the player here with what was saved last. */
    void recover(Message.RecoverPlayer m) {
        arrivals.put(m.player(), new Arrival(null, false, m.spot(), tick));
    }

    void startWithout(UUID id) {
        ServerPlayer p = server.getPlayerList().getPlayer(id);
        if (p != null && waiting.contains(id)) start(p, null);
    }

    void joined(PlayerJoinEvent event) {
        ServerPlayer p = ((org.bukkit.craftbukkit.entity.CraftPlayer) event.getPlayer()).getHandle();
        UUID id = p.getUUID();
        joining.remove(id);
        listChanged = true;
        p.connection.resetPosition(); // Or Paper thinks that the player just came from 0, 0, 0, until its next tick.
        Arrival a = arrivals.remove(id);
        if (a == null) {
            if (event.joinMessage() != null) tellOthers(event.joinMessage());
            return;
        }
        event.joinMessage(null);
        waiting.add(id);
        p.setPermanentlyInvulnerable(true);
        event.getPlayer().setVisibleByDefault(false);
        if (a.last()) worker.later(1, () -> { if (waiting.contains(id)) start(p, a.tag()); });
    }

    /** From this moment the player runs here. Without a tag, what the player joined with is all there is. */
    private void start(ServerPlayer p, CompoundTag tag) {
        UUID id = p.getUUID();
        waiting.remove(id);
        if (tag != null) {
            ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag);
            p.load(in);
            p.connection.teleport(p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
            p.connection.resetPosition();
            p.loadAndSpawnParentVehicle(in);
            p.getRootVehicle().getSelfAndPassengers().forEach(worker.mobs()::replaces);
            Hooks.notTeleported(p.connection); // Getting into the boat is a teleport too.
            p.loadAndSpawnEnderPearls(in);
        } else {
            p.setPermanentlyInvulnerable(false);
        }
        server.getPlayerList().sendAllPlayerInfo(p);
        server.getPlayerList().sendActivePlayerEffects(p);
        p.connection.send(new ClientboundSetHeldSlotPacket(p.getInventory().getSelectedSlot()));
        p.resetSentInfo();
        p.getBukkitEntity().setVisibleByDefault(true);
        // Everything before this is what the player should see now. The gateway switches exactly here.
        p.connection.send(new ClientboundCustomPayloadPacket(new DiscardedPayload(Identifier.fromNamespaceAndPath("crosscurrent", "go"), new byte[0])));
        p.getBukkitEntity().sendMessage(Component.text("You're on " + worker.name() + " now", net.kyori.adventure.text.format.NamedTextColor.GRAY));
        store.ask(new Message.ClaimPlayer(id)).whenComplete((answer, error) -> worker.main(() -> {
            if (server.getPlayerList().getPlayer(id) != p) return;
            if (answer instanceof Message.Claimed c) {
                turns.put(id, c.turn());
                save(p);
            } else {
                worker.log("Couldn't claim " + p.getGameProfile().name() + ": " + error);
            }
        }));
        listChanged = true;
    }

    void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        boolean quiet = waiting.contains(id) || gone.contains(id);
        if (quiet) event.quitMessage(null);
        else if (event.quitMessage() != null) tellOthers(event.quitMessage());
        listChanged = true;
        worker.later(1, () -> { // Paper saves the player after this event.
            if (server.getPlayerList().getPlayer(id) != null) return;
            waiting.remove(id);
            gone.remove(id);
            moving.remove(id);
            turns.remove(id);
        });
    }

    /** Something that's open can't stay open when its land stops running here. */
    void closeContainers(Predicate<ChunkPos> ending) {
        for (ServerPlayer p : here()) if (p.containerMenu != p.inventoryMenu) closeIfElsewhere(p, ending);
    }

    private void closeIfElsewhere(ServerPlayer p, Predicate<ChunkPos> ending) {
        Location at = p.getBukkitEntity().getOpenInventory().getTopInventory().getLocation();
        if (at == null) return;
        ChunkPos chunk = new ChunkPos(Dimension.OVERWORLD, at.getBlockX() >> 4, at.getBlockZ() >> 4);
        if (ending != null ? ending.test(chunk) : !land.runs(net.minecraft.world.level.ChunkPos.pack(chunk.x(), chunk.z()))) p.closeContainer();
    }

    // ---- Chat and the player list ----

    void tellOthers(Component text) {
        String json = GsonComponentSerializer.gson().serialize(text);
        for (String peer : worker.peers()) if (worker.peer(peer) != null) worker.peer(peer).send(new Message.Say(json));
    }

    void say(Message.Say m) {
        Component text = GsonComponentSerializer.gson().deserialize(m.text());
        for (ServerPlayer p : here()) p.getBukkitEntity().sendMessage(text);
    }

    void peerJoined(String name) {
        worker.peer(name).send(list());
    }

    void peerLeft(String name) {
        if (others.remove(name) != null) listChanged = true;
    }

    void list(String from, Message.PlayerList m) {
        others.put(from, m.players());
        listChanged = true;
    }

    private Message.PlayerList list() {
        return new Message.PlayerList(here().stream().map(p -> new Message.Profile(p.getUUID(), p.getGameProfile().name(),
                p.getGameProfile().properties().values().stream().map(x -> new Message.Property(x.name(), x.value(), x.signature() == null ? "" : x.signature())).toList())).toList());
    }

    private void showList() {
        listChanged = false;
        Message.PlayerList mine = list();
        for (String peer : worker.peers()) if (worker.peer(peer) != null) worker.peer(peer).send(mine);
        Set<UUID> real = new HashSet<>();
        for (ServerPlayer p : here()) real.add(p.getUUID());
        List<ClientboundPlayerInfoUpdatePacket.Entry> entries = new ArrayList<>();
        Set<UUID> now = new HashSet<>();
        for (List<Message.Profile> list : others.values()) {
            for (Message.Profile p : list) {
                if (real.contains(p.id()) || !now.add(p.id())) continue;
                Multimap<String, Property> properties = LinkedHashMultimap.create();
                for (Message.Property x : p.properties()) properties.put(x.name(), new Property(x.name(), x.value(), x.signature().isEmpty() ? null : x.signature()));
                entries.add(new ClientboundPlayerInfoUpdatePacket.Entry(p.id(), new GameProfile(p.id(), p.name(), new PropertyMap(properties)), true, 0,
                        GameType.SURVIVAL, null, true, 0, null));
            }
        }
        shown.removeAll(now);
        shown.removeAll(real);
        for (UUID w : waiting) shown.remove(w);
        List<UUID> left = List.copyOf(shown);
        shown = now;
        for (ServerPlayer p : level.players()) {
            if (!left.isEmpty()) p.connection.send(new ClientboundPlayerInfoRemovePacket(left));
            if (!entries.isEmpty()) p.connection.send(new ClientboundPlayerInfoUpdatePacket(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
                    ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED), entries));
        }
    }
}
