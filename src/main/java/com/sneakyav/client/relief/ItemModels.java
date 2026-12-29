package com.sneakyav.client.relief;

import com.google.common.base.Suppliers;
import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.common.collect.MapMaker;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import org.joml.Vector3fc;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Item models in less memory. Minecraft keeps all faces of all items ready, seen or not, and makes everything about a
 * model again for each place that an item definition names it, which menus made of thousands of parts do. Here all of
 * those share one, with its faces {@linkplain PackedQuads packed}. Only on 26.3 and later: 26.2 keeps them another way.
 */
public final class ItemModels {
    /** Off with -Dsneakyav.models=vanilla, to compare. */
    public static final boolean ON = !"vanilla".equals(System.getProperty("sneakyav.models"));

    /** By identity, and only for as long as Minecraft keeps the model it made them from: while it loads. */
    private static final Map<QuadCollection, Shared> SHARED = new MapMaker().weakKeys().makeMap();
    private static final Interner<List<ItemTintSource>> TINTS = Interners.newWeakInterner();

    static {
        FreedMemory.always(SHARED::clear); // weak keys alone keep what belonged to them until the map is used again
    }

    /** What is the same wherever a model is used. */
    public record Shared(ItemQuads quads, Supplier<Vector3fc[]> extents, ModelRenderProperties properties) {
    }

    private ItemModels() {
    }

    public static Shared shared(QuadCollection model, ItemQuads quads, ModelRenderProperties properties) {
        Shared shared = SHARED.get(model);
        if (shared != null) return shared;
        List<BakedQuad> all = PackedQuads.of(quads.all());
        ItemQuads packed = quads.isEmpty() ? quads : new ItemQuads(all, part(quads.solid(), all), part(quads.translucent(), all));
        shared = new Shared(packed, Suppliers.memoize(() -> CuboidItemModelWrapper.computeExtents(all)), properties);
        Shared other = SHARED.putIfAbsent(model, shared);
        return other == null ? shared : other;
    }

    /** The solid or the translucent faces, in the order of all: mostly they are all. */
    private static List<BakedQuad> part(List<BakedQuad> part, List<BakedQuad> all) {
        return part.size() == all.size() ? all : PackedQuads.of(part);
    }

    public static List<ItemTintSource> tints(List<ItemTintSource> tints) {
        return tints.isEmpty() ? tints : TINTS.intern(tints);
    }
}
