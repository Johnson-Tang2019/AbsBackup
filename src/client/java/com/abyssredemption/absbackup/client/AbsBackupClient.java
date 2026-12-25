package com.abyssredemption.absbackup.client;

import com.abyssredemption.absbackup.Wire;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class AbsBackupClient implements ClientModInitializer {
    private static BackupScreen manager;
    private static int sequence;

    @Override
    public void onInitializeClient() {
        KeyMapping open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.absbackup.open",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_F8,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("absbackup", "backup"))),
                KeyMappingContext.IN_GAME);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.consumeClick()) {
                if (client.player != null && client.gui.screen() == null) {
                    openManager(client);
                }
            }
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof TitleScreen) {
                Screens.getWidgets(screen).add(Button.builder(Component.translatable("absbackup.local"),
                        button -> client.gui.setScreen(new LocalBackupsScreen(screen)))
                        .bounds(width - 124, 8, 116, 20).build());
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(Wire.Reply.TYPE, (message, context) -> {
            if (manager != null) {
                manager.receive(message);
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(Wire.Tiles.TYPE, (message, context) -> {
            if (manager != null) {
                manager.receive(message);
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((listener, client) -> manager = null);
    }

    static int sequence() {
        return ++sequence;
    }

    public static void openManager(Minecraft client) {
        manager = new BackupScreen(client.gui.screen(), client.player);
        client.gui.setScreen(manager);
    }
}
