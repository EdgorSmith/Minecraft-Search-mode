package ru.searchmod.client.scan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import ru.searchmod.SearchMod;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scans loaded chunks/entities for selected blocks and entity types. Work is dispatched
 * to a single background thread so the client tick is never blocked, even when the user
 * selects a very common block. Chunk references are captured on the client thread and
 * the actual iteration runs off-thread.
 *
 * <p>Per-section palette pre-filter ({@link LevelChunkSection#maybeHas}) is used to skip
 * sections that cannot contain any selected block before paying the per-block iteration
 * cost. The {@code Block -> color} map uses an {@link IdentityHashMap} because Block
 * instances are registry singletons compared by identity.
 *
 * <p>Each {@link ScanResult.BlockTarget} carries a precomputed {@link AABB} so the
 * renderer never allocates one per frame; combined with frustum culling in the
 * renderer this is the main FPS-stability improvement.
 *
 * <p>"1 block" mode ({@link SearchConfig#singleMode}) takes a completely separate path
 * inside this class — it never touches {@link SearchConfig#selectedBlocks} or the
 * existing entity scan, so the original behavior is preserved exactly when single
 * mode is off.
 */
public final class SearchScanner {
	public static final int SCAN_INTERVAL_TICKS = 20; // ~1 scan per second
	/** Hard guard against pathological selections (e.g. selecting "minecraft:stone"). */
	public static final int ABSOLUTE_HARD_CAP = 10_000;
	/** Upper bound on chunk-radius for blocks regardless of render distance. */
	public static final int MAX_BLOCK_SCAN_RADIUS = 16;
	/** Tiny inflate so outlines sit just outside the block faces. */
	private static final double BLOCK_BOX_INFLATE = 0.002;

	private static volatile ScanResult latestResult = ScanResult.empty();
	private static int tickCounter = 0;

	/** Cache of color arrays keyed by registry-id string. Filled on first lookup
	 *  and never invalidated (color is a pure function of the id). Avoids creating
	 *  a fresh {@code float[3]} for every scan hit — under "REMOVE LIMIT" with a
	 *  common block selected this used to allocate {@literal ~10 000} arrays/sec.
	 *  ConcurrentHashMap because the scan thread is the primary writer/reader. */
	private static final Map<String, float[]> COLOR_CACHE = new ConcurrentHashMap<>(64);

	private static final AtomicBoolean scanInFlight = new AtomicBoolean(false);
	private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "SearchMod-Scanner");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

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

		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null) return;

		// Don't enqueue another scan while one is still running.
		if (!scanInFlight.compareAndSet(false, true)) return;

		// Snapshot everything we need on the main thread.
		ScanJob job = prepareJob(mc, level, player, cfg);
		if (job == null) {
			scanInFlight.set(false);
			return;
		}

		EXECUTOR.execute(() -> {
			try {
				latestResult = runScan(job);
			} catch (Throwable t) {
				SearchMod.LOGGER.warn("Scan failed", t);
			} finally {
				scanInFlight.set(false);
			}
		});
	}

	private static ScanJob prepareJob(Minecraft mc, ClientLevel level, LocalPlayer player, SearchConfig cfg) {
		BlockPos eye = BlockPos.containing(player.getEyePosition());
		double eyeX = player.getX();
		double eyeY = player.getY();
		double eyeZ = player.getZ();

		// IdentityHashMap: Block instances are registry singletons; identity comparison
		// is faster than HashMap's hash + equals on a non-final Object.hashCode.
		Map<Block, float[]> selectedBlockMap = new IdentityHashMap<>();
		// Multi-block selection (BLOCKS tab) ALWAYS contributes to the scan, regardless
		// of {@link SearchConfig#singleMode}. Earlier behavior gated the multi list off
		// in single-mode, which broke the "main" highlight for any user that toggled
		// SingleMode on at any point — even if they later re-checked blocks in the
		// BLOCKS tab, nothing rendered.
		for (String id : cfg.selectedBlocks) {
			ResourceLocation rl = ResourceLocation.tryParse(id);
			if (rl == null) continue;
			Block b = BuiltInRegistries.BLOCK.getValue(rl);
			if (b != null && b != net.minecraft.world.level.block.Blocks.AIR) {
				selectedBlockMap.put(b, colorForId(id));
			}
		}
		// If single-mode is active, *also* include the picked block from the 1-BLOCK tab.
		// In single-mode we still take the nearest-only fast path inside runScan(),
		// but we now run it over the union of multi + single, so SingleMode acts as a
		// rendering-style hint ("show me only the closest match") rather than as a
		// completely independent scan mode.
		boolean singleMode = cfg.singleMode;
		if (cfg.singleBlock != null && !cfg.singleBlock.isEmpty()) {
			ResourceLocation rl = ResourceLocation.tryParse(cfg.singleBlock);
			if (rl != null) {
				Block b = BuiltInRegistries.BLOCK.getValue(rl);
				if (b != null && b != net.minecraft.world.level.block.Blocks.AIR) {
					selectedBlockMap.putIfAbsent(b, colorForId(cfg.singleBlock));
				}
			}
		}
		// Resolve selected entity ids to EntityType references once per scan. The
		// scan loop then compares by EntityType identity instead of building a
		// ResourceLocation string per entity per scan tick.
		Map<EntityType<?>, float[]> selectedEntityMap = new IdentityHashMap<>();
		for (String id : cfg.selectedEntities) {
			ResourceLocation rl = ResourceLocation.tryParse(id);
			if (rl == null) continue;
			EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(rl);
			if (t != null) selectedEntityMap.put(t, colorForId(id));
		}

		int viewDistance = mc.options.getEffectiveRenderDistance();
		int configured = cfg.scanRadius > 0 ? cfg.scanRadius : 8;
		int radius = Math.max(1, Math.min(Math.min(viewDistance, configured), MAX_BLOCK_SCAN_RADIUS));
		ChunkPos center = new ChunkPos(eye);

		// Snapshot chunk references that are loaded right now (main thread).
		List<LevelChunk> chunks = new ArrayList<>();
		if (!selectedBlockMap.isEmpty()) {
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dx = -radius; dx <= radius; dx++) {
					LevelChunk chunk = level.getChunkSource().getChunk(center.x + dx, center.z + dz, false);
					if (chunk != null) chunks.add(chunk);
				}
			}
		}

		// Snapshot entities to iterate off-thread. Iterable.iterator() on a Level's entity
		// view from another thread is unsafe; copy now. Pre-filter by selected types on
		// the main thread so the background scan only sees entities it actually cares
		// about (real wins when the world has many entities but only a couple selected).
		List<Entity> entities = new ArrayList<>();
		if (!selectedEntityMap.isEmpty()) {
			for (Entity e : level.entitiesForRendering()) {
				if (e == null) continue;
				if (selectedEntityMap.containsKey(e.getType())) entities.add(e);
			}
		}

		int limit = cfg.limit;
		return new ScanJob(chunks, entities, selectedBlockMap, selectedEntityMap,
				eyeX, eyeY, eyeZ, limit, singleMode);
	}

	private record ScanJob(
			List<LevelChunk> chunks,
			List<Entity> entities,
			Map<Block, float[]> selectedBlocks,
			Map<EntityType<?>, float[]> selectedEntities,
			double eyeX,
			double eyeY,
			double eyeZ,
			int limit,
			boolean singleMode
	) {}

	private static ScanResult runScan(ScanJob job) {
		double eyeX = job.eyeX, eyeY = job.eyeY, eyeZ = job.eyeZ;

		List<ScanResult.BlockTarget> blockHits = new ArrayList<>();
		// In single mode the hard cap is effectively meaningless because we always
		// trim to 1; we still cap the search so a pathological selection (e.g.
		// "minecraft:stone") doesn't fill memory.
		int hardCap;
		if (job.singleMode) {
			hardCap = Math.min(4096, ABSOLUTE_HARD_CAP);
		} else if (job.limit > 0) {
			hardCap = Math.min(Math.max(64, job.limit * 4), ABSOLUTE_HARD_CAP);
		} else {
			hardCap = ABSOLUTE_HARD_CAP;
		}

		if (!job.selectedBlocks.isEmpty()) {
			if (job.singleMode) {
				// Single-block fast path: track only the current best (closest) hit.
				// Chunks are sorted closest-first below so we can early-out per chunk:
				// if a chunk's nearest-XZ corner is already farther than the current
				// best hit, no block in that chunk can ever be closer.
				List<LevelChunk> ordered = new ArrayList<>(job.chunks);
				ordered.sort((a, b) -> Double.compare(
						chunkXZMinDistSq(a.getPos(), eyeX, eyeZ),
						chunkXZMinDistSq(b.getPos(), eyeX, eyeZ)));
				ScanResult.BlockTarget[] best = new ScanResult.BlockTarget[]{ null };
				double[] bestDist = new double[]{ Double.POSITIVE_INFINITY };
				int scanned = 0;
				for (LevelChunk chunk : ordered) {
					if (chunkXZMinDistSq(chunk.getPos(), eyeX, eyeZ) > bestDist[0]) break;
					scanChunkNearest(chunk, job.selectedBlocks, eyeX, eyeY, eyeZ, best, bestDist);
					scanned++;
					if (scanned > hardCap) break; // defensive — never expected to trigger
				}
				if (best[0] != null) blockHits.add(best[0]);
			} else {
				// Multi-mode: scan chunks **closest-first** so that when we hit
				// {@code hardCap} (which happens for "common" selections like stone
				// at large radii), the kept matches are the NEAR ones — not whichever
				// chunk happened to come first in (dz, dx) iteration. Without this,
				// a player with limit=64 in a 16-chunk radius would see ores from
				// the far corner of the scanned cube instead of from right next to
				// them. The cost is a single O(C log C) sort over loaded chunks,
				// which is negligible vs the per-block scan inside.
				List<LevelChunk> ordered = new ArrayList<>(job.chunks);
				ordered.sort((a, b) -> Double.compare(
						chunkXZMinDistSq(a.getPos(), eyeX, eyeZ),
						chunkXZMinDistSq(b.getPos(), eyeX, eyeZ)));
				outer:
				for (LevelChunk chunk : ordered) {
					if (scanChunk(chunk, job.selectedBlocks, blockHits, hardCap)) {
						break outer;
					}
				}
			}
		}

		List<ScanResult.EntityTarget> entityHits = new ArrayList<>();
		if (!job.selectedEntities.isEmpty()) {
			for (Entity e : job.entities) {
				if (e == null || !e.isAlive()) continue;
				// Identity lookup on EntityType — entity types are registry singletons.
				// Skips the per-entity ResourceLocation registry-key lookup + toString()
				// + HashSet.contains the original code did.
				float[] col = job.selectedEntities.get(e.getType());
				if (col == null) continue;
				entityHits.add(new ScanResult.EntityTarget(e, col[0], col[1], col[2]));
				if (entityHits.size() >= hardCap) break;
			}
		}

		// Sort by distance. In single mode blockHits has at most 1 item, so the sort
		// is a no-op. We avoid recomputing distSq inside the comparator by
		// pre-storing squared distance in a parallel array... but the lists are small
		// enough that the simple O(N log N) comparator is fine in practice.
		blockHits.sort((a, b) -> Double.compare(
				distSq(a.pos(), eyeX, eyeY, eyeZ),
				distSq(b.pos(), eyeX, eyeY, eyeZ)));
		entityHits.sort((a, b) -> Double.compare(
				a.entity().distanceToSqr(eyeX, eyeY, eyeZ),
				b.entity().distanceToSqr(eyeX, eyeY, eyeZ)));

		// In single mode, the block list is already trimmed to 1.
		if (!job.singleMode && job.limit > 0) {
			int totalLimit = job.limit;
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

	/** Multi-target chunk scan. @return true to abort outer iteration when hard cap reached. */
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
			// Fast-path: skip whole section if its palette contains none of our blocks.
			if (!sectionMaybeHasAny(section, selected)) continue;
			int baseY = (minSectionY + sIdx) * 16;
			// section.getBlockState reads the palette which the main thread may resize
			// concurrently. If that happens drop the whole section rather than risk
			// emitting a target with the wrong block id / wrong coordinates.
			try {
				for (int y = 0; y < 16; y++) {
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							BlockState state = section.getBlockState(x, y, z);
							Block b = state.getBlock();
							float[] col = selected.get(b);
							if (col == null) continue;
							BlockPos pos = new BlockPos(baseX + x, baseY + y, baseZ + z);
							out.add(new ScanResult.BlockTarget(pos, b, makeBox(pos),
									col[0], col[1], col[2]));
							if (out.size() >= hardCap) return true;
						}
					}
				}
			} catch (Throwable t) {
				// Concurrent mutation — skip this section.
			}
		}
		return false;
	}

	/**
	 * Single-block "nearest" chunk scan. Updates {@code best[0]} / {@code bestDist[0]}
	 * in place whenever a closer match is found. The palette pre-filter is identical
	 * to the multi-target scan, so chunks/sections without the target block are
	 * skipped entirely.
	 */
	private static void scanChunkNearest(LevelChunk chunk, Map<Block, float[]> selected,
										 double eyeX, double eyeY, double eyeZ,
										 ScanResult.BlockTarget[] best, double[] bestDist) {
		ChunkPos cp = chunk.getPos();
		int baseX = cp.getMinBlockX();
		int baseZ = cp.getMinBlockZ();
		LevelChunkSection[] sections = chunk.getSections();
		int minSectionY = chunk.getMinSectionY();
		for (int sIdx = 0; sIdx < sections.length; sIdx++) {
			LevelChunkSection section = sections[sIdx];
			if (section == null || section.hasOnlyAir()) continue;
			if (!sectionMaybeHasAny(section, selected)) continue;
			int baseY = (minSectionY + sIdx) * 16;
			// See scanChunk: defensive skip on concurrent palette mutation.
			try {
				for (int y = 0; y < 16; y++) {
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							BlockState state = section.getBlockState(x, y, z);
							Block b = state.getBlock();
							float[] col = selected.get(b);
							if (col == null) continue;
							int wx = baseX + x;
							int wy = baseY + y;
							int wz = baseZ + z;
							double dx = wx + 0.5 - eyeX;
							double dy = wy + 0.5 - eyeY;
							double dz = wz + 0.5 - eyeZ;
							double d2 = dx * dx + dy * dy + dz * dz;
							if (d2 < bestDist[0]) {
								bestDist[0] = d2;
								BlockPos pos = new BlockPos(wx, wy, wz);
								best[0] = new ScanResult.BlockTarget(pos, b, makeBox(pos),
										col[0], col[1], col[2]);
							}
						}
					}
				}
			} catch (Throwable t) {
				// Concurrent mutation — skip this section.
			}
		}
	}

	private static AABB makeBox(BlockPos pos) {
		return new AABB(pos).inflate(BLOCK_BOX_INFLATE);
	}

	/** Min squared XZ-plane distance from a chunk to the given eye position.
	 *  Used by the single-mode nearest scan to skip whole chunks that can't possibly
	 *  contain a closer match than the current best. */
	private static double chunkXZMinDistSq(ChunkPos cp, double eyeX, double eyeZ) {
		double minX = cp.getMinBlockX();
		double maxX = minX + 15.0;
		double minZ = cp.getMinBlockZ();
		double maxZ = minZ + 15.0;
		double clampedX = eyeX < minX ? minX : (eyeX > maxX ? maxX : eyeX);
		double clampedZ = eyeZ < minZ ? minZ : (eyeZ > maxZ ? maxZ : eyeZ);
		double dx = eyeX - clampedX;
		double dz = eyeZ - clampedZ;
		return dx * dx + dz * dz;
	}

	private static boolean sectionMaybeHasAny(LevelChunkSection section, Map<Block, float[]> selected) {
		try {
			return section.maybeHas(state -> selected.containsKey(state.getBlock()));
		} catch (Throwable t) {
			// Defensive: if the predicate-based fast path is unavailable for any reason,
			// fall back to scanning the section.
			return true;
		}
	}

	private static double distSq(BlockPos p, double x, double y, double z) {
		double dx = p.getX() + 0.5 - x;
		double dy = p.getY() + 0.5 - y;
		double dz = p.getZ() + 0.5 - z;
		return dx * dx + dy * dy + dz * dz;
	}

	/** Deterministic per-id color (HSV from hash). Cached — see {@link #COLOR_CACHE}. */
	public static float[] colorForId(String id) {
		float[] cached = COLOR_CACHE.get(id);
		if (cached != null) return cached;
		int hash = id.hashCode();
		float hue = ((hash & 0xFFFF) / (float) 0xFFFF);
		float[] computed = hsvToRgb(hue, 0.85f, 1.0f);
		float[] prev = COLOR_CACHE.putIfAbsent(id, computed);
		return prev != null ? prev : computed;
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
