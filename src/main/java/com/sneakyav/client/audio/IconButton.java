package com.sneakyav.client.audio;

import net.minecraft.client.gui.ActiveTextCollector;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;

/**
 * A button with an icon at its left and the rest of its width for the text, which scrolls there when it's too long. The
 * icon is a letter of our own font, so it's drawn as text and nothing here depends on how a version draws.
 */
public final class IconButton extends Button.Plain {

    static final String SPEAKER = "s", MICROPHONE = "m", GHOST = "v";
    private static final Style FONT = Style.EMPTY.withFont(
        new FontDescription.Resource(Identifier.fromNamespaceAndPath(AudioModule.MOD_ID, "icons")));
    private static final int ICON = 12, GAP = 4, GREY = 0xA0A0A0;

    /** The microphone, to draw as text. */
    public static Component microphone() {
        return Component.literal(MICROPHONE).withStyle(FONT);
    }

    /** The ghost of a vanished player, to draw as text. */
    public static Component ghost() {
        return Component.literal(GHOST).withStyle(FONT);
    }

    private final String icon;
    private final String title;

    /** {@code title} is what the icon stands for, read out before the text. */
    IconButton(String icon, String title, Component text, Runnable press) {
        super(0, 0, DEFAULT_WIDTH, DEFAULT_HEIGHT, text, b -> press.run(), DEFAULT_NARRATION);
        this.icon = icon;
        this.title = title;
    }

    @Override
    protected void extractDefaultLabel(ActiveTextCollector text) {
        Component drawn = Component.literal(icon).withStyle(active ? FONT : FONT.withColor(GREY));
        text.accept(getX() + GAP, getY() + (getHeight() - 8) / 2, drawn);
        text.acceptScrollingWithDefaultCenter(getMessage(), getX() + GAP + ICON + GAP, getX() + getWidth() - GAP, getY(), getY() + getHeight());
    }

    @Override
    protected MutableComponent createNarrationMessage() {
        return Component.literal(title + ": ").append(super.createNarrationMessage());
    }
}
