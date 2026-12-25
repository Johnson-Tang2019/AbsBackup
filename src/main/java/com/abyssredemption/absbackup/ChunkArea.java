package com.abyssredemption.absbackup;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;

import java.util.ArrayList;
import java.util.List;

public record ChunkArea(int minX, int minZ, int maxX, int maxZ) {
    public static final int MAX_BACKUP_CHUNKS = 64;
    public static final int MAX_MAP_CHUNKS = 225;
    public static final int MAX_COORDINATE = ChunkPyramid.MAX_CHUNK_COORDINATE_VALUE;

    public static ChunkArea between(int x1, int z1, int x2, int z2) {
        return new ChunkArea(Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2));
    }

    public long size() {
        if (!validPosition(minX, minZ) || !validPosition(maxX, maxZ) || minX > maxX || minZ > maxZ) {
            return 0;
        }
        return ((long) maxX - minX + 1) * ((long) maxZ - minZ + 1);
    }

    public static boolean validPosition(int x, int z) {
        return Math.abs((long) x) <= MAX_COORDINATE && Math.abs((long) z) <= MAX_COORDINATE;
    }

    public boolean valid(int limit) {
        long count = size();
        return count > 0 && count <= limit;
    }

    public boolean contains(ChunkPos pos) {
        return minX <= pos.x() && pos.x() <= maxX && minZ <= pos.z() && pos.z() <= maxZ;
    }

    public List<ChunkPos> positions(int limit) {
        if (!valid(limit)) {
            throw new IllegalArgumentException("Invalid chunk bounds");
        }
        List<ChunkPos> positions = new ArrayList<>((int) size());
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                positions.add(new ChunkPos(x, z));
            }
        }
        return positions;
    }
}
