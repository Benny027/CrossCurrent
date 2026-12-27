package dev.crosscurrent.paper;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.core.Lease;
import dev.crosscurrent.core.Region;
import dev.crosscurrent.protocol.Link;
import dev.crosscurrent.protocol.Message;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32C;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.ticks.LevelChunkTicks;

/**
 * The world as this worker sees it. Chunks on its own land run and are saved. All others are views: they show what
 * their owner streams, or what was saved last, and nothing in them happens here.
 *
 * <p>Only for the server's main thread, except for read().
 */
final class Land {
    /** Puts a block somewhere without anything reacting to it, but shows it to the players. */
    private static final int SILENT = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS | Block.UPDATE_SKIP_ON_PLACE;
    private static final long OPEN_WAIT = 5_000;
    /** How long refreshing chunks may take in each tick. */
    private static final long WORK_NANOS = 12_000_000;
    private static final int RETRY_TICKS = 10;

    /** What to do once a chunk runs here, or when it turns out that it won't. */
    private record Waiting(Runnable run, Runnable no) {}

    private final Worker worker;
    private final Store store;
    private final ServerLevel level;
    private final Long2ObjectOpenHashMap<LandChunk> chunks = new Long2ObjectOpenHashMap<>();
    /** Leases whose region this worker opened in the storage. Read by Paper's loading threads too. */
    private volatile List<Lease> open = List.of();
    private final Map<Long, Lease> active = new HashMap<>();
    private final Set<Long> announced = new HashSet<>();
    private volatile Region area;
    private Message.RoutingMap map;

    /** Under which lease a chunk was read, and which bytes. */
    private record Read(long version, long seen, boolean missing) {}

    private final Map<ChunkPos, Read> reads = new ConcurrentHashMap<>();
    /** Workers that want to hear about changes in a chunk, and if they want it to be kept running. */
    private final Long2ObjectOpenHashMap<Map<String, Boolean>> watchers = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<List<Waiting>> waiting = new Long2ObjectOpenHashMap<>();
    private final ReferenceOpenHashSet<LandChunk> touched = new ReferenceOpenHashSet<>();
    private final ArrayDeque<Runnable> work = new ArrayDeque<>();
    /** A change from somewhere else is being put into the world, so it isn't one of ours. */
    private boolean applying;
    private CompletableFuture<?> lastSave = CompletableFuture.completedFuture(null);

    Land(Worker worker, Store store, ServerLevel level) {
        this.worker = worker;
        this.store = store;
        this.level = level;
    }

    // ---- What runs here ----

    boolean runs(long key) {
        LandChunk c = chunks.get(key);
        return c != null && c.running;
    }

    boolean runs(BlockPos pos) {
        return runs(key(pos));
    }

