package com.sneakyav.client.relief.mixin;

import com.sneakyav.client.relief.FreedMemory;
import com.sneakyav.client.relief.SpriteImages;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** Items only: mods for maps and far terrain read the blocks' pictures while playing. */
@Mixin(TextureAtlas.class)
abstract class TextureAtlasMixin {

    @Shadow
    @Final
    public static Identifier LOCATION_ITEMS;
    @Shadow
    @Final
    private Identifier location;
    @Shadow
    private List<TextureAtlasSprite> sprites;

    @Inject(method = "upload", at = @At("RETURN"))
    private void sneakyavclient$uploaded(CallbackInfo ci) {
        if (location.equals(LOCATION_ITEMS)) FreedMemory.loaded(this::sneakyavclient$release);
    }

    @Unique
    private void sneakyavclient$release() {
        if (!SpriteImages.ON) return;
        for (TextureAtlasSprite sprite : sprites) {
            ((SpriteImages.Releasable) (Object) ((SpriteContentsAccessor) sprite.contents()).sneakyavclient$image()).sneakyavclient$release();
        }
    }
}
