package com.sneakyav.client.relief.mixin;

import com.sneakyav.client.relief.PackedElements;
import net.minecraft.client.resources.model.cuboid.CuboidModel;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.List;

@Mixin(CuboidModel.Deserializer.class)
abstract class ModelElementsMixin {

    @ModifyArg(method = "getElements", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/resources/model/cuboid/UnbakedCuboidGeometry;<init>(Ljava/util/List;)V"))
    private List<CuboidModelElement> sneakyavclient$pack(List<CuboidModelElement> elements) {
        return PackedElements.of(elements);
    }
}