    static long key(BlockPos pos) {
        return net.minecraft.world.level.ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** It and everything next to it. */
    boolean runsAround(BlockPos pos) {
        int x = pos.getX() & 15;
        int z = pos.getZ() & 15;
        return runs(pos) && (x > 0 || runs(pos.west())) && (x < 15 || runs(pos.east())) && (z > 0 || runs(pos.north())) && (z < 15 || runs(pos.south()));
    }

    boolean mayTick(Entity entity) {
        if (entity instanceof ServerPlayer) return true;
        if (worker.mobs().isPuppet(entity)) return false;
        if (runs(entity.chunkPosition().toLong())) return true;
        // A boat or horse goes with its rider, who's about to be moved.
        return entity.getRootVehicle().hasExactlyOnePlayerPassenger();
    }

    LandChunk chunk(long key) {
        return chunks.get(key);
    }

    Collection<LandChunk> chunks() {
        return chunks.values();
    }

    Lease leaseOf(ChunkPos pos) {
        for (Lease l : open) if (l.region().contains(pos)) return l;
        return null;
    }

    /** The other worker that runs a chunk, or null. */
    String ownerOf(ChunkPos pos) {
        if (map == null) return null;
        for (Lease l : map.leases()) if (l.region().contains(pos)) return l.worker().equals(worker.name()) ? null : l.worker();
        return null;
    }

    /** Whether the block is where players are allowed to go. */
    boolean exists(int blockX, int blockZ) {
        Region a = area;
        return a == null || a.contains(new ChunkPos(Dimension.OVERWORLD, blockX >> 4, blockZ >> 4));
    }

    /** How many blocks it is to the closest land that runs here, or more than the limit. */
    double distance(double x, double z, int limit) {
        double best = limit + 1;
        for (Lease l : open) {
            Region r = l.region();
            double dx = Math.max(Math.max(r.minX() * 16.0 - x, x - (r.maxX() * 16.0 + 16)), 0);
            double dz = Math.max(Math.max(r.minZ() * 16.0 - z, z - (r.maxZ() * 16.0 + 16)), 0);
            best = Math.min(best, Math.max(dx, dz));
        }
        return best;
    }

    void area(Region area) {
        this.area = area;
    }

    // ---- Leases ----

    /** Compares what the leases say with what's running. */
    void update(List<Lease> running) {
        Set<Long> versions = new HashSet<>();
        for (Lease l : running) {
            versions.add(l.version());
            if (active.putIfAbsent(l.version(), l) == null) begin(l);
        }
        for (Lease l : List.copyOf(active.values())) if (!versions.contains(l.version())) end(l);
    }

    private void begin(Lease lease) {
        store.askOk(new Message.OpenLease(lease, OPEN_WAIT)).whenComplete((ok, error) -> worker.main(() -> {
            if (!active.containsKey(lease.version())) return;
            if (error != null) {
                worker.later(RETRY_TICKS, () -> { if (active.containsKey(lease.version())) begin(lease); });
                return;
            }
            if (!ok) {
                worker.log("Someone else has a newer lease for " + lease.region());
                active.remove(lease.version());
                worker.forget(lease.version());
                return;
            }
            List<Lease> more = new ArrayList<>(open);
            more.add(lease);
            open = List.copyOf(more);
            for (LandChunk c : chunks.values()) if (lease.region().contains(c.pos)) own(c, lease, false);
            announce();
        }));
    }

    /** Tells the master once every loaded chunk of a lease runs. */
    private void announce() {
        for (Lease l : open) {
            if (announced.contains(l.version())) continue;
            if (chunks.values().stream().allMatch(c -> c.running || c.missing || !l.region().contains(c.pos))) {
                announced.add(l.version());
                worker.tellMaster(new Message.Running(l.version()));
            }
        }
    }

    void announceAgain() {
        announced.clear();
        announce();
    }

    private void end(Lease lease) {
        active.remove(lease.version());
        announced.remove(lease.version());
        worker.people().closeContainers(lease.region());
        open = open.stream().filter(l -> l.version() != lease.version()).toList();
        List<LandChunk> mine = chunks.values().stream().filter(c -> c.running && c.version == lease.version()).toList();
        List<LandChunk> unsaved = mine.stream().filter(this::dirty).toList();
        CompletableFuture<Boolean> saved = saveAll(lease.version(), unsaved, worker.mobs().byChunk(), mine);
        saved.handle((ok, error) -> {
            if (error != null || !ok) worker.log("The last save of " + lease.region() + " wasn't accepted, so someone else already runs it");
            return store.askOk(new Message.Seal(lease.version()));
        }).whenComplete((sealed, error) -> worker.main(() -> worker.forget(lease.version())));
        for (LandChunk c : mine) {
            c.running = false;
            worker.mobs().unload(c);
        }
        for (long key : List.copyOf(waiting.keySet())) if (lease.region().contains(pos(key))) waiting.remove(key).forEach(w -> w.no().run());
        for (long key : List.copyOf(watchers.keySet())) if (lease.region().contains(pos(key))) unwatchAll(key);
        for (LandChunk c : chunks.values()) if (lease.region().contains(c.pos)) view(c);
    }

    /** The last thing before this server stops. */
    void close() {
        List<CompletableFuture<?>> all = new ArrayList<>();
        for (Lease l : open) {
            List<LandChunk> mine = chunks.values().stream().filter(c -> c.running && c.version == l.version()).toList();
            all.add(saveAll(l.version(), mine.stream().filter(this::dirty).toList(), worker.mobs().byChunk(), mine)
                    .thenCompose(ok -> store.askOk(new Message.Seal(l.version()))));
        }
        open = List.of();
        for (LandChunk c : chunks.values()) c.running = false;
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).orTimeout(20, java.util.concurrent.TimeUnit.SECONDS).exceptionally(e -> {
            worker.log("Couldn't save everything: " + e);
            return null;
        }).join();
    }

