package ru.searchmod.client.scan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Immutable-ish snapshot of latest scan: lists of block targets and entity targets,
 * intended to be swapped wholesale by the scanner and read by the renderer.
 */
public final class ScanResult {
	public record BlockTarget(BlockPos pos, Block block, float r, float g, float b) {}
	public record EntityTarget(Entity entity, float r, float g, float b) {}

	public final List<BlockTarget> blocks;
	public final List<EntityTarget> entities;

	public ScanResult(List<BlockTarget> blocks, List<EntityTarget> entities) {
		this.blocks = blocks;
		this.entities = entities;
	}

	public static ScanResult empty() {
		return new ScanResult(new ArrayList<>(), new CopyOnWriteArrayList<>());
	}
}
