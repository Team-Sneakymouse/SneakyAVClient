package com.sneakyav.client.api;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import org.lwjgl.sdl.SDLMouse;

/**
 * A key that counts as held for as long as it is, also with an inventory or a menu open, where Minecraft lets go of all keys. One pressed
 * while typing is a letter and doesn't count, but one already held goes on.
 */
public final class HeldKey {
    private final KeyMapping key;
    private boolean held, wasDown;

    public HeldKey(KeyMapping key) {
        this.key = key;
    }

    /** Every client tick. */
    public boolean tick(Minecraft client) {
        boolean down = down(client);
        held = held(held, wasDown, down, typing(client.gui.screen()));
        wasDown = down;
        return held;
    }

    /** A press that began as a letter stays one until the key is let go, also once the chat closed. */
    static boolean held(boolean before, boolean wasDown, boolean down, boolean typing) {
        return down && (before || !typing && !wasDown);
    }

    private boolean down(Minecraft client) {
        InputConstants.Key bound = KeyMappingHelper.getBoundKeyOf(key);
        if (key.isUnbound() || !client.isWindowActive()) return false;
        return switch (bound.getType()) {
            case KEYBOARD -> InputConstants.isKeyDown(bound.getValue());
            case MOUSE -> (SDLMouse.SDL_GetMouseState(null, null) & 1 << bound.getValue() - 1) != 0;
        };
    }

    private static boolean typing(Screen screen) {
        if (screen == null) return false;
        if (screen instanceof AbstractSignEditScreen || screen instanceof BookEditScreen) return true;
        GuiEventListener focused = screen.getFocused();
        while (focused instanceof ContainerEventHandler inside && inside.getFocused() != null) focused = inside.getFocused();
        return focused instanceof EditBox || focused instanceof MultiLineEditBox;
    }
}
