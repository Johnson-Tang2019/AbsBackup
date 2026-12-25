package com.abyssredemption.absbackup;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class Wire {
    public static final int PAGE_SIZE = 8;
    public static final int TILE_EDGE = 4;
    public static final int TILE_PIXELS = TILE_EDGE * TILE_EDGE;
    public static final UUID NONE = new UUID(0, 0);

    private Wire() {}

    public enum Action {
        LIST, MAP, REGION, WORLD, HOT, COLD, DELETE, EXPORT_WORLD
    }

    public record Request(int sequence, Action action, String dimension, ChunkArea area,
                          UUID snapshot, String label, int page) implements CustomPacketPayload {
        public static final Type<Request> TYPE = new Type<>(id("request_v1"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, msg) -> {
                    buf.writeVarInt(msg.sequence);
                    buf.writeEnum(msg.action);
                    buf.writeUtf(msg.dimension, 128);
                    writeArea(buf, msg.area);
                    buf.writeUUID(msg.snapshot);
                    buf.writeUtf(msg.label, 80);
                    buf.writeVarInt(msg.page);
                },
                buf -> new Request(buf.readVarInt(), buf.readEnum(Action.class), buf.readUtf(128), readArea(buf),
                        buf.readUUID(), buf.readUtf(80), buf.readVarInt()));

        @Override public Type<Request> type() { return TYPE; }
    }

    public record Reply(int sequence, Action action, boolean success, Component message, int page, boolean more,
                        List<Snapshot> snapshots, List<String> dimensions) implements CustomPacketPayload {
        public static final Type<Reply> TYPE = new Type<>(id("reply_v1"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC = StreamCodec.of(
                (buf, msg) -> {
                    buf.writeVarInt(msg.sequence);
                    buf.writeEnum(msg.action);
                    buf.writeBoolean(msg.success);
                    ComponentSerialization.TRUSTED_STREAM_CODEC.encode(buf, msg.message);
                    buf.writeVarInt(msg.page);
                    buf.writeBoolean(msg.more);
                    buf.writeVarInt(msg.snapshots.size());
                    for (Snapshot row : msg.snapshots) {
                        writeSnapshot(buf, row);
                    }
                    buf.writeVarInt(msg.dimensions.size());
                    for (String dimension : msg.dimensions) {
                        buf.writeUtf(dimension, 128);
                    }
                },
                buf -> {
                    int sequence = buf.readVarInt();
                    Action action = buf.readEnum(Action.class);
                    boolean success = buf.readBoolean();
                    Component text = ComponentSerialization.TRUSTED_STREAM_CODEC.decode(buf);
                    int page = buf.readVarInt();
                    boolean more = buf.readBoolean();
                    int count = boundedCount(buf, PAGE_SIZE);
                    var snapshots = new ArrayList<Snapshot>(count);
                    for (int i = 0; i < count; i++) {
                        snapshots.add(readSnapshot(buf));
                    }
                    int length = boundedCount(buf, 128);
                    var dimensions = new ArrayList<String>(length);
                    for (int i = 0; i < length; i++) {
                        dimensions.add(buf.readUtf(128));
                    }
                    return new Reply(sequence, action, success, text, page, more, snapshots, dimensions);
                });

        @Override public Type<Reply> type() { return TYPE; }
    }

    public record Tiles(int sequence, String dimension, ChunkArea area, int[] colors) implements CustomPacketPayload {
        public static final Type<Tiles> TYPE = new Type<>(id("tiles_v1"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Tiles> CODEC = StreamCodec.of(
                (buf, msg) -> {
                    buf.writeVarInt(msg.sequence);
                    buf.writeUtf(msg.dimension, 128);
                    writeArea(buf, msg.area);
                    buf.writeVarIntArray(msg.colors);
                },
                buf -> {
                    var result = new Tiles(buf.readVarInt(), buf.readUtf(128), readArea(buf),
                            buf.readVarIntArray(ChunkArea.MAX_MAP_CHUNKS * TILE_PIXELS));
                    if (result.area == null || !result.area.valid(ChunkArea.MAX_MAP_CHUNKS)
                            || result.colors.length != result.area.size() * TILE_PIXELS) {
                        throw new IllegalArgumentException("Invalid map response");
                    }
                    return result;
                });

        @Override public Type<Tiles> type() { return TYPE; }
    }

    private static void writeArea(FriendlyByteBuf buf, ChunkArea area) {
        buf.writeBoolean(area != null);
        if (area != null) {
            buf.writeInt(area.minX()).writeInt(area.minZ()).writeInt(area.maxX()).writeInt(area.maxZ());
        }
    }

    private static ChunkArea readArea(FriendlyByteBuf buf) {
        return buf.readBoolean() ? new ChunkArea(buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt()) : null;
    }

    private static void writeSnapshot(FriendlyByteBuf buf, Snapshot row) {
        buf.writeUUID(row.id());
        buf.writeLong(row.time());
        buf.writeEnum(row.kind());
        buf.writeUtf(row.world(), 128);
        buf.writeUtf(row.label(), 80);
        buf.writeUtf(row.dimension(), 128);
        writeArea(buf, row.area());
        buf.writeVarInt(row.chunks());
        buf.writeLong(row.bytes());
    }

    private static Snapshot readSnapshot(FriendlyByteBuf buf) {
        return new Snapshot(buf.readUUID(), buf.readLong(), buf.readEnum(Snapshot.Kind.class), buf.readUtf(128),
                buf.readUtf(80), buf.readUtf(128), readArea(buf), buf.readVarInt(), buf.readLong());
    }

    private static int boundedCount(FriendlyByteBuf buf, int maximum) {
        int count = buf.readVarInt();
        if (count < 0 || count > maximum) {
            throw new IllegalArgumentException("Invalid list count");
        }
        return count;
    }

    private static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath("absbackup", name);
    }
}
