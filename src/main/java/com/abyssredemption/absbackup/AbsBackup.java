package com.abyssredemption.absbackup;

import com.abyssredemption.absbackup.world.WorldBackups;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public final class AbsBackup implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("AbsBackup");
    private static final Map<MinecraftServer, WorldBackups> WORLDS = new HashMap<>();
    private static final Map<ServerPlayer, long[]> THROTTLE = new HashMap<>();

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.serverboundPlay().register(Wire.Request.TYPE, Wire.Request.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Wire.Reply.TYPE, Wire.Reply.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Wire.Tiles.TYPE, Wire.Tiles.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(Wire.Request.TYPE, (request, context) ->
                receive(context.server(), context.player(), request));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> THROTTLE.remove(handler.player));
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
                BackupCommands.register(dispatcher, environment));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            try {
                WORLDS.put(server, new WorldBackups(server, home()));
            } catch (IOException | RuntimeException error) {
                LOGGER.error("Could not open AbsBackup storage", error);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            WorldBackups backups = WORLDS.remove(server);
            if (backups != null) {
                backups.close();
            }
        });
    }

    private static void receive(MinecraftServer server, ServerPlayer player, Wire.Request request) {
        if (!ServerPlayNetworking.canSend(player, Wire.Reply.TYPE)) {
            return;
        }
        int group = switch (request.action()) {
            case LIST -> 0;
            case MAP -> 1;
            default -> 2;
        };
        long now = System.nanoTime();
        long[] previous = THROTTLE.computeIfAbsent(player, ignored -> new long[3]);
        if (previous[group] != 0 && now - previous[group] < (group == 2 ? 500_000_000L : 180_000_000L)) {
            ServerPlayNetworking.send(player, WorldBackups.response(request, false, Component.translatable("absbackup.throttled")));
            return;
        }
        previous[group] = now;
        if (!allowed(player.createCommandSourceStack())) {
            ServerPlayNetworking.send(player, WorldBackups.response(request, false, Component.translatable("absbackup.denied")));
            return;
        }
        WorldBackups backups = lookup(server);
        if (backups == null) {
            ServerPlayNetworking.send(player, WorldBackups.response(request, false, Component.translatable("absbackup.unavailable")));
            return;
        }
        backups.handle(request, reply -> {
            if (server.getPlayerList().getPlayer(player.getUUID()) == player) {
                ServerPlayNetworking.send(player, reply);
            }
        }, map -> {
            if (server.getPlayerList().getPlayer(player.getUUID()) == player
                    && ServerPlayNetworking.canSend(player, Wire.Tiles.TYPE)) {
                ServerPlayNetworking.send(player, map);
            }
        });
    }

    static boolean allowed(CommandSourceStack source) {
        if (CommandPermissionLevels.LEVEL_GAMEMASTERS.check(source.permissions())) {
            return true;
        }
        return source.getEntity() instanceof ServerPlayer player && !source.getServer().isDedicatedServer()
                && source.getServer().isSingleplayerOwner(new NameAndId(player.getGameProfile()));
    }

    static WorldBackups lookup(MinecraftServer server) {
        return WORLDS.get(server);
    }

    public static Path home() {
        return FabricLoader.getInstance().getGameDir().resolve("absbackup");
    }
}
