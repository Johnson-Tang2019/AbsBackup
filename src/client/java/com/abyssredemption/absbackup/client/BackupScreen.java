package com.abyssredemption.absbackup.client;

import com.abyssredemption.absbackup.ChunkArea;
import com.abyssredemption.absbackup.Snapshot;
import com.abyssredemption.absbackup.Wire;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

final class BackupScreen extends Screen {
    private static final int BACKGROUND = 0xF0121920;
    private static final int PANEL = 0xFF202B33;
    private static final int TEXT = 0xFFF0F5F7;
    private static final int FAINT = 0xFF9DB1BA;
    private static final int ACCENT = 0xFF70E2BE;
    private static final int WARNING = 0xFFFFBD73;
    private static final int DIVIDER = 0xFF33434A;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");

    private final Screen parent;
    private final ChunkPos spawn;
    private final String spawnDimension;
    private boolean map;
    private boolean initialized;
    private boolean ready;
    private boolean connected;
    private int left;
    private int right;
    private int listSequence;
    private int queuedListPage = -1;
    private long lastListSent;
    private int mapSequence;
    private int operation;
    private int page;
    private boolean more;
    private List<Snapshot> snapshots = List.of();
    private List<String> dimensions = List.of();
    private Snapshot selected;
    private String dimension;
    private String label = "";
    private Component status = Component.empty();
    private boolean failed;
    private int centerX;
    private int centerZ;
    private int tile = 16;
    private int mapLeft;
    private int mapTop;
    private ChunkArea eyes;
    private ChunkArea selection;
    private ChunkPos anchor;
    private boolean panning;
    private double panX;
    private double panZ;
    private long refreshAt;
    private Wire.Tiles terrain;
    private EditBox centerInput;
    private Button regionButton;
    private Button hotButton;
    private Button coldButton;

    BackupScreen(Screen parent, LocalPlayer player) {
        super(Component.literal("AbsBackup"));
        this.parent = parent;
        spawn = player.chunkPosition();
        centerX = spawn.x();
        centerZ = spawn.z();
        spawnDimension = player.level().dimension().identifier().toString();
        dimension = spawnDimension;
    }

    @Override
    protected void init() {
        int contentWidth = Math.min(700, width - 16);
        left = (width - contentWidth) / 2;
        right = left + contentWidth;
        connected = ClientPlayNetworking.canSend(Wire.Request.TYPE);
        if (!initialized) {
            initialized = true;
            if (connected) {
                list(0);
            } else {
                status = tr("unsupported");
            }
        }
        rebuild();
    }

    private void rebuild() {
        clearWidgets();
        button(left, 28, 76, 20, tr("snapshots"), () -> switchTab(false)).active = map;
        button(left + 80, 28, 72, 20, tr("map"), () -> switchTab(true)).active = !map && ready;
        button(right - 132, 28, 100, 20, tr("local"), () -> minecraft.gui.setScreen(new LocalBackupsScreen(this)));
        button(right - 28, 28, 28, 20, Component.literal("×"), this::onClose);
        if (!ready) {
            return;
        }
        if (map) {
            layoutMap();
        } else {
            layoutList();
        }
        updateButtons();
    }

    private void layoutList() {
        fullBackupButton(left, 53);
        button(left + 80, 53, 56, 20, tr("refresh"), () -> list(page)).active = operation == 0;
        EditBox name = new EditBox(font, left + 140, 53, Math.max(36, right - left - 226), 20, tr("label"));
        name.setMaxLength(80);
        name.setValue(label);
        name.setHint(tr("label"));
        name.setResponder(value -> label = value);
        addRenderableWidget(name);
        button(right - 82, 53, 36, 20, Component.literal("‹"), () -> list(page - 1)).active = page > 0 && operation == 0;
        button(right - 38, 53, 36, 20, Component.literal("›"), () -> list(page + 1)).active = more && operation == 0;

        int rowH = Math.clamp((height - 156) / Wire.PAGE_SIZE, 10, 20);
        for (int i = 0; i < snapshots.size(); i++) {
            Snapshot row = snapshots.get(i);
            int y = 78 + i * rowH;
            String label = snapshotLabel(row);
            String text = timestamp(row) + "  " + tr("kind." + row.kind().name().toLowerCase(java.util.Locale.ROOT)).getString()
                    + "  " + row.shortId() + (label.isBlank() ? "" : "  " + label);
            Button choose = button(left + 2, y, right - left - 4, rowH, Component.literal(
                    font.plainSubstrByWidth(text, right - left - 28)), () -> {
                selected = row;
                rebuild();
            });
            choose.active = operation == 0 && (selected == null || !selected.id().equals(row.id()));
        }
        int y = height - 52;
        hotButton = button(left, y, 72, 20, tr("hot"), () -> confirm(Wire.Action.HOT, null));
        coldButton = button(left + 76, y, 84, 20, tr("cold"), () -> confirm(Wire.Action.COLD, null));
        if (selected != null && selected.kind() == Snapshot.Kind.WORLD) {
            button(right - 124, y, 72, 20, tr("export_zip"),
                    () -> perform(Wire.Action.EXPORT_WORLD, selected, null)).active = operation == 0;
        } else {
            button(right - 108, y, 56, 20, tr("locate"), this::locateSnapshot)
                    .active = selected != null && selected.area() != null && operation == 0;
        }
        button(right - 48, y, 48, 20, tr("delete"), () -> confirm(Wire.Action.DELETE, null))
                .active = selected != null && operation == 0;
    }

