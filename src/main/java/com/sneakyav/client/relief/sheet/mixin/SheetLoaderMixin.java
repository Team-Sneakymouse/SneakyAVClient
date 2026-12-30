package com.sneakyav.client.relief.sheet.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.sneakyav.client.relief.sheet.ItemSheet;
import com.sneakyav.client.relief.sheet.PlannedSprites;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.atlas.SpriteResourceLoader;
import net.minecraft.resources.Identifier;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SpriteLoader.class)
abstract class SheetLoaderMixin {

    @Shadow
    @Final
    private Identifier location;

    @Unique
    private boolean sneakyavclient$sheet() {
        return ItemSheet.ON && location.equals(TextureAtlas.LOCATION_ITEMS);
    }

    @ModifyExpressionValue(method = "loadAndStitch", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/atlas/SpriteResourceLoader;create(Ljava/util/Set;)Lnet/minecraft/client/renderer/texture/atlas/SpriteResourceLoader;"))
    private SpriteResourceLoader sneakyavclient$letGo(SpriteResourceLoader loader) {
        return sneakyavclient$sheet() ? PlannedSprites.lettingGo(loader) : loader;
    }

    @ModifyExpressionValue(method = "stitch", at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/texture/SpriteLoader;maxSupportedTextureSize:I", opcode = Opcodes.GETFIELD))
    private int sneakyavclient$anySize(int largest) {
        return sneakyavclient$sheet() ? ItemSheet.LARGEST_PLANNED : largest;
    }
}
