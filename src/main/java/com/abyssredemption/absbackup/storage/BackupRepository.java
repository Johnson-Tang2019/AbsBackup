package com.abyssredemption.absbackup.storage;

import com.abyssredemption.absbackup.BackupProblem;
import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Snapshot;
import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

public final class BackupRepository {
    public static final String WORLD_ID_FILE = ".absbackup-id";
    private static final int FORMAT = 1;
    private static final int MAX_OBJECT_BYTES = 16 * 1024 * 1024;
    private static final long MAX_REGION_BYTES = 128L * 1024 * 1024;
    private static final long MAX_MANIFEST_BYTES = 64 * 1024;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Gson JSON = new Gson();

    private final Path root;
    private final Path manifests;
    private final Path objects;
    private final Path archives;

    public BackupRepository(Path root) {
        this.root = root;
        manifests = root.resolve("snapshots");
        objects = root.resolve("objects");
        archives = root.resolve("archives");
    }

    public static BackupRepository forWorld(Path home, Path world) throws IOException {
        Path marker = world.resolve(WORLD_ID_FILE);
        if (!Files.exists(marker)) {
            writeAtomic(marker, UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        }
        if (Files.size(marker) != 36) {
            throw new BackupProblem("world_identity", "The world identity file is invalid.");
        }
        UUID identity = UUID.fromString(Files.readString(marker));
        String key = digest((identity + "\n" + world.toRealPath()).getBytes(StandardCharsets.UTF_8));
        return new BackupRepository(home.resolve("worlds").resolve(key));
    }

    public Path temporaryDirectory(String prefix) throws IOException {
        Files.createDirectories(root);
        return Files.createTempDirectory(root, prefix);
    }

    public synchronized Snapshot saveRegion(Snapshot.Kind kind, String world, String label, String dimension,
                                             ChunkArea area, Map<ChunkPos, CompoundTag> chunks) throws IOException {
        if (chunks.isEmpty() || !area.valid(ChunkArea.MAX_BACKUP_CHUNKS)) {
            throw new BackupProblem("no_full_chunks", "The selection contains no saved full chunks.");
        }
        UUID id = UUID.randomUUID();
        List<ChunkRef> refs = new ArrayList<>(chunks.size());
        long size = 0;
        Files.createDirectories(objects);
        for (var entry : chunks.entrySet()) {
            if (!area.contains(entry.getKey())) {
                throw new BackupProblem("chunk_outside_selection", "Chunk %s lies outside the snapshot selection.", entry.getKey().toString());
            }
            var buffer = new ByteArrayOutputStream();
            NbtIo.writeCompressed(entry.getValue(), buffer);
            byte[] compressed = buffer.toByteArray();
            size += compressed.length;
            if (compressed.length > MAX_OBJECT_BYTES || size > MAX_REGION_BYTES) {
                throw new BackupProblem("snapshot_too_large", "The chunk snapshot exceeds the storage limits.");
            }
            String hash = digest(compressed);
            Path object = objectPath(hash);
            if (!Files.isRegularFile(object) || Files.size(object) != compressed.length
                    || !Arrays.equals(compressed, Files.readAllBytes(object))) {
                writeAtomic(object, compressed);
            }
            refs.add(new ChunkRef(entry.getKey().pack(), hash, compressed.length));
        }
        Snapshot info = new Snapshot(id, System.currentTimeMillis(), kind, world, label, dimension,
                area, refs.size(), size);
        writeManifest(new Manifest(FORMAT, info, refs));
        return info;
    }

    public synchronized Snapshot saveArchive(Snapshot.Kind kind, String world, String label, Path stage) throws IOException {
        if (kind != Snapshot.Kind.WORLD && kind != Snapshot.Kind.CLIENT) {
            throw new IllegalArgumentException("Invalid archive type");
        }
        UUID id = UUID.randomUUID();
        Files.createDirectories(archives);
        Path temporary = Files.createTempFile(archives, ".archive-", ".zip");
        Path destination = archive(id);
        try {
            Archives.zip(stage, temporary);
            Archives.force(temporary);
            long size = Files.size(temporary);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            Snapshot info = new Snapshot(id, System.currentTimeMillis(), kind, world, label, "",
                    null, 0, size);
            try {
                writeManifest(new Manifest(FORMAT, info, List.of()));
            } catch (IOException error) {
                Files.deleteIfExists(destination);
                throw error;
            }
            return info;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public synchronized List<Snapshot> list() throws IOException {
        List<Snapshot> snapshots = new ArrayList<>();
        for (Path path : manifestPaths()) {
            try {
                String filename = path.getFileName().toString();
                UUID id = UUID.fromString(filename.substring(0, filename.length() - 5));
                snapshots.add(readManifest(id).info());
            } catch (IOException | IllegalArgumentException error) {
                org.slf4j.LoggerFactory.getLogger("AbsBackup").warn("Skipping unreadable snapshot {}", path, error);
            }
        }
        snapshots.sort(Comparator.comparingLong(Snapshot::time).reversed().thenComparing(Snapshot::id));
        return snapshots;
    }

    public synchronized Snapshot find(UUID id) throws IOException {
        return readManifest(id).info();
    }

    public synchronized Map<ChunkPos, CompoundTag> readRegion(UUID id, Collection<ChunkPos> positions) throws IOException {
        Manifest manifest = readManifest(id);
        var requested = new HashSet<>(positions);
        Map<ChunkPos, CompoundTag> values = new LinkedHashMap<>();
        for (ChunkRef ref : manifest.refs()) {
            ChunkPos pos = ChunkPos.unpack(ref.position());
            if (!requested.contains(pos)) {
                continue;
            }
            Path file = objectPath(ref.digest());
            if (!Files.isRegularFile(file) || Files.size(file) != ref.size()) {
                throw new BackupProblem("missing_chunk_data", "Snapshot data for chunk %s is missing or truncated.", pos.toString());
            }
            byte[] compressed = Files.readAllBytes(file);
            if (!digest(compressed).equals(ref.digest())) {
                throw new BackupProblem("chunk_checksum", "Snapshot checksum mismatch for chunk %s.", pos.toString());
            }
            values.put(pos, NbtIo.readCompressed(new ByteArrayInputStream(compressed),
                    NbtAccounter.create(Archives.NBT_LIMIT)));
        }
        return values;
    }

    public synchronized Path export(UUID id, Path destination) throws IOException {
        Snapshot info = readManifest(id).info();
        return Archives.extractCopy(archive(id), destination, info.kind() == Snapshot.Kind.WORLD);
    }

    public synchronized Path exportWorldZip(UUID id, Path home) throws IOException {
        Snapshot info = find(id);
        if (info.kind() != Snapshot.Kind.WORLD) {
            throw new BackupProblem("world_required", "Select a full save backup.");
        }
        Path source = archive(id);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) != info.bytes()) {
            throw new BackupProblem("snapshot_unavailable", "Snapshot %s is unavailable.", id.toString());
        }
        Path folder = Files.createDirectories(home.resolve("exports"));
        Path destination = folder.resolve("world-" + id + ".zip");
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(source, destination) == -1) {
                return destination;
            }
            throw new BackupProblem("destination_exists", "The recovery destination already exists.");
        }
        Path temporary = Files.createTempFile(folder, ".world-", ".tmp");
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            Archives.force(temporary);
            Archives.verifyWorldZip(temporary);
            return Files.move(temporary, destination);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public synchronized void delete(UUID id) throws IOException {
        Manifest manifest = readManifest(id);
        if (manifest.refs().isEmpty()) {
            Files.delete(manifestPath(id));
            Files.deleteIfExists(archive(id));
            return;
        }
        var retained = new HashSet<String>();
        for (Path path : manifestPaths()) {
            String name = path.getFileName().toString();
            UUID other = UUID.fromString(name.substring(0, name.length() - 5));
            if (!other.equals(id)) {
                readManifest(other).refs().forEach(ref -> retained.add(ref.digest()));
            }
        }
        Files.delete(manifestPath(id));
        for (ChunkRef ref : manifest.refs()) {
            if (!retained.contains(ref.digest())) {
                Files.deleteIfExists(objectPath(ref.digest()));
            }
        }
    }

