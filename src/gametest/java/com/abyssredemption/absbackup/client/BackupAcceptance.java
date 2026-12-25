package com.abyssredemption.absbackup.client;

import com.abyssredemption.absbackup.AbsBackup;
import com.abyssredemption.absbackup.BackupProblem;
import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Snapshot;
import com.abyssredemption.absbackup.storage.Archives;
import com.abyssredemption.absbackup.storage.BackupRepository;
import com.abyssredemption.absbackup.storage.RegionData;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.zip.ZipFile;

@SuppressWarnings("UnstableApiUsage")
public final class BackupAcceptance implements FabricClientGameTest {
    private static final BlockPos WEST = new BlockPos(-11, 70, 4);
    private static final BlockPos EAST = new BlockPos(4, 70, 4);
    private static final BlockPos CHEST = new BlockPos(-9, 70, 4);
    private static final BlockPos LECTERN = new BlockPos(5, 70, 4);
    private static final BlockPos OUTSIDE = new BlockPos(17, 70, 4);
    private static final BlockPos LIGHT = new BlockPos(-4, 73, 4);
    private static final BlockPos RESTORE_TICK = new BlockPos(-10, 71, 6);
    private static final BlockPos RESTORE_FLUID = new BlockPos(3, 71, 6);
    private static final ChunkPos WEST_CHUNK = new ChunkPos(-1, 0);
    private static final ChunkPos EAST_CHUNK = new ChunkPos(0, 0);
    private static final ChunkPos OUTSIDE_CHUNK = new ChunkPos(1, 0);
    private static final String LABEL = "cross-region";
    private static final UUID LEGACY_REGION = UUID.fromString("43c14d58-6496-4b15-bffc-6e24eab1de32");
    private static final UUID LEGACY_WORLD = UUID.fromString("da546dd5-59de-4919-80d5-08a988a231cb");
    private static final int TIMEOUT = 1_200;

