package com.sneakyav.client.relief;

import com.google.common.base.Suppliers;
import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.common.collect.MapMaker;
import com.sneakyav.client.relief.mixin.QuadCollectionAccessor;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.core.Direction;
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

    /** The faces of {@code model} if it has been here already. */
    public static ItemQuads known(QuadCollection model) {
        Shared shared = ON ? SHARED.get(model) : null;
        return shared == null ? null : shared.quads();
    }

    public static Shared shared(QuadCollection model, ItemQuads quads, ModelRenderProperties properties) {
        Shared shared = SHARED.get(model);
        if (shared != null) return shared;
        List<BakedQuad> all = PackedQuads.of(quads.all());
        ItemQuads packed = quads.isEmpty() ? quads : new ItemQuads(all, part(quads.solid(), all), part(quads.translucent(), all));
        shared = new Shared(packed, Suppliers.memoize(() -> CuboidItemModelWrapper.computeExtents(all)), properties);
        Shared other = SHARED.putIfAbsent(model, shared);
        if (other != null) return other;
        letGo(model, all);
        return shared;
    }

    /**
     * Minecraft keeps every model it has made until all are, so {@code model} gets the packed faces in place of its own. Not
     * one of blocks: those are few, and are read all the time to draw the world.
     */
    private static void letGo(QuadCollection model, List<BakedQuad> packed) {
        if (!(packed instanceof PackedQuads) || packed.size() != model.getAll().size()) return;
        TextureAtlasSprite sprite = model.getAll().getFirst().materialInfo().sprite(); // not of the packed ones: that would open them
        if (sprite.atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS) && !ItemTextures.model(sprite.contents())) return;
        model.materialFlags(); // looks at all faces, once
        QuadCollectionAccessor faces = (QuadCollectionAccessor) model;
        int at = 0;
        faces.sneakyavclient$unculled(packed.subList(at, at += model.getQuads(null).size()));
        faces.sneakyavclient$north(packed.subList(at, at += model.getQuads(Direction.NORTH).size()));
        faces.sneakyavclient$south(packed.subList(at, at += model.getQuads(Direction.SOUTH).size()));
        faces.sneakyavclient$east(packed.subList(at, at += model.getQuads(Direction.EAST).size()));
        faces.sneakyavclient$west(packed.subList(at, at += model.getQuads(Direction.WEST).size()));
        faces.sneakyavclient$up(packed.subList(at, at += model.getQuads(Direction.UP).size()));
        faces.sneakyavclient$down(packed.subList(at, at + model.getQuads(Direction.DOWN).size()));
        faces.sneakyavclient$all(packed);
    }

    /** The solid or the translucent faces, in the order of all: mostly they are all. */
    private static List<BakedQuad> part(List<BakedQuad> part, List<BakedQuad> all) {
        return part.size() == all.size() ? all : PackedQuads.of(part);
    }

    public static List<ItemTintSource> tints(List<ItemTintSource> tints) {
        return tints.isEmpty() ? tints : TINTS.intern(tints);
    }
}
