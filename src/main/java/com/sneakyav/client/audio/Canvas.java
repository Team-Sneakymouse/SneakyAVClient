package com.sneakyav.client.audio;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/**
 * Drawing of our own in a screen; it takes no input. The one place that draws: Minecraft 26.4 changed the arguments of
 * its drawing methods, and one jar runs on 26.2 to 26.4, so both forms are here, neither marked as overriding. Each
 * version calls its own. Nothing else in the menu overrides one.
 */
public final class Canvas extends AbstractWidget {

    private final Consumer<GuiGraphicsExtractor> draw;

    public Canvas(int x, int y, int width, int height, Consumer<GuiGraphicsExtractor> draw) {
        super(x, y, width, height, Component.empty());
        this.draw = draw;
        active = false; // clicks go past it
    }

    /** 26.2 and 26.3. */
    public void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        draw.accept(graphics);
    }

    /** 26.4. */
    public void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
        draw.accept(graphics);
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
    }
}
