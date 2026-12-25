package com.abyssredemption.absbackup.world;

import com.abyssredemption.absbackup.AbsBackup;
import com.abyssredemption.absbackup.BackupProblem;
import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Snapshot;
import com.abyssredemption.absbackup.mixin.ChunkAccessAccessor;
import com.abyssredemption.absbackup.mixin.LevelChunkAccessor;
import com.abyssredemption.absbackup.storage.RegionData;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.LevelChunkTicks;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class HotRestore {
    private static final int LIGHT_UPDATE_LIMIT = 40_000;

    private HotRestore() {}

    static CompletableFuture<Component> apply(WorldBackups backups, ServerLevel level, ChunkArea area,
                                              Map<ChunkPos, CompoundTag> requested, Snapshot source) throws IOException {
        if (level == null) {
            throw new BackupProblem("restore_dimension", "The dimension required for this restore is unavailable.");
        }
        List<ChunkPos> unloaded = requested.keySet().stream().filter(pos -> level.getChunkSource()
                .getChunkNow(pos.x(), pos.z()) == null).toList();
        if (!unloaded.isEmpty() && RegionData.read(backups.world(), level.dimension(), unloaded).size() != unloaded.size()) {
            throw new BackupProblem("missing_live_chunks", "The live world is missing selected chunks. Restore a cold copy.");
        }
        Map<ChunkPos, LevelChunk> live = new LinkedHashMap<>();
        for (ChunkPos pos : requested.keySet()) {
            live.put(pos, level.getChunk(pos.x(), pos.z()));
        }
        backups.flushWorld();
        Map<ChunkPos, CompoundTag> before = RegionData.read(backups.world(), level.dimension(), live.keySet());
        if (before.size() != live.size()) {
            throw new BackupProblem("undo_capture", "Could not capture all selected chunks for the undo snapshot.");
        }

        var factory = PalettedContainerFactory.create(level.registryAccess());
        List<Change> changes = new ArrayList<>(live.size());
        int lightChanges = 0;
        for (var entry : live.entrySet()) {
            ChunkPos pos = entry.getKey();
            LevelChunk chunk = entry.getValue();
            Prepared oldState = prepare(level, pos, before.get(pos), factory);
            Prepared newState = prepare(level, pos, requested.get(pos), factory);
            Change change = compare(chunk, oldState, newState);
            lightChanges += change.light().size();
            if (lightChanges > LIGHT_UPDATE_LIMIT) {
                throw new BackupProblem("light_limit",
                        "Too many lighting changes for a live restore. Select a smaller area or restore a cold copy.");
            }
            changes.add(change);
        }
        Map<ServerPlayer, Vec3> destinations = destinations(level, live.keySet());
        Snapshot undo = backups.repository().saveRegion(Snapshot.Kind.UNDO, backups.worldName(),
                "Before " + source.shortId(), level.dimension().identifier().toString(), area, before);

        int started = 0;
        try {
            for (ServerPlayer player : level.players()) {
                if (player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
            }
            for (var entry : destinations.entrySet()) {
                ServerPlayer player = entry.getKey();
                Vec3 safe = entry.getValue();
                player.stopRiding();
                player.stopFallFlying();
                player.setDeltaMovement(Vec3.ZERO);
                player.resetFallDistance();
                if (!player.teleportTo(level, safe.x, safe.y, safe.z, Set.of(), player.getYRot(), player.getXRot(), true)) {
                    throw new BackupProblem("evacuation", "Could not move %s to safety.", player.getScoreboardName());
                }
            }
            for (Change change : changes) {
                started++;
                install(level, change, false);
            }
            sync(level, changes);
            backups.flushWorld();
        } catch (IOException | RuntimeException error) {
            List<Change> attempted = changes.subList(0, started);
            try {
                for (Change change : attempted) {
                    install(level, change, true);
                }
                sync(level, attempted);
                backups.flushWorld();
            } catch (IOException | RuntimeException recovery) {
                error.addSuppressed(recovery);
                AbsBackup.LOGGER.error("Undo snapshot {} remains available for cold recovery", undo.id(), error);
                throw new BackupProblem(error, "recovery_incomplete", "Live recovery incomplete. Restore a cold copy from undo snapshot %s.",
                        undo.id().toString());
            }
            throw new BackupProblem(error, "restore_reverted", "Live restore was reverted. Undo snapshot %s.", undo.id().toString());
        }
        return CompletableFuture.completedFuture(Component.translatableWithFallback("absbackup.restored_hot",
                "Restored %s chunks. Undo %s. Moved %s players.", changes.size(),
                undo.id().toString(), destinations.size()));
    }

    private static Prepared prepare(ServerLevel level, ChunkPos pos, CompoundTag record,
                                    PalettedContainerFactory factory) throws IOException {
        var terrain = record.getCompoundOrEmpty(RegionData.TERRAIN);
        RegionData.checkTerrain(pos, terrain);
        checkVersion(pos, terrain);
        SerializableChunkData data = SerializableChunkData.parse(level, factory, terrain);
        if (data == null || data.minSectionY() != level.getMinSectionY()) {
            throw new BackupProblem("vertical_layout", "Chunk %s has an incompatible vertical layout.", pos.toString());
        }
        LevelChunkSection[] sections = MapTiles.sections(data, level, factory);
        var entities = new ArrayList<BlockEntity>();
        var points = new HashMap<BlockPos, Boolean>();
        for (CompoundTag tag : data.blockEntities()) {
            BlockPos point = BlockEntity.getPosFromTag(pos, tag);
            if (!pos.contains(point) || level.isOutsideBuildHeight(point) || points.put(point, true) != null) {
                throw new BackupProblem("invalid_block_entity", "Invalid block entity at %s.", point.toShortString());
            }
            var state = sections[level.getSectionIndex(point.getY())]
                    .getBlockState(SectionPos.sectionRelative(point.getX()), SectionPos.sectionRelative(point.getY()),
                            SectionPos.sectionRelative(point.getZ()));
            BlockEntity entity;
            if ("DUMMY".equals(tag.getStringOr("id", "")) && state.getBlock() instanceof EntityBlock block) {
                entity = block.newBlockEntity(point, state);
            } else {
                entity = BlockEntity.loadStatic(point, state, tag, level.registryAccess());
            }
            if (entity == null || !entity.isValidBlockState(state)) {
                throw new BackupProblem("load_block_entity", "Could not load the block entity at %s.", point.toShortString());
            }
            entities.add(entity);
        }
        for (var tick : data.packedTicks().blocks()) {
            validateTick(level, pos, tick.pos());
        }
        for (var tick : data.packedTicks().fluids()) {
            validateTick(level, pos, tick.pos());
        }
        return new Prepared(sections, entities, data.packedTicks(), data.inhabitedTime());
    }

    static void checkVersion(ChunkPos pos, CompoundTag terrain) throws IOException {
        if (terrain.getIntOr("DataVersion", -1) != SharedConstants.getCurrentVersion().dataVersion().version()) {
            throw new BackupProblem("incompatible_chunk_version",
                    "Chunk %s cannot be hot-restored with this Minecraft version. Use a cold copy.", pos.toString());
        }
    }

    private static void validateTick(ServerLevel level, ChunkPos chunk, BlockPos pos) throws IOException {
        if (!chunk.contains(pos) || level.isOutsideBuildHeight(pos)) {
            throw new BackupProblem("invalid_tick", "Invalid scheduled tick at %s.", pos.toShortString());
        }
    }

    private static Change compare(LevelChunk chunk, Prepared before, Prepared target) {
        List<BlockPos> light = new ArrayList<>();
        List<PoiChange> points = new ArrayList<>();
        ChunkPos pos = chunk.getPos();
        for (int index = 0; index < before.sections().length; index++) {
            LevelChunkSection oldSection = before.sections()[index];
            LevelChunkSection newSection = target.sections()[index];
            if (oldSection.hasOnlyAir() && newSection.hasOnlyAir()) {
                continue;
            }
            int base = SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(index));
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        var oldBlock = oldSection.getBlockState(x, y, z);
                        var newBlock = newSection.getBlockState(x, y, z);
                        if (oldBlock == newBlock) {
                            continue;
                        }
                        BlockPos point = pos.getBlockAt(x, base + y, z);
                        if (LightEngine.hasDifferentLightProperties(oldBlock, newBlock)) {
                            light.add(point);
                        }
                        var oldPoi = PoiTypes.forState(oldBlock).orElse(null);
                        var newPoi = PoiTypes.forState(newBlock).orElse(null);
                        if (!Objects.equals(oldPoi, newPoi)) {
                            points.add(new PoiChange(point, newPoi, oldPoi));
                        }
                    }
                }
            }
        }
        return new Change(chunk, before, target, light, points);
    }

    private static void install(ServerLevel level, Change change, boolean undo) {
        LevelChunk chunk = change.chunk();
        Prepared state = undo ? change.before() : change.target();
        List.copyOf(chunk.getBlockEntities().keySet()).forEach(chunk::removeBlockEntity);
        ((ChunkAccessAccessor) chunk).absbackup$pendingBlockEntities().clear();

        var sections = chunk.getSections();
        var lighting = level.getChunkSource().getLightEngine();
        for (int index = 0; index < sections.length; index++) {
            boolean wasEmpty = sections[index].hasOnlyAir();
            sections[index] = state.sections()[index];
            if (wasEmpty != sections[index].hasOnlyAir()) {
                lighting.updateSectionStatus(SectionPos.of(chunk.getPos(), chunk.getSectionYFromSectionIndex(index)),
                        sections[index].hasOnlyAir());
            }
        }
        Heightmap.primeHeightmaps(chunk, EnumSet.allOf(Heightmap.Types.class));
        chunk.initializeLightSources();
        change.light().forEach(lighting::checkBlock);
        for (PoiChange point : change.points()) {
            var manager = level.getPoiManager();
            var type = undo ? point.before() : point.target();
            var current = manager.getType(point.pos()).orElse(null);
            if (!Objects.equals(type, current)) {
                if (current != null) {
                    manager.remove(point.pos());
                }
                if (type != null) {
                    manager.add(point.pos(), type);
                }
            }
        }
        for (BlockEntity entity : state.entities()) {
            chunk.addAndRegisterBlockEntity(entity);
        }

        chunk.unregisterTickContainerFromLevel(level);
        var access = (LevelChunkAccessor) chunk;
        access.absbackup$setBlockTicks(new LevelChunkTicks<>(state.ticks().blocks()));
        access.absbackup$setFluidTicks(new LevelChunkTicks<>(state.ticks().fluids()));
        chunk.unpackTicks(level.getGameTime());
        chunk.registerTickContainerInLevel(level);
        chunk.setInhabitedTime(state.inhabitedTime());
        chunk.markUnsaved();
    }

    private static void sync(ServerLevel level, List<Change> changes) throws IOException {
        var chunks = level.getChunkSource();
        var lighting = chunks.getLightEngine();
        var fences = changes.stream().map(change -> {
            ChunkPos pos = change.chunk().getPos();
            return lighting.waitForPendingTasks(pos.x(), pos.z());
        }).toArray(CompletableFuture[]::new);
        var complete = CompletableFuture.allOf(fences);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (true) {
            lighting.tryScheduleUpdate();
            try {
                complete.get(10, TimeUnit.MILLISECONDS);
                break;
            } catch (TimeoutException error) {
                if (System.nanoTime() >= deadline) {
                    throw new BackupProblem(error, "light_timeout", "Chunk lighting synchronization timed out.");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new BackupProblem(error, "light_interrupted", "Chunk lighting synchronization was interrupted.");
            } catch (ExecutionException error) {
                throw new BackupProblem(error, "light_sync", "Could not synchronize chunk lighting.");
            }
        }
        for (Change change : changes) {
            LevelChunk chunk = change.chunk();
            var players = chunks.chunkMap.getPlayers(chunk.getPos(), false);
            if (!players.isEmpty()) {
                var packet = new ClientboundLevelChunkWithLightPacket(chunk, lighting, null, null);
                players.forEach(player -> player.connection.send(packet));
            }
        }
    }

    private static Map<ServerPlayer, Vec3> destinations(ServerLevel level, Set<ChunkPos> changes) throws IOException {
        Map<ServerPlayer, Vec3> result = new LinkedHashMap<>();
        for (ServerPlayer player : level.players()) {
            if (!player.isAlive()) {
                continue;
            }
            var bounds = player.getBoundingBox();
            if (changes.stream().noneMatch(pos -> bounds.maxX >= pos.getMinBlockX() && bounds.minX <= pos.getMaxBlockX() + 1
                    && bounds.maxZ >= pos.getMinBlockZ() && bounds.minZ <= pos.getMaxBlockZ() + 1)) {
                continue;
            }
            Vec3 dest = findSafePosition(level, player, changes);
            if (dest == null) {
                throw new BackupProblem("no_safe_position", "No safe position outside the selection was found for %s.",
                        player.getScoreboardName());
            }
            result.put(player, dest);
        }
        return result;
    }

    private static Vec3 findSafePosition(ServerLevel level, ServerPlayer player, Set<ChunkPos> changes) {
        ChunkPos center = player.chunkPosition();
        int startY = Math.clamp(player.getBlockY(), level.getMinY() + 1, level.getMaxY() - 2);
        for (int radius = 1; radius <= 10; radius++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                        continue;
                    }
                    var pos = new ChunkPos(center.x() + dx, center.z() + dz);
                    if (changes.contains(pos) || level.getChunkSource().getChunkNow(pos.x(), pos.z()) == null) {
                        continue;
                    }
                    int x = pos.getMiddleBlockX();
                    int z = pos.getMiddleBlockZ();
                    for (int step = 0; step <= 128; step++) {
                        int y = startY + ((step & 1) == 0 ? step / 2 : -(step + 1) / 2);
                        Vec3 safe = safeAt(level, player, new BlockPos(x, y, z));
                        if (safe != null) {
                            return safe;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Vec3 safeAt(ServerLevel level, ServerPlayer player, BlockPos feet) {
        if (feet.getY() <= level.getMinY() || feet.getY() + 1 >= level.getMaxY()
                || !level.getWorldBorder().isWithinBounds(feet)
                || !level.getBlockState(feet).isAir() || !level.getBlockState(feet.above()).isAir()) {
            return null;
        }
        BlockPos below = feet.below();
        var floor = level.getBlockState(below);
        if (!floor.getFluidState().isEmpty() || floor.is(BlockTags.DANGEROUS_FOR_TELEPORTATION)
                || floor.is(Blocks.POWDER_SNOW) || !floor.isFaceSturdy(level, below, Direction.UP)) {
            return null;
        }
        Vec3 dest = Vec3.atBottomCenterOf(feet);
        return level.noCollision(player, player.getBoundingBox().move(dest.subtract(player.position()))) ? dest : null;
    }

    private record Prepared(LevelChunkSection[] sections, List<BlockEntity> entities, ChunkAccess.PackedTicks ticks,
                            long inhabitedTime) {}

    private record Change(LevelChunk chunk, Prepared before, Prepared target, List<BlockPos> light,
                          List<PoiChange> points) {}

    private record PoiChange(BlockPos pos, Holder<PoiType> target, Holder<PoiType> before) {}
}
