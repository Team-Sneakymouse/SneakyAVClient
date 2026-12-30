package com.sneakyav.client.relief.sheet.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;
import java.util.Map;

@Mixin(TextureAtlas.class)
public interface TextureAtlasAccessor {

    @Accessor("texturesByName")
    void sneakyavclient$names(Map<Identifier, TextureAtlasSprite> sprites);

    @Accessor("sprites")
    void sneakyavclient$sprites(List<TextureAtlasSprite> sprites);

    @Accessor("sprites")
    List<TextureAtlasSprite> sneakyavclient$sprites();

    @Accessor("missingSprite")
    void sneakyavclient$missing(TextureAtlasSprite sprite);

    @Accessor("animatedTexturesStates")
    void sneakyavclient$animations(List<SpriteContents.AnimationState> animations);

    @Accessor("texture")
    TextureResources sneakyavclient$texture();

    @Accessor("texture")
    void sneakyavclient$texture(TextureResources texture);

    @Accessor("mipViews")
    GpuTextureView[] sneakyavclient$views();

    @Accessor("mipViews")
    void sneakyavclient$views(GpuTextureView[] views);

    @Accessor("width")
    void sneakyavclient$width(int width);

    @Accessor("height")
    void sneakyavclient$height(int height);

    @Accessor("textureManager")
    TextureManager sneakyavclient$textures();

    @Accessor("maxMipLevel")
    void sneakyavclient$maxMipLevel(int level);

    @Accessor("mipLevelCount")
    void sneakyavclient$mipLevels(int count);

    @Invoker("uploadAnimationFrames")
    void sneakyavclient$draw();
}
