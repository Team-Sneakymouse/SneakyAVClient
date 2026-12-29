package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.font.GlyphProvider;
import com.mojang.blaze3d.systems.RenderSystem;
import com.sneakyav.client.relief.FontSheets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.font.FontManager;
import net.minecraft.client.gui.font.FontOption;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Makes a font when text first uses it, not all of them on every reload: each has a texture of its own, 256 KB on the
 * graphics card, from the start.
 */
@Mixin(FontManager.class)
abstract class FontManagerMixin {

    @Shadow
    @Final
    private Map<Identifier, FontSet> fontSets;

    @Shadow
    private static Set<FontOption> getFontOptions(Options options) {
        throw new AssertionError();
    }

    /** The fonts nothing has used yet, with what they are made of. */
    @Unique
    private final Map<Identifier, List<GlyphProvider.Conditional>> sneakyavclient$unused = new ConcurrentHashMap<>();
    /** Minecraft's own way to make one, with the options of when the fonts were loaded. */
    @Unique
    private BiConsumer<Identifier, List<GlyphProvider.Conditional>> sneakyavclient$make;
    /** The options since then, or null if they didn't change. */
    @Unique
    private Set<FontOption> sneakyavclient$options;

    @WrapOperation(method = "apply", at = @At(value = "INVOKE", target = "Ljava/util/Map;forEach(Ljava/util/function/BiConsumer;)V"))
    private void sneakyavclient$later(Map<Identifier, List<GlyphProvider.Conditional>> fonts,
                                      BiConsumer<Identifier, List<GlyphProvider.Conditional>> make, Operation<Void> forEach) {
        if (!FontSheets.ON) {
            forEach.call(fonts, make);
            return;
        }
        sneakyavclient$unused.clear();
        sneakyavclient$unused.putAll(fonts);
        sneakyavclient$make = make;
        sneakyavclient$options = null;
        sneakyavclient$use(Minecraft.DEFAULT_FONT); // Minecraft checks for it right after this
    }

    @Inject(method = "getFontSetRaw", at = @At("HEAD"))
    private void sneakyavclient$asked(Identifier font, CallbackInfoReturnable<FontSet> info) {
        sneakyavclient$use(font);
    }

    @Inject(method = "updateOptions", at = @At("HEAD"))
    private void sneakyavclient$options(Options options, CallbackInfo info) {
        sneakyavclient$options = getFontOptions(options);
    }

    @Unique
    private void sneakyavclient$use(Identifier font) {
        if (!sneakyavclient$unused.containsKey(font)) return;
        if (!RenderSystem.isOnRenderThread()) { // its texture can only be made there
            Minecraft.getInstance().executeBlocking(() -> sneakyavclient$use(font));
            return;
        }
        List<GlyphProvider.Conditional> of = sneakyavclient$unused.remove(font);
        if (of == null) return;
        sneakyavclient$make.accept(font, of);
        if (sneakyavclient$options != null) fontSets.get(font).reload(sneakyavclient$options);
    }
}
