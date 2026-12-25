package com.abyssredemption.absbackup;

import java.util.UUID;

public record Snapshot(UUID id, long time, Kind kind, String world, String label,
                       String dimension, ChunkArea area, int chunks, long bytes) {
    public enum Kind {
        REGION, WORLD, UNDO, CLIENT
    }

    public String shortId() {
        return id.toString().substring(0, 8);
    }
}
