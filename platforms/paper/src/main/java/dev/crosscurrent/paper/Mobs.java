package dev.crosscurrent.paper;

import com.mojang.authlib.GameProfile;
import com.mojang.datafixers.util.Pair;
import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.bukkit.event.entity.CreatureSpawnEvent;

/**
 * Mobs, items and other entities. Each one runs on exactly one worker. Workers that can see it get a puppet: a real
 * entity with the same number that never does anything by itself, and only follows what its worker says.
 */
final class Mobs {
    private static final byte ADD = 0;
    private static final byte UPDATE = 1;
    private static final byte REMOVE = 2;

    private static final int MOVED = 1;
    private static final int DATA = 2;
    private static final int EQUIPMENT = 4;
    private static final int VEHICLE = 8;
    private static final int SWING = 16;
    private static final int HURT = 32;

    /** Data numbers up to here mean the same for a player and for the mannequin that stands in for one. */
    private static final int LAST_AVATAR_DATA = 16;
    private static final String NUMBER = "crosscurrent_id";
    private static final EquipmentSlot[] SLOTS = EquipmentSlot.values();

    /** What a neighbor already knows about one of our entities. */
    private static final class Sent {
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        float head;
        Vec3 speed = Vec3.ZERO;
        boolean ground;
        final Map<Integer, Object> data = new HashMap<>();
        final ItemStack[] equipment = new ItemStack[SLOTS.length];
        int vehicle = -1;
        LivingEntity.SwingDescription swing;
        int hurt;
        long tick;
    }

    private static final class Puppet {
        final int id;
        final String from;
        CompoundTag tag;
        GameProfile profile;
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        float head;
        Vec3 speed = Vec3.ZERO;
        boolean ground;
        final Map<Integer, SynchedEntityData.DataValue<?>> data = new HashMap<>();
        final Map<EquipmentSlot, ItemStack> equipment = new HashMap<>();
        int vehicle = -1;
        Entity entity;

        Puppet(int id, String from) {
            this.id = id;
            this.from = from;
        }
    }

    private final Worker worker;
    private final Land land;
    private final ServerLevel level;
    private final Map<String, Map<Integer, Sent>> sent = new HashMap<>();
    private final Int2ObjectOpenHashMap<Puppet> puppets = new Int2ObjectOpenHashMap<>();
    private final ReferenceOpenHashSet<Entity> puppetEntities = new ReferenceOpenHashSet<>();
    private final Set<UUID> leaving = new HashSet<>();
    private long tick;

    Mobs(Worker worker, Land land, ServerLevel level) {
        this.worker = worker;
        this.land = land;
        this.level = level;
    }

    boolean isPuppet(Entity entity) {
        return puppetEntities.contains(entity);
    }

