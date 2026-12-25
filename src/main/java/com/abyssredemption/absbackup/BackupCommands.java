package com.abyssredemption.absbackup;

import com.abyssredemption.absbackup.world.WorldBackups;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.UUID;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.hasPermission;
import static net.minecraft.commands.Commands.literal;
import static net.minecraft.commands.arguments.IntegerArgument.getInteger;
import static net.minecraft.commands.arguments.IntegerArgument.integer;
import static net.minecraft.commands.arguments.StringArgument.getString;
import static net.minecraft.commands.arguments.StringArgument.greedyString;

final class BackupCommands {
    private BackupCommands() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, Commands.CommandSelection environment) {
        // An integrated world's owner can back up with cheats disabled. Check ownership when the command runs.
        var permission = environment == Commands.CommandSelection.DEDICATED
                ? CommandPermissionLevels.LEVEL_GAMEMASTERS : CommandPermissionLevels.LEVEL_ALL;
        dispatcher.register(literal("absbackup").requires(hasPermission(permission))
                .executes(ctx -> list(ctx, 0))
                .then(literal("list").executes(ctx -> list(ctx, 0))
                        .then(argument("page", integer(1, 100_001)).executes(ctx -> list(ctx, getInteger(ctx, "page") - 1))))
                .then(literal("backup").executes(ctx -> request(ctx, Wire.Action.WORLD, Wire.NONE, null, "", 0))
                        .then(argument("label", greedyString()).executes(ctx ->
                                request(ctx, Wire.Action.WORLD, Wire.NONE, null, getString(ctx, "label"), 0))))
                .then(literal("region").then(coordinates(argument("z2", integer()), tail ->
                        tail.executes(ctx -> request(ctx, Wire.Action.REGION, Wire.NONE, area(ctx), "", 0))
                                .then(argument("label", greedyString()).executes(ctx ->
                                        request(ctx, Wire.Action.REGION, Wire.NONE, area(ctx), getString(ctx, "label"), 0))))))
                .then(literal("info").then(snapshot().executes(BackupCommands::info)))
                .then(literal("export").then(snapshot().executes(ctx ->
                        request(ctx, Wire.Action.EXPORT_WORLD, id(ctx), null, "", 0))))
                .then(restore("cold", Wire.Action.COLD, false))
                .then(restore("hot", Wire.Action.HOT, true))
                .then(literal("delete").then(snapshot().then(literal("confirm")
                        .executes(ctx -> request(ctx, Wire.Action.DELETE, id(ctx), null, "", 0))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> restore(String name, Wire.Action action, boolean confirm) {
        var snapshot = snapshot();
        if (confirm) {
            snapshot.then(literal("confirm").executes(ctx -> request(ctx, action, id(ctx), null, "", 0)));
            snapshot.then(coordinates(argument("z2", integer()), tail -> tail.then(literal("confirm")
                    .executes(ctx -> request(ctx, action, id(ctx), area(ctx), "", 0)))));
        } else {
            snapshot.executes(ctx -> request(ctx, action, id(ctx), null, "", 0));
            snapshot.then(coordinates(argument("z2", integer()), tail -> tail
                    .executes(ctx -> request(ctx, action, id(ctx), area(ctx), "", 0))));
        }
        return literal(name).then(snapshot);
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> coordinates(
            RequiredArgumentBuilder<CommandSourceStack, Integer> last,
            java.util.function.UnaryOperator<RequiredArgumentBuilder<CommandSourceStack, Integer>> configure) {
        return argument("x1", integer()).then(argument("z1", integer())
                .then(argument("x2", integer()).then(configure.apply(last))));
    }

    private static RequiredArgumentBuilder<CommandSourceStack, UUID> snapshot() {
        return argument("snapshot", UuidArgument.uuid());
    }

    private static UUID id(CommandContext<CommandSourceStack> ctx) {
        return UuidArgument.getUuid(ctx, "snapshot");
    }

    private static ChunkArea area(CommandContext<CommandSourceStack> ctx) {
        return ChunkArea.between(getInteger(ctx, "x1"), getInteger(ctx, "z1"),
                getInteger(ctx, "x2"), getInteger(ctx, "z2"));
    }

    private static int list(CommandContext<CommandSourceStack> ctx, int page) {
        return request(ctx, Wire.Action.LIST, Wire.NONE, null, "", page);
    }

    private static int info(CommandContext<CommandSourceStack> ctx) {
        var source = ctx.getSource();
        if (!AbsBackup.allowed(source)) {
            source.sendFailure(denied());
            return 0;
        }
        var backups = AbsBackup.lookup(source.getServer());
        if (backups == null) {
            source.sendFailure(Component.translatableWithFallback("absbackup.unavailable", "World backup storage is unavailable."));
            return 0;
        }
        try {
            Snapshot row = backups.info(id(ctx));
            source.sendSuccess(() -> describe(row), false);
            return 1;
        } catch (IOException error) {
            source.sendFailure(BackupProblem.feedback(error));
            return 0;
        }
    }

    private static int request(CommandContext<CommandSourceStack> ctx, Wire.Action action, UUID id,
                               ChunkArea area, String label, int page) {
        var source = ctx.getSource();
        if (!AbsBackup.allowed(source)) {
            source.sendFailure(denied());
            return 0;
        }
        var backups = AbsBackup.lookup(source.getServer());
        if (backups == null) {
            source.sendFailure(Component.translatableWithFallback("absbackup.unavailable", "World backup storage is unavailable."));
            return 0;
        }
        String dimension = action == Wire.Action.REGION || area != null
                ? source.getLevel().dimension().identifier().toString() : "";
        backups.handle(new Wire.Request(0, action, dimension, area, id, label, page), reply -> {
            if (!reply.success()) {
                source.sendFailure(reply.message());
            } else if (action == Wire.Action.LIST) {
                source.sendSuccess(() -> Component.translatableWithFallback(
                        "absbackup.list_page", "AbsBackup snapshots (page %s)", reply.page() + 1), false);
                reply.snapshots().forEach(row -> source.sendSuccess(() -> describe(row), false));
            } else {
                source.sendSuccess(reply::message, false);
            }
        }, ignored -> {});
        return 1;
    }

    private static Component denied() {
        return Component.translatableWithFallback("absbackup.denied",
                "Only the singleplayer owner or a server operator can manage backups.");
    }

    private static Component describe(Snapshot row) {
        String selected = row.area() == null ? "" : " " + row.dimension() + " "
                + row.area().minX() + "," + row.area().minZ() + " → " + row.area().maxX() + "," + row.area().maxZ()
                + " (" + row.chunks() + " chunks)";
        return Component.literal(row.id() + " " + row.kind() + " "
                + java.time.Instant.ofEpochMilli(row.time()) + selected + " " + row.label());
    }
}
