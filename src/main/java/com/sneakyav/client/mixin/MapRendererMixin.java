package com.sneakyav.client.mixin;

import com.sneakyav.client.video.gpu.MapBindings;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Map screens: when a map id is bound to a video tile, draw the tile's texture instead of the map's 128 x 128
 * colours. MapRenderer draws a map as one quad with UV 0..1, so any texture size works (a 4 x 2 wall can show
 * 1280 x 720). Item frames, held maps and the map screen all go through extractRenderState. The method's signature
 * was unchanged from 26.1 to 26.4.
 *
 * <p>What this relies on, to recheck on every Minecraft update: extractRenderState sets {@code state.texture} for the
 * map and nothing after the method reads it before rendering (so TAIL, after vanilla's assignment, wins); the
 * renderer draws {@code state.texture} over the whole map quad with UV 0..1; and the method runs on the render thread
 * (MapBindings is a concurrent map anyway). The injection must match ({@code defaultRequire: 1} in the mixin config):
 * a renamed or re-signed method fails loudly at startup. A changed body (texture set elsewhere, or read before TAIL)
 * would not: then maps quietly show their own pixels, which the e2e check (a map screen showing video) catches.
 */
@Mixin(MapRenderer.class)
public abstract class MapRendererMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void sneakyav$swapTexture(MapId mapId, MapItemSavedData data, MapRenderState state, CallbackInfo ci) {
        Identifier bound = MapBindings.get(mapId.id());
        if (bound != null) state.texture = bound;
    }
}
