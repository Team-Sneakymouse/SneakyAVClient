package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/** Where a sprite was meant to be, and where it is if it is on the {@link ItemSheet}. Render thread, but for what is final. */
public final class Slot {
    /** On a {@link TextureAtlasSprite}. */
    public interface Holder {
        void sneakyavclient$slot(Slot slot);

        /** Null unless the sprite is one of the items' sheet that is in use. */
        Slot sneakyavclient$slot();

        /** Tells everybody who asks from now on that it is there, {@code width} x {@code height} large. */
        void sneakyavclient$move(int x, int y, int padding, int width, int height, int sheetWidth, int sheetHeight);

        int sneakyavclient$padding();
    }

    enum State {
        /** Nobody has seen it lately. */
        AWAY,
        /** Has a place, but its picture is still being read. */
        COMING,
        THERE
    }

    final ItemSheet sheet;
    final TextureAtlasSprite sprite;
    final int padding;
    /** As the models were made for: the sprite's corner and size in pixels, on a sheet this large. */
    final int x, y, width, height, sheetWidth, sheetHeight;

    volatile State state = State.AWAY;
    /** With its padding. */
    int atX, atY;
    /** {@link ItemSheet#now} when it was last drawn, and when its picture came. */
    volatile long seen;
    long came;
    /** When there was last no room for it. */
    long refused = Long.MIN_VALUE / 2;
    boolean reading;
    /** Has a place on the sheet that was just made. */
    boolean placed;
    /** Has been made smaller, if the player wants that. */
    volatile boolean sized;

    SpriteContents.AnimationState frames;
    GpuBuffer framesInfo;
    /** Ticks until the animation starts over; 0 is not known yet. */
    int cycle;
    /** When it last moved on, counted as {@link ItemSheet} does. */
    long tick;
    /** Its picture couldn't be read. */
    boolean broken;
    /** Its frames couldn't be made: the first one stays. */
    boolean still;

    Slot(ItemSheet sheet, TextureAtlasSprite sprite, int sheetWidth, int sheetHeight) {
        this.sheet = sheet;
        this.sprite = sprite;
        this.padding = ((Holder) sprite).sneakyavclient$padding();
        x = sprite.getX() + padding;
        y = sprite.getY() + padding;
        width = sprite.contents().width();
        height = sprite.contents().height();
        this.sheetWidth = sheetWidth;
        this.sheetHeight = sheetHeight;
    }

    /** Smaller than {@link #width} if the player wants smaller textures. */
    int nowWidth() {
        return sprite.contents().width();
    }

    int nowHeight() {
        return sprite.contents().height();
    }

    int fullWidth() {
        return nowWidth() + 2 * padding;
    }

    int fullHeight() {
        return nowHeight() + 2 * padding;
    }

    /** From where a model wants its texture to where that is now. */
    float u(float u) {
        return (float) ((atX + padding + ((double) u * sheetWidth - x) / width * nowWidth()) / sheet.width());
    }

    float v(float v) {
        return (float) ((atY + padding + ((double) v * sheetHeight - y) / height * nowHeight()) / sheet.height());
    }

    boolean animated() {
        return sprite.contents().isAnimated();
    }

    /** What was read: {@code first} goes on the sheet; null if it is there already, or was given up. */
    record Read(Slot slot, NativeImage first, Throwable error) {
        void close() {
            if (first != null) first.close();
        }
    }
}
