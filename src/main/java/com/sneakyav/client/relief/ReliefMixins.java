package com.sneakyav.client.relief;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** Leaves out what the Minecraft it runs on has no place for. Loads none of Minecraft's classes. */
public final class ReliefMixins implements IMixinConfigPlugin {

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.contains(".sheet.")) return has("net/minecraft/client/renderer/texture/TextureResources.class"); // 26.4
        boolean models = mixin.endsWith(".ItemModelMixin") || mixin.endsWith(".ModelElementsMixin") || mixin.endsWith(".QuadCollectionAccessor");
        return !models || has("net/minecraft/client/resources/model/geometry/ItemQuads.class"); // 26.3
    }

    private boolean has(String type) {
        return getClass().getClassLoader().getResource(type) != null;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> mine, Set<String> others) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {
    }

    @Override
    public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
    }
}