    private static ChunkPos chunk(double x, double z) {
        return new ChunkPos(Dimension.OVERWORLD, (int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
    }

    private static long key(double x, double z) {
        return net.minecraft.world.level.ChunkPos.pack((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
    }

    // ---- Saving and loading ----

    /** This worker's own entities, without players. */
    Map<Long, List<Entity>> byChunk() {
        Map<Long, List<Entity>> all = new HashMap<>();
        for (Entity e : level.getAllEntities()) {
            if (e instanceof ServerPlayer || e.isRemoved() || isPuppet(e)) continue;
            all.computeIfAbsent(e.chunkPosition().pack(), k -> new ArrayList<>()).add(e);
        }
        return all;
    }

    CompoundTag save(LandChunk c, List<Entity> entities) {
        ListTag list = new ListTag();
        for (Entity e : entities) {
            if (!e.shouldBeSaved()) continue;
            CompoundTag tag = write(e);
            if (tag != null) list.add(tag);
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        tag.putIntArray("Position", new int[] {c.pos.x(), c.pos.z()});
        tag.put("Entities", list);
        return tag;
    }

    /** With everything that rides on it. Null for things that Minecraft never saves, like lightning. */
    private CompoundTag write(Entity e) {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        return e.save(out) ? out.buildResult() : null;
    }

    void load(LandChunk c, CompoundTag tag) {
        for (CompoundTag one : tag.getListOrEmpty("Entities").compoundStream().toList()) add(one, 0);
    }

    private void add(CompoundTag tag, int number) {
        Entity e = EntityType.loadEntityRecursive(tag, level, new EntitySpawnRequest(EntitySpawnReason.LOAD, false), EntityProcessor.NOP);
        if (e == null) return;
        Entity same = level.getEntity(e.getUUID());
        if (same != null && !same.isRemoved()) return; // It crossed the border and came back in the meantime.
        if (number != 0 && level.getEntity(number) == null) e.setId(number);
        level.tryAddFreshEntityWithPassengers(e, CreatureSpawnEvent.SpawnReason.DEFAULT);
    }

    /** After these chunks were saved for the last time here. */
    void unload(List<LandChunk> gone) {
        if (gone.isEmpty()) return;
        Map<Long, List<Entity>> all = byChunk();
        for (LandChunk c : gone) {
            for (Entity e : all.getOrDefault(c.key, List.of())) if (!e.getRootVehicle().hasExactlyOnePlayerPassenger()) takeOut(e);
        }
    }

    /** Without dropping anything. */
    private static void takeOut(Entity e) {
        if (!e.isRemoved()) e.remove(Entity.RemovalReason.CHANGED_DIMENSION, null);
    }

    // ---- Crossing the border ----

    private void cross() {
        for (Entity e : level.getAllEntities()) {
            if (e instanceof ServerPlayer || e.isRemoved() || e.isPassenger() || isPuppet(e) || leaving.contains(e.getUUID())) continue;
            if (land.runs(e.chunkPosition().pack()) || e.hasExactlyOnePlayerPassenger()) continue;
            ChunkPos to = chunk(e.getX(), e.getZ());
            if (land.leaseOf(to) != null) continue; // Ours soon.
            String owner = land.ownerOf(to);
            Link peer = owner == null ? null : worker.peer(owner);
            if (peer != null) {
                leave(e, to, peer);
            } else if (land.runs(key(e.xo, e.zo))) {
                // Nobody could run it there, so it can't go there.
                e.setPos(e.xo, e.yo, e.zo);
                e.setDeltaMovement(Vec3.ZERO);
            }
        }
    }

    private void leave(Entity e, ChunkPos to, Link peer) {
        CompoundTag tag = write(e);
        if (tag == null) {
            takeOut(e);
            return;
        }
        tag.putInt(NUMBER, e.getId());
        UUID id = e.getUUID();
        leaving.add(id); // It doesn't tick anymore, because its chunk isn't ours. So nothing can change until the answer.
        peer.askOk(new Message.TakeEntity(to, Store.write(tag))).whenComplete((ok, error) -> worker.main(() -> {
            if (error == null && ok) {
                leaving.remove(id);
                e.getSelfAndPassengers().toList().forEach(Mobs::takeOut);
            } else {
                worker.later(20, () -> leaving.remove(id));
            }
        }));
    }

    /** Something comes over from a neighbor. It's ours once it's saved. */
    CompletableFuture<Message.Answer> take(Message.TakeEntity m) {
        CompletableFuture<Message.Answer> done = new CompletableFuture<>();
        land.whenRunning(m.chunk(), () -> {
            CompoundTag tag = Store.read(m.data());
            int number = tag.getIntOr(NUMBER, 0);
            tag.remove(NUMBER);
            remove(puppets.remove(number));
            add(tag, number);
            LandChunk c = land.chunk(net.minecraft.world.level.ChunkPos.pack(m.chunk().x(), m.chunk().z()));
            land.saveEntities(c).whenComplete((ok, error) -> done.complete(new Message.Answer(error == null && ok)));
        }, () -> done.complete(new Message.Answer(false)));
        return done;
    }

    // ---- Showing ours to the neighbors ----

    void tickEnd() {
        tick++;
        cross();
        Map<String, List<Entity>> show = new HashMap<>();
        for (Entity e : level.getAllEntities()) {
            if (e.isRemoved() || isPuppet(e)) continue;
            // Players and what they ride can be in someone else's land, so everyone gets those.
            if (e instanceof ServerPlayer p ? !worker.people().isWaiting(p) : e.hasExactlyOnePlayerPassenger()) {
                for (String peer : worker.peers()) show.computeIfAbsent(peer, k -> new ArrayList<>()).add(e);
            } else if (!(e instanceof ServerPlayer) && land.runs(e.chunkPosition().pack())) {
                Map<String, Boolean> watchers = land.watchers(e.chunkPosition().pack());
                if (watchers != null) for (String peer : watchers.keySet()) show.computeIfAbsent(peer, k -> new ArrayList<>()).add(e);
            }
        }
        for (String peer : worker.peers()) {
            Map<Integer, Sent> known = sent.computeIfAbsent(peer, k -> new HashMap<>());
            RegistryFriendlyByteBuf out = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
            for (Entity e : show.getOrDefault(peer, List.of())) write(out, e, known);
            known.entrySet().removeIf(old -> {
                if (old.getValue().tick == tick) return false;
                out.writeByte(REMOVE);
                out.writeVarInt(old.getKey());
                return true;
            });
            if (out.readableBytes() > 0) {
                byte[] data = new byte[out.readableBytes()];
                out.readBytes(data);
                Link link = worker.peer(peer);
                if (link != null) link.send(new Message.Entities(data));
            }
            out.release();
        }
        for (Puppet p : List.copyOf(puppets.values())) show(p);
    }

    private void write(RegistryFriendlyByteBuf out, Entity e, Map<Integer, Sent> known) {
        Sent last = known.get(e.getId());
        boolean all = last == null;
        if (all) {
            CompoundTag tag = e instanceof ServerPlayer ? null : writeOne(e);
            if (tag == null && !(e instanceof ServerPlayer)) return;
            out.writeByte(ADD);
            out.writeVarInt(e.getId());
            out.writeBoolean(tag == null);
            if (tag == null) net.minecraft.network.codec.ByteBufCodecs.GAME_PROFILE.encode(out, ((ServerPlayer) e).getGameProfile());
            else out.writeNbt(tag);
            known.put(e.getId(), last = new Sent());
        }
        last.tick = tick;
        int what = 0;
        Vec3 speed = e.getDeltaMovement();
        if (all || e.getX() != last.x || e.getY() != last.y || e.getZ() != last.z || e.getYRot() != last.yaw || e.getXRot() != last.pitch
                || e.getYHeadRot() != last.head || e.onGround() != last.ground || !speed.equals(last.speed)) what |= MOVED;
        List<SynchedEntityData.DataValue<?>> data = new ArrayList<>();
        List<SynchedEntityData.DataValue<?>> values = e.getEntityData().packAll();
        if (values != null) {
            for (SynchedEntityData.DataValue<?> v : values) {
                // The name above a player's stand-in is set by the stand-in itself (2 and 3).
                if (e instanceof ServerPlayer && (v.id() == 2 || v.id() == 3 || v.id() > LAST_AVATAR_DATA)) continue;
                if (last.data.containsKey(v.id()) && Objects.equals(last.data.get(v.id()), v.value())) continue;
                last.data.put(v.id(), v.value());
                data.add(v);
            }
        }
        if (!data.isEmpty()) what |= DATA;
        List<EquipmentSlot> slots = new ArrayList<>();
        if (e instanceof LivingEntity l) {
            for (int i = 0; i < SLOTS.length; i++) {
                ItemStack now = l.getItemBySlot(SLOTS[i]);
                ItemStack before = last.equipment[i] == null ? ItemStack.EMPTY : last.equipment[i];
                if (ItemStack.matches(now, before)) continue;
                last.equipment[i] = now.copy();
                slots.add(SLOTS[i]);
            }
            // Every swing is another object, also when the next one starts before the last one is over.
            LivingEntity.SwingDescription swing = l.getCurrentSwing();
            if (swing != null && swing != last.swing) what |= SWING;
            last.swing = swing;
            if (l.hurtTime > last.hurt) what |= HURT;
            last.hurt = l.hurtTime;
        }
        if (!slots.isEmpty()) what |= EQUIPMENT;
        int vehicle = e.getVehicle() == null ? -1 : e.getVehicle().getId();
        if (vehicle != last.vehicle) what |= VEHICLE;
        last.vehicle = vehicle;
        if (what == 0) return;

        out.writeByte(UPDATE);
        out.writeVarInt(e.getId());
        out.writeByte(what);
        if ((what & MOVED) != 0) {
            out.writeDouble(last.x = e.getX());
            out.writeDouble(last.y = e.getY());
            out.writeDouble(last.z = e.getZ());
            out.writeFloat(last.yaw = e.getYRot());
            out.writeFloat(last.pitch = e.getXRot());
            out.writeFloat(last.head = e.getYHeadRot());
            last.speed = speed;
            out.writeDouble(speed.x);
            out.writeDouble(speed.y);
            out.writeDouble(speed.z);
            out.writeBoolean(last.ground = e.onGround());
        }
        if ((what & DATA) != 0) {
            for (SynchedEntityData.DataValue<?> v : data) v.write(out);
            out.writeByte(255);
        }
        if ((what & EQUIPMENT) != 0) {
            out.writeVarInt(slots.size());
            for (EquipmentSlot s : slots) {
                out.writeByte(s.ordinal());
                ItemStack.OPTIONAL_STREAM_CODEC.encode(out, last.equipment[s.ordinal()]);
            }
        }
        if ((what & VEHICLE) != 0) out.writeVarInt(vehicle + 1);
        if ((what & SWING) != 0) {
            out.writeByte(last.swing.hand() == InteractionHand.OFF_HAND ? 1 : 0);
            SwingAnimation.STREAM_CODEC.encode(out, last.swing.animation());
        }
    }

    /** Without what rides on it, because that's sent by itself. */
    private CompoundTag writeOne(Entity e) {
        if (!e.getType().canSerialize()) return null;
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        out.putString("id", EntityType.getKey(e.getType()).toString());
        e.saveWithoutId(out);
        CompoundTag tag = out.buildResult();
        tag.remove("Passengers");
        return tag;
    }

    void peerLeft(String name) {
        sent.remove(name);
        for (Puppet p : List.copyOf(puppets.values())) if (p.from.equals(name)) remove(puppets.remove(p.id));
    }

    // ---- Showing theirs here ----

    void receive(String from, Message.Entities m) {
        RegistryFriendlyByteBuf in = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(m.data()), level.registryAccess());
        while (in.isReadable()) {
            byte kind = in.readByte();
            int id = in.readVarInt();
            switch (kind) {
                case ADD -> {
                    remove(puppets.remove(id));
                    Puppet p = new Puppet(id, from);
                    if (in.readBoolean()) p.profile = net.minecraft.network.codec.ByteBufCodecs.GAME_PROFILE.decode(in);
                    else p.tag = in.readNbt();
                    puppets.put(id, p);
                }
                case REMOVE -> {
                    Puppet p = puppets.get(id);
                    if (p != null && p.from.equals(from)) remove(puppets.remove(id));
                }
                case UPDATE -> {
                    Puppet p = puppets.get(id);
                    boolean known = p != null && p.from.equals(from);
                    update(in, known ? p : new Puppet(id, from)); // Unknown ones still have to be read.
                }
                default -> throw new IllegalStateException("Unknown entity message " + kind);
            }
        }
    }

    private void update(RegistryFriendlyByteBuf in, Puppet p) {
        int what = in.readByte();
        Entity e = p.entity;
        if ((what & MOVED) != 0) {
            p.x = in.readDouble();
            p.y = in.readDouble();
            p.z = in.readDouble();
            p.yaw = in.readFloat();
            p.pitch = in.readFloat();
            p.head = in.readFloat();
            p.speed = new Vec3(in.readDouble(), in.readDouble(), in.readDouble());
            p.ground = in.readBoolean();
            if (e != null) {
                if (land.chunk(key(p.x, p.z)) == null) remove(p);
                else move(p);
            }
        }
        if ((what & DATA) != 0) {
            for (int id = in.readUnsignedByte(); id != 255; id = in.readUnsignedByte()) {
                SynchedEntityData.DataValue<?> v = SynchedEntityData.DataValue.read(in, id);
                p.data.put(id, v);
                if (p.entity != null) set(p.entity, v);
            }
        }
        if ((what & EQUIPMENT) != 0) {
            List<Pair<EquipmentSlot, ItemStack>> changed = new ArrayList<>();
            for (int i = in.readVarInt(); i > 0; i--) {
                EquipmentSlot slot = SLOTS[in.readByte()];
                ItemStack item = ItemStack.OPTIONAL_STREAM_CODEC.decode(in);
                p.equipment.put(slot, item);
                if (p.entity instanceof LivingEntity l) l.setItemSlot(slot, item, true);
                changed.add(Pair.of(slot, item));
            }
            if (p.entity != null) level.getChunkSource().sendToTrackingPlayers(p.entity, new ClientboundSetEquipmentPacket(p.id, changed));
        }
        if ((what & VEHICLE) != 0) p.vehicle = in.readVarInt() - 1;
        if ((what & SWING) != 0) {
            InteractionHand hand = in.readByte() == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            SwingAnimation animation = SwingAnimation.STREAM_CODEC.decode(in);
            if (p.entity instanceof LivingEntity l) l.swing(hand, animation, false);
        }
        if ((what & HURT) != 0 && p.entity != null) level.broadcastDamageEvent(p.entity, level.damageSources().generic());
    }

    /** Puts a puppet into the world when its chunk is loaded, and on whatever it rides. */
    private void show(Puppet p) {
        if (p.entity != null && p.entity.isRemoved()) remove(p);
        if (p.entity == null) {
            LandChunk c = land.chunk(key(p.x, p.z));
            if (c == null || level.getEntity(p.id) != null) return;
            Entity e = create(p);
            if (e == null) return;
            UUID id = p.profile == null ? e.getUUID() : p.profile.id();
            if (level.getEntity(puppetOf(id)) != null) return; // Its last worker is still about to say that it's gone.
            p.entity = e;
            e.setId(p.id);
            e.setUUID(puppetOf(id));
            e.persist = false;
            move(p);
            p.data.values().forEach(v -> set(e, v));
            if (e instanceof LivingEntity l) p.equipment.forEach((slot, item) -> l.setItemSlot(slot, item, true));
            puppetEntities.add(e);
            if (!level.addFreshEntity(e, CreatureSpawnEvent.SpawnReason.CUSTOM)) remove(p);
        }
        if (p.entity == null) return;
        Entity vehicle = p.vehicle < 0 ? null : level.getEntity(p.vehicle);
        if (vehicle != p.entity.getVehicle()) {
            p.entity.stopRiding();
            if (vehicle != null) p.entity.startRiding(vehicle, true, false);
        }
    }

    /** A puppet can't have the same one as what it shows, because that can come here too. */
    private static UUID puppetOf(UUID id) {
        return new UUID(id.getMostSignificantBits() ^ 0x43433035L, id.getLeastSignificantBits());
    }

    /** The real one is here now. Without this, a boat would bump into its own puppet until the other worker says that it's gone. */
    void replaces(Entity real) {
        Entity e = level.getEntity(puppetOf(real.getUUID()));
        if (e != null && isPuppet(e)) remove(puppets.remove(e.getId()));
    }

    private Entity create(Puppet p) {
        if (p.profile == null) {
            return EntityType.create(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), p.tag), level, new EntitySpawnRequest(EntitySpawnReason.LOAD, false)).orElse(null);
        }
        Mannequin m = Mannequin.create(EntityTypes.MANNEQUIN, level);
        if (m == null) return null;
        m.setProfile(ResolvableProfile.createResolved(p.profile));
        m.setHideDescription(true);
        m.setCustomName(Component.literal(p.profile.name()));
        m.setCustomNameVisible(true);
        m.setImmovable(true);
        return m;
    }

    private static void move(Puppet p) {
        Entity e = p.entity;
        e.setOldPosAndRot();
        if (!e.isPassenger()) e.setPos(p.x, p.y, p.z);
        e.setYRot(p.yaw);
        e.setXRot(p.pitch);
        e.setYHeadRot(p.head);
        e.setDeltaMovement(p.speed);
        e.setOnGround(p.ground);
    }

    private static <T> void set(Entity e, SynchedEntityData.DataValue<T> value) {
        EntityDataAccessor<T> accessor = value.serializer().createAccessor(value.id());
        e.getEntityData().set(accessor, value.value(), true);
    }

    private void remove(Puppet p) {
        if (p == null || p.entity == null) return;
        Entity e = p.entity;
        p.entity = null;
        e.stopRiding();
        takeOut(e);
        puppetEntities.remove(e);
    }

    // ---- Fighting across the border ----

    /** A player here hit a puppet, so the worker that really has it decides what happens. */
    void hit(Entity puppet, Entity attacker, double damage) {
        Puppet p = puppets.get(puppet.getId());
        Link peer = p == null ? null : worker.peer(p.from);
        if (peer != null) peer.send(new Message.Hit(p.id, attacker == null ? -1 : attacker.getId(), (float) damage));
    }

    void hit(Message.Hit m) {
        Entity target = level.getEntity(m.entity());
        if (target == null || isPuppet(target)) return;
        Entity attacker = level.getEntity(m.attacker());
        DamageSource source = attacker == null ? level.damageSources().generic()
                : new DamageSource(level.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(DamageTypes.PLAYER_ATTACK), attacker);
        target.hurtServer(level, source, m.damage());
    }
}