    void map(Message.RoutingMap map) {
        this.map = map;
        for (LandChunk c : chunks.values()) if (!c.running && leaseOf(c.pos) == null && !Objects.equals(ownerOf(c.pos), c.owner)) view(c);
    }

    // ---- Loading ----

    /** On Paper's loading threads. */
    DataInputStream read(ChunkPos pos) throws IOException {
        Region a = area;
        if (a != null && !a.contains(pos)) return Hooks.nothing(pos, level.getMinSectionY());
        Lease lease = leaseOf(pos);
        Message.Loaded data = store.loadNow(Message.Kind.BLOCKS, pos);
        reads.put(pos, new Read(lease == null ? 0 : lease.version(), checksum(data.data()), !data.found()));
        if (data.found()) return Store.open(data.compression(), data.data());
        // The owner makes new land. Everyone else has to wait until it's saved.
        return lease != null ? null : Hooks.nothing(pos, level.getMinSectionY());
    }

    private static long checksum(byte[] data) {
        CRC32C crc = new CRC32C();
        crc.update(data);
        return crc.getValue() << 32 | data.length;
    }

    void loaded(LevelChunk chunk) {
        LandChunk c = new LandChunk(chunk, new ChunkPos(Dimension.OVERWORLD, chunk.getPos().x, chunk.getPos().z));
        chunks.put(c.key, c);
        Section.watch(this, c);
        Region a = area;
        if (a != null && !a.contains(c.pos)) {
            c.missing = true;
            return;
        }
        Read read = reads.remove(c.pos);
        if (read != null) {
            c.seen = read.seen();
            c.missing = read.missing() && read.version() == 0;
        }
        Lease lease = leaseOf(c.pos);
        if (lease != null && !c.missing) own(c, lease, read != null && read.version() == lease.version());
        else view(c);
    }

    void unloaded(LevelChunk chunk) {
        LandChunk c = chunks.get(chunk.getPos().toLong());
        if (c == null || c.chunk != chunk) return;
        chunks.remove(c.key);
        touched.remove(c);
        c.sync++;
        if (c.running) {
            saveAll(c.version, dirty(c) ? List.of(c) : List.of(), worker.mobs().byChunk(), List.of(c));
            c.running = false;
            worker.mobs().unload(c);
        } else if (c.owner != null && worker.peer(c.owner) != null) {
            worker.peer(c.owner).send(new Message.Unwatch(c.pos));
        }
    }

