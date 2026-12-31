package dev.crosscurrent.paper;

import dev.crosscurrent.core.ChunkPos;
import dev.crosscurrent.protocol.Message;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** A loaded chunk. It either runs here, or it's a view of what another worker or the storage has. */
final class LandChunk {
    final LevelChunk chunk;
    final ChunkPos pos;
    final long key;

    /** It ticks, can be changed, and gets saved. */
    boolean running;
    /** The lease it runs under. */
    long version;
    /** Goes up whenever it's loaded again, so late answers to older questions can be ignored. */
    int sync;
    /** Which bytes from the storage it was last made of. */
    long seen;
    boolean savedOnce;
    /** How long its mobs, players and machines took since it was last asked. */
    long nanos;
    /** What was last saved of its mobs and items. */
    long savedEntities;

    /** For a view: the worker that runs it, or null. */
    String owner;
    /** For a view: it's exactly what the owner has. */
    boolean synced;
    /** For a view: a player here is so close that it should run at the owner. */
    boolean hold;
    boolean syncedBefore;
    /** There is no such chunk in the storage. */
    boolean missing;
    final List<Message.Blocks> waiting = new ArrayList<>();

    /** Running: blocks that changed since the last tick. */
    final IntLinkedOpenHashSet changed = new IntLinkedOpenHashSet();
    /** View: what blocks were before something here changed them. */
    final Int2ObjectLinkedOpenHashMap<BlockState> before = new Int2ObjectLinkedOpenHashMap<>();

    LandChunk(LevelChunk chunk, ChunkPos pos) {
        this.chunk = chunk;
        this.pos = pos;
        this.key = net.minecraft.world.level.ChunkPos.pack(pos.x(), pos.z());
    }

    BlockPos block(int position) {
        return new BlockPos(pos.x() * 16 + (position & 15), chunk.getMinY() + (position >> 8), pos.z() * 16 + (position >> 4 & 15));
    }

    BlockState state(int position) {
        return chunk.getBlockState(position & 15, chunk.getMinY() + (position >> 8), position >> 4 & 15);
    }
}
