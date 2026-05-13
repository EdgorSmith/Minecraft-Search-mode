package ru.searchmod.client.scan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import ru.searchmod.SearchMod;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Performs the scan of loaded chunks/entities on the main client thread, but only
 * every {@link #SCAN_INTERVAL_TICKS} ticks to keep frame cost low. Reads selection
 * sets from {@link SearchConfig}, writes results into {@link #latestResult}.
 */
public final class SearchScanner {
	public static final int SCAN_INTERVAL_TICKS = 10; // ~2 scans per second
	/** Hard guard against pathological selections (e.g. selecting "minecraft:stone"). */
	public static final int ABSOLUTE_HARD_CAP = 10_000;

	private static volatile ScanResult latestResult = ScanResult.empty();
	private static int tickCounter = 0;

	private SearchScanner() {}

	public static ScanResult getResult() {
		return latestResult;
	}

	public static void onClientTick(Minecraft mc) {
		tickCounter++;
		SearchConfig cfg = ConfigManager.get();
		if (!cfg.enabled) {
			if (!latestResult.blocks.isEmpty() || !latestResult.entities.isEmpty()) {
				latestResult = ScanResult.empty();
			}
			return;
		}
		if (tickCounter % SCAN_INTERVAL_TICKS != 0) return;

		try {
			latestResult = runScan(mc, cfg);
		} catch (Throwable t) {
			SearchMod.LOGGER.warn("Scan failed", t);
		}
	}

	private static ScanResult runScan(Minecraft mc, SearchConfig cfg) {
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null) return ScanResult.empty();

		BlockPos eye = BlockPos.containing(player.getEyePosition());
		double eyeX = player.getX();
		double eyeY = player.getY();
		double eyeZ = player.getZ();

		// Resolve selected blocks to actual Block instances ahead of time.
		Map<Block, float[]> selectedBlockMap = new HashMap<>();
		for (String id : cfg.selectedBlocks) {
			ResourceLocation rl = ResourceLocation.tryParse(id);
			if (rl == null) continue;
			Block b = BuiltInRegistries.BLOCK.getValue(rl);
			if (b != null && b != net.minecraft.world.level.block.Blocks.AIR) {
				selectedBlockMap.put(b, colorForId(id));
			}
		}
		Set<String> selectedEntityIds = new HashSet<>(cfg.selectedEntities);

		int viewDistance = mc.options.getEffectiveRenderDistance();
		// Cap chunk scanning radius to render distance for safety.
		int radius = Math.max(1, Math.min(viewDistance, 16));
		ChunkPos center = new ChunkPos(eye);

		List<ScanResult.BlockTarget> blockHits = new ArrayList<>();

		int hardCap = cfg.limit > 0 ? Math.min(cfg.limit * 4, ABSOLUTE_HARD_CAP) : ABSOLUTE_HARD_CAP;

		if (!selectedBlockMap.isEmpty()) {
			outer:
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dx = -radius; dx <= radius; dx++) {
					LevelChunk chunk = level.getChunkSource().getChunk(center.x + dx, center.z + dz, false);
					if (chunk == null) continue;
					if (scanChunk(chunk, selectedBlockMap, blockHits, hardCap)) {
						break outer;
					}
				}
			}
		}

		// Entities are cheap — iterate everything currently loaded.
		List<ScanResult.EntityTarget> entityHits = new ArrayList<>();
		if (!selectedEntityIds.isEmpty()) {
			for (Entity e : level.entitiesForRendering()) {
				if (e == null || !e.isAlive()) continue;
				ResourceLocation typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
				if (typeId == null) continue;
				String id = typeId.toString();
				if (!selectedEntityIds.contains(id)) continue;
				float[] col = colorForId(id);
				entityHits.add(new ScanResult.EntityTarget(e, col[0], col[1], col[2]));
				if (entityHits.size() >= hardCap) break;
			}
		}

		// Sort by distance ascending and apply limit.
		blockHits.sort((a, b) -> Double.compare(
				distSq(a.pos(), eyeX, eyeY, eyeZ),
				distSq(b.pos(), eyeX, eyeY, eyeZ)));
		entityHits.sort((a, b) -> Double.compare(
				a.entity().distanceToSqr(eyeX, eyeY, eyeZ),
				b.entity().distanceToSqr(eyeX, eyeY, eyeZ)));

		if (cfg.limit > 0) {
			int totalLimit = cfg.limit;
			// Distribute limit between blocks and entities proportionally to available,
			// but always allow at least one of each if both have hits.
			int totalFound = blockHits.size() + entityHits.size();
			if (totalFound > totalLimit) {
				int blocksAllowed;
				int entitiesAllowed;
				if (blockHits.isEmpty()) {
					blocksAllowed = 0;
					entitiesAllowed = totalLimit;
				} else if (entityHits.isEmpty()) {
					blocksAllowed = totalLimit;
					entitiesAllowed = 0;
				} else {
					blocksAllowed = Math.max(1, (int) Math.round(totalLimit * (blockHits.size() / (double) totalFound)));
					entitiesAllowed = Math.max(1, totalLimit - blocksAllowed);
					if (blocksAllowed > blockHits.size()) {
						entitiesAllowed += (blocksAllowed - blockHits.size());
						blocksAllowed = blockHits.size();
					}
					if (entitiesAllowed > entityHits.size()) {
						blocksAllowed = Math.min(blockHits.size(), blocksAllowed + (entitiesAllowed - entityHits.size()));
						entitiesAllowed = entityHits.size();
					}
				}
				if (blockHits.size() > blocksAllowed) blockHits = new ArrayList<>(blockHits.subList(0, blocksAllowed));
				if (entityHits.size() > entitiesAllowed) entityHits = new ArrayList<>(entityHits.subList(0, entitiesAllowed));
			}
		}

		return new ScanResult(blockHits, entityHits);
	}

	/** @return true to abort outer iteration when hard cap reached. */
	private static boolean scanChunk(LevelChunk chunk, Map<Block, float[]> selected,
									  List<ScanResult.BlockTarget> out, int hardCap) {
		ChunkPos cp = chunk.getPos();
		int baseX = cp.getMinBlockX();
		int baseZ = cp.getMinBlockZ();
		LevelChunkSection[] sections = chunk.getSections();
		int minSectionY = chunk.getMinSectionY();
		for (int sIdx = 0; sIdx < sections.length; sIdx++) {
			LevelChunkSection section = sections[sIdx];
			if (section == null || section.hasOnlyAir()) continue;
			int baseY = (minSectionY + sIdx) * 16;
			for (int y = 0; y < 16; y++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						BlockState state = section.getBlockState(x, y, z);
						Block b = state.getBlock();
						float[] col = selected.get(b);
						if (col == null) continue;
						out.add(new ScanResult.BlockTarget(
								new BlockPos(baseX + x, baseY + y, baseZ + z),
								b, col[0], col[1], col[2]));
						if (out.size() >= hardCap) return true;
					}
				}
			}
		}
		return false;
	}

	private static double distSq(BlockPos p, double x, double y, double z) {
		double dx = p.getX() + 0.5 - x;
		double dy = p.getY() + 0.5 - y;
		double dz = p.getZ() + 0.5 - z;
		return dx * dx + dy * dy + dz * dz;
	}

	/** Deterministic per-id color (HSV from hash). */
	public static float[] colorForId(String id) {
		int hash = id.hashCode();
		float hue = ((hash & 0xFFFF) / (float) 0xFFFF);
		return hsvToRgb(hue, 0.85f, 1.0f);
	}

	private static float[] hsvToRgb(float h, float s, float v) {
		int i = (int) (h * 6f);
		float f = h * 6f - i;
		float p = v * (1f - s);
		float q = v * (1f - f * s);
		float t = v * (1f - (1f - f) * s);
		return switch (i % 6) {
			case 0 -> new float[]{v, t, p};
			case 1 -> new float[]{q, v, p};
			case 2 -> new float[]{p, v, t};
			case 3 -> new float[]{p, q, v};
			case 4 -> new float[]{t, p, v};
			default -> new float[]{v, p, q};
		};
	}
}
