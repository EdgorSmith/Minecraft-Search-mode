package ru.searchmod.client.config;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Plain settings container — serialized to JSON via Gson.
 */
public class SearchConfig {
	/** Block ids selected for highlighting (e.g. "minecraft:diamond_ore"). */
	public Set<String> selectedBlocks = new LinkedHashSet<>();
	/** Entity type ids selected for highlighting (e.g. "minecraft:zombie"). */
	public Set<String> selectedEntities = new LinkedHashSet<>();

	/** Master toggle for the whole module. */
	public boolean enabled = false;
	/** If true — draw lines from camera to each target. */
	public boolean tracers = true;
	/** If true — draw outline box around each target. */
	public boolean boxes = true;
	/** If true — render through walls (no depth test). */
	public boolean xray = true;
	/** Combined target limit. 1..1000, or unlimited when -1. */
	public int limit = 64;
	/** Chunk scan radius (capped by render distance and MAX_BLOCK_SCAN_RADIUS). */
	public int scanRadius = 8;

	/**
	 * "1 block" mode — when {@code true}, ignores {@link #selectedBlocks} and instead
	 * scans only for {@link #singleBlock}, highlighting only the single closest match.
	 * Entity scanning is unaffected. Mutually exclusive with the regular multi-block list.
	 */
	public boolean singleMode = false;
	/** Block id used when {@link #singleMode} is true (e.g. {@code "minecraft:diamond_ore"}). */
	public String singleBlock = "minecraft:diamond_ore";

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
}
