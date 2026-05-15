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
	/** {@link ConfigManager#version()} value when {@link #cache} was built. Used
	 *  to skip rebuild work when nothing in the config has changed since the last
	 *  refresh. The config-version compare is one volatile read + one int compare,
	 *  vs. O(n) Set.hashCode() each tick which was the old implementation. */
	private static volatile int cachedConfigVersion = -1;
	/** Snapshot of the hide flag — used by chunk mesher fast-path. */
	private static volatile boolean cachedActive = false;

	/** Cheap "is this enabled at all" check for {@link ru.searchmod.client.mixin.BlockMixin}.
	 *  Called from chunk-mesh threads, so the underlying field is volatile. */
	public static boolean active() {
		return cachedActive;
	}

	/**
	 * Re-read config + rebuild the identity set if (and only if) the config changed
	 * since the last refresh. Safe to call from the client tick on every tick — it
	 * short-circuits to two volatile reads + an int compare in the steady state.
	 */
	public static void refresh() {
		int v = ConfigManager.version();
		if (v == cachedConfigVersion) return;
		cachedConfigVersion = v;
		SearchConfig cfg = ConfigManager.get();
		cachedActive = cfg.enabled && cfg.xrayHideOthers;
		if (!cachedActive) {
			cache = Collections.emptyMap();
			return;
		}
		IdentityHashMap<Block, Boolean> next = new IdentityHashMap<>();
		addBlock(next, cfg.singleBlock);
		for (String id : cfg.selectedBlocks) addBlock(next, id);
		cache = next;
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
