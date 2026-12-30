package com.sneakyav.client.relief.sheet;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.sneakyav.client.relief.sheet.mixin.TextureAtlasAccessor;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Tells Iris which texture the items' sheet is, as Iris itself does where Minecraft makes one. Shader packs ask it how large
 * the sheet of what they draw is, and take items for something else if it doesn't know.
 */
final class ShaderPacks {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    /** Of Iris: takes a texture and whose it is. Null without Iris. */
    private static final MethodHandle TRACK = find();

    private ShaderPacks() {
    }

    private static MethodHandle find() {
        try {
            Class<?> tracker = Class.forName("net.irisshaders.iris.pbr.TextureTracker");
            return MethodHandles.publicLookup().findVirtual(tracker, "trackTexture", MethodType.methodType(void.class, GpuTexture.class, Object.class))
                    .bindTo(tracker.getField("INSTANCE").get(null));
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException | LinkageError e) {
            LOG.warn("Shader packs may light items differently: this Iris isn't known", e);
            return null;
        }
    }

    /**
     * A sheet is in use. Iris gets a stand-in without any textures in it: from the real one it would make sheets for shine and
     * bumps too, with the places of this moment.
     */
    static void use(TextureAtlas atlas, GpuTexture texture, int width, int height) {
        if (TRACK == null) return;
        try {
            TextureAtlasAccessor access = (TextureAtlasAccessor) atlas;
            TextureAtlas shown = new TextureAtlas(access.sneakyavclient$textures(), atlas.location());
            ((TextureAtlasAccessor) shown).sneakyavclient$width(width);
            ((TextureAtlasAccessor) shown).sneakyavclient$height(height);
            TRACK.invoke(texture, (Object) shown);
        } catch (Throwable e) {
            LOG.warn("Couldn't tell Iris about the items' sheet", e);
        }
    }
}
