package com.sneakyav.client.relief.sheet.mixin;

import com.sneakyav.client.relief.sheet.ItemSheet;
import com.sneakyav.client.relief.sheet.Slot;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** What draws a sprite without a model, such as crumbs of food and pictures in text, asks it where it is. */
@Mixin(TextureAtlasSprite.class)
abstract class SheetSpriteMixin implements Slot.Holder {

    @Shadow
    @Final
    @Mutable
    private int x;
    @Shadow
    @Final
    @Mutable
    private int y;
    @Shadow
    @Final
    @Mutable
    private float u0;
    @Shadow
    @Final
    @Mutable
    private float u1;
    @Shadow
    @Final
    @Mutable
    private float v0;
    @Shadow
    @Final
    @Mutable
    private float v1;
    @Shadow
    @Final
    private int padding;

    @Unique
    private Slot sneakyavclient$slot;

    @Override
    public void sneakyavclient$slot(Slot slot) {
        sneakyavclient$slot = slot;
    }

    @Override
    public Slot sneakyavclient$slot() {
        return sneakyavclient$slot;
    }

    @Override
    public int sneakyavclient$padding() {
        return padding;
    }

    @Override
    public void sneakyavclient$move(int x, int y, int padding, int width, int height, int sheetWidth, int sheetHeight) {
        this.x = x;
        this.y = y;
        u0 = (float) (x + padding) / sheetWidth;
        u1 = (float) (x + padding + width) / sheetWidth;
        v0 = (float) (y + padding) / sheetHeight;
        v1 = (float) (y + padding + height) / sheetHeight;
    }

    @Inject(method = {"getU0", "getU1", "getV0", "getV1", "getU", "getV"}, at = @At("HEAD"))
    private void sneakyavclient$asked(CallbackInfoReturnable<Float> cir) {
        if (sneakyavclient$slot != null) ItemSheet.asked(sneakyavclient$slot);
    }
}
