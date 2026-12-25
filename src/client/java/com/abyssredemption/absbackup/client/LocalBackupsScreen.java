package com.abyssredemption.absbackup.client;

import com.abyssredemption.absbackup.AbsBackup;
import com.abyssredemption.absbackup.BackupProblem;
import com.abyssredemption.absbackup.Snapshot;
import com.abyssredemption.absbackup.storage.Archives;
import com.abyssredemption.absbackup.storage.BackupRepository;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.DirectoryLock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static com.abyssredemption.absbackup.client.BackupScreen.tr;

final class LocalBackupsScreen extends Screen {
    private static final List<String> PROFILE_FILES = List.of("options.txt", "optionsof.txt", "servers.dat",
            "hotbar.nbt", "config", "resourcepacks", "shaderpacks");
    private static final java.util.concurrent.Executor EXECUTOR = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("AbsBackup local archives").factory());
    private static final int PAGE_SIZE = 7;

    private final Screen parent;
    private final BackupRepository profile = new BackupRepository(AbsBackup.home().resolve("client"));
    private List<Row> archives = List.of();
    private List<Path> saves = List.of();
    private int page;
    private boolean choosingWorld;
    private boolean initialized;
    private boolean busy;
    private Row selected;
    private Component status = Component.empty();
    private int left;
    private int right;

    LocalBackupsScreen(Screen parent) {
        super(tr("local"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int contentWidth = Math.min(600, width - 16);
        left = (width - contentWidth) / 2;
        right = left + contentWidth;
        if (!initialized) {
            initialized = true;
            load(tr("loading"));
        }
        rebuild();
    }

    private void rebuild() {
        clearWidgets();
        button(left, 29, 102, tr("client_backup"), this::backupProfile).active = !busy;
        if (minecraft.player == null) {
            button(left + 106, 29, 92, tr(choosingWorld ? "snapshots" : "choose_save"), () -> {
                choosingWorld = !choosingWorld;
                page = 0;
                selected = null;
                load(tr("loading"));
            }).active = !busy;
        }
        button(right - 35, 29, 35, Component.literal("×"), this::onClose);
        int count = choosingWorld ? saves.size() : archives.size();
        int rowHeight = Math.clamp((height - 122) / PAGE_SIZE, 12, 20);
        for (int index = page * PAGE_SIZE; index < Math.min((page + 1) * PAGE_SIZE, count); index++) {
            int y = 55 + index % PAGE_SIZE * rowHeight;
            if (choosingWorld) {
                Path save = saves.get(index);
                Button choose = addRenderableWidget(Button.builder(Component.literal(font.plainSubstrByWidth(
                        save.getFileName().toString(), right - left - 12)), button -> confirmWorld(save))
                        .bounds(left, y, right - left, rowHeight).build());
                choose.active = !busy;
            } else {
                Row row = archives.get(index);
                String name = BackupScreen.timestamp(row.info()) + "  "
                        + (row.info().kind() == Snapshot.Kind.CLIENT ? tr("kind.client").getString() : row.info().world())
                        + "  " + row.info().shortId();
                Button choose = addRenderableWidget(Button.builder(Component.literal(font.plainSubstrByWidth(
                        name, right - left - 12)), button -> {
                    selected = row;
                    rebuild();
                }).bounds(left, y, right - left, rowHeight).build());
                choose.active = !busy && row != selected;
            }
        }
        int footer = height - 50;
        if (!choosingWorld) {
            button(left, footer, 102, tr("local_extract"), () -> confirmArchive(false)).active = !busy && selected != null;
            button(left + 106, footer, 52, tr("delete"), () -> confirmArchive(true)).active = !busy && selected != null;
            if (selected != null && selected.info().kind() == Snapshot.Kind.WORLD) {
                Row world = selected;
                button(left + 162, footer, 60, tr("export_zip"), () -> work(() -> {
                    Path zip = world.repository().exportWorldZip(world.info().id(), AbsBackup.home());
                    return tr("zip_saved", "absbackup/exports/" + zip.getFileName());
                })).active = !busy;
            }
        }
        button(right - 82, footer, 36, Component.literal("‹"), () -> {
            page--;
            rebuild();
        }).active = page > 0 && !busy;
        button(right - 36, footer, 36, Component.literal("›"), () -> {
            page++;
            rebuild();
        }).active = (page + 1) * PAGE_SIZE < count && !busy;
    }

    private void backupProfile() {
        work(() -> {
            Path game = minecraft.gameDirectory.toPath().toAbsolutePath().normalize();
            Path stage = profile.temporaryDirectory("profile-stage-");
            try {
                Archives.stage(game, stage, PROFILE_FILES, false);
                Snapshot info = profile.saveArchive(Snapshot.Kind.CLIENT, "Minecraft", "", stage);
                return tr("saved_client", info.shortId());
            } finally {
                Archives.removeTree(stage);
            }
        });
    }

    private void confirmWorld(Path world) {
        minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            minecraft.gui.setScreen(this);
            if (yes) {
                choosingWorld = false;
                page = 0;
                work(() -> {
                    try (var lock = DirectoryLock.create(world)) {
                        BackupRepository target = BackupRepository.forWorld(AbsBackup.home(), world);
                        Path stage = target.temporaryDirectory("world-stage-");
                        try {
                            Archives.stage(world, stage, List.of(), true);
                            Snapshot info = target.saveArchive(Snapshot.Kind.WORLD, world.getFileName().toString(), "", stage);
                            return tr("saved_world", info.id().toString());
                        } finally {
                            Archives.removeTree(stage);
                        }
                    }
                });
            }
        }, tr("full_backup"), tr("confirm.world", world.getFileName().toString())));
    }

    private void confirmArchive(boolean delete) {
        Row row = selected;
        if (row == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            minecraft.gui.setScreen(this);
            if (yes) {
                work(() -> {
                    if (delete) {
                        row.repository().delete(row.info().id());
                        return tr("deleted", row.info().shortId());
                    }
                    Path parent = row.info().kind() == Snapshot.Kind.WORLD
                            ? savesDirectory() : AbsBackup.home().resolve("client-recovered");
                    Path destination = parent.resolve("Recovered-" + row.info().shortId() + "-"
                            + UUID.randomUUID().toString().substring(0, 8));
                    row.repository().export(row.info().id(), destination);
                    return tr("exported", destination.toString());
                });
            }
        }, tr(delete ? "delete" : "local_extract"), tr(delete ? "confirm.delete" : "confirm.cold",
                row.info().shortId(), row.info().world())));
    }

    private void work(Callable<Component> operation) {
        if (busy) {
            return;
        }
        busy = true;
        status = tr("working");
        rebuild();
        EXECUTOR.execute(() -> {
            Component result;
            try {
                result = operation.call();
            } catch (Exception error) {
                AbsBackup.LOGGER.warn("Local backup operation failed", error);
                result = BackupProblem.feedback(error);
            }
            Component message = result;
            minecraft.execute(() -> {
                selected = null;
                load(message);
            });
        });
    }

    private void load(Component message) {
        busy = true;
        status = message;
        rebuild();
        boolean offline = minecraft.player == null;
        EXECUTOR.execute(() -> {
            try {
                List<Row> found = findArchives(offline);
                List<Path> worlds = offline ? findSaves() : List.of();
                minecraft.execute(() -> {
                    archives = found;
                    saves = worlds;
                    int count = choosingWorld ? saves.size() : archives.size();
                    page = Math.min(page, Math.max(0, (count - 1) / PAGE_SIZE));
                    busy = false;
                    status = message.equals(tr("loading")) ? Component.empty() : message;
                    rebuild();
                });
            } catch (IOException error) {
                minecraft.execute(() -> {
                    busy = false;
                    status = BackupProblem.feedback(error);
                    rebuild();
                });
            }
        });
    }

    private List<Row> findArchives(boolean offline) throws IOException {
        var result = new ArrayList<Row>();
        profile.list().forEach(info -> result.add(new Row(profile, info)));
        Path worlds = AbsBackup.home().resolve("worlds");
        if (offline && Files.isDirectory(worlds)) {
            try (var folders = Files.list(worlds)) {
                for (Path path : folders.filter(Files::isDirectory).toList()) {
                    var store = new BackupRepository(path);
                    store.list().stream().filter(info -> info.kind() == Snapshot.Kind.WORLD)
                            .forEach(info -> result.add(new Row(store, info)));
                }
            }
        }
        result.sort(Comparator.comparingLong((Row row) -> row.info().time()).reversed());
        return result;
    }

    private List<Path> findSaves() throws IOException {
        Path directory = savesDirectory();
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            return files.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(path.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)).sorted().toList();
        }
    }

    private Path savesDirectory() {
        return minecraft.gameDirectory.toPath().toAbsolutePath().resolve("saves");
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics) {
        graphics.fill(0, 0, width, height, 0xF0121920);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        g.text(font, title, left, 12, 0xFF70E2BE);
        g.fill(left, 24, right, 25, 0xFF33434A);
        if (!busy && (choosingWorld ? saves.isEmpty() : archives.isEmpty())) {
            g.text(font, tr(choosingWorld ? "no_worlds" : "empty"), left, 61, 0xFF9DB1BA);
        }
        if (selected != null) {
            g.text(font, font.plainSubstrByWidth(BackupScreen.summary(selected.info()).getString(), right - left),
                    left, height - 65, 0xFF70E2BE);
        }
        g.textWithWordWrap(font, status, left, height - 26, right - left, 0xFFD0E0E6);
        super.extractRenderState(g);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    private Button button(int x, int y, int w, Component label, Runnable action) {
        return addRenderableWidget(Button.builder(label, ignored -> action.run()).bounds(x, y, w, 20).build());
    }

    private record Row(BackupRepository repository, Snapshot info) {}
}
