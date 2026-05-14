package ru.searchmod.client.scan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable-ish snapshot of latest scan: lists of block targets and entity targets,
 * intended to be swapped wholesale by the scanner and read by the renderer.
 *
 * <p>BlockTarget stores a precomputed {@link AABB} (slightly inflated) so the renderer
 * does not allocate one per block every frame. EntityTargets fetch the bounding box
 * from the live entity at render time because entities move between scans.
 *
 * <p>{@link #blockAlive} is a mutable parallel array (one entry per block target). It
 * is only ever written by the renderer thread, which periodically validates each
 * target against the live world state and flips the flag to {@code false} when the
 * block has been mined / replaced / unloaded. Drawing skips entries with
 * {@code alive == false}. This lets the renderer pay the cost of a chunk lookup
 * once per N frames instead of every frame, which is the single biggest FPS win
 * when many targets are highlighted.
 */
public final class ScanResult {
	public record BlockTarget(BlockPos pos, Block block, AABB box, float r, float g, float b) {}
	public record EntityTarget(Entity entity, float r, float g, float b) {}

	public final List<BlockTarget> blocks;
	public final List<EntityTarget> entities;
	/** Per-block "still alive" flags. Length == blocks.size(); written by renderer only. */
	public final boolean[] blockAlive;

	public ScanResult(List<BlockTarget> blocks, List<EntityTarget> entities) {
		this.blocks = blocks;
		this.entities = entities;
		this.blockAlive = new boolean[blocks.size()];
		// Optimistic default: assume blocks are alive until the renderer says otherwise.
		java.util.Arrays.fill(this.blockAlive, true);
	}

	public static ScanResult empty() {
		return new ScanResult(new ArrayList<>(), new ArrayList<>());
	}
}
