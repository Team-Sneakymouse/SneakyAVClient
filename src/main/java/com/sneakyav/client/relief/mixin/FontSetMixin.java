package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.sneakyav.client.relief.FontSheets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.client.gui.font.GlyphStitcher;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.client.gui.font.glyphs.SpecialGlyphs;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.EnumMap;
import java.util.Map;

/**
 * Every font starts with the box for a missing character and the white dot of underlines, and so with a texture of its
 * own: 256 KB on the graphics card, also for fonts nobody sees. Here those two are drawn once for all fonts, and a font
 * gets a texture with its first letter. The default font, whose dot is the only one used, keeps its own beside its letters.
 */
@Mixin(FontSet.class)
abstract class FontSetMixin {

    /** Kept for good: old fonts show them until a reload is done. Render thread. */
    @Unique
    private static final Map<SpecialGlyphs, BakedSheetGlyph> sneakyavclient$SHARED = new EnumMap<>(SpecialGlyphs.class);
    @Unique
    private static GlyphStitcher sneakyavclient$stitcher;

    @WrapOperation(method = "resetTextures", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/font/glyphs/SpecialGlyphs;bake(Lnet/minecraft/client/gui/font/GlyphStitcher;)Lnet/minecraft/client/gui/font/glyphs/BakedSheetGlyph;"))
    private BakedSheetGlyph sneakyavclient$share(SpecialGlyphs glyph, GlyphStitcher own, Operation<BakedSheetGlyph> bake) {
        GlyphStitcherAccessor font = (GlyphStitcherAccessor) own;
        if (!FontSheets.ON || font.sneakyavclient$font().equals(Minecraft.DEFAULT_FONT)) return bake.call(glyph, own);
        if (sneakyavclient$stitcher == null) {
            sneakyavclient$stitcher = new GlyphStitcher(font.sneakyavclient$textures(), Identifier.fromNamespaceAndPath("sneakyavclient", "special_glyphs"));
        }
        BakedSheetGlyph shared = sneakyavclient$SHARED.get(glyph);
        if (shared == null) sneakyavclient$SHARED.put(glyph, shared = bake.call(glyph, sneakyavclient$stitcher));
        return shared;
    }
}
