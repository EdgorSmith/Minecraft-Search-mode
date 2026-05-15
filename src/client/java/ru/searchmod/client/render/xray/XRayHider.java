package ru.searchmod.client.render.xray;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Tracks which blocks are "highlighted" for the X-Ray Hide mode (everything that isn't
 * one of the user-selected blocks gets its faces culled at chunk-mesh time, so the
 * world becomes transparent except for those blocks).
 *
 * <p>The active set is rebuilt lazily after the configuration changes. The
 * comparison uses {@link IdentityHashMap} because vanilla {@link Block} instances are
 * registry singletons; identity-equality avoids per-block hash work in the chunk
 * mesher's tight loop.
 *
 * <p>When the X-Ray Hide toggle flips state, {@link #forceWorldReload()} asks the
 * client to rebake all chunk meshes — without this, already-baked sections keep
 * displaying the old visibility.
 */
public final class XRayHider {
	private XRayHider() {}

	/** Cached identity set of selected blocks. */
	private static volatile Map<Block, Boolean> cache = Collections.emptyMap();
	/** Snapshot of the config selection used to build {@link #cache}; rebuilt only on change. */
	private static volatile int cachedSelectionStamp = -1;
	/** Snapshot of the singleBlock id used to build {@link #cache}; rebuilt on change. */
	private static volatile String cachedSingle = null;
	/** Snapshot of the hide flag — used by chunk mesher fast-path. */
	private static volatile boolean cachedActive = false;

	/** Cheap "is this enabled at all" check for {@link ru.searchmod.client.mixin.BlockMixin}. */
	public static boolean active() {
		// Avoid touching ConfigManager during chunk mesh which can run on worker threads:
		// cachedActive is updated only on the client tick / GUI toggle.
		return cachedActive;
	}

	/** Re-read config + rebuild the identity set. Cheap; safe to call from the client tick. */
	public static void refresh() {
		SearchConfig cfg = ConfigManager.get();
		cachedActive = cfg.enabled && cfg.xrayHideOthers;
		if (!cachedActive) {
			cache = Collections.emptyMap();
			return;
		}
		int stamp = cfg.selectedBlocks.hashCode();
		String single = cfg.singleBlock;
		if (stamp == cachedSelectionStamp && safeEquals(single, cachedSingle)) return;
		cachedSelectionStamp = stamp;
		cachedSingle = single;

		IdentityHashMap<Block, Boolean> next = new IdentityHashMap<>();
		addBlock(next, cfg.singleBlock);
		for (String id : cfg.selectedBlocks) addBlock(next, id);
		cache = next;
	}

	private static boolean safeEquals(String a, String b) {
		return a == null ? b == null : a.equals(b);
	}

	private static void addBlock(Map<Block, Boolean> into, String id) {
		if (id == null || id.isEmpty()) return;
		ResourceLocation rl = ResourceLocation.tryParse(id);
		if (rl == null) return;
		Block b = BuiltInRegistries.BLOCK.getValue(rl);
		if (b == null || b == net.minecraft.world.level.block.Blocks.AIR) return;
		into.put(b, Boolean.TRUE);
	}

	/** True for blocks the user explicitly selected — these should keep their faces visible. */
	public static boolean isTarget(BlockState state) {
		if (state == null) return false;
		Map<Block, Boolean> c = cache;
		if (c.isEmpty()) return false;
		return c.containsKey(state.getBlock());
	}

	/** Force every chunk mesh to be re-baked. Call after toggling the flag so the world
	 *  visibility flips immediately instead of waiting for chunks to scroll out / in. */
	public static void forceWorldReload() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		try {
			if (mc.levelRenderer != null) mc.levelRenderer.allChanged();
		} catch (Throwable t) {
			// Defensive — LevelRenderer.allChanged shape is stable in 1.21.x but
			// we don't want a refresh failure to crash the client.
		}
	}

	/** Exposed for tests / debugging. */
	public static Set<Block> snapshot() {
		return cache.keySet();
	}
}
