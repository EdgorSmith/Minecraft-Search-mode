package ru.searchmod.client.scan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable-ish snapshot of latest scan: lists of block targets and entity targets,
 * intended to be swapped wholesale by the scanner and read by the renderer.
 *
 * Targets carry their id so the renderer can look up the user-configured color
 * (per-id, customizable in the GUI) on every frame without re-scanning.
 */
public final class ScanResult {
	public record BlockTarget(BlockPos pos, Block block, String id) {}
	public record EntityTarget(Entity entity, String id) {}

	public final List<BlockTarget> blocks;
	public final List<EntityTarget> entities;

	public ScanResult(List<BlockTarget> blocks, List<EntityTarget> entities) {
		this.blocks = blocks;
		this.entities = entities;
	}

	public static ScanResult empty() {
		return new ScanResult(new ArrayList<>(), new ArrayList<>());
	}
}
