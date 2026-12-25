package com.abyssredemption.absbackup.mixin;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LevelChunk.class)
public interface LevelChunkAccessor {
    @Mutable
    @Accessor("blockTicks")
    void absbackup$setBlockTicks(LevelChunkTicks<Block> ticks);

    @Mutable
    @Accessor("fluidTicks")
    void absbackup$setFluidTicks(LevelChunkTicks<Fluid> ticks);
}
