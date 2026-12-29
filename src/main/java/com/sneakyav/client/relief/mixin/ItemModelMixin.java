package com.sneakyav.client.relief.mixin;

import com.sneakyav.client.relief.ItemModels;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Supplier;

/** Not on 26.2: see {@link com.sneakyav.client.relief.ReliefMixins}. */
@Mixin(CuboidItemModelWrapper.class)
abstract class ItemModelMixin {

    @Shadow
    @Final
    @Mutable
    private List<ItemTintSource> tints;
    @Shadow
    @Final
    @Mutable
    private ItemQuads itemQuads;
    @Shadow
    @Final
    @Mutable
    private Supplier<Vector3fc[]> extents;
    @Shadow
    @Final
    @Mutable
    private ModelRenderProperties properties;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void sneakyavclient$share(List<ItemTintSource> tints, QuadCollection model, ModelRenderProperties properties, Matrix4fc transformation, CallbackInfo ci) {
        if (!ItemModels.ON) return;
        ItemModels.Shared shared = ItemModels.shared(model, itemQuads, properties);
        this.tints = ItemModels.tints(tints);
        itemQuads = shared.quads();
        extents = shared.extents();
        if (shared.properties().equals(properties)) this.properties = shared.properties();
    }
}