    /** Makes a chunk run here. Fresh means that its blocks were just read under this lease. */
    private void own(LandChunk c, Lease lease, boolean fresh) {
        int sync = ++c.sync;
        c.owner = null;
        c.synced = false;
        CompletableFuture<Message.Loaded> blocks = fresh ? CompletableFuture.completedFuture(null) : store.load(Message.Kind.BLOCKS, c.pos);
        CompletableFuture<CompoundTag> entities = store.load(Message.Kind.ENTITIES, c.pos).thenApplyAsync(Store::read, worker.background());
        blocks.thenApplyAsync(this::parse, worker.background()).thenCombine(entities, (b, e) -> (Runnable) () -> {
            if (c.sync != sync || leaseOf(c.pos) != lease) return;
            if (b != null) apply(c, b, true);
            c.before.clear();
            c.changed.clear();
            c.version = lease.version();
            c.running = true;
            c.savedEntities = 0;
            if (e != null) worker.mobs().load(c, e);
            if (c.chunk.getFullStatus().isOrAfter(FullChunkStatus.ENTITY_TICKING)) level.moonrise$getEntityTickingChunks().add(c.chunk);
            level.moonrise$markChunkForPlayerTicking(c.chunk);
            List<Waiting> then = waiting.remove(c.key);
            if (then != null) then.forEach(w -> w.run().run());
            announce();
        }).whenComplete((apply, error) -> worker.main(() -> {
            if (c.sync != sync) return;
            if (error == null) work.add(apply);
            else worker.later(RETRY_TICKS, () -> { if (c.sync == sync && leaseOf(c.pos) == lease) own(c, lease, fresh); });
        }));
    }

    /** Makes a chunk show what its owner has, and stay that way. */
    private void view(LandChunk c) {
        int sync = ++c.sync;
        c.synced = false;
        c.waiting.clear();
        c.owner = ownerOf(c.pos);
        Link peer = c.owner == null ? null : worker.peer(c.owner);
        if (c.missing && c.owner == null) return;
        if (c.owner == null) {
            refresh(c, sync);
            return;
        }
        c.hold = isNear(c);
        CompletableFuture<Boolean> watching = peer == null ? CompletableFuture.completedFuture(false) : peer.askOk(new Message.Watch(c.pos, c.hold));
        watching.whenComplete((ok, error) -> worker.main(() -> {
            if (c.sync != sync) return;
            if (error == null && ok) refresh(c, sync);
            else worker.later(RETRY_TICKS, () -> { if (c.sync == sync) view(c); });
        }));
    }

    private void refresh(LandChunk c, int sync) {
        store.load(Message.Kind.BLOCKS, c.pos).thenApplyAsync(data -> {
            long seen = checksum(data.data());
            Parsed parsed = seen == c.seen ? null : parse(data);
            return (Runnable) () -> {
                if (c.sync != sync) return;
                // Usually nothing changed since Paper loaded the chunk.
                if (parsed != null) apply(c, parsed, c.syncedBefore);
                else if (!c.before.isEmpty()) undo(c);
                c.synced = true;
                c.syncedBefore = true;
                for (Message.Blocks b : c.waiting) apply(c, b);
                c.waiting.clear();
            };
        }, worker.background()).whenComplete((apply, error) -> worker.main(() -> {
            if (c.sync != sync) return;
            if (error == null) work.add(apply);
            else worker.later(RETRY_TICKS, () -> { if (c.sync == sync) view(c); });
        }));
    }

    private record Parsed(SerializableChunkData data, long seen) {}

    private Parsed parse(Message.Loaded loaded) {
        if (loaded == null || !loaded.found()) return null;
        return new Parsed(SerializableChunkData.parse(level, level.palettedContainerFactory(), Store.read(loaded)), checksum(loaded.data()));
    }

