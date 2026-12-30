package com.sneakyav.client.relief.sheet.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.sneakyav.client.relief.sheet.ItemSheet;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CuboidItemModelWrapper.class)
abstract class SheetModelMixin {

    @Shadow
    @Final
    private ItemQuads itemQuads;

    @Inject(method = "update", at = @At("HEAD"))
    private void sneakyavclient$show(CallbackInfo ci, @Local(argsOnly = true) ItemStackRenderState output) {
        if (ItemSheet.ON) ItemSheet.show(itemQuads.all(), output);
    }
}