    private void fullBackupButton(int x, int y) {
        button(x, y, 76, 20, tr("full_backup"), () -> perform(Wire.Action.WORLD, null, null))
                .active = operation == 0;
    }

    private void layoutMap() {
        fullBackupButton(right - 76, 2);
        button(left, 53, 76, 20, Component.literal(font.plainSubstrByWidth(
                dimensionName(dimension).getString(), 66)), this::nextDimension);
        centerInput = new EditBox(font, left + 80, 53, Math.max(52, right - left - 182), 20, tr("coordinates"));
        centerInput.setMaxLength(32);
        centerInput.setHint(tr("coordinates"));
        addRenderableWidget(centerInput);
        button(right - 98, 53, 48, 20, tr("go"), this::goTo);
        button(right - 46, 53, 46, 20, tr("reset"), this::resetMap);
        int y = height - 52;
        regionButton = button(left, y, 88, 20, tr("region_backup"), () -> perform(Wire.Action.REGION, null, selection));
        hotButton = button(left + 92, y, 74, 20, tr("hot"), () -> confirm(Wire.Action.HOT, selection));
        coldButton = button(left + 170, y, 78, 20, tr("cold"), () -> confirm(Wire.Action.COLD, selection));
        viewport();
    }

    private void viewport() {
        int cols = Math.clamp((right - left - 4) / tile, 1, 15);
        int rows = Math.clamp((height - 154) / tile, 1, 15);
        int limit = ChunkArea.MAX_COORDINATE;
        int minX = Math.clamp(centerX - cols / 2, -limit, limit - cols + 1);
        int minZ = Math.clamp(centerZ - rows / 2, -limit, limit - rows + 1);
        eyes = new ChunkArea(minX, minZ, minX + cols - 1, minZ + rows - 1);
        mapLeft = left + (right - left - cols * tile) / 2;
        mapTop = 79;
        refreshAt = System.nanoTime() + 230_000_000L;
    }

    @Override
    public void tick() {
        if (queuedListPage >= 0) {
            list(queuedListPage);
        }
        if (map && refreshAt != 0 && mapSequence == 0 && System.nanoTime() >= refreshAt && ClientPlayNetworking.canSend(Wire.Request.TYPE)) {
            refreshAt = 0;
            if (eyes.valid(ChunkArea.MAX_MAP_CHUNKS)) {
                mapSequence = send(Wire.Action.MAP, dimension, eyes, Wire.NONE, "", 0);
            }
        }
    }

    private void switchTab(boolean showMap) {
        map = showMap;
        rebuild();
    }

    private void list(int page) {
        if (operation == 0 && ClientPlayNetworking.canSend(Wire.Request.TYPE)) {
            long now = System.nanoTime();
            if (lastListSent != 0 && now - lastListSent < 240_000_000L) {
                queuedListPage = page;
                return;
            }
            lastListSent = now;
            queuedListPage = -1;
            listSequence = send(Wire.Action.LIST, "", null, Wire.NONE, "", page);
        }
    }

    private void perform(Wire.Action action, Snapshot snapshot, ChunkArea area) {
        if (operation != 0 || !ClientPlayNetworking.canSend(Wire.Request.TYPE)) {
            return;
        }
        String targetDimension = action == Wire.Action.REGION || area != null ? dimension : "";
        status = tr("working");
        failed = false;
        operation = send(action, targetDimension, area, snapshot == null ? Wire.NONE : snapshot.id(), label, 0);
        rebuild();
    }

