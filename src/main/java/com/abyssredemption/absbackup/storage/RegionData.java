package com.abyssredemption.absbackup.storage;

import com.abyssredemption.absbackup.BackupProblem;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.dimension.DimensionType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class RegionData {
    public static final String TERRAIN = "region";
    private static final String ENTITIES = "entities";
    private static final String POI = "poi";

    private RegionData() {}

    public static Map<ChunkPos, CompoundTag> read(Path world, ResourceKey<Level> dimension,
                                                   Collection<ChunkPos> positions) throws IOException {
        Path folder = DimensionType.getStorageFolder(dimension, world);
        Map<ChunkPos, CompoundTag> terrain = readFiles(folder.resolve(TERRAIN),
                storage(dimension, TERRAIN), positions);
        Map<ChunkPos, CompoundTag> packed = new LinkedHashMap<>();
        for (var entry : terrain.entrySet()) {
            if (isFull(entry.getValue())) {
                var data = new CompoundTag();
                data.put(TERRAIN, entry.getValue());
                packed.put(entry.getKey(), data);
            }
        }
        for (String type : Set.of(ENTITIES, POI)) {
            readFiles(folder.resolve(type), storage(dimension, type), packed.keySet())
                    .forEach((pos, value) -> packed.get(pos).put(type, value));
        }
        return packed;
    }

    private static Map<ChunkPos, CompoundTag> readFiles(Path folder, RegionStorageInfo info,
                                                        Collection<ChunkPos> positions) throws IOException {
        Map<ChunkPos, CompoundTag> result = new LinkedHashMap<>();
        Map<ChunkPos, RegionFile> regions = new LinkedHashMap<>();
        try {
            for (ChunkPos pos : positions) {
                var coordinate = new ChunkPos(pos.getRegionX(), pos.getRegionZ());
                if (!regions.containsKey(coordinate)) {
                    Path file = folder.resolve("r." + coordinate.x() + "." + coordinate.z() + ".mca");
                    regions.put(coordinate, Files.isRegularFile(file) ? new RegionFile(info, file, folder, false) : null);
                }
                RegionFile region = regions.get(coordinate);
                if (region != null && region.hasChunk(pos)) {
                    try (var in = region.getChunkDataInputStream(pos)) {
                        if (in == null) {
                            throw new BackupProblem("unreadable_chunk", "Could not read saved chunk %s.", pos.toString());
                        }
                        result.put(pos, NbtIo.read(in, NbtAccounter.create(Archives.NBT_LIMIT)));
                    }
                }
            }
            return result;
        } finally {
            IOException failure = null;
            for (RegionFile region : regions.values()) {
                if (region != null) {
                    try {
                        region.close();
                    } catch (IOException error) {
                        if (failure == null) {
                            failure = error;
                        } else {
                            failure.addSuppressed(error);
                        }
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    public static void applyOffline(Path world, ResourceKey<Level> dimension,
                                    Map<ChunkPos, CompoundTag> replacements) throws IOException {
        Path folder = DimensionType.getStorageFolder(dimension, world);
        for (var entry : replacements.entrySet()) {
            checkTerrain(entry.getKey(), entry.getValue().getCompoundOrEmpty(TERRAIN));
        }
        for (String type : Set.of(TERRAIN, ENTITIES, POI)) {
            try (var regions = new RegionFileStorage(storage(dimension, type), folder.resolve(type), true)) {
                for (var replacement : replacements.entrySet()) {
                    regions.write(replacement.getKey(), replacement.getValue().getCompound(type).orElse(null));
                }
                regions.flush();
            }
        }
    }

    public static boolean isFull(CompoundTag terrain) {
        // Minecraft 26.4 renamed the stored chunk status to lowercase.
        if (terrain.contains("Status") && !terrain.contains("status")
                && terrain.getIntOr("DataVersion", -1) < SharedConstants.getCurrentVersion().dataVersion().version()) {
            return terrain.read("Status", ChunkStatus.CODEC).orElse(ChunkStatus.EMPTY) == ChunkStatus.FULL;
        }
        return SerializableChunkData.getChunkStatusFromTag(terrain) == ChunkStatus.FULL;
    }

    public static CompoundTag upgradeTerrain(ServerLevel level, CompoundTag terrain) {
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (terrain.getIntOr("DataVersion", -1) >= currentVersion) {
            return terrain;
        }
        var chunks = level.getChunkSource();
        CompoundTag context = ChunkMap.getChunkDataFixContextTag(level.dimension(),
                chunks.getGenerator().getTypeNameForDataFixer());
        return chunks.chunkMap.upgradeChunkTag(terrain.copy(), -1, context, currentVersion);
    }

    public static void checkTerrain(ChunkPos expected, CompoundTag terrain) throws IOException {
        if (!isFull(terrain)
                || terrain.getIntOr("xPos", Integer.MAX_VALUE) != expected.x()
                || terrain.getIntOr("zPos", Integer.MAX_VALUE) != expected.z()) {
            throw new BackupProblem("invalid_terrain", "Invalid terrain data for chunk %s.", expected.toString());
        }
    }

    public static RegionStorageInfo storage(ResourceKey<Level> dimension, String type) {
        return new RegionStorageInfo("AbsBackup", dimension, type);
    }
}
