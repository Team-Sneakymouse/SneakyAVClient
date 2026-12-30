package com.sneakyav.client.relief.sheet.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.sneakyav.client.relief.ItemTextures;
import com.sneakyav.client.relief.sheet.ItemSheet;
import com.sneakyav.client.relief.sheet.PlannedSprites;
import net.minecraft.client.renderer.texture.atlas.SpriteSource;
import net.minecraft.client.renderer.texture.atlas.SpriteSourceList;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** ModelEngine's textures go to the items' sheet instead of the blocks' one. Minecraft looks for a model's textures on both. */
@Mixin(SpriteSourceList.class)
abstract class SheetSourcesMixin implements PlannedSprites.For {

    @Shadow
    @Final
    private List<SpriteSource> sources;

    @Unique
    private Identifier sneakyavclient$sheet;

    @Override
    public void sneakyavclient$sheet(Identifier sheet) {
        sneakyavclient$sheet = sheet;
    }

    @Inject(method = "load", at = @At("RETURN"))
    private static void sneakyavclient$loaded(ResourceManager manager, Identifier sheet, CallbackInfoReturnable<SpriteSourceList> cir) {
        ((PlannedSprites.For) cir.getReturnValue()).sneakyavclient$sheet(sheet);
    }

    @Inject(method = "list", at = @At(value = "INVOKE", target = "Lcom/google/common/collect/ImmutableList;builder()Lcom/google/common/collect/ImmutableList$Builder;"))
    private void sneakyavclient$move(ResourceManager manager, CallbackInfoReturnable<List<SpriteSource.Loader>> cir,
                                     @Local Map<Identifier, SpriteSource.DiscardableLoader> sprites) {
        if (!ItemSheet.ON || sneakyavclient$sheet == null) return;
        if (sneakyavclient$sheet.equals(AtlasIds.BLOCKS)) {
            sprites.entrySet().removeIf(sprite -> {
                if (!ItemTextures.model(sprite.getKey())) return false;
                sprite.getValue().discard();
                return true;
            });
        } else if (sneakyavclient$sheet.equals(AtlasIds.ITEMS)) {
            SpriteSource.Output models = new SpriteSource.Output() {
                @Override
                public void add(Identifier id, SpriteSource.DiscardableLoader sprite) {
                    SpriteSource.DiscardableLoader before = ItemTextures.model(id) ? sprites.put(id, sprite) : sprite;
                    if (before != null) before.discard();
                }

                @Override
                public void removeAll(Predicate<Identifier> which) {
                    sprites.entrySet().removeIf(sprite -> {
                        if (!ItemTextures.model(sprite.getKey()) || !which.test(sprite.getKey())) return false;
                        sprite.getValue().discard();
                        return true;
                    });
                }
            };
            for (SpriteSource source : ((SheetSourcesMixin) (Object) SpriteSourceList.load(manager, AtlasIds.BLOCKS)).sources) source.run(manager, models);
        }
    }
}