    private void confirm(Wire.Action action, ChunkArea area) {
        Snapshot row = selected;
        if (row == null || operation != 0) {
            return;
        }
        String suffix = switch (action) {
            case HOT -> "hot";
            case COLD -> "cold";
            case DELETE -> "delete";
            default -> throw new IllegalArgumentException();
        };
        ChunkArea bounds = area == null ? row.area() : area;
        minecraft.gui.setScreen(new ConfirmScreen(answer -> {
            minecraft.gui.setScreen(this);
            if (answer) {
                perform(action, row, area);
            }
        }, tr(suffix), tr("confirm." + suffix, row.shortId(), bounds == null ? tr("full_world") : range(bounds))));
    }

    private void locateSnapshot() {
        if (selected != null && selected.area() != null) {
            dimension = selected.dimension();
            selection = selected.area();
            centerX = (selection.minX() + selection.maxX()) / 2;
            centerZ = (selection.minZ() + selection.maxZ()) / 2;
            switchTab(true);
        }
    }

    private void nextDimension() {
        if (dimensions.isEmpty()) {
            return;
        }
        dimension = dimensions.get((dimensions.indexOf(dimension) + 1) % dimensions.size());
        selection = null;
        terrain = null;
        centerX = dimension.equals(spawnDimension) ? spawn.x() : 0;
        centerZ = dimension.equals(spawnDimension) ? spawn.z() : 0;
        rebuild();
    }

    private void goTo() {
        try {
            String[] coordinates = centerInput.getValue().strip().split("[,\\s]+");
            if (coordinates.length != 2) {
                throw new NumberFormatException();
            }
            int x = Integer.parseInt(coordinates[0]);
            int z = Integer.parseInt(coordinates[1]);
            if (!ChunkArea.validPosition(x, z)) {
                throw new NumberFormatException();
            }
            recenter(x, z);
        } catch (NumberFormatException error) {
            status = tr("coordinates_invalid");
            failed = true;
        }
    }

    private void resetMap() {
        dimension = minecraft.player.level().dimension().identifier().toString();
        centerX = minecraft.player.chunkPosition().x();
        centerZ = minecraft.player.chunkPosition().z();
        selection = null;
        terrain = null;
        rebuild();
    }

    private void recenter(int x, int z) {
        centerX = Math.clamp(x, -ChunkArea.MAX_COORDINATE, ChunkArea.MAX_COORDINATE);
        centerZ = Math.clamp(z, -ChunkArea.MAX_COORDINATE, ChunkArea.MAX_COORDINATE);
        viewport();
    }

    private void updateButtons() {
        boolean allowed = operation == 0;
        boolean valid = selection != null && selection.valid(ChunkArea.MAX_BACKUP_CHUNKS);
        if (map && regionButton != null) {
            regionButton.active = allowed && valid;
        }
        if (hotButton != null && coldButton != null) {
            boolean same = selected != null && (selected.kind() == Snapshot.Kind.WORLD || dimension.equals(selected.dimension()));
            hotButton.active = allowed && selected != null && (map ? valid && same : selected.area() != null);
            coldButton.active = allowed && selected != null && (!map || valid && same);
        }
    }

    void receive(Wire.Reply message) {
        if (message.action() == Wire.Action.MAP && message.sequence() == mapSequence) {
            mapSequence = 0;
            status = message.message();
            failed = true;
            return;
        }
        if (message.action() == Wire.Action.LIST && message.sequence() == listSequence) {
            if (message.success()) {
                ready = true;
                snapshots = message.snapshots();
                page = message.page();
                more = message.more();
                dimensions = message.dimensions();
            } else {
                status = message.message();
                failed = true;
            }
            rebuild();
            return;
        }
        if (message.sequence() == operation) {
            operation = 0;
            status = message.message();
            failed = !message.success();
            if (minecraft.gui.screen() != this && minecraft.player != null) {
                minecraft.gui.hud.getChat().addClientSystemMessage(status);
            }
            if (message.success()) {
                if (message.action() == Wire.Action.WORLD) {
                    map = false;
                    selected = null;
                }
                if (message.action() == Wire.Action.DELETE) {
                    if (selected != null) {
                        UUID removed = selected.id();
                        snapshots = snapshots.stream().filter(row -> !row.id().equals(removed)).toList();
                    }
                    selected = null;
                }
                list(0);
                if (map) {
                    viewport();
                }
            }
            rebuild();
        }
    }

    void receive(Wire.Tiles message) {
        if (message.sequence() == mapSequence) {
            mapSequence = 0;
            if (message.dimension().equals(dimension)) {
                terrain = message;
            }
        }
    }

