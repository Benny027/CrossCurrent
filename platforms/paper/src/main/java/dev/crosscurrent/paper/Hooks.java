package dev.crosscurrent.paper;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController;
import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.core.Dimension;
import dev.crosscurrent.protocol.Message;
import io.papermc.paper.configuration.type.fallback.FallbackValue;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.ticks.LevelTicks;

/**
 * Everything that reaches into Paper's insides, in one place, because this is what a new Minecraft version
 * can break. Each hook replaces one of Paper's objects with one that asks Land first.
 */
final class Hooks {
    /** How many chunks are read from the storage at once. */
    static final int AT_ONCE = 32;

    private Hooks() {}

    static void install(ServerLevel level, Land land, Path folder) throws IOException, ReflectiveOperationException {
        Files.createDirectories(folder);
        journal(level.moonrise$getChunkDataController(), folder.resolve("blocks"), land, true);
        // Mobs and items are loaded by Mobs, and points of interest are worked out again from the blocks.
        journal(level.moonrise$getEntityChunkDataController(), folder.resolve("entities"), land, false);
        journal(level.moonrise$getPoiChunkDataController(), folder.resolve("poi"), land, false);
        // Paper's own saving would mark chunks as saved before Land has seen that they changed.
        field(FallbackValue.Int.class, "value").set(level.paperConfig().chunks.autoSaveInterval, OptionalInt.of(Integer.MAX_VALUE));
        LongPredicate runs = land::runs;
        for (LevelTicks<?> ticks : List.of(level.getBlockTicks(), level.getFluidTicks())) {
            LongPredicate paper = (LongPredicate) field(LevelTicks.class, "tickCheck").get(ticks);
            field(LevelTicks.class, "tickCheck").set(ticks, runs.and(paper));
        }
        field(ServerLevel.class, "entityTickList").set(level, new Entities(land));
        field(Level.class, "blockEntityTickers").set(level, new Tickers(land));
        Field updater = field(Level.class, "neighborUpdater");
        int most = (int) field(CollectingNeighborUpdater.class, "maxChainedNeighborUpdates").get(updater.get(level));
        updater.set(level, new Neighbors(level, most, land));
    }

    static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /**
     * Every worker counts from its own number, so the same number always means the same mob on every worker. It's a
     * different one after a restart, because mobs from before it can still be around on the others.
     *
     * <p>Turning the bits around puts every new worker in the middle of the biggest gap that's left: 0, a half, a quarter,
     * three quarters and so on. So there's no fixed number of workers, and each has as much room as possible.
     */
    static void entityNumbers(int worker) throws ReflectiveOperationException {
        int start = (Integer.reverse(worker) >>> 1) + ThreadLocalRandom.current().nextInt(1, 1 << 22);
        ((AtomicInteger) field(ServerLevel.class, "ENTITY_COUNTER").get(null)).set(start);
    }

    /**
     * After a teleport, Paper forgets the first move of a boat that the player steers. When the second one comes in the
     * same tick, it thinks that the boat went too far, and puts it back. Someone who only changes workers wasn't teleported.
     */
    static void notTeleported(ServerGamePacketListenerImpl player) {
        try {
            field(ServerGamePacketListenerImpl.class, "justTeleported").set(player, false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("This isn't the right version of Paper", e);
        }
    }

    private static void journal(RegionDataController data, Path dummy, Land land, boolean blocks) throws IOException, ReflectiveOperationException {
        RegionFileStorage storage = data.getCache();
        RegionStorageInfo info = (RegionStorageInfo) field(RegionFileStorage.class, "info").get(storage);
        List<Optional<RegionFile>> files = new ArrayList<>();
        for (int i = 0; i < (blocks ? AT_ONCE : 1); i++) files.add(Optional.of(new JournalFile(info, Files.createDirectories(dummy), land, blocks)));
        field(RegionFileStorage.class, "regionCache").set(storage, new NoFiles(files));
    }

    /**
     * Paper looks here for the file of every region first. They're all the same, but Paper only reads one chunk of each
     * at a time. If the storage is on another computer, every chunk takes a while, so each gets the next one.
     */
    private static final class NoFiles extends Long2ObjectLinkedOpenHashMap<Optional<RegionFile>> {
        private final List<Optional<RegionFile>> files;
        private final AtomicInteger next = new AtomicInteger();

        NoFiles(List<Optional<RegionFile>> files) {
            this.files = files;
        }

        private Optional<RegionFile> next() {
            return files.get(Math.floorMod(next.getAndIncrement(), files.size()));
        }

        @Override
        public Optional<RegionFile> get(long key) {
            return next();
        }

        @Override
        public Optional<RegionFile> getAndMoveToFirst(long key) {
            return next();
        }

        @Override
        public boolean containsKey(long key) {
            return true;
        }
    }

    /** Looks like a region file to Paper, but reads from the storage machine. Land does the saving, so it never writes. */
    private static final class JournalFile extends RegionFile {
        private final Land land;
        private final boolean blocks;

        JournalFile(RegionStorageInfo info, Path folder, Land land, boolean blocks) throws IOException {
            super(info, folder.resolve("unused.mca"), folder, false);
            this.land = land;
            this.blocks = blocks;
        }

        @Override
        public DataInputStream getChunkDataInputStream(net.minecraft.world.level.ChunkPos pos) throws IOException {
            return blocks ? land.read(new ChunkPos(Dimension.OVERWORLD, pos.x(), pos.z())) : null;
        }

        @Override
        public boolean doesChunkExist(net.minecraft.world.level.ChunkPos pos) {
            return blocks;
        }

        @Override
        public boolean hasChunk(net.minecraft.world.level.ChunkPos pos) {
            return blocks;
        }

        @Override
        protected void write(net.minecraft.world.level.ChunkPos pos, ByteBuffer data) {
            if (blocks) land.paperSaved(pos.pack());
        }

        @Override
        public void clear(net.minecraft.world.level.ChunkPos pos) {}
    }

    /** A chunk of air, for places that don't exist. */
    static DataInputStream nothing(ChunkPos pos, int bottomSection) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        tag.putInt("xPos", pos.x());
        tag.putInt("zPos", pos.z());
        tag.putInt("yPos", bottomSection);
        tag.putString("Status", "minecraft:full");
        tag.put("sections", new ListTag());
        return new DataInputStream(new ByteArrayInputStream(Store.write(tag)));
    }

