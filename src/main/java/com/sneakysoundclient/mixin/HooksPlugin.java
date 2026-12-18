package com.sneakysoundclient.mixin;

import com.sneakysoundclient.SoundDeviceHooks;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Checks that both hooks of {@link SoundLibraryMixin} really went in. A hook that doesn't fit this version of Minecraft
 * is left out without a word, and one without the other would leave a sound context open on a closed device.
 */
public final class HooksPlugin implements IMixinConfigPlugin {

    @Override
    public void postApply(String targetClassName, ClassNode target, String mixinClassName, IMixinInfo mixinInfo) {
        SoundDeviceHooks.inPlace = calls(target, "init", "sneakysoundclient$opened") && calls(target, "cleanup", "sneakysoundclient$closing");
    }

    private static boolean calls(ClassNode target, String method, String hook) {
        for (MethodNode m : target.methods) {
            if (!m.name.equals(method)) continue;
            for (AbstractInsnNode i : m.instructions) if (i instanceof MethodInsnNode call && call.name.endsWith(hook)) return true;
        }
        return false;
    }

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