    private static int send(Wire.Action action, String dimension, ChunkArea bounds, UUID snapshot, String label, int page) {
        int seq = AbsBackupClient.sequence();
        ClientPlayNetworking.send(new Wire.Request(seq, action, dimension, bounds, snapshot, label, page));
        return seq;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics) {
        graphics.fill(0, 0, width, height, BACKGROUND);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        g.text(font, title, left, 12, ACCENT);
        g.fill(left, 24, right, 25, DIVIDER);
        if (ready && map) {
            drawMap(g, g.mouseX(), g.mouseY());
        } else if (ready) {
            if (snapshots.isEmpty()) {
                g.text(font, tr("empty"), left + 2, 84, FAINT);
            }
            if (selected != null) {
                drawLine(g, summary(selected), height - 70, ACCENT);
            }
        }
        if (!status.getString().isEmpty()) {
            g.textWithWordWrap(font, status, left, height - 28, right - left, failed ? WARNING : ACCENT);
        }
        super.extractRenderState(g);
    }

    private void drawMap(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int mapRight = mapLeft + columns() * tile;
        int mapBottom = mapTop + (eyes.maxZ() - eyes.minZ() + 1) * tile;
        g.fill(mapLeft - 1, mapTop - 1, mapRight + 1, mapBottom + 1, DIVIDER);
        g.enableScissor(mapLeft, mapTop, mapRight, mapBottom);
        for (int z = eyes.minZ(); z <= eyes.maxZ(); z++) {
            for (int x = eyes.minX(); x <= eyes.maxX(); x++) {
                int sx = screenX(x);
                int sz = screenZ(z);
                g.fill(sx, sz, sx + tile, sz + tile, ((x + z) & 1) == 0 ? PANEL : 0xFF1C262F);
                drawTile(g, new ChunkPos(x, z), sx, sz);
                g.fill(sx, sz, sx + tile, sz + 1, 0x53313D4A);
                g.fill(sx, sz, sx + 1, sz + tile, 0x53313D4A);
            }
        }
        if (selected != null && selected.area() != null && dimension.equals(selected.dimension())) {
            mark(g, selected.area(), 0x1AFFBD73, WARNING);
        }
        if (selection != null) {
            boolean valid = selection.valid(ChunkArea.MAX_BACKUP_CHUNKS);
            mark(g, selection, valid ? 0x4070E2BE : 0x40FF6666, valid ? ACCENT : 0xFFFF6666);
        }
        if (minecraft.player != null && dimension.equals(minecraft.player.level().dimension().identifier().toString())) {
            ChunkPos pos = minecraft.player.chunkPosition();
            int x = screenX(pos.x()) + tile / 2;
            int z = screenZ(pos.z()) + tile / 2;
            g.fill(x - 2, z - 2, x + 3, z + 3, 0xFFFFFFFF);
        }
        g.disableScissor();
        ChunkPos hover = chunkAt(mouseX, mouseY, false);
        Component coordinates = hover == null ? tr("map_controls") : tr("map_hover", hover.x(), hover.z());
        if (selection != null) {
            coordinates = tr("selected_area", range(selection), selection.size());
        }
        drawLine(g, coordinates, height - 75, FAINT);
        if (selected != null) {
            drawLine(g, summary(selected), height - 64, WARNING);
        }
    }

    private void drawTile(GuiGraphicsExtractor g, ChunkPos pos, int sx, int sz) {
        if (terrain == null || !terrain.area().contains(pos)) {
            return;
        }
        ChunkArea data = terrain.area();
        int start = ((pos.z() - data.minZ()) * (data.maxX() - data.minX() + 1) + pos.x() - data.minX()) * Wire.TILE_PIXELS;
        for (int row = 0; row < Wire.TILE_EDGE; row++) {
            for (int col = 0; col < Wire.TILE_EDGE; col++) {
                int color = terrain.colors()[start + row * Wire.TILE_EDGE + col];
                if (color != 0) {
                    g.fill(sx + col * tile / Wire.TILE_EDGE, sz + row * tile / Wire.TILE_EDGE,
                            sx + (col + 1) * tile / Wire.TILE_EDGE, sz + (row + 1) * tile / Wire.TILE_EDGE, color);
                }
            }
        }
    }

    private void mark(GuiGraphicsExtractor g, ChunkArea area, int fill, int stroke) {
        int x = screenX(area.minX());
        int z = screenZ(area.minZ());
        int w = (area.maxX() - area.minX() + 1) * tile;
        int h = (area.maxZ() - area.minZ() + 1) * tile;
        g.fill(x, z, x + w, z + h, fill);
        g.outline(x, z, w, h, stroke);
    }

