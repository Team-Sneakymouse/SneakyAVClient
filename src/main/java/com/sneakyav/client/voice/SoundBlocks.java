package com.sneakyav.client.voice;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** The game's blocks as sound meets them. Client thread. What isn't loaded is air. */
final class SoundBlocks implements Acoustics.World {
    /** Of a wall: a thin or partly open thing in the way, such as a door, a pane or a slab; and per block of leaves, glass and water. */
    private static final double THIN = 0.5, LEAVES = 0.15, GLASS = 0.7, WATER = 0.25;
    /** How much sound they swallow: stone and glass, wood, and wool, carpets, leaves and snow. */
    static final double HARD = 0.1, WOOD = 0.2, SOFT = 0.7;

    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
    BlockGetter level;

    @Override
    public double wall(int x, int y, int z, double[] from, double[] to, double length) {
        BlockState block = level.getBlockState(at.set(x, y, z));
        if (block.isAir()) return 0;
        if (block.getFluidState().is(FluidTags.WATER)) return length * WATER;
        if (block.is(BlockTags.LEAVES)) return length * LEAVES;
        // barriers are what furniture stands on: there is nothing to see there
        if (block.is(Blocks.BARRIER)) return 0;
        if (block.isCollisionShapeFullBlock(level, at)) return block.getBlock() instanceof HalfTransparentBlock ? length * GLASS : length;
        return hit(block, from, to) ? THIN * Math.min(1, 2 * length) : 0;
    }

    @Override
    public double soaks(int x, int y, int z, double[] from, double[] to) {
        BlockState block = level.getBlockState(at.set(x, y, z));
        if (block.isAir() || block.is(Blocks.BARRIER)) return -1;
        // carpets and snow have next to no shape, but are what sound lands on
        if (block.is(BlockTags.DAMPENS_VIBRATIONS) || block.is(BlockTags.LEAVES) || block.is(BlockTags.SNOW)) return SOFT;
        if (!block.isCollisionShapeFullBlock(level, at) && !hit(block, from, to)) return -1;
        return block.ignitedByLava() ? WOOD : HARD;
    }

    private boolean hit(BlockState block, double[] from, double[] to) {
        return block.getCollisionShape(level, at).clip(new Vec3(from[0], from[1], from[2]), new Vec3(to[0], to[1], to[2]), at) != null;
    }
}