    public Path archive(UUID id) {
        return archives.resolve(id + ".zip");
    }

    public Path root() {
        return root;
    }

    private List<Path> manifestPaths() throws IOException {
        if (!Files.isDirectory(manifests)) {
            return List.of();
        }
        try (var paths = Files.list(manifests)) {
            return paths.filter(path -> path.getFileName().toString().endsWith(".json")).toList();
        }
    }

    private void writeManifest(Manifest manifest) throws IOException {
        Files.createDirectories(manifests);
        writeAtomic(manifestPath(manifest.info().id()), JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
    }

    private Manifest readManifest(UUID id) throws IOException {
        Path path = manifestPath(id);
        if (!Files.isRegularFile(path) || Files.size(path) > MAX_MANIFEST_BYTES) {
            throw new BackupProblem("snapshot_unavailable", "Snapshot %s is unavailable.", id.toString());
        }
        try {
            Manifest manifest = JSON.fromJson(Files.readString(path), Manifest.class);
            if (manifest == null || manifest.format() != FORMAT || manifest.info() == null || manifest.refs() == null) {
                throw new BackupProblem("invalid_snapshot", "The manifest for snapshot %s is invalid.", id.toString());
            }
            Snapshot info = manifest.info();
            boolean region = info.kind() == Snapshot.Kind.REGION || info.kind() == Snapshot.Kind.UNDO;
            if (!id.equals(info.id()) || info.kind() == null || info.world() == null || info.label() == null
                    || info.dimension() == null || info.chunks() != manifest.refs().size()
                    || (region && (info.area() == null || !info.area().valid(ChunkArea.MAX_BACKUP_CHUNKS)
                    || info.chunks() < 1 || info.chunks() > info.area().size()))
                    || (!region && !manifest.refs().isEmpty())) {
                throw new BackupProblem("invalid_snapshot", "The manifest for snapshot %s is invalid.", id.toString());
            }
            var seen = new HashSet<Long>();
            for (ChunkRef ref : manifest.refs()) {
                if (ref == null || ref.digest() == null || !HASH.matcher(ref.digest()).matches()
                        || ref.size() < 1 || ref.size() > MAX_OBJECT_BYTES || !seen.add(ref.position())
                        || !info.area().contains(ChunkPos.unpack(ref.position()))) {
                    throw new BackupProblem("invalid_snapshot", "The manifest for snapshot %s is invalid.", id.toString());
                }
            }
            return manifest;
        } catch (JsonParseException | IllegalArgumentException error) {
            throw new BackupProblem(error, "invalid_snapshot", "The manifest for snapshot %s is invalid.", id.toString());
        }
    }

    private Path manifestPath(UUID id) {
        return manifests.resolve(id + ".json");
    }

    private Path objectPath(String digest) {
        return objects.resolve(digest + ".nbt");
    }

    private static void writeAtomic(Path destination, byte[] content) throws IOException {
        Path staged = Files.createTempFile(destination.getParent(), ".write-", ".tmp");
        try {
            Files.write(staged, content);
            Archives.force(staged);
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Manifest(int format, Snapshot info, List<ChunkRef> refs) {}

    private record ChunkRef(long position, String digest, int size) {}
}
