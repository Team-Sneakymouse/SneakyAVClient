package com.sneakyav.client.relief.sheet.mixin;

import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.AnimationState.class)
public interface AnimationStateAccessor {

    @Accessor("frame")
    int sneakyavclient$frame();

    @Accessor("frame")
    void sneakyavclient$frame(int frame);

    @Accessor("subFrame")
    int sneakyavclient$subFrame();

    @Accessor("subFrame")
    void sneakyavclient$subFrame(int subFrame);

    @Accessor("isDirty")
    void sneakyavclient$dirty(boolean dirty);
}
