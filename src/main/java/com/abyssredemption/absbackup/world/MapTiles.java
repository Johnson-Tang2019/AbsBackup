package com.abyssredemption.absbackup.world;

import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Wire;
import com.abyssredemption.absbackup.storage.RegionData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

final class MapTiles {
    private MapTiles() {}

    static CompletableFuture<int[]> sample(ServerLevel level, ChunkArea area, Executor executor) {
        var chunks = level.getChunkSource();
        LevelHeightAccessor height = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
        PalettedContainerFactory factory = PalettedContainerFactory.create(level.registryAccess());
        int ceiling = level.dimensionType().hasCeiling()
                ? level.getMinY() + level.dimensionType().logicalHeight() - 10 : level.getMaxY();
        int[] colors = new int[(int) area.size() * Wire.TILE_PIXELS];
        List<CompletableFuture<Void>> background = new ArrayList<>();
        int index = 0;
        for (ChunkPos pos : area.positions(ChunkArea.MAX_MAP_CHUNKS)) {
            int start = index;
            index += Wire.TILE_PIXELS;
            var loaded = chunks.getChunkNow(pos.x(), pos.z());
            if (loaded != null) {
                write(colors, start, loaded.getSections(), height.getMinY(), ceiling);
            } else {
                CompletableFuture<Optional<CompoundTag>> read = chunks.chunkMap.read(pos);
                background.add(read.thenAcceptAsync(tag -> tag.filter(RegionData::isFull).ifPresent(nbt -> {
                    SerializableChunkData data = SerializableChunkData.parse(height, factory,
                            RegionData.upgradeTerrain(level, nbt));
                    if (data != null) {
                        write(colors, start, sections(data, height, factory), height.getMinY(), ceiling);
                    }
                }), executor));
            }
        }
        return CompletableFuture.allOf(background.toArray(CompletableFuture[]::new)).thenApply(ignored -> colors);
    }

    static LevelChunkSection[] sections(SerializableChunkData data, LevelHeightAccessor height,
                                       PalettedContainerFactory factory) {
        var sections = new LevelChunkSection[height.getSectionsCount()];
        for (var section : data.sectionData()) {
            int index = height.getSectionIndexFromSectionY(section.y());
            if (index >= 0 && index < sections.length) {
                sections[index] = section.chunkSection();
            }
        }
        for (int index = 0; index < sections.length; index++) {
            if (sections[index] == null) {
                sections[index] = new LevelChunkSection(factory);
            }
        }
        return sections;
    }

    private static void write(int[] colors, int start, LevelChunkSection[] sections, int minY, int ceiling) {
        for (int z = 0; z < Wire.TILE_EDGE; z++) {
            for (int x = 0; x < Wire.TILE_EDGE; x++) {
                int localX = x * 4 + 2;
                int localZ = z * 4 + 2;
                int color = color(sections, minY, ceiling, localX, localZ);
                colors[start + z * Wire.TILE_EDGE + x] = color;
            }
        }
    }

    private static int color(LevelChunkSection[] sections, int minY, int ceiling, int x, int z) {
        int end = Math.min(ceiling, minY + sections.length * 16 - 1);
        for (int y = end; y >= minY; y--) {
            LevelChunkSection section = sections[(y - minY) >> 4];
            if (section.hasOnlyAir()) {
                y = (y - minY & ~15) + minY;
                continue;
            }
            var state = section.getBlockState(x, SectionPos.sectionRelative(y), z);
            MapColor color = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (color != MapColor.NONE) {
                return 0xFF000000 | color.col;
            }
        }
        return 0xFF243343;
    }
}