    @Override
    public void runTest(ClientGameTestContext context) {
        check(!ChunkArea.between(Integer.MIN_VALUE, 0, Integer.MIN_VALUE, 0).valid(ChunkArea.MAX_BACKUP_CHUNKS),
                "An out-of-bounds chunk was accepted");
        try {
            context.waitForScreen(TitleScreen.class);
            check(context.computeOnClient(client -> hasRow(client, "Local backups")), "English title entry is missing");
            useClientLanguage(context, "zh_cn", "本机备份");
            check(context.computeOnClient(client -> BackupProblem.feedback(new BackupProblem("selection_limit",
                    "Select between 1 and %s valid chunks.", ChunkArea.MAX_BACKUP_CHUNKS)).getString()
                    .equals("操作失败。请选择 1 至 64 个有效区块。")), "The client did not localize the backup error");
            Path legacyRegion = testDedicated(context);
            testSingleplayer(context);
            Path regionSave = context.computeOnClient(client -> client.gameDirectory.toPath().resolve("saves")
                    .resolve(legacyRegion.getFileName()));
            Archives.stage(legacyRegion, regionSave, List.of(), true);
            openRecovered(context, regionSave, Blocks.GOLD_BLOCK);
            System.out.println("ABS_BACKUP_26_3_REGION_PASSED: opened " + regionSave.getFileName());
            useClientLanguage(context, "en_us", "Local backups");
            System.out.println("ABS_BACKUP_ACCEPTANCE_PASSED: client languages, dedicated client, region, hot, cold, singleplayer and local files");
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static void useClientLanguage(ClientGameTestContext context, String code, String expectedTitleEntry) {
        var reload = context.computeOnClient(client -> {
            client.getLanguageManager().setSelected(code);
            client.options.languageCode = code;
            client.options.save();
            return client.reloadResourcePacks();
        });
        context.waitFor(client -> reload.isDone(), TIMEOUT);
        reload.join();
        context.setScreen(TitleScreen::new);
        context.waitFor(client -> hasRow(client, expectedTitleEntry), TIMEOUT);
    }

    private static Path testDedicated(ClientGameTestContext context) throws IOException {
        var settings = new Properties();
        settings.setProperty("level-name", "absbackup-dedicated-fixture");
        settings.setProperty("server-ip", "127.0.0.1");
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            settings.setProperty("server-port", Integer.toString(socket.getLocalPort()));
        }
        settings.setProperty("online-mode", "false");
        settings.setProperty("view-distance", "7");
        settings.setProperty("simulation-distance", "5");
        settings.setProperty("sync-chunk-writes", "true");
        try (var server = context.worldBuilder().setUseConsistentSettings(true).createServer(settings);
             TestDedicatedServerConnection connection = server.connect()) {
            Path world = server.computeOnServer(s -> s.getWorldPath(LevelResource.ROOT).toRealPath());
            var store = BackupRepository.forWorld(AbsBackup.home(), world);
            connection.waitForChunksDownload();
            open(context);
            context.runOnClient(client -> client.getConnection().sendCommand("absbackup backup denied-command"));
            context.waitTicks(10);
            check(!context.computeOnClient(client -> hasButton(client, "map", true)), "Non-operator can use map");
            check(store.list().isEmpty(), "Permission check created a snapshot");
            context.runOnClient(client -> client.gui.screen().onClose());

            server.runOnServer(s -> {
                var player = connection.getServerPlayer();
                s.getPlayerList().op(new NameAndId(player.getGameProfile()));
                prepare(s.overworld());
                player.teleportTo(-7.5, 71, 8.5);
            });
            connection.waitForChunksRender();
            context.waitFor(client -> WEST_CHUNK.equals(client.player.chunkPosition()), TIMEOUT);
            open(context);
            context.waitFor(client -> hasButton(client, "map", true), TIMEOUT);
            check(context.computeOnClient(client -> hasRow(client, "备份列表") && hasRow(client, "区块地图")),
                    "The backup manager did not follow the Simplified Chinese locale");
            context.runOnClient(client -> Screens.getWidgets(client.gui.screen()).stream()
                    .filter(EditBox.class::isInstance).map(EditBox.class::cast).findFirst().orElseThrow().setValue(LABEL));
            button(context, "map");
            context.waitTicks(20);
            check(context.computeOnClient(client -> hasRow(client, "主世界") && hasRow(client, "备份选区")),
                    "The map controls are missing Chinese labels");
            dragChunks(context, WEST_CHUNK, EAST_CHUNK);
            context.waitFor(client -> hasButton(client, "region_backup", true), TIMEOUT);
            context.runOnClient(client -> client.gui.toastManager().clear());
            context.takeScreenshot("absbackup-zh-cn-region-map");
            button(context, "region_backup");
            Snapshot original = waitForSnapshot(context, store, Snapshot.Kind.REGION, LABEL);
            check(original.area().equals(new ChunkArea(-1, 0, 0, 0)) && original.chunks() == 2,
                    "Unexpected selection " + original.area() + " with " + original.chunks() + " saved chunks");
            Map<ChunkPos, CompoundTag> raw = store.readRegion(original.id(), List.of(WEST_CHUNK, EAST_CHUNK, OUTSIDE_CHUNK));
            check(raw.size() == 2 && !raw.containsKey(OUTSIDE_CHUNK), "Neighbor leaked into the snapshot");
            check(raw.get(WEST_CHUNK).contains("entities") && raw.get(EAST_CHUNK).contains("poi"),
                    "Region capture must include separate entity and POI storage");

            button(context, "snapshots");
            context.waitFor(client -> Screens.getWidgets(client.gui.screen()).stream()
                    .anyMatch(widget -> widget.getMessage().getString().contains(LABEL)), TIMEOUT);
            chooseRow(context, LABEL);
            context.takeScreenshot("absbackup-zh-cn-snapshots");
            server.runOnServer(s -> edit(s.overworld()));
            context.waitFor(client -> client.level.getBlockState(WEST).is(Blocks.WOOL.red()), TIMEOUT);
            button(context, "hot");
            context.waitForScreen(ConfirmScreen.class);
            check(context.computeOnClient(client -> client.gui.screen().getNarrationMessage().getString().contains("回退快照")),
                    "The hot restore confirmation is missing its Chinese instructions");
            context.takeScreenshot("absbackup-zh-cn-hot-confirm");
            context.clickScreenButton(Component.translatable("gui.no").getString());
            context.waitTicks(6);
            check(server.computeOnServer(s -> s.overworld().getBlockState(WEST).is(Blocks.WOOL.red())),
                    "Cancelling hot restore changed the world");
            button(context, "hot");
            accept(context);
            Snapshot undo = waitForSnapshot(context, store, Snapshot.Kind.UNDO, "Before " + original.shortId());
            context.waitFor(client -> client.level.getBlockState(WEST).is(Blocks.WOOL.blue())
                    && client.level.getBlockState(EAST).is(Blocks.WOOL.green()), TIMEOUT);
            context.waitFor(client -> hasButton(client, "hot", true), TIMEOUT);
            context.waitFor(client -> !original.area().contains(client.player.chunkPosition()), TIMEOUT);
            server.runOnServer(s -> {
                assertRestoredChunks(s.overworld());
                check(connection.getServerPlayer().isAlive(), "Player did not survive evacuation");
            });
            context.waitFor(client -> client.level.getBrightness(LightLayer.BLOCK, LIGHT) >= 15, TIMEOUT);
            assertOnDisk(server, world, WEST, Blocks.WOOL.blue());
            assertOnDisk(server, world, EAST, Blocks.WOOL.green());

            chooseRow(context, undo.shortId());
            button(context, "hot");
            accept(context);
            context.waitFor(client -> client.level.getBlockState(WEST).is(Blocks.WOOL.red()), TIMEOUT);
            context.waitFor(client -> hasButton(client, "cold", true), TIMEOUT);
            chooseRow(context, LABEL);
            button(context, "cold");
            accept(context);
            context.waitFor(client -> hasButton(client, "cold", true), TIMEOUT);
            Path recovered = recovered(AbsBackup.home().resolve("recovered"), original.shortId());
            var cold = RegionData.read(recovered, Level.OVERWORLD, List.of(WEST_CHUNK, EAST_CHUNK, OUTSIDE_CHUNK));
            check(raw.get(WEST_CHUNK).equals(cold.get(WEST_CHUNK))
                    && raw.get(EAST_CHUNK).equals(cold.get(EAST_CHUNK)),
                    "Cold copy failed to restore exact selected terrain, entities and POIs");
            check(RegionData.read(world, Level.OVERWORLD, List.of(OUTSIDE_CHUNK))
                    .equals(Map.of(OUTSIDE_CHUNK, cold.get(OUTSIDE_CHUNK))), "Cold restore changed a neighboring chunk");

            button(context, "delete");
            accept(context);
            context.waitFor(client -> !hasRow(client, LABEL), TIMEOUT);
            check(store.list().stream().noneMatch(row -> row.id().equals(original.id())), "Delete did not remove the snapshot");
            check(store.readRegion(undo.id(), List.of(WEST_CHUNK)).size() == 1, "Delete damaged another snapshot");

            server.runCommand("absbackup backup command-full");
            Snapshot full = waitForSnapshot(context, store, Snapshot.Kind.WORLD, "command-full");
            server.runCommand("absbackup export " + full.id());
            verifyExport(context, store, full);
            // The storage worker publishes the file before the server thread sends the command reply.
            context.waitTicks(8);
            server.runOnServer(s -> {
                s.overworld().setBlockAndUpdate(WEST, Blocks.WOOL.yellow().defaultBlockState());
                s.overworld().setBlockAndUpdate(EAST, Blocks.WOOL.yellow().defaultBlockState());
                s.overworld().setBlockAndUpdate(OUTSIDE, Blocks.EMERALD_BLOCK.defaultBlockState());
            });
            server.runCommand("absbackup hot " + full.id() + " -1 0 -1 0 confirm");
            waitForSnapshot(context, store, Snapshot.Kind.UNDO, "Before " + full.shortId());
            context.waitFor(client -> client.level.getBlockState(WEST).is(Blocks.WOOL.red()), TIMEOUT);
            check(server.computeOnServer(s -> s.overworld().getBlockState(EAST).is(Blocks.WOOL.yellow())
                    && s.overworld().getBlockState(OUTSIDE).is(Blocks.EMERALD_BLOCK)),
                    "A one-chunk restore from a world ZIP changed an excluded chunk");
            assertOnDisk(server, world, WEST, Blocks.WOOL.red());
            Path recoveryRoot = AbsBackup.home().resolve("recovered");
            server.runCommand("absbackup cold " + full.id() + " 0 0 0 0");
            context.waitFor(client -> hasRecovery(recoveryRoot, full.shortId()), TIMEOUT);
            Path archiveCopy = recovered(recoveryRoot, full.shortId());
            assertOnDisk(server, archiveCopy, EAST, Blocks.WOOL.red());
            assertOnDisk(server, archiveCopy, OUTSIDE, Blocks.EMERALD_BLOCK);
            check(server.computeOnServer(s -> s.overworld().getBlockState(EAST).is(Blocks.WOOL.yellow())),
                    "Creating a cold copy modified the loaded world");

            var distant = new ChunkPos(96, 0);
            BlockPos far = distant.getMiddleBlockPosition(72);
            server.runOnServer(s -> {
                s.overworld().setBlockAndUpdate(far, Blocks.GOLD_BLOCK.defaultBlockState());
                s.saveEverything(true, true, true);
            });
            server.waitFor(s -> s.overworld().getChunkSource().getChunkNow(distant.x(), distant.z()) == null, TIMEOUT);
            server.runCommand("absbackup region 96 0 96 0 unloaded");
            Snapshot unloaded = waitForSnapshot(context, store, Snapshot.Kind.REGION, "unloaded");
            check(store.readRegion(unloaded.id(), List.of(distant)).size() == 1,
                    "An unloaded but generated chunk was omitted");
            check(server.computeOnServer(s -> s.overworld().getChunkSource().getChunkNow(distant.x(), distant.z()) == null),
                    "A backup forced the unloaded target chunk into memory");
            check(store.list().stream().noneMatch(row -> row.label().equals("denied-command")),
                    "A non-operator ran a backup command");
            Path legacyCopy = testLegacyRegion(context, server, store);
            System.out.println("ABS_BACKUP_DEDICATED_PASSED: " + original.id() + " undo " + undo.id());
            return legacyCopy;
        }
    }

    private static Path testLegacyRegion(ClientGameTestContext context, TestServerContext server,
                                         BackupRepository store) throws IOException {
        copyLegacyFixture(store,
                "objects/456b01b66f07afec378b47500f744ace67ab916be5c74dc0d36059855a252f53.nbt",
                "objects/29d5775b2e8dd4bb4efe72c524e884a324defac440497eb9b3fa08a4ec5eb33a.nbt",
                "snapshots/" + LEGACY_REGION + ".json");
        var selected = List.of(WEST_CHUNK, EAST_CHUNK);
        var raw = store.readRegion(LEGACY_REGION, selected);
        check(raw.size() == 2 && raw.values().stream().allMatch(chunk -> chunk.getCompoundOrEmpty(RegionData.TERRAIN)
                .getIntOr("DataVersion", -1) == 5023), "The fixture is not an original 26.3 region backup");
        Snapshot legacy = store.find(LEGACY_REGION);
        context.runOnClient(client -> client.gui.screen().onClose());
        server.runOnServer(s -> edit(s.overworld()));
        open(context);
        context.waitFor(client -> hasRow(client, legacy.shortId()) && client.level.getBlockState(WEST).is(Blocks.WOOL.red())
                && client.level.getBlockState(EAST).is(Blocks.WOOL.red()), TIMEOUT);
        chooseRow(context, legacy.shortId());
        button(context, "hot");
        accept(context);
        context.waitFor(client -> hasButton(client, "hot", true), TIMEOUT);
        check(store.list().stream().noneMatch(row -> row.label().equals("Before " + legacy.shortId())),
                "Attempting a cross-version hot restore created an undo snapshot");
        check(server.computeOnServer(s -> s.overworld().getBlockState(WEST).is(Blocks.WOOL.red())
                && s.overworld().getBlockState(EAST).is(Blocks.WOOL.red())), "Cross-version hot restore changed the active chunks");

        context.waitTicks(15);
        button(context, "cold");
        accept(context);
        Path recoveryRoot = AbsBackup.home().resolve("recovered");
        context.waitFor(client -> hasRecovery(recoveryRoot, legacy.shortId()), TIMEOUT);
        context.waitFor(client -> hasButton(client, "cold", true), TIMEOUT);
        Path copy = recovered(recoveryRoot, legacy.shortId());
        check(RegionData.read(copy, Level.OVERWORLD, selected).equals(raw),
                "Cold restore changed data from the 26.3 region backup");
        check(store.readRegion(LEGACY_REGION, selected).equals(raw), "Restore changed the 26.3 snapshot");
        return copy;
    }

    private static void testSingleplayer(ClientGameTestContext context) throws IOException {
        context.waitForScreen(TitleScreen.class);
        Path game = context.computeOnClient(client -> client.gameDirectory.toPath().toAbsolutePath());
        var profile = new BackupRepository(AbsBackup.home().resolve("client"));
        Files.createDirectories(game.resolve("config"));
        Files.writeString(game.resolve("config/absbackup-test.txt"), "local profile fixture");
        button(context, "local");
        context.waitFor(client -> hasButton(client, "client_backup", true), TIMEOUT);
        check(context.computeOnClient(client -> hasRow(client, "备份客户端") && hasRow(client, "离线存档")),
                "The local backup controls are missing Chinese labels");
        context.takeScreenshot("absbackup-zh-cn-local-backups");
        button(context, "client_backup");
        Snapshot client = waitForSnapshot(context, profile, Snapshot.Kind.CLIENT, "");
        context.waitFor(minecraft -> hasRow(minecraft, client.shortId()), TIMEOUT);
        chooseRow(context, client.shortId());
        button(context, "local_extract");
        accept(context);
        context.waitFor(minecraft -> hasButton(minecraft, "client_backup", true), TIMEOUT);
        Path profileCopy = recovered(AbsBackup.home().resolve("client-recovered"), client.shortId());
        check(Files.readString(profileCopy.resolve("config/absbackup-test.txt")).equals("local profile fixture"),
                "Client configuration did not round-trip");
        context.runOnClient(minecraft -> minecraft.gui.screen().onClose());
        context.waitForScreen(TitleScreen.class);

        String name = "AbsBackup Singleplayer Fixture";
        TestWorldSave save;
        Path original;
        Snapshot snapshot;
        try (var world = context.worldBuilder().setUseConsistentSettings(true).adjustSettings(state -> {
            state.setName(name);
            state.setGameMode(WorldCreationUiState.SelectedGameMode.SURVIVAL);
            state.setAllowCommands(false);
        }).create()) {
            save = world.getWorldSave();
            original = save.getSaveDirectory().toAbsolutePath();
            var store = BackupRepository.forWorld(AbsBackup.home(), original);
            copyLegacyFixture(store, "archives/" + LEGACY_WORLD + ".zip", "snapshots/" + LEGACY_WORLD + ".json");
            world.getConnection().waitForChunksDownload();
            Files.createDirectories(original.resolve("mod-data/nested"));
            Files.writeString(original.resolve("mod-data/nested/state.txt"), "full save fixture");
            world.getServer().runOnServer(server -> {
                var player = world.getConnection().getServerPlayer();
                prepare(server.overworld());
                server.getLevel(Level.NETHER).setBlockAndUpdate(EAST, Blocks.DIAMOND_BLOCK.defaultBlockState());
                server.getLevel(Level.END).setBlockAndUpdate(WEST, Blocks.EMERALD_BLOCK.defaultBlockState());
                player.teleportTo(-7.5, 71, 8.5);
            });
            context.waitFor(minecraft -> WEST_CHUNK.equals(minecraft.player.chunkPosition()), TIMEOUT);
            open(context);
            context.waitFor(minecraft -> hasButton(minecraft, "full_backup", true), TIMEOUT);
            button(context, "map");
            dragChunks(context, WEST_CHUNK, EAST_CHUNK);
            context.waitFor(minecraft -> hasButton(minecraft, "region_backup", true), TIMEOUT);
            button(context, "full_backup");
            snapshot = waitForSnapshot(context, store, Snapshot.Kind.WORLD, "", LEGACY_WORLD);
            context.waitFor(minecraft -> hasRow(minecraft, snapshot.shortId()), TIMEOUT);
            chooseRow(context, snapshot.shortId());
            context.takeScreenshot("absbackup-full-save");
            context.waitTicks(15);
            button(context, "export_zip");
            Path zip = verifyExport(context, store, snapshot);
            context.waitFor(minecraft -> hasButton(minecraft, "cold", true), TIMEOUT);
            Path portable = Archives.extractCopy(zip, game.resolve("saves/PortableWorld"), true);
            check(Files.readString(portable.resolve("mod-data/nested/state.txt")).equals("full save fixture"),
                    "Full save did not preserve custom data");
            assertOnDisk(world.getServer(), portable, OUTSIDE, Blocks.IRON_BLOCK);
            context.waitTicks(15);
            world.getServer().runOnServer(s -> edit(s.overworld()));
            button(context, "cold");
            accept(context);
            context.waitFor(minecraft -> hasButton(minecraft, "cold", true), TIMEOUT);
            check(Files.isRegularFile(recovered(game.resolve("saves"), snapshot.shortId()).resolve("level.dat")),
                    "Singleplayer cold copy did not produce a complete save");
            context.runOnClient(minecraft -> minecraft.getConnection().sendCommand(
                    "absbackup hot " + snapshot.id() + " -1 0 0 0 confirm"));
            waitForSnapshot(context, store, Snapshot.Kind.UNDO, "Before " + snapshot.shortId());
            context.waitFor(minecraft -> minecraft.level.getBlockState(WEST).is(Blocks.WOOL.blue()), TIMEOUT);
            context.waitFor(minecraft -> hasButton(minecraft, "cold", true), TIMEOUT);
            String legacyId = store.find(LEGACY_WORLD).shortId();
            chooseRow(context, legacyId);
            button(context, "cold");
            accept(context);
            context.waitFor(minecraft -> hasRecovery(game.resolve("saves"), legacyId), TIMEOUT);
            context.waitFor(minecraft -> hasButton(minecraft, "cold", true), TIMEOUT);
        }
        try (var reopened = save.open()) {
            reopened.getConnection().waitForChunksDownload();
            check(reopened.getServer().computeOnServer(s -> s.overworld().getBlockState(WEST).is(Blocks.WOOL.blue())
                    && s.overworld().getBlockState(OUTSIDE).is(Blocks.GOLD_BLOCK)),
                    "Live restore was not preserved after shutting down and reopening the same world");
        }
        context.waitForScreen(TitleScreen.class);
        button(context, "local");
        context.waitFor(minecraft -> hasRow(minecraft, snapshot.shortId()), TIMEOUT);
        button(context, "choose_save");
        context.waitFor(minecraft -> hasRow(minecraft, original.getFileName().toString()), TIMEOUT);
        chooseRow(context, original.getFileName().toString());
        accept(context);
        var store = BackupRepository.forWorld(AbsBackup.home(), original);
        Snapshot offline = waitForSnapshot(context, store, Snapshot.Kind.WORLD, "", snapshot.id(), LEGACY_WORLD);
        chooseRow(context, offline.shortId());
        button(context, "export_zip");
        Path exported = verifyExport(context, store, offline);
        context.waitFor(minecraft -> hasButton(minecraft, "client_backup", true), TIMEOUT);
        chooseRow(context, offline.shortId());
        button(context, "delete");
        accept(context);
        context.waitFor(minecraft -> !hasRow(minecraft, offline.shortId()), TIMEOUT);
        check(Files.isRegularFile(exported) && !Files.exists(store.archive(offline.id())),
                "The exported ZIP must survive deletion of its snapshot");
        context.runOnClient(minecraft -> minecraft.gui.screen().onClose());
        context.waitForScreen(TitleScreen.class);

        Path copy = recovered(game.resolve("saves"), snapshot.shortId());
        openRecovered(context, copy, Blocks.IRON_BLOCK);
        System.out.println("ABS_BACKUP_SINGLEPLAYER_PASSED: opened " + copy.getFileName());
        openRecovered(context, game.resolve("saves/PortableWorld"), Blocks.IRON_BLOCK);
        System.out.println("ABS_BACKUP_FULL_SAVE_PASSED: dedicated, singleplayer and offline ZIP exports");
        Path legacyCopy = recovered(game.resolve("saves"), store.find(LEGACY_WORLD).shortId());
        openRecovered(context, legacyCopy, Blocks.IRON_BLOCK);
        System.out.println("ABS_BACKUP_26_3_WORLD_PASSED: opened " + legacyCopy.getFileName());
    }

    private static Path verifyExport(ClientGameTestContext context, BackupRepository store, Snapshot snapshot)
            throws IOException {
        Path zip = AbsBackup.home().resolve("exports/world-" + snapshot.id() + ".zip");
        context.waitFor(client -> Files.isRegularFile(zip), TIMEOUT);
        check(Files.mismatch(store.archive(snapshot.id()), zip) == -1, "Export differs from the full snapshot");
        try (var archive = new ZipFile(zip.toFile())) {
            check(archive.getEntry("level.dat") != null && archive.getEntry("session.lock") == null
                    && archive.getEntry(BackupRepository.WORLD_ID_FILE) == null, "Incorrect world ZIP root");
            check(archive.stream().anyMatch(entry -> entry.getName().startsWith("players/data/")
                    && entry.getName().endsWith(".dat")), "Missing player data");
            for (String dimension : List.of("overworld", "the_nether", "the_end")) {
                check(archive.stream().anyMatch(entry -> !entry.isDirectory()
                        && entry.getName().startsWith("dimensions/minecraft/" + dimension + "/")),
                        "Missing dimension " + dimension);
            }
        }
        return zip;
    }

    private static void openRecovered(ClientGameTestContext context, Path copy, Block outside) {
        context.runOnClient(minecraft -> minecraft.createWorldOpenFlows().openWorld(copy.getFileName().toString(),
                () -> { throw new AssertionError("Cold recovery copy could not be opened"); }));
        context.waitFor(minecraft -> minecraft.getSingleplayerServer() != null && minecraft.player != null, TIMEOUT);
        context.waitFor(minecraft -> minecraft.level.getBlockState(WEST).is(Blocks.WOOL.blue())
                && minecraft.level.getBlockState(EAST).is(Blocks.WOOL.green())
                && minecraft.level.getBlockState(OUTSIDE).is(outside), TIMEOUT);
        var server = context.computeOnClient(minecraft -> minecraft.getSingleplayerServer());
        if (copy.getFileName().toString().equals("PortableWorld")) {
            var dimensions = server.submit(() -> server.getLevel(Level.NETHER).getBlockState(EAST).is(Blocks.DIAMOND_BLOCK)
                    && server.getLevel(Level.END).getBlockState(WEST).is(Blocks.EMERALD_BLOCK));
            context.waitFor(minecraft -> dimensions.isDone(), TIMEOUT);
            check(dimensions.join(), "Nether or End changes were missing in the reopened full save");
        }
        Thread serverThread = server.getRunningThread();
        context.runOnClient(minecraft -> minecraft.disconnectWithSavingScreen());
        context.waitFor(minecraft -> !serverThread.isAlive() && minecraft.getSingleplayerServer() == null, TIMEOUT);
        context.setScreen(TitleScreen::new);
    }

    private static void copyLegacyFixture(BackupRepository store, String... files) throws IOException {
        for (String name : files) {
            Path target = store.root().resolve(name);
            Files.createDirectories(target.getParent());
            try (var fixture = BackupAcceptance.class.getResourceAsStream("/legacy-26.3/" + name)) {
                if (fixture == null) {
                    throw new IOException("Missing 26.3 backup fixture " + name);
                }
                Files.copy(fixture, target);
            }
        }
    }

    private static void prepare(ServerLevel level) {
        for (int z = -1; z <= 1; z++) {
            for (int x = -2; x <= 1; x++) {
                level.setBlockAndUpdate(new ChunkPos(x, z).getMiddleBlockPosition(70), Blocks.STONE.defaultBlockState());
            }
        }
        level.setBlockAndUpdate(WEST, Blocks.WOOL.blue().defaultBlockState());
        level.setBlockAndUpdate(EAST, Blocks.WOOL.green().defaultBlockState());
        level.setBlockAndUpdate(OUTSIDE, Blocks.IRON_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(CHEST, Blocks.CHEST.defaultBlockState());
        chest(level).setItem(0, new ItemStack(Items.DIAMOND, 7));
        chest(level).setChanged();
        level.setBlockAndUpdate(LECTERN, Blocks.LECTERN.defaultBlockState());
        level.setBlockAndUpdate(LIGHT, Blocks.SEA_LANTERN.defaultBlockState());
        level.getBlockTicks().schedule(new net.minecraft.world.ticks.ScheduledTick<>(Blocks.STONE, RESTORE_TICK,
                level.getGameTime() + 10_000, 0));
        level.getFluidTicks().schedule(new net.minecraft.world.ticks.ScheduledTick<>(Fluids.WATER, RESTORE_FLUID,
                level.getGameTime() + 10_000, 1));
        var stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
        stand.setPos(-8.5, 71, 8.5);
        stand.setNoGravity(true);
        stand.setCustomName(Component.literal("AbsBackup entity fixture"));
        level.addFreshEntity(stand);
    }

    private static void edit(ServerLevel level) {
        level.setBlockAndUpdate(WEST, Blocks.WOOL.red().defaultBlockState());
        level.setBlockAndUpdate(EAST, Blocks.WOOL.red().defaultBlockState());
        level.setBlockAndUpdate(OUTSIDE, Blocks.GOLD_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(LECTERN, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(LIGHT, Blocks.AIR.defaultBlockState());
        chest(level).setItem(0, new ItemStack(Items.COAL));
        chest(level).setChanged();
        level.getBlockTicks().clearArea(BoundingBox.fromCorners(RESTORE_TICK, RESTORE_TICK));
        level.getFluidTicks().clearArea(BoundingBox.fromCorners(RESTORE_FLUID, RESTORE_FLUID));
    }

    private static ChestBlockEntity chest(ServerLevel level) {
        return (ChestBlockEntity) level.getBlockEntity(CHEST);
    }

    private static void assertRestoredChunks(ServerLevel level) {
        check(level.getBlockState(WEST).is(Blocks.WOOL.blue()) && level.getBlockState(EAST).is(Blocks.WOOL.green()),
                "The server's active chunks did not restore");
        check(level.getBlockState(OUTSIDE).is(Blocks.GOLD_BLOCK), "Neighbor changed during hot restore");
        check(chest(level).getItem(0).getCount() == 7 && chest(level).getItem(0).is(Items.DIAMOND),
                "Chest contents were not restored");
        check(level.getBlockTicks().hasScheduledTick(RESTORE_TICK, Blocks.STONE), "Block ticks were not restored");
        check(level.getFluidTicks().hasScheduledTick(RESTORE_FLUID, Fluids.WATER), "Fluid ticks were not restored");
        check(level.getPoiManager().getType(LECTERN).isPresent(), "POI was not restored");
        check(level.getBrightness(LightLayer.BLOCK, LIGHT) >= 15, "Block light was not propagated");
    }

    private static void assertOnDisk(TestServerContext server, Path world, BlockPos pos, Block block) throws IOException {
        ChunkPos chunk = ChunkPos.containing(pos);
        CompoundTag terrain = RegionData.read(world, Level.OVERWORLD, List.of(chunk)).get(chunk)
                .getCompoundOrEmpty(RegionData.TERRAIN);
        server.runOnServer(s -> {
            ServerLevel level = s.overworld();
            var data = SerializableChunkData.parse(level, PalettedContainerFactory.create(level.registryAccess()), terrain);
            int y = net.minecraft.core.SectionPos.blockToSectionCoord(pos.getY());
            var saved = data.sectionData().stream().filter(section -> section.y() == y).findFirst().orElseThrow();
            check(saved.chunkSection().getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15).is(block),
                    "Restored block is missing from the Anvil file at " + pos);
        });
    }

    private static Snapshot waitForSnapshot(ClientGameTestContext context, BackupRepository store,
                                            Snapshot.Kind kind, String label, java.util.UUID... excluded) throws IOException {
        List<java.util.UUID> skip = List.of(excluded);
        for (int tick = 0; tick < TIMEOUT; tick++) {
            var newest = store.list().stream().filter(row -> row.kind() == kind
                    && row.label().equals(label) && !skip.contains(row.id())).findFirst();
            if (newest.isPresent()) {
                context.waitTicks(8);
                return newest.get();
            }
            context.waitTick();
        }
        throw new AssertionError("Snapshot did not appear: " + kind + " " + label);
    }

    private static Path recovered(Path root, String shortId) throws IOException {
        try (var files = Files.list(root)) {
            return files.filter(file -> file.getFileName().toString().startsWith("Recovered-" + shortId + "-"))
                    .findFirst().orElseThrow(() -> new AssertionError("No recovered copy for " + shortId + " in " + root));
        }
    }

    private static boolean hasRecovery(Path root, String shortId) {
        try (var files = Files.list(root)) {
            return files.anyMatch(file -> file.getFileName().toString().startsWith("Recovered-" + shortId + "-"));
        } catch (IOException error) {
            return false;
        }
    }

    private static void open(ClientGameTestContext context) {
        context.getInput().pressKey(InputConstants.KEY_F8);
        context.waitForScreen(BackupScreen.class);
    }

    private static void button(ClientGameTestContext context, String key) {
        context.clickScreenButton(Component.translatable("absbackup." + key).getString());
    }

    private static boolean hasButton(net.minecraft.client.Minecraft client, String key, boolean active) {
        return client.gui.screen() != null && Screens.getWidgets(client.gui.screen()).stream().anyMatch(widget ->
                widget.getMessage().getString().equals(Component.translatable("absbackup." + key).getString())
                        && (!active || widget.active));
    }

    private static boolean hasRow(net.minecraft.client.Minecraft client, String text) {
        return client.gui.screen() != null && Screens.getWidgets(client.gui.screen()).stream()
                .anyMatch(widget -> widget.getMessage().getString().contains(text));
    }

    private static void chooseRow(ClientGameTestContext context, String text) {
        context.waitFor(client -> client.gui.screen() != null && Screens.getWidgets(client.gui.screen()).stream()
                .anyMatch(widget -> widget.active && widget.getMessage().getString().contains(text)), TIMEOUT);
        String label = context.computeOnClient(client -> Screens.getWidgets(client.gui.screen()).stream()
                .filter(widget -> widget.active && widget.getMessage().getString().contains(text))
                .findFirst().orElseThrow().getMessage().getString());
        context.clickScreenButton(label);
    }

    private static void accept(ClientGameTestContext context) {
        context.waitForScreen(ConfirmScreen.class);
        context.clickScreenButton(Component.translatable("gui.yes").getString());
    }

    private static void dragChunks(ClientGameTestContext context, ChunkPos first, ChunkPos last) {
        double[] points = context.computeOnClient(client -> {
            var screen = client.gui.screen();
            int content = Math.min(700, screen.width - 16);
            int cols = Math.clamp((content - 4) / 16, 1, 15);
            int rows = Math.clamp((screen.height - 154) / 16, 1, 15);
            int x = (screen.width - content) / 2 + (content - cols * 16) / 2;
            int z = 79;
            var pos = client.player.chunkPosition();
            int minX = pos.x() - cols / 2;
            int minZ = pos.z() - rows / 2;
            double scaleX = client.getWindow().getScreenWidth() / (double) screen.width;
            double scaleY = client.getWindow().getScreenHeight() / (double) screen.height;
            return new double[] {
                    (x + (first.x() - minX) * 16 + 8) * scaleX,
                    (z + (first.z() - minZ) * 16 + 8) * scaleY,
                    (x + (last.x() - minX) * 16 + 8) * scaleX,
                    (z + (last.z() - minZ) * 16 + 8) * scaleY
            };
        });
        var input = context.getInput();
        input.setCursorPos(points[0], points[1]);
        input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
        context.waitTick();
        input.setCursorPos(points[2], points[3]);
        context.waitTick();
        input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
