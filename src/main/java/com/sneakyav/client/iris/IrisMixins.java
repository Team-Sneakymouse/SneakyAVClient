package com.sneakyav.client.iris;

import com.sneakyav.client.VideoMixinPlugin;
import net.fabricmc.loader.api.FabricLoader;

import java.util.List;

/** Names the mixin into Iris only if Iris is there: without it each start of the game would warn of a missing class. */
public final class IrisMixins extends VideoMixinPlugin {
    @Override
    public List<String> getMixins() {
        // nobody else asks shouldApplyMixin about what is named here
        boolean apply = FabricLoader.getInstance().isModLoaded("iris") && shouldApplyMixin(null, null);
        return apply ? List.of("ShadowRendererMixin") : null;
    }
}
