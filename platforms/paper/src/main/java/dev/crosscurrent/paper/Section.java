package dev.crosscurrent.paper;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/** 16 x 16 x 16 blocks that tell Land about every change, whatever caused it. */
final class Section extends LevelChunkSection {
    private final Land land;
    private final LandChunk chunk;
    private final int bottom;

    @SuppressWarnings("unchecked")
    private Section(LevelChunkSection from, Land land, LandChunk chunk, int index) {
        super(from.getStates(), (PalettedContainer<Holder<Biome>>) from.getBiomes());
        this.land = land;
        this.chunk = chunk;
        this.bottom = index << 12;
    }

    static void watch(Land land, LandChunk chunk) {
        LevelChunkSection[] sections = chunk.chunk.getSections();
        for (int i = 0; i < sections.length; i++) sections[i] = new Section(sections[i], land, chunk, i);
    }

    @Override
    public BlockState setBlockState(int x, int y, int z, BlockState state, boolean lock) {
        BlockState before = super.setBlockState(x, y, z, state, lock);
        if (before != state) land.changed(chunk, bottom | y << 8 | z << 4 | x, before);
        return before;
    }
}
