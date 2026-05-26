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
import net.minecraft.world.phys.AABB;
import ru.searchmod.SearchMod;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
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
 */
public final class SearchScanner {
	public static final int SCAN_INTERVAL_TICKS = 20; // ~1 scan per second
	/** Hard guard against pathological selections (e.g. selecting "minecraft:stone"). */
	public static final int ABSOLUTE_HARD_CAP = 10_000;
	/** Upper bound on chunk-radius for blocks regardless of render distance. */
	public static final int MAX_BLOCK_SCAN_RADIUS = 32;
	/** Tiny inflate so outlines sit just outside the block faces. */
	private static final double BLOCK_BOX_INFLATE = 0.002;

	private static volatile ScanResult latestResult = ScanResult.empty();
	private static int tickCounter = 0;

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
		// AutoMiner reads getResult() each tick to find the nearest ore to walk to,
		// so the scan loop must also run while the user has only AutoMiner active —
		// otherwise the miner sees an empty list and idles forever despite ores being
		// in range.
		boolean wantScan = cfg.enabled || cfg.autoMine;
		if (!wantScan) {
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
		for (String id : cfg.selectedBlocks) {
			ResourceLocation rl = ResourceLocation.tryParse(id);
			if (rl == null) continue;
			Block b = BuiltInRegistries.BLOCK.getValue(rl);
			if (b != null && b != net.minecraft.world.level.block.Blocks.AIR) {
				selectedBlockMap.put(b, colorFor(id, cfg.blockColorOverrides));
			}
		}
		Set<String> selectedEntityIds = new HashSet<>(cfg.selectedEntities);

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
		// view from another thread is unsafe; copy now.
		List<Entity> entities = new ArrayList<>();
		if (!selectedEntityIds.isEmpty()) {
			for (Entity e : level.entitiesForRendering()) {
				if (e != null) entities.add(e);
			}
		}

		int limit = cfg.limit;
		return new ScanJob(chunks, entities, selectedBlockMap, selectedEntityIds,
				eyeX, eyeY, eyeZ, limit);
	}

	private record ScanJob(
			List<LevelChunk> chunks,
			List<Entity> entities,
			Map<Block, float[]> selectedBlocks,
			Set<String> selectedEntities,
			double eyeX,
			double eyeY,
			double eyeZ,
			int limit
	) {}

	private static ScanResult runScan(ScanJob job) {
		double eyeX = job.eyeX, eyeY = job.eyeY, eyeZ = job.eyeZ;

		List<ScanResult.BlockTarget> blockHits = new ArrayList<>();

		// limit <= 0 means "no limit" — fall back to ABSOLUTE_HARD_CAP so a pathological
		// selection (e.g. "minecraft:stone") can't OOM the client.
		int blockCap = job.limit > 0 ? job.limit : ABSOLUTE_HARD_CAP;

		if (!job.selectedBlocks.isEmpty()) {
			// Nearest-first scan: process chunks in order of closest XZ to the player
			// and accumulate hits into a bounded max-heap on squared distance. Once
			// the heap holds {@code blockCap} entries, any new candidate replaces the
			// current farthest only if it's strictly closer. This means the lower the
			// limit the closer-to-player the retained set is, exactly what the user
			// expects: smaller limit → only closest, bigger limit → reaches further.
			List<LevelChunk> ordered = new ArrayList<>(job.chunks);
			ordered.sort((a, b) -> Double.compare(
					chunkXZMinDistSq(a.getPos(), eyeX, eyeZ),
					chunkXZMinDistSq(b.getPos(), eyeX, eyeZ)));

			// Max-heap by distSq: peek() returns the FARTHEST kept hit.
			PriorityQueue<BlockHeapEntry> heap = new PriorityQueue<>(
					Comparator.comparingDouble((BlockHeapEntry e) -> e.distSq).reversed());

			for (LevelChunk chunk : ordered) {
				// Chunk-level prune: once the heap is full, any chunk whose nearest XZ
				// corner is already farther than the heap's farthest hit can be
				// skipped entirely — nothing in it could ever beat the worst element.
				if (heap.size() >= blockCap
						&& chunkXZMinDistSq(chunk.getPos(), eyeX, eyeZ) >= heap.peek().distSq) {
					break;
				}
				scanChunkBounded(chunk, job.selectedBlocks, eyeX, eyeY, eyeZ, heap, blockCap);
			}

			blockHits = new ArrayList<>(heap.size());
			for (BlockHeapEntry e : heap) blockHits.add(e.target);
		}

		List<ScanResult.EntityTarget> entityHits = new ArrayList<>();
		if (!job.selectedEntities.isEmpty()) {
			int entityCap = job.limit > 0 ? job.limit : ABSOLUTE_HARD_CAP;
			PriorityQueue<EntityHeapEntry> heap = new PriorityQueue<>(
					Comparator.comparingDouble((EntityHeapEntry e) -> e.distSq).reversed());
			SearchConfig cfg = ConfigManager.get();
			for (Entity e : job.entities) {
				if (e == null || !e.isAlive()) continue;
				ResourceLocation typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
				if (typeId == null) continue;
				String id = typeId.toString();
				if (!job.selectedEntities.contains(id)) continue;
				double d = e.distanceToSqr(eyeX, eyeY, eyeZ);
				if (heap.size() < entityCap) {
					float[] col = colorFor(id, cfg.entityColorOverrides);
					heap.offer(new EntityHeapEntry(new ScanResult.EntityTarget(e, col[0], col[1], col[2]), d));
				} else if (d < heap.peek().distSq) {
					float[] col = colorFor(id, cfg.entityColorOverrides);
					heap.poll();
					heap.offer(new EntityHeapEntry(new ScanResult.EntityTarget(e, col[0], col[1], col[2]), d));
				}
			}
			for (EntityHeapEntry e : heap) entityHits.add(e.target);
		}

		// Sort each list nearest-first so consumers (AutoMiner, GUI) can take the first
		// element as "the nearest target".
		blockHits.sort((a, b) -> Double.compare(
				distSq(a.pos(), eyeX, eyeY, eyeZ),
				distSq(b.pos(), eyeX, eyeY, eyeZ)));
		entityHits.sort((a, b) -> Double.compare(
				a.entity().distanceToSqr(eyeX, eyeY, eyeZ),
				b.entity().distanceToSqr(eyeX, eyeY, eyeZ)));

		// Per-kind cap only. Each list is already bounded to {@code job.limit} by the
		// nearest-N heaps above; we do NOT do a combined trim afterwards. The combined
		// trim made the "Limit" slider feel broken when both blocks and entities were
		// selected: with 50 close-by mobs and a small block budget, mobs ate the entire
		// shared cap and zero blocks ever got rendered. With independent caps the user
		// gets "up to N nearest blocks AND up to N nearest entities", which is what
		// the slider visually suggests.

		return new ScanResult(blockHits, entityHits);
	}