    /** Only entities on this worker's own land tick, and players wherever they are. */
    private static final class Entities extends EntityTickList {
        private final Land land;

        Entities(Land land) {
            this.land = land;
        }

        @Override
        public void forEach(Consumer<Entity> action) {
            super.forEach(entity -> {
                if (!land.mayTick(entity)) return;
                long key = entity.chunkPosition().pack();
                long start = System.nanoTime();
                action.accept(entity);
                land.took(key, System.nanoTime() - start);
            });
        }
    }

    /** Furnaces, hoppers and so on. */
    private static final class Tickers extends ArrayList<TickingBlockEntity> {
        private final Land land;

        Tickers(Land land) {
            this.land = land;
        }

        @Override
        public boolean add(TickingBlockEntity ticker) {
            return super.add(new Ticker(land, ticker));
        }

        @Override
        public boolean addAll(Collection<? extends TickingBlockEntity> tickers) {
            for (TickingBlockEntity t : tickers) add(t);
            return !tickers.isEmpty();
        }
    }

    private record Ticker(Land land, TickingBlockEntity real) implements TickingBlockEntity {
        @Override
        public void tick() {
            BlockPos pos = real.getPos();
            if (!land.runs(pos)) return;
            long start = System.nanoTime();
            real.tick();
            land.took(Land.key(pos), System.nanoTime() - start);
        }

        @Override
        public boolean isRemoved() {
            return real.isRemoved();
        }

        @Override
        public BlockPos getPos() {
            return real.getPos();
        }

        @Override
        public String getType() {
            return real.getType();
        }

        /** Paper keeps removed ones in a set by identity, and so does this. */
        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    /**
     * "The block next to you changed." Only blocks that run here react to it. The others' worker hears about the
     * change too, and lets them react there. Otherwise a torch would fall off twice.
     */
    private static final class Neighbors extends CollectingNeighborUpdater {
        private final Land land;

        Neighbors(Level level, int most, Land land) {
            super(level, most);
            this.land = land;
        }

        @Override
        public void shapeUpdate(Direction side, BlockState neighbor, BlockPos pos, BlockPos neighborPos, int flags, int left) {
            if (land.runs(pos)) super.shapeUpdate(side, neighbor, pos, neighborPos, flags, left);
        }

        @Override
        public void neighborChanged(BlockPos pos, Block block, Orientation orientation) {
            if (land.runs(pos)) super.neighborChanged(pos, block, orientation);
        }

        @Override
        public void neighborChanged(BlockState state, BlockPos pos, Block block, Orientation orientation, boolean moved) {
            if (land.runs(pos)) super.neighborChanged(state, pos, block, orientation, moved);
        }

        @Override
        public void updateNeighborsAtExceptFromFacing(BlockPos pos, Block block, Direction except, Orientation orientation) {
            if (land.runsAround(pos)) {
                super.updateNeighborsAtExceptFromFacing(pos, block, except, orientation);
                return;
            }
            for (Direction d : UPDATE_ORDER) if (d != except) neighborChanged(pos.relative(d), block, orientation);
        }
    }
}