    /** Changes a loaded chunk into what was saved. Everything also brings its block entities and planned ticks. */
    private void apply(LandChunk c, Parsed parsed, boolean everything) {
        SerializableChunkData data = parsed.data();
        LevelChunkSection[] wanted = new LevelChunkSection[c.chunk.getSectionsCount()];
        for (SerializableChunkData.SectionData s : data.sectionData()) {
            int index = c.chunk.getSectionIndexFromSectionY(s.y());
            if (index >= 0 && index < wanted.length) wanted[index] = s.chunkSection();
        }
        BlockState air = Blocks.AIR.defaultBlockState();
        applying = true;
        try {
            for (int i = 0; i < wanted.length; i++) {
                LevelChunkSection now = c.chunk.getSections()[i];
                LevelChunkSection goal = wanted[i];
                if (now.hasOnlyAir() && (goal == null || goal.hasOnlyAir())) continue;
                for (int p = 0; p < 4096; p++) {
                    BlockState state = goal == null ? air : goal.getBlockState(p & 15, p >> 8, p >> 4 & 15);
                    if (now.getBlockState(p & 15, p >> 8, p >> 4 & 15) != state) level.setBlock(c.block(i << 12 | p), state, SILENT);
                }
            }
            if (everything) {
                for (BlockPos pos : List.copyOf(c.chunk.getBlockEntities().keySet())) c.chunk.removeBlockEntity(pos);
                for (CompoundTag tag : data.blockEntities()) {
                    BlockPos pos = BlockEntity.getPosFromTag(c.chunk.getPos(), tag);
                    BlockState state = c.chunk.getBlockState(pos);
                    BlockEntity made = BlockEntity.loadStatic(pos, state, tag, level.registryAccess());
                    if (made == null) continue;
                    c.chunk.addAndRegisterBlockEntity(made);
                    level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                }
                ((LevelChunkTicks<?>) c.chunk.getBlockTicks()).removeIf(t -> true);
                ((LevelChunkTicks<?>) c.chunk.getFluidTicks()).removeIf(t -> true);
                long time = level.getGameTime();
                data.packedTicks().blocks().forEach(t -> level.getBlockTicks().schedule(t.unpack(time, level.nextSubTickCount())));
                data.packedTicks().fluids().forEach(t -> level.getFluidTicks().schedule(t.unpack(time, level.nextSubTickCount())));
            }
        } finally {
            applying = false;
        }
        c.before.clear();
        c.missing = false;
        c.seen = parsed.seen();
    }

    // ---- Changing blocks ----

    /** From Section: a block isn't what it was. */
    void changed(LandChunk c, int position, BlockState before) {
        if (applying || !worker.isMain() || chunks.get(c.key) != c) return;
        if (c.running) c.changed.add(position);
        else c.before.putIfAbsent(position, before);
        touched.add(c);
    }

    /** After every tick: tells the others what changed here, and asks them about what was changed in their land. */
    private void flush() {
        if (touched.isEmpty()) return;
        List<LandChunk> now = List.copyOf(touched);
        touched.clear();
        for (LandChunk c : now) {
            if (c.running) {
                Map<String, Boolean> to = watchers.get(c.key);
                if (to != null && !c.changed.isEmpty()) {
                    Message.Blocks message = blocks(c, c.changed.toIntArray());
                    for (String name : to.keySet()) if (worker.peer(name) != null) worker.peer(name).send(message);
                }
                c.changed.clear();
            } else if (!c.before.isEmpty()) {
                askOwner(c);
            }
        }
    }

    private static Message.Blocks blocks(LandChunk c, int[] positions) {
        int[] states = new int[positions.length];
        for (int i = 0; i < states.length; i++) states[i] = Block.getId(c.state(positions[i]));
        return new Message.Blocks(c.pos, positions, states);
    }

    private void askOwner(LandChunk c) {
        Link peer = c.owner == null || !c.synced ? null : worker.peer(c.owner);
        IntArrayList positions = new IntArrayList();
        IntArrayList before = new IntArrayList();
        IntArrayList after = new IntArrayList();
        boolean again = false;
        applying = true;
        try {
            for (var e : c.before.int2ObjectEntrySet()) {
                BlockState was = e.getValue();
                BlockState is = c.state(e.getIntKey());
                if (was == is) continue;
                if (peer != null && canSend(was) && canSend(is)) {
                    positions.add(e.getIntKey());
                    before.add(Block.getId(was));
                    after.add(Block.getId(is));
                } else {
                    level.setBlock(c.block(e.getIntKey()), was, SILENT);
                    again |= was.hasBlockEntity();
                }
            }
        } finally {
            applying = false;
        }
        c.before.clear();
        if (!positions.isEmpty()) peer.send(new Message.AskBlocks(c.pos, positions.toIntArray(), before.toIntArray(), after.toIntArray()));
        if (again) {
            c.seen = 0; // What was inside it has to come from the storage again.
            view(c);
        }
    }

