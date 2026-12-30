package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.sneakyav.client.relief.ItemModels;
import com.sneakyav.client.relief.PackedQuads;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.resources.model.geometry.BakedQuad;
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

    /** Whether all faces are on one sheet was asked before they were packed. */
    @Inject(method = "validateAtlasUsage", at = @At("HEAD"), cancellable = true)
    private static void sneakyavclient$checkOnce(List<BakedQuad> quads, CallbackInfo ci) {
        if (quads instanceof PackedQuads) ci.cancel();
    }

    /** Not again for each place that names the model: that would open its packed faces. */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/resources/model/geometry/ItemQuads;split(Ljava/util/List;)Lnet/minecraft/client/resources/model/geometry/ItemQuads;"))
    private ItemQuads sneakyavclient$splitOnce(List<BakedQuad> quads, Operation<ItemQuads> split, @Local(argsOnly = true) QuadCollection model) {
        ItemQuads known = ItemModels.known(model);
        return known != null ? known : split.call(quads);
    }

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
