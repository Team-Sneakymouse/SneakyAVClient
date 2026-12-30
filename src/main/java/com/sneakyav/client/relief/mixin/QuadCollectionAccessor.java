package com.sneakyav.client.relief.mixin;

import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(QuadCollection.class)
public interface QuadCollectionAccessor {

    @Mutable
    @Accessor("all")
    void sneakyavclient$all(List<BakedQuad> quads);

    @Mutable
    @Accessor("unculled")
    void sneakyavclient$unculled(List<BakedQuad> quads);

    @Mutable
    @Accessor("north")
    void sneakyavclient$north(List<BakedQuad> quads);

    @Mutable
    @Accessor("south")
    void sneakyavclient$south(List<BakedQuad> quads);

    @Mutable
    @Accessor("east")
    void sneakyavclient$east(List<BakedQuad> quads);

    @Mutable
    @Accessor("west")
    void sneakyavclient$west(List<BakedQuad> quads);

    @Mutable
    @Accessor("up")
    void sneakyavclient$up(List<BakedQuad> quads);

    @Mutable
    @Accessor("down")
    void sneakyavclient$down(List<BakedQuad> quads);
}
