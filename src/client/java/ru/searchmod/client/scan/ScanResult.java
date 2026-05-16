package ru.searchmod.client.scan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Immutable-ish snapshot of latest scan: lists of block targets and entity targets,
 * intended to be swapped wholesale by the scanner and read by the renderer.
 *
 * <p>BlockTarget stores a precomputed {@link AABB} (slightly inflated) so the renderer
 * does not allocate one per block every frame. EntityTargets fetch the bounding box
 * from the live entity at render time because entities move between scans.
 *
 * <p>{@link #blockPositions} is a side-set of all {@code blocks[].pos()} so consumers
 * (AutoMiner) can answer "is this pos still a valid scan target?" in O(1) instead of
 * scanning the list every tick.
 */
public final class ScanResult {
	public record BlockTarget(BlockPos pos, Block block, AABB box, float r, float g, float b) {}
	public record EntityTarget(Entity entity, float r, float g, float b) {}

	public final List<BlockTarget> blocks;
	public final List<EntityTarget> entities;
	/** O(1) membership lookup for {@code blocks[].pos()}. Immutable from caller's POV. */
	public final Set<BlockPos> blockPositions;

	public ScanResult(List<BlockTarget> blocks, List<EntityTarget> entities) {
		this.blocks = blocks;
		this.entities = entities;
		if (blocks.isEmpty()) {
			this.blockPositions = Collections.emptySet();
		} else {
			Set<BlockPos> positions = new HashSet<>(Math.max(16, blocks.size() * 2));
			for (BlockTarget bt : blocks) positions.add(bt.pos());
			this.blockPositions = positions;
		}
	}

	public static ScanResult empty() {
		return new ScanResult(new ArrayList<>(), new ArrayList<>());
	}
}