	/** Pair of {@code BlockTarget} + squared distance from the eye, used by the bounded
	 *  nearest-hit heap in {@code runScan}. */
	private record BlockHeapEntry(ScanResult.BlockTarget target, double distSq) {}

	/** Pair of {@code EntityTarget} + squared distance from the eye, used by the bounded
	 *  nearest-entity heap in {@code runScan}. */
	private record EntityHeapEntry(ScanResult.EntityTarget target, double distSq) {}

	/**
	 * Scan one chunk for any selected block, but instead of dumping every hit into a
	 * list, push hits into a bounded max-heap keyed by squared distance from the eye.
	 * Once the heap holds {@code cap} entries, new candidates replace the farthest
	 * only if they're strictly closer. This is what makes the limit slider behave like
	 * "keep only the N nearest blocks" regardless of chunk iteration order.
	 */
	private static void scanChunkBounded(LevelChunk chunk, Map<Block, float[]> selected,
										 double eyeX, double eyeY, double eyeZ,
										 PriorityQueue<BlockHeapEntry> heap, int cap) {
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
							if (heap.size() < cap) {
								BlockPos pos = new BlockPos(wx, wy, wz);
								heap.offer(new BlockHeapEntry(
										new ScanResult.BlockTarget(pos, b, makeBox(pos),
												col[0], col[1], col[2]),
										d2));
							} else if (d2 < heap.peek().distSq) {
								BlockPos pos = new BlockPos(wx, wy, wz);
								heap.poll();
								heap.offer(new BlockHeapEntry(
										new ScanResult.BlockTarget(pos, b, makeBox(pos),
												col[0], col[1], col[2]),
										d2));
							}
						}
					}
				}
			} catch (Throwable t) {
				// Concurrent palette mutation — skip this section.
			}
		}
	}

	private static AABB makeBox(BlockPos pos) {
		return new AABB(pos).inflate(BLOCK_BOX_INFLATE);
	}

	/** Min squared XZ-plane distance from a chunk to the given eye position.
	 *  Used by chunk-level pruning so chunks that can't possibly contain a closer
	 *  match than the current heap's farthest hit are skipped entirely. */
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

	/** Per-id HSV color cache. The HSV → RGB conversion is deterministic, so once
	 *  we've computed the triple for an id we can reuse the same array forever.
	 *  Callers must treat the returned array as immutable; nothing on the scan path
	 *  mutates it (we only ever read {@code col[0..2]} into BlockTarget/EntityTarget
	 *  primitive fields). This is the bug-5 FPS fix — without the cache the scanner
	 *  allocated a fresh {@code new float[3]} per entity per scan, which for big
	 *  mob farms is hundreds of allocations per second on the off-thread executor. */
	private static final java.util.concurrent.ConcurrentHashMap<String, float[]> COLOR_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** Deterministic per-id color (HSV from hash). Cached — the returned array is
	 *  reused across calls for the same id. */
	public static float[] colorForId(String id) {
		float[] cached = COLOR_CACHE.get(id);
		if (cached != null) return cached;
		int hash = id.hashCode();
		float hue = ((hash & 0xFFFF) / (float) 0xFFFF);
		float[] col = hsvToRgb(hue, 0.85f, 1.0f);
		COLOR_CACHE.put(id, col);
		return col;
	}

	/**
	 * Color for an id taking the per-id override map into account. Returns the
	 * override (24-bit RGB) decoded to a float triplet when present, falling back
	 * to {@link #colorForId} otherwise. The result is the same shape as
	 * {@link #colorForId} so callers can treat both paths identically.
	 *
	 * <p>The override branch decodes a fresh float triplet because the override
	 * value can change at any time (the user clicks a swatch and we mutate the
	 * map). Callers that retain the returned array must NOT mutate it.
	 */
	public static float[] colorFor(String id, java.util.Map<String, Integer> overrides) {
		if (overrides != null) {
			Integer rgb = overrides.get(id);
			if (rgb != null) {
				float r = ((rgb >> 16) & 0xFF) / 255.0f;
				float g = ((rgb >> 8) & 0xFF) / 255.0f;
				float b = (rgb & 0xFF) / 255.0f;
				return new float[]{r, g, b};
			}
		}
		return colorForId(id);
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