    private void drawLine(GuiGraphicsExtractor g, Component value, int y, int color) {
        g.text(font, font.plainSubstrByWidth(value.getString(), right - left), left, y, color);
    }

    private int screenX(int chunkX) { return mapLeft + (chunkX - eyes.minX()) * tile; }
    private int screenZ(int chunkZ) { return mapTop + (chunkZ - eyes.minZ()) * tile; }
    private int columns() { return eyes.maxX() - eyes.minX() + 1; }

    private ChunkPos chunkAt(double x, double z, boolean clamp) {
        int col = (int) Math.floor((x - mapLeft) / tile) + eyes.minX();
        int row = (int) Math.floor((z - mapTop) / tile) + eyes.minZ();
        var point = new ChunkPos(col, row);
        if (clamp) {
            return new ChunkPos(Math.clamp(col, eyes.minX(), eyes.maxX()), Math.clamp(row, eyes.minZ(), eyes.maxZ()));
        }
        return eyes.contains(point) ? point : null;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (map && ready) {
            ChunkPos c = chunkAt(event.x(), event.y(), false);
            if (c != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                anchor = c;
                select(c);
                return true;
            }
            if (c != null && event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
                panning = true;
                panX = 0;
                panZ = 0;
                return true;
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dz) {
        if (map && anchor != null) {
            select(chunkAt(event.x(), event.y(), true));
            return true;
        }
        if (map && panning) {
            panX += dx;
            panZ += dz;
            int mx = (int) (panX / tile);
            int mz = (int) (panZ / tile);
            if (mx != 0 || mz != 0) {
                panX -= mx * tile;
                panZ -= mz * tile;
                recenter(centerX - mx, centerZ - mz);
            }
            return true;
        }
        return super.mouseDragged(event, dx, dz);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (map && anchor != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            select(chunkAt(event.x(), event.y(), true));
            anchor = null;
            return true;
        }
        if (panning && event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            panning = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontally, double vertically) {
        if (map && ready && chunkAt(x, y, false) != null && vertically != 0) {
            tile = Math.clamp(tile + (vertically > 0 ? 4 : -4), 8, 36);
            viewport();
            return true;
        }
        return super.mouseScrolled(x, y, horizontally, vertically);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (map && ready && !centerInput.isFocused()) {
            int dx = 0;
            int dz = 0;
            switch (event.key()) {
                case InputConstants.KEY_LEFT -> dx = -1;
                case InputConstants.KEY_RIGHT -> dx = 1;
                case InputConstants.KEY_UP -> dz = -1;
                case InputConstants.KEY_DOWN -> dz = 1;
                default -> { return super.keyPressed(event); }
            }
            recenter(centerX + dx, centerZ + dz);
            return true;
        }
        return super.keyPressed(event);
    }

    private void select(ChunkPos end) {
        selection = ChunkArea.between(anchor.x(), anchor.z(), end.x(), end.z());
        updateButtons();
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    private Button button(int x, int y, int width, int height, Component text, Runnable action) {
        return addRenderableWidget(Button.builder(text, ignored -> action.run()).bounds(x, y, width, height).build());
    }

    static String timestamp(Snapshot row) {
        return DATE.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(row.time()));
    }

    static Component summary(Snapshot row) {
        String size = row.bytes() >= 1024 * 1024 ? (row.bytes() / (1024 * 1024)) + " MiB"
                : Math.max(1, row.bytes() / 1024) + " KiB";
        return row.area() == null ? tr("archive_summary", row.shortId(), row.world(), size)
                : tr("region_summary", row.shortId(), dimensionName(row.dimension()), range(row.area()),
                        row.chunks(), row.area().size(), size);
    }

    private static Component dimensionName(String identifier) {
        return switch (identifier) {
            case "minecraft:overworld" -> tr("dimension.overworld");
            case "minecraft:the_nether" -> tr("dimension.the_nether");
            case "minecraft:the_end" -> tr("dimension.the_end");
            default -> Component.literal(identifier);
        };
    }

    private static String snapshotLabel(Snapshot row) {
        String prefix = "Before ";
        return row.kind() == Snapshot.Kind.UNDO && row.label().startsWith(prefix)
                ? tr("undo_label", row.label().substring(prefix.length())).getString() : row.label();
    }

    private static String range(ChunkArea area) {
        return area.minX() + "," + area.minZ() + " → " + area.maxX() + "," + area.maxZ();
    }

    static Component tr(String key, Object... values) {
        return Component.translatable("absbackup." + key, values);
    }
}
