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

	/**
	 * Max horizontal distance (in blocks) at which scanned blocks are still rendered.
	 * {@code 0} = auto-derive from {@link #scanRadius} (= {@code scanRadius * 16 + 8}).
	 * Used by {@link ru.searchmod.client.render.SearchRenderer} as a safety net so a
	 * stale scan result (chunk just unloaded, or the player teleported between scan
	 * ticks) cannot ghost-paint outlines far from where the player actually is.
	 */
	public int renderDistanceBlocks = 0;

	/* ===== AutoMiner ===== */
	/** Master toggle for the AutoMiner module. */
	public boolean autoMine = false;
	/**
	 * If true, the autominer adds easing + per-tick micro-jitter on yaw/pitch and short
	 * randomized pauses before starting/finishing a block — looks closer to a human.
	 * If false, rotates strictly with no jitter, with the speed cap still applied.
	 */
	public boolean autoMineHumanize = true;
	/**
	 * Max yaw delta (degrees) the autominer is allowed to apply per client tick.
	 * Capped to keep rotation human-paced. Pitch uses {@code yawSpeed * 0.7}.
	 */
	public float autoMineYawSpeed = 8.0f;
	/** Switch to next pickaxe in the hotbar when the current main-hand item is not a pickaxe. */
	public boolean autoMineAutoSwapPick = true;
	/** Reach (in blocks, center-to-block-center) at which the autominer stops walking and starts mining. */
	public float autoMineReach = 4.5f;
	/**
	 * If true, the autominer pauses mining and fights back when a hostile mob gets
	 * within {@link #autoMineCombatRange} blocks: smoothly turns toward the mob,
	 * switches to the best sword in the hotbar, and attacks on the regular attack
	 * cooldown until the mob dies / flees, then resumes mining.
	 */
	public boolean autoMineFight = true;
	/** Distance (blocks) at which a hostile mob becomes a fight target. */
	public float autoMineCombatRange = 8.0f;
	/** If true, the autominer refuses to walk into lava or off ledges that would cause fall damage. */
	public boolean autoMineAvoidHazards = true;
	/** Max number of empty blocks below the next walk step before we consider it an unsafe fall. */
	public int autoMineSafeFallBlocks = 3;
	/**
	 * If true, the autominer also breaks intervening blocks (stone/dirt) so it can dig a
	 * tunnel toward an ore target instead of just standing in place when blocked. Also
	 * enables a 1:1 staircase pattern when the target is significantly below the player.
	 * Recommended ON for AFK ore farming.
	 */
	public boolean autoMineTunnel = true;
	/** Max vertical depth (blocks below feet) the staircase descent is willing to dig. Safety guard. */
	public int autoMineMaxDescent = 64;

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
