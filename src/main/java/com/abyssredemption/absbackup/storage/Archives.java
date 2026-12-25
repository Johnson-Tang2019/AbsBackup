package com.abyssredemption.absbackup.storage;

import com.abyssredemption.absbackup.BackupProblem;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CheckedInputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class Archives {
    public static final long NBT_LIMIT = 64L * 1024 * 1024;

    private Archives() {}

    public static void stage(Path root, Path stage, Collection<String> includedRoots, boolean skipWorldLock) throws IOException {
        if (stage.startsWith(root) && (includedRoots.isEmpty()
                || includedRoots.contains(root.relativize(stage).getName(0).toString()))) {
            throw new BackupProblem("staging_overlap", "The staging directory overlaps the backup source.");
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(root) && !allowed(root.relativize(dir))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(stage.resolve(root.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path relative = root.relativize(file);
                if (!allowed(relative)) {
                    return FileVisitResult.CONTINUE;
                }
                if (!attrs.isRegularFile()) {
                    throw new BackupProblem("unsupported_file", "This file cannot be archived. %s", relative.toString());
                }
                Files.copy(file, stage.resolve(relative));
                return FileVisitResult.CONTINUE;
            }

            private boolean allowed(Path relative) {
                String first = relative.getName(0).toString();
                if (skipWorldLock && (first.equals("session.lock") || first.equals(BackupRepository.WORLD_ID_FILE))) {
                    return false;
                }
                return includedRoots.isEmpty() || includedRoots.contains(first);
            }
        });
    }

    public static void zip(Path stage, Path output) throws IOException {
        try (var files = Files.walk(stage);
             var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
            for (var iterator = files.iterator(); iterator.hasNext(); ) {
                Path file = iterator.next();
                if (file.equals(stage)) {
                    continue;
                }
                String name = name(stage.relativize(file));
                boolean directory = Files.isDirectory(file);
                zip.putNextEntry(new ZipEntry(directory ? name + "/" : name));
                if (!directory) {
                    Files.copy(file, zip);
                }
                zip.closeEntry();
            }
        }
    }

    public static Path extractCopy(Path zipFile, Path destination, boolean world) throws IOException {
        Files.createDirectories(destination.getParent());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new BackupProblem("destination_exists", "The recovery destination already exists.");
        }
        Path stage = Files.createTempDirectory(destination.getParent().getParent(), ".absbackup-extract-");
        try {
            try (var zip = new ZipFile(zipFile.toFile())) {
                for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                    ZipEntry entry = entries.nextElement();
                    Path target = stage.resolve(entry.getName()).normalize();
                    if (!target.startsWith(stage) || target.equals(stage) || entry.getName().contains("\\")) {
                        throw new BackupProblem("invalid_archive_entry", "Invalid archive entry %s.", entry.getName());
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        copyEntry(zip, entry, target);
                    }
                }
            }
            if (world && !Files.isRegularFile(stage.resolve("level.dat"))) {
                throw new BackupProblem("missing_level_data", "The world archive is missing level.dat.");
            }
            return Files.move(stage, destination, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            removeTree(stage);
        }
    }

    public static Map<ChunkPos, CompoundTag> readWorldChunks(Path zipFile, Path temporaryParent,
                                                            String directory, RegionStorageInfo storage,
                                                            Collection<ChunkPos> positions) throws IOException {
        Path stage = Files.createTempDirectory(temporaryParent, "region-read-");
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            Map<String, RegionFile> opened = new LinkedHashMap<>();
            Map<ChunkPos, CompoundTag> result = new LinkedHashMap<>();
            try {
                for (ChunkPos pos : positions) {
                    String region = "r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca";
                    String prefix = directory + "/";
                    if (!opened.containsKey(region)) {
                        Path file = stage.resolve(region);
                        opened.put(region, copyEntry(zip, prefix + region, file)
                                ? new RegionFile(storage, file, stage, false) : null);
                    }
                    RegionFile source = opened.get(region);
                    if (source == null || !source.hasChunk(pos)) {
                        continue;
                    }
                    String external = "c." + pos.x() + "." + pos.z() + ".mcc";
                    copyEntry(zip, prefix + external, stage.resolve(external));
                    try (var in = source.getChunkDataInputStream(pos)) {
                        if (in == null) {
                            throw new BackupProblem("unreadable_chunk", "Could not read saved chunk %s.", pos.toString());
                        }
                        result.put(pos, NbtIo.read(in, NbtAccounter.create(NBT_LIMIT)));
                    }
                }
            } finally {
                for (RegionFile file : opened.values()) {
                    if (file != null) {
                        file.close();
                    }
                }
            }
            return result;
        } finally {
            removeTree(stage);
        }
    }

    private static boolean copyEntry(ZipFile zip, String name, Path target) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            return false;
        }
        copyEntry(zip, entry, target);
        return true;
    }

    static void verifyWorldZip(Path file) throws IOException {
        try (var zip = new ZipFile(file.toFile())) {
            ZipEntry level = zip.getEntry("level.dat");
            if (level == null || level.isDirectory() || level.getSize() == 0) {
                throw new BackupProblem("missing_level_data", "The world archive is missing level.dat.");
            }
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory()) {
                    copyChecked(zip, entry, OutputStream.nullOutputStream());
                }
            }
        }
    }

    private static void copyEntry(ZipFile zip, ZipEntry entry, Path target) throws IOException {
        try (var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
            copyChecked(zip, entry, output);
        }
    }

    private static void copyChecked(ZipFile zip, ZipEntry entry, OutputStream output) throws IOException {
        try (var checked = new CheckedInputStream(new BufferedInputStream(zip.getInputStream(entry)), new CRC32())) {
            long bytes = checked.transferTo(output);
            if (bytes != entry.getSize() || checked.getChecksum().getValue() != entry.getCrc()) {
                throw new BackupProblem("archive_checksum", "ZIP checksum mismatch in %s.", entry.getName());
            }
        }
    }

    public static String name(Path path) {
        return path.toString().replace('\\', '/');
    }

    public static void force(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    public static void removeTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
