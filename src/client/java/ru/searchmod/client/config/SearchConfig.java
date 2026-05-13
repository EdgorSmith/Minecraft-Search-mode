package ru.searchmod.client.config;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Plain settings container — serialized to JSON via Gson.
 */
public class SearchConfig {
	/** Default highlight color: a soft, easy-on-the-eyes light green. */
	public static final int DEFAULT_COLOR = 0xFF80FF80;

	/** Block ids selected for highlighting (e.g. "minecraft:diamond_ore"). */
	public Set<String> selectedBlocks = new LinkedHashSet<>();
	/** Entity type ids selected for highlighting (e.g. "minecraft:zombie"). */
	public Set<String> selectedEntities = new LinkedHashSet<>();

	/** Per-id ARGB color override (id -> 0xAARRGGBB). Missing entries fall back to DEFAULT_COLOR. */
	public Map<String, Integer> blockColors = new HashMap<>();
	public Map<String, Integer> entityColors = new HashMap<>();

	/** Master toggle for the whole module. */
	public boolean enabled = false;
	/** If true — draw lines from player to each target. */
	public boolean tracers = true;
	/** If true — draw outline box around each target. */
	public boolean boxes = true;
	/** If true — render through walls (no depth test). */
	public boolean xray = true;
	/** If true — only draw tracers to targets that are inside the camera's view frustum. */
	public boolean cullTracers = true;
	/** Combined target limit. 1..1000, or unlimited when -1. */
	public int limit = 64;
	/** Chunk scan radius (capped by render distance and MAX_BLOCK_SCAN_RADIUS). */
	public int scanRadius = 8;

	/** GUI window position (persisted between sessions). */
	public int guiX = 40;
	public int guiY = 40;

	public static SearchConfig withDefaults() {
		SearchConfig c = new SearchConfig();
		c.selectedBlocks.add("minecraft:diamond_ore");
		c.selectedBlocks.add("minecraft:deepslate_diamond_ore");
		c.selectedBlocks.add("minecraft:ancient_debris");
		c.selectedEntities.add("minecraft:zombie");
		c.selectedEntities.add("minecraft:creeper");
		return c;
	}

	/** Get current color (ARGB) for a block id; falls back to DEFAULT_COLOR. */
	public int colorForBlock(String id) {
		Integer c = blockColors.get(id);
		return c != null ? c : DEFAULT_COLOR;
	}

	/** Get current color (ARGB) for an entity id; falls back to DEFAULT_COLOR. */
	public int colorForEntity(String id) {
		Integer c = entityColors.get(id);
		return c != null ? c : DEFAULT_COLOR;
	}
}