    /** What's inside chests and signs doesn't travel with a block, so those only change where they run. */
    static boolean canSend(BlockState state) {
        return !state.hasBlockEntity() && !state.is(Blocks.MOVING_PISTON);
    }

    private void undo(LandChunk c) {
        applying = true;
        try {
            c.before.int2ObjectEntrySet().forEach(e -> level.setBlock(c.block(e.getIntKey()), e.getValue(), SILENT));
        } finally {
            applying = false;
        }
        c.before.clear();
    }

    /** From a chunk's owner. */
    void blocks(String from, Message.Blocks m) {
        LandChunk c = chunks.get(net.minecraft.world.level.ChunkPos.asLong(m.chunk().x(), m.chunk().z()));
        if (c == null || c.running || !from.equals(c.owner)) return;
        if (c.synced) apply(c, m);
        else c.waiting.add(m);
    }

    private void apply(LandChunk c, Message.Blocks m) {
        applying = true;
        try {
            for (int i = 0; i < m.positions().length; i++) {
                BlockState state = Block.stateById(m.states()[i]);
                if (c.state(m.positions()[i]) != state) level.setBlock(c.block(m.positions()[i]), state, SILENT);
                c.before.remove(m.positions()[i]);
            }
        } finally {
            applying = false;
        }
        // Water, torches and redstone on this side of the border react here.
        for (int position : m.positions()) {
            int x = position & 15;
            int z = position >> 4 & 15;
            if (x > 0 && x < 15 && z > 0 && z < 15) continue;
            BlockPos pos = c.block(position);
            BlockState state = c.state(position);
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos next = pos.relative(d);
                if (key(next) == c.key || !runs(next)) continue;
                level.neighborShapeChanged(d.getOpposite(), next, pos, state, Block.UPDATE_ALL, 512);
                level.neighborChanged(next, state.getBlock(), null);
            }
        }
    }

    /** Another worker changed something in land that runs here. */
    void askBlocks(Link from, Message.AskBlocks m) {
        whenRunning(m.chunk(), () -> {
            LandChunk c = chunks.get(net.minecraft.world.level.ChunkPos.asLong(m.chunk().x(), m.chunk().z()));
            IntArrayList no = new IntArrayList();
            IntArrayList done = new IntArrayList();
            for (int i = 0; i < m.positions().length; i++) {
                int position = m.positions()[i];
                BlockState now = c.state(position);
                BlockState after = Block.stateById(m.after()[i]);
                if (now == after) continue;
                if (Block.getId(now) != m.before()[i] || !canSend(now) || !canSend(after)) {
                    no.add(position);
                    continue;
                }
                // All of them first, so the two halves of a door never miss each other.
                level.setBlock(c.block(position), after, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
                done.add(position);
            }
            for (int position : done) {
                BlockPos pos = c.block(position);
                BlockState state = c.state(position);
                state.updateNeighbourShapes(level, pos, Block.UPDATE_ALL);
                level.updateNeighborsAt(pos, state.getBlock());
            }
            if (!no.isEmpty()) from.send(blocks(c, no.toIntArray()));
        }, () -> {});
    }

    /** Loads the chunk first if it has to. */
    void whenRunning(ChunkPos pos, Runnable run, Runnable no) {
        long key = net.minecraft.world.level.ChunkPos.asLong(pos.x(), pos.z());
        if (runs(key)) {
            run.run();
        } else if (leaseOf(pos) == null) {
            no.run();
        } else {
            waiting.computeIfAbsent(key, k -> new ArrayList<>()).add(new Waiting(run, no));
            if (!chunks.containsKey(key)) level.getWorld().getChunkAtAsync(pos.x(), pos.z());
        }
    }

    // ---- Watching ----

    CompletableFuture<Message.Answer> watch(String peer, Message.Watch m) {
        long key = net.minecraft.world.level.ChunkPos.asLong(m.chunk().x(), m.chunk().z());
        if (leaseOf(m.chunk()) == null) return CompletableFuture.completedFuture(new Message.Answer(false));
        watchers.computeIfAbsent(key, k -> new HashMap<>()).put(peer, m.hold());
        ticket(key);
        LandChunk c = chunks.get(key);
        CompletableFuture<Boolean> saved = c != null && c.running && dirty(c)
                ? saveAll(c.version, List.of(c), worker.mobs().byChunk(), List.of()) : store.settled(m.chunk());
        return saved.thenApply(Message.Answer::new);
    }

    void unwatch(String peer, ChunkPos pos) {
        long key = net.minecraft.world.level.ChunkPos.asLong(pos.x(), pos.z());
        Map<String, Boolean> of = watchers.get(key);
        if (of == null || of.remove(peer) == null) return;
        ticket(key);
        if (of.isEmpty()) watchers.remove(key);
    }

    private void unwatchAll(long key) {
        watchers.get(key).clear();
        ticket(key);
        watchers.remove(key);
    }

    Map<String, Boolean> watchers(long key) {
        return watchers.get(key);
    }

    private void ticket(long key) {
        ChunkPos pos = pos(key);
        if (watchers.get(key).containsValue(true)) level.getWorld().addPluginChunkTicket(pos.x(), pos.z(), worker.plugin());
        else level.getWorld().removePluginChunkTicket(pos.x(), pos.z(), worker.plugin());
    }

    void peerJoined(String name) {
        for (LandChunk c : chunks.values()) if (name.equals(c.owner)) view(c);
    }

    void peerLeft(String name) {
        for (long key : List.copyOf(watchers.keySet())) unwatch(name, pos(key));
        for (LandChunk c : chunks.values()) if (name.equals(c.owner)) c.synced = false;
    }

    private boolean isNear(LandChunk c) {
        int distance = level.getWorld().getSimulationDistance();
        for (ServerPlayer p : level.players()) {
            if (Math.max(Math.abs(p.chunkPosition().x - c.pos.x()), Math.abs(p.chunkPosition().z - c.pos.z())) <= distance) return true;
        }
        return false;
    }

    // ---- Saving ----

    /** Paper saved a chunk by itself, for example for /save-all, and that went nowhere. So it still has to be saved. */
    void paperSaved(long key) {
        worker.main(() -> {
            LandChunk c = chunks.get(key);
            if (c != null && c.running) c.chunk.markUnsaved();
        });
    }

    private boolean dirty(LandChunk c) {
        return c.chunk.isUnsaved();
    }

    /** All in one step. Blocks are saved for the first list, and mobs for both. */
    private CompletableFuture<Boolean> saveAll(long version, List<LandChunk> blocks, Map<Long, List<Entity>> entities, List<LandChunk> alsoEntities) {
        List<java.util.function.Supplier<Message.Piece>> pieces = new ArrayList<>();
        for (LandChunk c : blocks) {
            c.chunk.tryMarkSaved();
            SerializableChunkData data = SerializableChunkData.copyOf(level, c.chunk);
            pieces.add(() -> Store.piece(Message.Kind.BLOCKS, c.pos, data.write()));
            if (!c.savedOnce) {
                // These aren't kept up to date here. Without them, Minecraft works them out from the blocks.
                pieces.add(() -> new Message.Piece(Message.Kind.POI, c.pos, (byte) 0, new byte[0]));
                c.savedOnce = true;
            }
        }
        ReferenceOpenHashSet<LandChunk> both = new ReferenceOpenHashSet<>(alsoEntities);
        both.addAll(blocks);
        for (LandChunk c : both) {
            byte[] tag = Store.write(worker.mobs().save(c, entities.getOrDefault(c.key, List.of())));
            long sum = checksum(tag);
            if (sum == c.savedEntities) continue;
            c.savedEntities = sum;
            pieces.add(() -> new Message.Piece(Message.Kind.ENTITIES, c.pos, (byte) 3, tag));
        }
        if (pieces.isEmpty()) return CompletableFuture.completedFuture(true);
        // Compressing takes long, so that happens on other threads. Everything that could change was copied already.
        List<LandChunk> saved = List.copyOf(both);
        CompletableFuture<List<Message.Piece>> packed = CompletableFuture.supplyAsync(() -> pieces.parallelStream().map(java.util.function.Supplier::get).toList(), worker.background());
        // Sent in the order they were made, so an older save can never replace a newer one.
        CompletableFuture<CompletableFuture<Boolean>> sent = lastSave.handle((x, error) -> true).thenCombine(packed, (x, all) -> store.save(version, all));
        lastSave = sent;
        CompletableFuture<Boolean> done = sent.thenCompose(answer -> answer);
        CompletableFuture<Boolean> marked = done.whenComplete((ok, error) -> {
            if (error == null && ok) return;
            worker.main(() -> {
                for (LandChunk c : saved) {
                    c.savedEntities = 0;
                    if (c.running) c.chunk.markUnsaved(); // Tried again soon.
                }
            });
        });
        store.expect(saved.stream().map(c -> c.pos).toList(), marked);
        return marked;
    }

    /** Every second. */
    void saveChanged(boolean allEntities) {
        Map<Long, List<Entity>> entities = worker.mobs().byChunk();
        for (Lease l : open) {
            List<LandChunk> mine = chunks.values().stream().filter(c -> c.running && c.version == l.version()).toList();
            List<LandChunk> changed = mine.stream().filter(this::dirty).toList();
            if (!changed.isEmpty() || allEntities) saveAll(l.version(), changed, entities, allEntities ? mine : List.of());
        }
    }

    CompletableFuture<Boolean> saveEntities(LandChunk c) {
        return saveAll(c.version, dirty(c) ? List.of(c) : List.of(), worker.mobs().byChunk(), List.of(c));
    }

    // ---- Every tick ----

    void tickStart() {
        // Paper's lists of chunks for random ticks, weather and mob spawning.
        for (var list : List.of(level.moonrise$getEntityTickingChunks(), level.moonrise$getPlayerTickingChunks())) {
            for (int i = list.size() - 1; i >= 0; i--) {
                LevelChunk chunk = list.getUnchecked(i);
                if (!runs(chunk.getPos().toLong())) list.remove(chunk);
            }
        }
    }

    void tickEnd() {
        long until = System.nanoTime() + WORK_NANOS;
        while (!work.isEmpty() && System.nanoTime() < until) worker.safely(work.poll());
        flush();
    }

    /** Every second: players have moved, so other chunks of the neighbors matter now. */
    void updateHolds() {
        for (LandChunk c : chunks.values()) {
            if (c.running || c.owner == null || !c.synced || c.hold == isNear(c)) continue;
            c.hold = !c.hold;
            Link peer = worker.peer(c.owner);
            if (peer != null) peer.ask(new Message.Watch(c.pos, c.hold));
        }
    }

    List<Message.Busy> busy(Map<Long, List<Entity>> entities) {
        List<Message.Busy> all = new ArrayList<>();
        for (Lease l : open) {
            int players = 0;
            int mobs = 0;
            int loaded = 0;
            for (ServerPlayer p : level.players()) if (l.region().contains(new ChunkPos(Dimension.OVERWORLD, p.chunkPosition().x, p.chunkPosition().z))) players++;
            for (LandChunk c : chunks.values()) {
                if (!l.region().contains(c.pos)) continue;
                loaded++;
                mobs += entities.getOrDefault(c.key, List.of()).size();
            }
            all.add(new Message.Busy(l.version(), players, mobs, loaded));
        }
        return all;
    }

    static ChunkPos pos(long key) {
        return new ChunkPos(Dimension.OVERWORLD, net.minecraft.world.level.ChunkPos.getX(key), net.minecraft.world.level.ChunkPos.getZ(key));
    }
}
