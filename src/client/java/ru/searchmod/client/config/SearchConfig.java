package ru.searchmod.client.config;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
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
	 * <p>Off by default: the per-tick jitter is the main cause of "camera shaking"
	 * during AFK mining. Enable manually if you want the human-paced micro-movements
	 * for anti-detection.
	 */
	public boolean autoMineHumanize = false;
	/**
	 * Max yaw delta (degrees) the autominer is allowed to apply per client tick.
	 * Capped to keep rotation believable. Pitch uses {@code yawSpeed * 0.7}.
	 * <p>45°/tick = 900°/sec at 20 tps — very fast aim acquisition so the miner
	 * spends almost no time rotating before it can start breaking. The UI no
	 * longer exposes a Speed slider; this value alone drives the per-tick cap.
	 */
	public float autoMineYawSpeed = 45.0f;
	/** Switch to next pickaxe in the hotbar when the current main-hand item is not a pickaxe. */
	public boolean autoMineAutoSwapPick = true;
	/**
	 * Reach (in blocks, center-to-block-center) at which the autominer stops walking and
	 * starts mining. Kept under vanilla survival reach (4.5) so we never trip server-side
	 * reach checks.
	 */
	public float autoMineReach = 4.5f;
	/**
	 * If true, the autominer pauses mining and fights back hostile mobs that are
	 * within {@link #autoMineCombatRange} blocks AND visible to the player
	 * (line-of-sight test). Mobs behind walls / hidden are ignored so the
	 * miner doesn't try to attack things it can't actually hit. Once a
	 * visible mob is acquired the miner smoothly turns toward it, switches to
	 * the best sword in the hotbar, walks into melee reach, and swings on the
	 * regular attack cooldown until the mob dies / hides, then resumes mining.
	 */
	public boolean autoMineFight = true;
	/**
	 * Distance (blocks) within which a visible hostile mob becomes a fight target.
	 * 8.0 = covers vanilla aggro range of the common hostiles while keeping the
	 * miner from chasing mobs across the room.
	 */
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
	/**
	 * Radius (blocks) around each candidate ore in which lava is treated as a deal-breaker.
	 * The autominer checks the 6 cardinal directions (up/down/N/S/E/W) up to this many
	 * blocks; if any of those positions contains lava, the candidate is skipped and the
	 * autominer moves on to the next-nearest ore. {@code 0} disables the check.
	 */
	public int autoMineLavaCheckRadius = 4;
	/**
	 * If true, swing the main-hand item while mining (pickaxe animation). Purely visual —
	 * the breaking progress is driven by {@code continueDestroyBlock} either way, but
	 * vanilla normally swings the hand for the player; without this the pickaxe looks
	 * frozen mid-air.
	 */
	public boolean autoMineSwingAnimation = true;
	/**
	 * Max number of nodes the breadth-first reachability search expands per planning
	 * pass. Used by the autominer to decide whether the target is reachable via an
	 * existing passage (cheap walk) or whether we need to tunnel (expensive mine).
	 * Higher = smarter pathing at intersections, lower = lighter on CPU. 256 is a
	 * comfortable middle ground for 1.21.10.
	 */
	public int autoMinePathSearchNodes = 256;
	/**
	 * Ticks a target stays "cooled down" after we gave up trying to mine it (e.g. it's
	 * surrounded by lava, or we couldn't make progress for too long). Stops the
	 * autominer from immediately re-acquiring the same problematic ore on the next tick.
	 */
	public int autoMineTargetCooldownTicks = 240;
	/**
	 * Max ticks the autominer is willing to spend on a single target before giving up
	 * and blacklisting it. Tuned for one full Y descent (~12s at 20 tps).
	 */
	public int autoMineTargetMaxTicks = 240;
	/**
	 * If true, after a successful break the autominer briefly walks toward any dropped
	 * item entities within {@link #autoMinePickupRadius} blocks so they get sucked up
	 * by the vanilla pickup radius (~1.5 blocks). Resumes mining as soon as no drops
	 * remain in range. Vanilla-legal: only walks, no item teleportation.
	 */
	public boolean autoMinePickupItems = true;
	/**
	 * Horizontal radius (blocks) in which the autominer will detour to collect a
	 * dropped item. Should be larger than vanilla pickup radius so we actually walk
	 * over to drops that bounced a few blocks away.
	 */
	public float autoMinePickupRadius = 6.0f;

	/**
	 * If true, the autominer will look at the entire player inventory (not just the
	 * hotbar) for the right tool, and swap it into the hotbar when needed. The swap
	 * uses the regular SWAP container click (same shape of packet vanilla sends when
	 * the player presses a number key while hovering an inventory slot).
	 */
	public boolean autoMineUseFullInventory = true;
	/**
	 * If true, the autominer picks the right tool class (pickaxe for ores, axe for
	 * wood, shovel for dirt-like, shears for leaves/cobweb) for each block instead
	 * of always using a pickaxe.
	 */
	public boolean autoMinePerBlockTool = true;
	/** UI: whether the "Auto Miner" sub-menu is expanded in the SETTINGS tab. */
	public boolean autoMineMenuExpanded = false;

	/* ===== Per-block / per-entity color overrides ===== */
	/**
	 * Per-block-id color override (24-bit RGB, 0xRRGGBB). Used by both the renderer
	 * (tracers / outline boxes) and the GUI swatch. Empty = use the deterministic
	 * per-id color from {@code SearchScanner.colorForId}.
	 */
	public Map<String, Integer> blockColorOverrides = new HashMap<>();
	/** Per-entity-type-id color override (same format as {@link #blockColorOverrides}). */
	public Map<String, Integer> entityColorOverrides = new HashMap<>();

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
