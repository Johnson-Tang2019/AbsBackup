package com.abyssredemption.absbackup.world;

import com.abyssredemption.absbackup.AbsBackup;
import com.abyssredemption.absbackup.BackupProblem;
import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Snapshot;
import com.abyssredemption.absbackup.Wire;
import com.abyssredemption.absbackup.storage.Archives;
import com.abyssredemption.absbackup.storage.BackupRepository;
import com.abyssredemption.absbackup.storage.RegionData;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class WorldBackups implements AutoCloseable {
    private final MinecraftServer server;
    private final Path home;
    private final Path world;
    private final String worldName;
    private final BackupRepository repository;
    private final ExecutorService jobs = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .daemon().name("AbsBackup storage").factory());
    private final ExecutorService maps = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .daemon().name("AbsBackup map").factory());
    private boolean busy;
    private boolean mapping;

    public WorldBackups(MinecraftServer server, Path home) throws IOException {
        this.server = server;
        this.home = home;
        world = server.getWorldPath(LevelResource.ROOT).toRealPath();
        worldName = limit(server.getWorldData().getLevelName(), 128);
        repository = BackupRepository.forWorld(home, world);
    }

    public void handle(Wire.Request request, Consumer<Wire.Reply> reply, Consumer<Wire.Tiles> tiles) {
        if (request.action() == Wire.Action.MAP) {
            sendMap(request, reply, tiles);
            return;
        }
        if (request.action() == Wire.Action.LIST) {
            list(request, reply);
            return;
        }
        if (busy) {
            reply.accept(response(request, false, busyMessage()));
            return;
        }
        busy = true;
        try {
            CompletableFuture<Component> running = switch (request.action()) {
                case REGION -> backupRegion(request);
                case WORLD -> backupWorld(request.label());
                case EXPORT_WORLD -> io(() -> {
                    Path file = repository.exportWorldZip(request.snapshot(), home);
                    return Component.translatableWithFallback("absbackup.zip_saved",
                            "Full save exported to %s.", "absbackup/exports/" + file.getFileName());
                });
                case COLD -> restoreCopy(request);
                case HOT -> restoreHot(request);
                case DELETE -> io(() -> {
                    repository.delete(request.snapshot());
                    return Component.translatableWithFallback("absbackup.deleted", "Snapshot %s deleted.", request.snapshot().toString());
                });
                default -> throw new IllegalArgumentException("Unsupported operation");
            };
            running.whenComplete((message, error) -> server.execute(() -> {
                busy = false;
                reply.accept(error == null ? response(request, true, message) : failure(request, error));
            }));
        } catch (IOException | RuntimeException error) {
            busy = false;
            reply.accept(failure(request, error));
        }
    }

    private CompletableFuture<Component> backupRegion(Wire.Request request) throws IOException {
        ServerLevel level = level(request.dimension());
        ChunkArea area = requireArea(request.area());
        flushWorld();
        Map<ChunkPos, CompoundTag> chunks = RegionData.read(world, level.dimension(),
                area.positions(ChunkArea.MAX_BACKUP_CHUNKS));
        if (chunks.isEmpty()) {
            throw new BackupProblem("no_full_chunks", "The selection contains no saved full chunks.");
        }
        return io(() -> {
            Snapshot info = repository.saveRegion(Snapshot.Kind.REGION, worldName, label(request.label()),
                    request.dimension(), area, chunks);
            return Component.translatableWithFallback("absbackup.saved_region", "Snapshot %s saved (%s of %s chunks).",
                    info.id().toString(), info.chunks(), (int) area.size());
        });
    }

    private CompletableFuture<Component> backupWorld(String label) throws IOException {
        Path stage = stageWorld();
        return io(() -> {
            try {
                Snapshot info = repository.saveArchive(Snapshot.Kind.WORLD, worldName, label(label), stage);
                return Component.translatableWithFallback("absbackup.saved_world", "World snapshot %s saved.", info.id().toString());
            } finally {
                Archives.removeTree(stage);
            }
        });
    }

    private CompletableFuture<Component> restoreCopy(Wire.Request request) {
        return io(() -> repository.find(request.snapshot())).thenComposeAsync(info -> {
            try {
                if (request.area() == null && info.kind() == Snapshot.Kind.WORLD) {
                    return io(() -> exported(repository.export(info.id(), destination(info))));
                }
                return restoreRegionalCopy(request, info);
            } catch (IOException error) {
                return CompletableFuture.failedFuture(error);
            }
        }, server);
    }

    private CompletableFuture<Component> restoreRegionalCopy(Wire.Request request, Snapshot info) throws IOException {
        Target target = target(request, info);
        return io(() -> readTarget(target, true)).thenComposeAsync(chunks -> {
            try {
                Path destination = destination(info);
                Files.createDirectories(destination.getParent());
                Path stage = stageWorld();
                return io(() -> {
                    try {
                        RegionData.applyOffline(stage, target.dimension(), chunks);
                        return exported(Files.move(stage, destination, StandardCopyOption.ATOMIC_MOVE));
                    } finally {
                        Archives.removeTree(stage);
                    }
                });
            } catch (IOException error) {
                return CompletableFuture.failedFuture(error);
            }
        }, server);
    }

    private CompletableFuture<Component> restoreHot(Wire.Request request) {
        return io(() -> repository.find(request.snapshot())).thenComposeAsync(info -> {
            try {
                Target target = target(request, info);
                ServerLevel level = server.getLevel(target.dimension());
                return io(() -> readTarget(target, false)).thenComposeAsync(chunks -> {
                    try {
                        return HotRestore.apply(this, level, target.area(), chunks, info);
                    } catch (IOException error) {
                        return CompletableFuture.failedFuture(error);
                    }
                }, server);
            } catch (IOException error) {
                return CompletableFuture.failedFuture(error);
            }
        }, server);
    }

    private Target target(Wire.Request request, Snapshot info) throws IOException {
        ChunkArea area = requireArea(request.area() == null ? info.area() : request.area());
        String dimension = info.kind() == Snapshot.Kind.WORLD ? request.dimension() : info.dimension();
        if (!request.dimension().isEmpty() && !request.dimension().equals(dimension)) {
            throw new BackupProblem("snapshot_dimension", "This backup belongs to dimension %s.", dimension);
        }
        ResourceKey<Level> key = level(dimension).dimension();
        return new Target(info, area, key, request.area() != null || info.kind() == Snapshot.Kind.WORLD);
    }

    private Map<ChunkPos, CompoundTag> readTarget(Target target, boolean cold) throws IOException {
        List<ChunkPos> positions = target.area().positions(ChunkArea.MAX_BACKUP_CHUNKS);
        Map<ChunkPos, CompoundTag> data;
        if (target.info().kind() == Snapshot.Kind.WORLD) {
            Path relative = world.relativize(DimensionType.getStorageFolder(target.dimension(), world));
            data = new LinkedHashMap<>();
            Path areaRoot = relative.resolve(RegionData.TERRAIN);
            var terrain = Archives.readWorldChunks(repository.archive(target.info().id()), repository.root(),
                    Archives.name(areaRoot), RegionData.storage(target.dimension(), RegionData.TERRAIN), positions);
            terrain.forEach((pos, tag) -> {
                if (RegionData.isFull(tag)) {
                    var pack = new CompoundTag();
                    pack.put(RegionData.TERRAIN, tag);
                    data.put(pos, pack);
                }
            });
            if (cold) {
                for (String type : List.of("entities", "poi")) {
                    Archives.readWorldChunks(repository.archive(target.info().id()), repository.root(),
                            Archives.name(relative.resolve(type)), RegionData.storage(target.dimension(), type), data.keySet())
                            .forEach((pos, tag) -> data.get(pos).put(type, tag));
                }
            }
        } else {
            data = repository.readRegion(target.info().id(), positions);
        }
        if (data.isEmpty() || (target.strict() && data.size() != positions.size())) {
            throw new BackupProblem("missing_snapshot_chunks", "The snapshot contains %s of %s selected chunks.",
                    data.size(), positions.size());
        }
        for (var entry : data.entrySet()) {
            CompoundTag terrain = entry.getValue().getCompoundOrEmpty(RegionData.TERRAIN);
            RegionData.checkTerrain(entry.getKey(), terrain);
            if (!cold) {
                HotRestore.checkVersion(entry.getKey(), terrain);
            }
        }
        return data;
    }

    private void list(Wire.Request request, Consumer<Wire.Reply> reply) {
        if (busy || request.page() < 0 || request.page() > 100_000) {
            reply.accept(response(request, false, busyMessage()));
            return;
        }
        List<String> dimensions = server.levelKeys().stream().map(key -> key.identifier().toString())
                .filter(name -> name.length() <= 128).sorted().limit(128).toList();
        io(repository::list).whenComplete((rows, error) -> server.execute(() -> {
            if (error != null) {
                reply.accept(failure(request, error));
                return;
            }
            int start = Math.min(request.page() * Wire.PAGE_SIZE, rows.size());
            int end = Math.min(start + Wire.PAGE_SIZE, rows.size());
            reply.accept(new Wire.Reply(request.sequence(), request.action(), true, Component.empty(),
                    request.page(), end < rows.size(), rows.subList(start, end), dimensions));
        }));
    }

    private void sendMap(Wire.Request request, Consumer<Wire.Reply> reply, Consumer<Wire.Tiles> tiles) {
        if (mapping || request.area() == null || !request.area().valid(ChunkArea.MAX_MAP_CHUNKS)) {
            reply.accept(response(request, false, Component.translatable("absbackup.map_busy")));
            return;
        }
        try {
            ServerLevel level = level(request.dimension());
            var future = MapTiles.sample(level, request.area(), maps);
            mapping = true;
            future.whenComplete((pixels, error) -> server.execute(() -> {
                mapping = false;
                if (error == null) {
                    tiles.accept(new Wire.Tiles(request.sequence(), request.dimension(), request.area(), pixels));
                } else {
                    reply.accept(failure(request, error));
                }
            }));
        } catch (IOException | RuntimeException error) {
            reply.accept(failure(request, error));
        }
    }

    public Snapshot info(UUID id) throws IOException {
        return repository.find(id);
    }

    void flushWorld() throws IOException {
        if (!server.saveEverything(true, true, true)) {
            throw new BackupProblem("world_save", "Minecraft could not save the world.");
        }
    }

    private Path stageWorld() throws IOException {
        flushWorld();
        Path stage = repository.temporaryDirectory("world-stage-");
        try {
            Archives.stage(world, stage, List.of(), true);
            if (!Files.isRegularFile(stage.resolve("level.dat"))) {
                throw new BackupProblem("missing_level_data", "The world archive is missing level.dat.");
            }
            return stage;
        } catch (IOException | RuntimeException error) {
            Archives.removeTree(stage);
            throw error;
        }
    }

    private Path destination(Snapshot info) {
        Path parent = server.isDedicatedServer() ? home.resolve("recovered") : world.getParent();
        return parent.resolve("Recovered-" + info.shortId() + "-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private Component exported(Path destination) {
        return Component.translatableWithFallback("absbackup.exported", "Recovery copy created at %s.", server.isDedicatedServer()
                ? "absbackup/recovered/" + destination.getFileName() : destination.getFileName().toString());
    }

    private static Component busyMessage() {
        return Component.translatableWithFallback("absbackup.busy", "A backup operation is already running.");
    }

    private ServerLevel level(String name) throws IOException {
        Identifier identifier = Identifier.tryParse(name);
        if (identifier == null || name.isBlank()) {
            throw new BackupProblem("choose_dimension", "Select a dimension.");
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, identifier));
        if (level == null) {
            throw new BackupProblem("unknown_dimension", "Dimension %s is unavailable.", name);
        }
        return level;
    }

    private static ChunkArea requireArea(ChunkArea area) throws IOException {
        if (area == null || !area.valid(ChunkArea.MAX_BACKUP_CHUNKS)) {
            throw new BackupProblem("selection_limit", "Select between 1 and %s valid chunks.", ChunkArea.MAX_BACKUP_CHUNKS);
        }
        return area;
    }

    private static String label(String label) {
        return limit(label.strip(), 80);
    }

    private static String limit(String text, int length) {
        return text.substring(0, Math.min(text.length(), length));
    }

    private <T> CompletableFuture<T> io(Callable<T> work) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception error) {
                throw new CompletionException(error);
            }
        }, jobs);
    }

    public static Wire.Reply response(Wire.Request request, boolean success, Component message) {
        return new Wire.Reply(request.sequence(), request.action(), success, message, 0, false, List.of(), List.of());
    }

    private Wire.Reply failure(Wire.Request request, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        AbsBackup.LOGGER.warn("Backup operation {} failed", request.action(), cause);
        return response(request, false, BackupProblem.feedback(cause));
    }

    BackupRepository repository() { return repository; }
    Path world() { return world; }
    String worldName() { return worldName; }

    @Override
    public void close() {
        maps.shutdownNow();
        jobs.shutdown();
        try {
            if (!jobs.awaitTermination(30, TimeUnit.SECONDS)) {
                AbsBackup.LOGGER.warn("Backup worker is still finishing during server shutdown");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private record Target(Snapshot info, ChunkArea area, ResourceKey<Level> dimension, boolean strict) {}
}
