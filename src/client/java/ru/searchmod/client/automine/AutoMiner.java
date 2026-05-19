package ru.searchmod.client.automine;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import ru.searchmod.SearchMod;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;
import ru.searchmod.client.scan.ScanResult;
import ru.searchmod.client.scan.SearchScanner;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Client-side AutoMiner for AFK ore farming.
 *
 * <h2>What it does</h2>
 * <ul>
 *   <li>Reads selected blocks from {@link SearchScanner} and digs toward the
 *       nearest one that passes safety checks (no nearby lava, not blacklisted).</li>
 *   <li>Breaks intervening blocks (stone/dirt/etc.) so it can actually reach the ore.</li>
 *   <li>Prefers existing passages: a short BFS in air space is run before tunneling so
 *       that at intersections the autominer walks instead of breaking walls.</li>
 *   <li>Cuts a 1:1 staircase down when the target is below the player, and a 1:1
 *       staircase up (mining the forward head + over-head columns and jumping) when
 *       the target is above the player.</li>
 *   <li>Skips any candidate ore that has lava within {@code autoMineLavaCheckRadius}
 *       blocks in any of the 6 cardinal directions — no more "stuck on lava" loop.</li>
 *   <li>Auto-swaps to the best pickaxe in the hotbar; falls back to bare hands if absent.</li>
 *   <li>Pauses mining to fight nearby hostile mobs (sword preferred), then resumes.</li>
 *   <li>Swings the main-hand item while mining so the pickaxe animation matches vanilla.</li>
 *   <li>Tracks targets that we can't make progress on for {@code autoMineTargetMaxTicks}
 *       and blacklists them for {@code autoMineTargetCooldownTicks} — prevents the
 *       infinite-loop "trying to dig the same unreachable block" failure mode.</li>
 * </ul>
 *
 * <h2>State machine</h2>
 * <pre>
 *   IDLE        — no target / module off
 *   MINING      — rotating toward a block and breaking it (the "block to mine" may be the
 *                 actual ore OR an intermediate stone/dirt that's in the way)
 *   WALKING     — path forward is clear, walking toward the target
 *   COMBAT      — a hostile mob entered combat range, fighting before we resume mining
 *   NO_PICK     — no pickaxe in hotbar (paused, chat warned)
 *   HAZARD      — lava / drop ahead (paused, sneaking, chat warned)
 * </pre>
 *
 * <h2>Anti-cheat posture</h2>
 * <p>This module is input-emulation only. It writes to {@link ClientInput#keyPresses}
 * via a TAIL mixin on {@code KeyboardInput#tick} (so vanilla still reads real WASD
 * first), uses the regular {@code MultiPlayerGameMode.startDestroyBlock} /
 * {@code continueDestroyBlock} flow that any keyboard mining produces, respects the
 * vanilla attack cooldown, and caps the per-tick yaw delta at a human pace. Reach
 * never exceeds {@link SearchConfig#autoMineReach} (default 4.5) so server-side reach
 * checks never trip. Rotation is applied through {@code setYRot}/{@code setXRot} —
 * exactly what vanilla does when the player drags the mouse — and the actual rotation
 * packets are produced by vanilla code in {@code LocalPlayer.sendPosition}, not by
 * us. The mod does not bypass anti-cheats; it produces the same shape of traffic as
 * a normal player.
 */
public final class AutoMiner {
	/** Yaw/pitch error (deg) below which we accept aim as "on target". */
	private static final float AIM_OK_DEG = 4.0f;
	/** Yaw error (deg) below which we are willing to walk forward toward the target. */
	private static final float WALK_AIM_DEG = 30.0f;
	/** Cooldown ticks between repeated "no pickaxe" chat warnings. */
	private static final int NO_PICK_CHAT_COOLDOWN_TICKS = 20 * 6;
	/** Pause distribution before/after a block: uniform 0..N ticks (humanize on). */
	private static final int HUMANIZE_PAUSE_MAX_TICKS = 1;
	/** Per-tick micro-jitter on yaw/pitch (deg, +/-) when humanize is on. */
	private static final float HUMANIZE_JITTER_DEG = 0.15f;
	/** Ticks between forced main-hand swings while mining (visual only). */
	private static final int SWING_PERIOD_TICKS = 6;

	/** Min attack scale (0..1) before we'll launch a melee hit. <1 wastes the cooldown. */
	private static final float ATTACK_COOLDOWN_THRESHOLD = 0.95f;
	/** Melee reach — keep slightly under 3.0 so we don't get rejected by server-side reach check. */
	private static final double MELEE_REACH = 2.9;
	/** Cache Direction.values() once — the JDK clones the backing array on every call. */
	private static final Direction[] DIRS = Direction.values();
	/** Horizontal cardinals only, for walk planning. */
	private static final Direction[] HORIZONTAL = new Direction[] {
			Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
	};

	/** How far ahead {@link #isStepDangerous} samples lava / drops. */
	private static final double STEP_LOOKAHEAD = 0.9;

	private static final Random RNG = new Random();

	private enum State { IDLE, MINING, WALKING, COMBAT, NO_PICK, HAZARD, PICKUP }

	private static State state = State.IDLE;
	private static BlockPos miningTarget = null;
	private static Direction miningFace = Direction.UP;
	private static int pauseTicksRemaining = 0;
	private static int noPickChatCooldown = 0;
	private static int hazardChatCooldown = 0;
	/** Tick (exclusive) until which we'll detour to pick up nearby drops. Set after
	 *  every successful break to {@code tickCounter + PICKUP_WINDOW_TICKS}; while it's
	 *  in the future and a drop is in {@code autoMinePickupRadius}, we walk toward
	 *  that drop instead of selecting a new ore. */
	private static int pickupUntilTick = 0;
	/** How long after a break we keep trying to collect drops (10s @ 20tps). */
	private static final int PICKUP_WINDOW_TICKS = 200;
	/** Best (smallest) squared distance seen to the active pickup drop. Used
	 *  together with {@link #pickupBestDistTick} as a no-progress watchdog: if
	 *  the bot fails to shrink the distance for {@link #PICKUP_NO_PROGRESS_TICKS},
	 *  we abort the pickup window. Without this, an unreachable drop (sat in a
	 *  1-tall pocket, in lava, etc.) would loop us for the full 10s window. */
	private static double pickupBestDistSq = Double.MAX_VALUE;
	private static int pickupBestDistTick = 0;
	/** Pickup-progress watchdog timeout (3s @ 20tps). */
	private static final int PICKUP_NO_PROGRESS_TICKS = 60;

	/** Snapshot of {@link #miningTarget} for the mining-stuck timer. Reset whenever
	 *  the actively-broken block changes (and whenever the block finally breaks). */
	private static BlockPos miningStuckTracked = null;
	/** Tick {@link #miningStuckTracked} was first set on the current block. */
	private static int miningStartTick = 0;
	/** Maximum ticks to keep swinging at a single block before blacklisting it
	 *  and the active ore target. Without this, a wrong-tier pick (wood on
	 *  deepslate, iron on ancient debris, …) keeps the autominer pinned to
	 *  one block forever, because {@link #updateActiveTargetBookkeeping}
	 *  treats {@code miningTarget != null} as "making progress". 15s is well
	 *  past every legit slow-mine combo (diamond w/ wood ~3.7s) but short
	 *  enough that the user notices the bot moving on. */
	private static final int MINING_STUCK_TICKS = 300;
	/** Currently-targeted hostile mob (set when in combat). Reset to null whenever combat ends. */
	private static LivingEntity combatTarget = null;

	/* ===== per-tick caches ===== */
	/** TTL (ticks) for the lava-near-active-target check. Worlds don't fill with lava that fast. */
	private static final int LAVA_CACHE_TTL_TICKS = 40;
	/** TTL (ticks) for the BFS reachability cache while the player stays in the same block. */
	private static final int BFS_CACHE_TTL_TICKS = 5;
	/** Run {@link #expireBlacklist()} only every Nth tick — the map is tiny and stale entries are harmless. */
	private static final int BLACKLIST_SWEEP_PERIOD_TICKS = 20;
	/** Re-verify {@link #isStillSelected} on the active target every Nth tick — block IDs don't change fast. */
	private static final int STILL_SELECTED_RECHECK_PERIOD_TICKS = 10;

	/** Last lava-near result for {@link #activeOreTarget} (true=hazard). */
	private static boolean lavaCacheValue = false;
	/** Position the lava-cache was computed against; null = invalid. */
	private static BlockPos lavaCachePos = null;
	/** Tick at which {@link #lavaCacheValue} was computed. */
	private static int lavaCacheTick = -1000;

	/** Cached BFS first-step direction; null means "no path found". */
	private static Direction bfsCacheDir = null;
	/** Player block-pos when the BFS was computed; null = invalid. */
	private static BlockPos bfsCachePlayerPos = null;
	/** Target block-pos when the BFS was computed; null = invalid. */
	private static BlockPos bfsCacheTarget = null;
	/** Tick at which the BFS was computed. */
	private static int bfsCacheTick = -1000;
	/** Last tick {@link #isStillSelected} was actually run on the active target. */
	private static int stillSelectedLastTick = -1000;
	/** Position the still-selected cache was computed against; null = invalid. */
	private static BlockPos stillSelectedCachePos = null;
	/** Cached result of the last {@link #isStillSelected} call for the active target. */
	private static boolean stillSelectedCachedValue = true;
	/**
	 * Synthetic input the AutoMiner wants applied next time {@code KeyboardInput.tick()}
	 * runs. Written here at END_CLIENT_TICK, consumed by
	 * {@code ru.searchmod.client.mixin.KeyboardInputMixin} at TAIL of
	 * {@code KeyboardInput#tick}. {@code null} means "don't override, let the user drive".
	 * Volatile because the mixin runs on the client thread but is logically a
	 * separate handoff point from this tick callback.
	 */
	private static volatile Input pendingInput = null;

	/**
	 * Currently-engaged ore target (the one we're trying to walk/dig to).
	 * Separate from {@link #miningTarget} which is the block we're actively breaking
	 * this tick (often an obstacle, not the ore itself).
	 */
	private static BlockPos activeOreTarget = null;
	/** Ticks spent on {@link #activeOreTarget} without finishing it. */
	private static int activeOreTargetTicks = 0;
	/** Position of the player when {@link #activeOreTarget} was acquired; used to detect "stuck". */
	private static double activeOreStartX;
	private static double activeOreStartY;
	private static double activeOreStartZ;
	/** Last tick (in {@link #tickCounter}) at which we made measurable progress toward {@link #activeOreTarget}. */
	private static int lastProgressTick = 0;
	/** Last cardinal direction the walker / tunneler committed to. Used by
	 *  {@link #bestForwardDir} to break ties in favor of the previous pick — without
	 *  this the autominer can flap between two near-equal directions every tick and
	 *  visually run "back and forth". Reset on target change. */
	private static Direction lastWalkDir = null;
	/** Tick (exclusive) until which the walker is locked onto {@link #gapJumpLockedDir}
	 *  after committing to a 1-block-gap jump. Prevents the cardinal from flipping
	 *  mid-air when the player straddles the gap edge and {@code player.blockPosition()}
	 *  briefly resolves to the wrong side — that's the "ходит туда сюда" oscillation
	 *  the user reported after the first round of bug-3 fixes. */
	private static int gapJumpLockedUntilTick = 0;
	/** Cardinal direction locked in by the most recent gap-jump commit. Cleared
	 *  automatically once {@link #gapJumpLockedUntilTick} expires. */
	private static Direction gapJumpLockedDir = null;
	/** Window (ticks) the gap-jump lock stays active for. ~1s @ 20tps — long
	 *  enough to cover the full jump arc plus a couple of landing ticks. */
	private static final int GAP_JUMP_LOCK_TICKS = 20;
	/** Set by {@link #computeMiningStep} when BFS found a walkable air route to the
	 *  target. {@link #walkTowardTarget} consumes this so the walker actually follows
	 *  the BFS path instead of using {@link #bestForwardDir} (which only knows
	 *  "toward target as the crow flies" and would walk straight into a wall when
	 *  the path bends around). */
	private static Direction pendingBfsWalkDir = null;
	/** Per-step direction commit. Once the walker picks a cardinal it holds onto
	 *  that cardinal until {@code player.blockPosition()} changes — i.e. until we
	 *  finish walking the current block. Without this the BFS first-step
	 *  recomputes every tick and on diagonal targets it legitimately alternates
	 *  between two equally-short paths each tick → the bot visibly "ходит влево
	 *  вправо" for a second or two before settling. Committing per-block lets the
	 *  bot finish one move before reconsidering. Reset on target change, screen
	 *  open, hazard pause, and any other state transition that should
	 *  re-plan. */
	private static Direction stepCommitDir = null;
	/** Player block-pos when {@link #stepCommitDir} was set; commit is valid only
	 *  while {@code player.blockPosition()} still equals this. */
	private static BlockPos stepCommitStartBlock = null;
	/** Cooldown map: target pos → tick at which the cooldown expires. */
	private static final Map<BlockPos, Integer> blacklist = new HashMap<>();
	/** Monotonic tick counter — used for the cooldown map. */
	private static int tickCounter = 0;
	/** Last tick we sent a swing animation. */
	private static int lastSwingTick = -1000;

	/**
	 * Returns the synthetic input the mixin should swap into
	 * {@code KeyboardInput#keyPresses} this tick, or {@code null} when the AutoMiner
	 * has nothing to say (module off, paused, or genuinely idle).
	 *
	 * <p>Public on purpose — consumed by
	 * {@code ru.searchmod.client.mixin.KeyboardInputMixin}, which is in a separate
	 * package.
	 */
	public static Input getInputOverride() {
		return pendingInput;
	}

	private AutoMiner() {}

	/** Called every client tick from {@code SearchModClient}. */
	public static void onClientTick(Minecraft mc) {
		tickCounter++;
		SearchConfig cfg = ConfigManager.get();
		LocalPlayer player = mc.player;
		ClientLevel level = mc.level;
		MultiPlayerGameMode gm = mc.gameMode;

		// Toggling off / unavailable conditions -> stop, restore neutral input.
		// player.isAlive() check: when the death screen is up we don't want to keep
		// firing inputs; even if mc.screen catches the death overlay, networking can
		// briefly resolve to a dead-player-yet-no-screen state.
		if (!cfg.autoMine || player == null || !player.isAlive() || level == null || gm == null
				|| mc.screen != null /* GUI open -> don't drive */) {
			releaseControl(player, gm);
			state = State.IDLE;
			pauseTicksRemaining = 0;
			clearActiveTarget();
			return;
		}

		if (noPickChatCooldown > 0) noPickChatCooldown--;
		if (hazardChatCooldown > 0) hazardChatCooldown--;

		// Sweep the cooldown map only every BLACKLIST_SWEEP_PERIOD_TICKS — entries
		// being a few ticks late to expire is fine, doing a HashMap walk every tick
		// is not.
		if ((tickCounter % BLACKLIST_SWEEP_PERIOD_TICKS) == 0) expireBlacklist();

		// Self-defense — if a hostile mob is close, drop everything and fight first.
		if (cfg.autoMineFight) {
			LivingEntity threat = findThreateningMob(level, player, cfg.autoMineCombatRange);
			if (threat != null) {
				combatTarget = threat;
				handleCombat(mc, player, level, gm, cfg);
				return;
			}
			combatTarget = null;
		}

		// Auto-pickup window: for PICKUP_WINDOW_TICKS after each successful break,
		// detour to any drop within autoMinePickupRadius. Mining resumes the moment
		// no drop is in range or the window expires. Pure walking — vanilla pickup
		// radius (~1.5 blocks) does the actual collection.
		if (cfg.autoMinePickupItems && tickCounter < pickupUntilTick) {
			ItemEntity drop = findNearestDrop(level, player, cfg.autoMinePickupRadius);
			if (drop != null) {
				// No-progress watchdog: track best (smallest) distance to the drop
				// and bail if we don't shrink it for PICKUP_NO_PROGRESS_TICKS. This
				// stops the bot from looping forever next to a drop that landed in
				// an unreachable 1-tall pocket ("bot jumps but can't pick it up").
				double distSq = drop.distanceToSqr(player);
				if (distSq < pickupBestDistSq - 0.05) {
					pickupBestDistSq = distSq;
					pickupBestDistTick = tickCounter;
				}
				if (tickCounter - pickupBestDistTick > PICKUP_NO_PROGRESS_TICKS) {
					pickupUntilTick = 0;
					pickupBestDistSq = Double.MAX_VALUE;
				} else {
					// walkTowardEntity returns true while we're actively detouring; if it
					// returns false the drop is unreachable (hazard / fall blocks our
					// step) — try widening (mine the head obstacle to open a 2-tall
					// passage into a 1-tall pocket) before giving up.
					boolean ok = walkTowardEntity(player, level, drop, cfg);
					if (ok) {
						state = State.PICKUP;
						return;
					}
					BlockPos obstacle = pickupHeadObstacle(player, level, drop, cfg);
					if (obstacle != null) {
						mineBlock(player, level, gm, obstacle, cfg);
						return;
					}
					pickupUntilTick = 0;
					pickupBestDistSq = Double.MAX_VALUE;
				}
			} else {
				// No drop visible (maybe despawned or already picked up) — reset the
				// watchdog so the *next* drop gets a fresh budget.
				pickupBestDistSq = Double.MAX_VALUE;
				pickupBestDistTick = tickCounter;
			}
		}

		// Pick the best safe target out of the scan results.
		BlockPos targetPos = selectTarget(level, player, cfg);

		if (targetPos == null) {
			// No safe target — idle. The scanner runs every ~1s so we'll re-evaluate soon.
			releaseControl(player, gm);
			state = State.IDLE;
			clearActiveTarget();
			return;
		}

		updateActiveTargetBookkeeping(player, targetPos, cfg);

		// Pickaxe check — try once to swap. If swap fails (no pickaxe), pause +
		// chat once every NO_PICK_CHAT_COOLDOWN_TICKS so we don't spam.
		if (cfg.autoMineAutoSwapPick) {
			ItemStack held = player.getMainHandItem();
			if (held == null || held.isEmpty() || !held.is(ItemTags.PICKAXES)) {
				if (!trySwapToPickaxe(player)) {
					if (noPickChatCooldown == 0) {
						player.displayClientMessage(
								Component.literal("[AutoMiner] No pickaxe in hotbar — pausing"),
								true);
						noPickChatCooldown = NO_PICK_CHAT_COOLDOWN_TICKS;
					}
					releaseControl(player, gm);
					state = State.NO_PICK;
					return;
				}
			}
		}

		if (pauseTicksRemaining > 0) {
			pauseTicksRemaining--;
			pendingInput = Input.EMPTY;
			return;
		}

		// Compute which block to mine THIS tick — could be the actual target or a
		// stone/dirt obstacle in the path. Returns null if the way is clear and we
		// should walk forward instead.
		BlockPos toMine = computeMiningStep(level, player, targetPos, cfg);

		if (toMine == null) {
			// Path forward is clear — walk toward the target.
			walkTowardTarget(player, level, targetPos, gm, cfg);
			state = State.WALKING;
			return;
		}

		mineBlock(player, level, gm, toMine, cfg);
	}

	/* ===== target selection ===== */

	/**
	 * Pick the best target out of the current scan results: nearest one that passes
	 * the lava-proximity and blacklist filters. Falls through to the next candidate
	 * if the top one is unsafe. Returns {@code null} when nothing passes.
	 */
	private static BlockPos selectTarget(ClientLevel level, LocalPlayer player, SearchConfig cfg) {
		ScanResult result = SearchScanner.getResult();
		if (result == null || result.blocks.isEmpty()) return null;

		BlockPos preferred = activeOreTarget;
		if (preferred != null) {
			// Stick with the current target while it's still in the scan result,
			// not blacklisted, and still safe — avoids flapping every scan tick.
			// Costly checks are cached: O(1) set lookup for membership, TTL caches
			// for lava / still-selected so we don't re-do them every single tick.
			if (!isBlacklisted(preferred) && stillInResult(result, preferred)
					&& !hasLavaNearbyCached(level, preferred, cfg.autoMineLavaCheckRadius)
					&& isStillSelectedCached(level, preferred, cfg)) {
				return preferred;
			}
		}

		// Pick first candidate that passes filters. The scan list is already sorted
		// nearest-first so the first surviving entry is the best by Euclidean distance.
		// Lava check is fresh here (not cached) because we want correct answers when
		// scanning fresh candidates — the cache only short-circuits the active target.
		for (ScanResult.BlockTarget bt : result.blocks) {
			BlockPos p = bt.pos();
			if (isBlacklisted(p)) continue;
			if (cfg.autoMineLavaCheckRadius > 0 && hasLavaNearby(level, p, cfg.autoMineLavaCheckRadius)) continue;
			return p;
		}
		return null;
	}

	/** True if {@code pos} is one of the targets in the scan result.
	 *  Uses the precomputed position set for O(1) lookup; falls back to a linear
	 *  scan only if the set wasn't populated (defensive). */
	private static boolean stillInResult(ScanResult result, BlockPos pos) {
		if (result.blockPositions != null) return result.blockPositions.contains(pos);
		for (ScanResult.BlockTarget bt : result.blocks) {
			if (bt.pos().equals(pos)) return true;
		}
		return false;
	}

	/** Sanity check: the block at {@code pos} is still one of the selected types. */
	private static boolean isStillSelected(ClientLevel level, BlockPos pos, SearchConfig cfg) {
		try {
			BlockState st = level.getBlockState(pos);
			String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK
					.getKey(st.getBlock()).toString();
			return cfg.selectedBlocks.contains(id);
		} catch (Throwable t) {
			return false;
		}
	}

	/** {@link #isStillSelected} but throttled — recomputes at most every
	 *  {@link #STILL_SELECTED_RECHECK_PERIOD_TICKS} ticks per active target. The
	 *  block at a given pos doesn't usually change identity mid-mining; if it does
	 *  (someone replaced the ore), we'll catch it within a few ticks. Cache is
	 *  keyed by {@code pos} so switching active targets invalidates it immediately. */
	private static boolean isStillSelectedCached(ClientLevel level, BlockPos pos, SearchConfig cfg) {
		if (stillSelectedCachePos != null && stillSelectedCachePos.equals(pos)
				&& tickCounter - stillSelectedLastTick < STILL_SELECTED_RECHECK_PERIOD_TICKS) {
			return stillSelectedCachedValue;
		}
		stillSelectedCachedValue = isStillSelected(level, pos, cfg);
		stillSelectedCachePos = pos;
		stillSelectedLastTick = tickCounter;
		return stillSelectedCachedValue;
	}

	/**
	 * True if any of the 6 cardinal directions hits a lava block within
	 * {@code radius} steps. Also early-returns true if {@code pos} itself contains
	 * lava (shouldn't happen for an ore but cheap to check).
	 */
	private static boolean hasLavaNearby(ClientLevel level, BlockPos pos, int radius) {
		if (radius <= 0) return false;
		try {
			if (isLava(level.getBlockState(pos))) return true;
			BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
			for (Direction d : DIRS) {
				int x = pos.getX();
				int y = pos.getY();
				int z = pos.getZ();
				for (int step = 1; step <= radius; step++) {
					x += d.getStepX();
					y += d.getStepY();
					z += d.getStepZ();
					cursor.set(x, y, z);
					if (isLava(level.getBlockState(cursor))) return true;
				}
			}
		} catch (Throwable t) {
			// On any level-access failure, conservatively say "yes lava" so we don't
			// march into something we couldn't read.
			return true;
		}
		return false;
	}

	/** {@link #hasLavaNearby} but cached per-target. The world doesn't fill with
	 *  lava every tick, so checking 6 directions × radius blocks every single tick
	 *  is wasted work — TTL the result for {@link #LAVA_CACHE_TTL_TICKS}. */
	private static boolean hasLavaNearbyCached(ClientLevel level, BlockPos pos, int radius) {
		if (radius <= 0) return false;
		if (lavaCachePos != null && lavaCachePos.equals(pos)
				&& tickCounter - lavaCacheTick < LAVA_CACHE_TTL_TICKS) {
			return lavaCacheValue;
		}
		lavaCacheValue = hasLavaNearby(level, pos, radius);
		lavaCachePos = pos;
		lavaCacheTick = tickCounter;
		return lavaCacheValue;
	}

	/* ===== active-target bookkeeping ===== */

	private static void updateActiveTargetBookkeeping(LocalPlayer player, BlockPos target, SearchConfig cfg) {
		if (activeOreTarget == null || !activeOreTarget.equals(target)) {
			activeOreTarget = target;
			activeOreTargetTicks = 0;
			activeOreStartX = player.getX();
			activeOreStartY = player.getY();
			activeOreStartZ = player.getZ();
			lastProgressTick = tickCounter;
			// Reset walk-dir hysteresis: a new target may need a different cardinal,
			// and we'd rather pick the right one fresh than carry over the old bias.
			lastWalkDir = null;
			return;
		}
		activeOreTargetTicks++;

		// Did we make measurable progress toward the target since last check?
		//
		// "Progress" = either the player walked at least 1 block since the last
		// snapshot, OR we're currently breaking a block (miningTarget != null).
		// Without the mining clause, the autominer would blacklist its own target
		// after 6s of standing still mining a hard block (obsidian etc.) and then
		// run off to a different ore, causing visible "back and forth" behavior.
		double dx = player.getX() - activeOreStartX;
		double dy = player.getY() - activeOreStartY;
		double dz = player.getZ() - activeOreStartZ;
		boolean movedFar = dx * dx + dy * dy + dz * dz >= 1.0;
		boolean breakingBlock = miningTarget != null;
		// …but only count breaking as progress if we haven't been swinging at the
		// SAME block for an absurd amount of time. A wrong-tier pick on deepslate
		// / ancient debris will keep miningTarget non-null forever; without this
		// clause the stuck-budget never fires and the bot is frozen on one block.
		boolean miningStuck = miningStuckTracked != null
				&& miningStuckTracked.equals(miningTarget)
				&& (tickCounter - miningStartTick) > MINING_STUCK_TICKS;
		if (miningStuck) breakingBlock = false;
		if (movedFar || breakingBlock) {
			activeOreStartX = player.getX();
			activeOreStartY = player.getY();
			activeOreStartZ = player.getZ();
			lastProgressTick = tickCounter;
		}

		int maxTicks = cfg.autoMineTargetMaxTicks > 0 ? cfg.autoMineTargetMaxTicks : 240;
		int stuckBudget = Math.max(40, maxTicks / 2);
		boolean overall = activeOreTargetTicks > maxTicks;
		boolean stuck = (tickCounter - lastProgressTick) > stuckBudget;
		if (overall || stuck) {
			// Blacklist this target and clear so selectTarget() picks something else next tick.
			int cooldown = Math.max(40, cfg.autoMineTargetCooldownTicks);
			blacklist.put(target, tickCounter + cooldown);
			// Also blacklist the wall block we were stuck on if it's a different
			// block from the target — otherwise mineStep will re-pick that same
			// unbreakable wall on the next attempt and the bot gets stuck again.
			if (miningStuckTracked != null && !miningStuckTracked.equals(target)) {
				blacklist.put(miningStuckTracked.immutable(), tickCounter + cooldown);
			}
			clearActiveTarget();
		}
	}

	private static void clearActiveTarget() {
		activeOreTarget = null;
		activeOreTargetTicks = 0;
		lastWalkDir = null;
		// Wipe transient navigation state too. Carrying these across targets used
		// to occasionally pin the walker to a stale direction or gap-jump lock
		// even though the target had changed — manifested as "keeps walking the
		// wrong way for a moment after acquiring a new ore".
		pendingBfsWalkDir = null;
		gapJumpLockedDir = null;
		gapJumpLockedUntilTick = 0;
		bfsCacheDir = null;
		bfsCachePlayerPos = null;
		bfsCacheTarget = null;
		stepCommitDir = null;
		stepCommitStartBlock = null;
	}

	private static boolean isBlacklisted(BlockPos pos) {
		Integer expiry = blacklist.get(pos);
		return expiry != null && expiry > tickCounter;
	}

	private static void expireBlacklist() {
		if (blacklist.isEmpty()) return;
		Iterator<Map.Entry<BlockPos, Integer>> it = blacklist.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<BlockPos, Integer> e = it.next();
			if (e.getValue() <= tickCounter) it.remove();
		}
	}

	/* ===== pathing ===== */

	/**
	 * Decide which block the player should be breaking this tick. Logic in priority order:
	 * <ol>
	 *   <li>If the ore target is in reach, raycast from the eye toward it: if the cast
	 *       reaches the target with nothing in the way, mine the target; if it hits a
	 *       (breakable) block first, mine that obstacle. Runs BEFORE BFS so that a
	 *       1-2 block wall between the bot and a close ore is always punched through
	 *       directly instead of taking a long air detour through the cave. User-visible
	 *       fix: stops the "ходит влево-вправо на двух блоках" oscillation where BFS
	 *       found a long air path round-trip and the first-step flipped each block.</li>
	 *   <li>If the target is out of reach, BFS for a walkable air route; if one exists,
	 *       walk it instead of breaking blocks.</li>
	 *   <li>Stair UP if the target is at least 2 blocks above us: mine the forward
	 *       head+over-head columns so we can jump up; keep the forward floor as the
	 *       new step. Walker will jump.</li>
	 *   <li>Otherwise mine the next 1x2 tunnel step in the best direction toward target.</li>
	 *   <li>Stair DOWN if the target is at least 2 blocks below us: also mine the floor
	 *       square in front so we can step down — produces a clean 1:1 descending staircase.</li>
	 * </ol>
	 * Returns {@code null} if there's nothing to mine; caller should then walk.
	 */
	private static BlockPos computeMiningStep(ClientLevel level, LocalPlayer player,
											  BlockPos target, SearchConfig cfg) {
		Vec3 eye = player.getEyePosition();
		Vec3 targetCenter = Vec3.atCenterOf(target);
		double distSq = eye.distanceToSqr(targetCenter);
		double reach = cfg.autoMineReach;

		// (1) Within-reach direct mining: if the target is close enough to swing at
		// and the LoS ray reaches it, mine it (or the breakable obstacle in the way).
		// Runs BEFORE BFS so a thin wall between us and a close ore is always punched
		// through directly instead of the bot walking a long air detour. When the
		// obstacle is on the LoS ray its distance is <= distSq, so reach is sufficient.
		if (distSq <= reach * reach) {
			BlockHitResult hit;
			try {
				hit = level.clip(new ClipContext(eye, targetCenter,
						ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
			} catch (Throwable t) {
				SearchMod.LOGGER.debug("AutoMiner raycast failed", t);
				hit = null;
			}
			if (hit == null || hit.getType() == HitResult.Type.MISS
					|| hit.getBlockPos().equals(target)) {
				pendingBfsWalkDir = null;
				return target;
			}
			BlockPos obstacle = hit.getBlockPos();
			BlockState obState = level.getBlockState(obstacle);
			if (canMine(obState, level, obstacle)) {
				pendingBfsWalkDir = null;
				return obstacle;
			}
			// Obstacle is unbreakable (bedrock / barrier) — fall through to BFS so
			// the bot can try to walk around it instead.
		}

		// (1.5) Target directly above us (same XZ column) and not within reach.
		// Without this branch, bestForwardDir gets dx=dz=0 and returns an
		// arbitrary cardinal — the bot then walks side-to-side around the
		// column ("крутится в стороны не может собрать блок") instead of
		// digging up. Scan up from above-head until we find a breakable block
		// within reach; that's the next step toward the target.
		BlockPos feetForUp = player.blockPosition();
		if (target.getX() == feetForUp.getX() && target.getZ() == feetForUp.getZ()
				&& target.getY() > feetForUp.getY() + 1) {
			int topDy = Math.min(target.getY() - feetForUp.getY(), (int) Math.floor(reach) + 1);
			for (int dy = 2; dy <= topDy; dy++) {
				BlockPos pos = feetForUp.above(dy);
				BlockState st = level.getBlockState(pos);
				if (isObstacle(st, level, pos)) {
					if (canMine(st, level, pos)) {
						pendingBfsWalkDir = null;
						return pos;
					}
					break; // unbreakable ceiling — give up upward dig
				}
			}
		}

		// (2) Target out of reach (or blocked by an unbreakable obstacle within reach):
		// look for a walkable air route. If one exists, walk it.
		//
		// BFS is the single most expensive thing in the autominer (up to 256 nodes ×
		// 3 getBlockState calls per node). Cache by (playerBlockPos, target): while
		// the player stays in the same block AND the target is unchanged, re-running
		// the search just produces the same answer. Re-run on block change or after
		// BFS_CACHE_TTL_TICKS regardless so we don't get stuck with a stale "no path"
		// when the world changes.
		Direction bfsDir = null;
		if (cfg.autoMinePathSearchNodes > 0) {
			BlockPos playerBlock = player.blockPosition();
			boolean cacheHit = bfsCachePlayerPos != null
					&& bfsCacheTarget != null
					&& bfsCachePlayerPos.equals(playerBlock)
					&& bfsCacheTarget.equals(target)
					&& tickCounter - bfsCacheTick < BFS_CACHE_TTL_TICKS;
			if (cacheHit) {
				bfsDir = bfsCacheDir;
			} else {
				bfsDir = bfsTowardTarget(level, player, target,
						cfg.autoMinePathSearchNodes, cfg.autoMineReach);
				bfsCacheDir = bfsDir;
				bfsCachePlayerPos = playerBlock.immutable();
				bfsCacheTarget = target;
				bfsCacheTick = tickCounter;
			}
			if (bfsDir != null) {
				// Air path exists — let the walker follow it. Stash the first step
				// direction so walkTowardTarget uses it instead of bestForwardDir
				// (which only knows "toward target" and would walk into a wall).
				//
				// Defensive: BFS uses integer BlockPos coords, walker uses float
				// player coords. They normally agree, but mid-jump / partial-block
				// player Y can make walker's isHeadBlockedAheadCardinal disagree
				// with what canStandAt approved. Symptom: bot stands still next to
				// a wall BFS thinks is walkable ("крутится у стены ниче не делает").
				// If we can see a mineable head obstacle on the first BFS step,
				// just mine it now and let walker pick up next tick.
				BlockPos fwdFeet = player.blockPosition().relative(bfsDir);
				BlockPos fwdHead = fwdFeet.above();
				BlockState fwdHeadSt = level.getBlockState(fwdHead);
				if (isObstacle(fwdHeadSt, level, fwdHead) && canMine(fwdHeadSt, level, fwdHead)) {
					pendingBfsWalkDir = null;
					return fwdHead;
				}
				pendingBfsWalkDir = bfsDir;
				return null;
			}
		}
		pendingBfsWalkDir = null;

		// Tunnel-step direction toward target.
		Direction cardinal = bestForwardDir(level, player, target, cfg);
		BlockPos feet = player.blockPosition();
		BlockPos forwardFeet = feet.relative(cardinal);
		BlockPos forwardHead = forwardFeet.above();
		BlockState headSt = level.getBlockState(forwardHead);
		BlockState feetSt = level.getBlockState(forwardFeet);
		int dy = target.getY() - feet.getY();

		// (4) Stair UP: target is at least 2 blocks above us.
		//
		// To climb a 1-block step we need:
		//   - air at forwardHead (head room after the jump)            ← break headSt
		//   - air at forwardHead+1 (head room after we stand on step)  ← break aboveHead
		//   - SOLID at forwardFeet level (the step itself)             ← keep it!
		//
		// Bottom line: break headSt and above-head; do NOT break forwardFeet, then
		// signal "blocked ahead" so the walker jumps. The walker handles the jump
		// in walkTowardTarget via isBlockedAhead().
		if (cfg.autoMineTunnel && dy >= 2) {
			BlockPos aboveHead = forwardHead.above();
			BlockState aboveHeadSt = level.getBlockState(aboveHead);
			// Clear over-head first so the jump won't bonk our head.
			if (isObstacle(aboveHeadSt, level, aboveHead) && canMine(aboveHeadSt, level, aboveHead)) {
				pendingBfsWalkDir = null;
				return aboveHead;
			}
			// Then forward-head (the head position after the jump).
			if (isObstacle(headSt, level, forwardHead) && canMine(headSt, level, forwardHead)) {
				pendingBfsWalkDir = null;
				return forwardHead;
			}
			// Both head columns clear. If forwardFeet is solid, walker will jump up.
			// If forwardFeet is air, there's no step — fall through to the regular
			// tunnel step (handles dig-forward at feet level so we can at least keep
			// moving horizontally toward the column under the target, where the
			// "directly above" branch (1.5) will take over and dig straight up).
			if (isObstacle(feetSt, level, forwardFeet)) {
				return null; // forwardFeet is solid step, both head columns clear → jump
			}
			// else fall through to (5) regular tunnel
		}

		// (5) Regular tunnel — head first so we can stand up without bonking.
		if (isObstacle(headSt, level, forwardHead) && canMine(headSt, level, forwardHead)) {
			pendingBfsWalkDir = null;
			return forwardHead;
		}
		if (isObstacle(feetSt, level, forwardFeet) && canMine(feetSt, level, forwardFeet)) {
			pendingBfsWalkDir = null;
			return forwardFeet;
		}

		// (6) Stair DOWN: target meaningfully below us and the forward 2x1 is clear → cut
		// the floor block ahead so we descend one step per cycle. Bounded by the configured
		// max descent so a runaway scan can't dig us to bedrock.
		if (cfg.autoMineTunnel && dy <= -2 && dy >= -Math.abs(cfg.autoMineMaxDescent)) {
			BlockPos belowFwd = forwardFeet.below();
			BlockState belowSt = level.getBlockState(belowFwd);
			if (isObstacle(belowSt, level, belowFwd) && canMine(belowSt, level, belowFwd)) {
				pendingBfsWalkDir = null;
				return belowFwd;
			}
		}

		// Nothing to mine in the immediate path → caller will walk forward.
		return null;
	}

	/**
	 * Tiny BFS over walkable air positions. Expands up to {@code budget} nodes;
	 * returns the first horizontal step direction to take if a node within
	 * {@code reach} of the target is found. Returns {@code null} if the target is
	 * not reachable through air within the budget.
	 *
	 * <p>"Walkable" = standing position has air at feet AND air at head AND solid
	 * (or block-y, including the target) at the floor; OR vertical step up by 1 onto
	 * a slab/stair-equivalent.
	 */
	private static Direction bfsTowardTarget(ClientLevel level, LocalPlayer player,
											  BlockPos target, int budget, float reach) {
		BlockPos start = player.blockPosition();
		double reachSq = reach * reach;

		Deque<BfsNode> queue = new ArrayDeque<>();
		Set<BlockPos> visited = new HashSet<>();
		// The start node is exempt from canStandAt() — the player is already
		// standing there. Without this, BFS would refuse to expand at all if the
		// player's current spot was flagged unsafe by canStandAt (e.g. close to
		// lava they're already adjacent to, or on a 1-wide ledge).
		queue.add(new BfsNode(start, null));
		visited.add(start);

		int expanded = 0;
		while (!queue.isEmpty() && expanded < budget) {
			BfsNode node = queue.poll();
			expanded++;
			if (withinReach(node.pos, target, reachSq) && hasLineOfSight(level, node.pos, target)) {
				return node.firstStep;
			}
			for (Direction d : HORIZONTAL) {
				BlockPos next = node.pos.relative(d);
				if (!visited.add(next)) continue;
				// Same-Y walk OK.
				if (canStandAt(level, next)) {
					Direction firstStep = node.firstStep != null ? node.firstStep : d;
					queue.add(new BfsNode(next, firstStep));
					continue;
				}
				// Step up by 1 (slab/stair-equivalent — feet replaceable, head air).
				BlockPos upNext = next.above();
				if (canStandAt(level, upNext)) {
					Direction firstStep = node.firstStep != null ? node.firstStep : d;
					queue.add(new BfsNode(upNext, firstStep));
					continue;
				}
				// Step down by 1.
				BlockPos downNext = next.below();
				if (canStandAt(level, downNext)) {
					Direction firstStep = node.firstStep != null ? node.firstStep : d;
					queue.add(new BfsNode(downNext, firstStep));
					continue;
				}
				// 1-block gap jump — feet level air, no floor, but the next-next
				// block at the same Y is a valid landing. This is the bug-3 fix:
				// previously BFS would either step DOWN into a 1-block-deep hole
				// (and the walker would get stuck at the edge because it can't
				// climb back out the same tick) or skip the route entirely. With
				// the gap-jump rule, the path leaps over the 1-wide hole instead.
				BlockPos jumpLand = node.pos.relative(d, 2);
				BlockState midFeet = level.getBlockState(next);
				BlockState midHead = level.getBlockState(next.above());
				if (isPassable(midFeet, level, next) && isPassable(midHead, level, next.above())
						&& !isLava(midFeet) && !isLava(midHead)
						&& canStandAt(level, jumpLand)) {
					visited.add(jumpLand);
					Direction firstStep = node.firstStep != null ? node.firstStep : d;
					queue.add(new BfsNode(jumpLand, firstStep));
				}
			}
		}
		return null;
	}

	private record BfsNode(BlockPos pos, Direction firstStep) {}

	/**
	 * True if a player standing at {@code feet} (block coords) would fit:
	 * feet air, head air, ground supports, and no lava in any of the 6 cardinal
	 * neighbours. The neighbour-lava check is the bug-2 fix — without it, BFS would
	 * happily snake along a 1-block-wide ridge with lava on either side and one tick
	 * of mis-stepping would drop the player in. {@link #canStandAtPermissive} skips
	 * the neighbour-lava check and is used for "we're already there, just don't
	 * step OFF" decisions.
	 */
	private static boolean canStandAt(ClientLevel level, BlockPos feet) {
		if (!canStandAtPermissive(level, feet)) return false;
		// Neighbour-lava check: reject the position if any of the 4 horizontal
		// neighbours OR the ground block itself is lava. Stops BFS from suggesting
		// "walk along the lava lake shoreline" — the autominer routinely overshoots
		// by half a block, which drowns the player.
		try {
			BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
			for (Direction d : HORIZONTAL) {
				cur.set(feet.getX() + d.getStepX(), feet.getY(), feet.getZ() + d.getStepZ());
				if (isLava(level.getBlockState(cur))) return false;
				cur.set(feet.getX() + d.getStepX(), feet.getY() - 1, feet.getZ() + d.getStepZ());
				if (isLava(level.getBlockState(cur))) return false;
			}
			cur.set(feet.getX(), feet.getY() - 1, feet.getZ());
			if (isLava(level.getBlockState(cur))) return false;
		} catch (Throwable t) {
			return false;
		}
		return true;
	}

	/**
	 * Variant of {@link #canStandAt} that does not check neighbouring lava; used
	 * when we only care whether the player physically fits, not whether the spot
	 * is "safe-enough for BFS". Also rejects positions over a deep drop — anything
	 * more than {@code safeFall+1} blocks would just kill the player.
	 */
	private static boolean canStandAtPermissive(ClientLevel level, BlockPos feet) {
		try {
			BlockState f = level.getBlockState(feet);
			BlockState h = level.getBlockState(feet.above());
			if (!isPassable(f, level, feet)) return false;
			if (!isPassable(h, level, feet.above())) return false;
			if (isLava(f) || isLava(h)) return false;
			BlockState ground = level.getBlockState(feet.below());
			if (!isObstacle(ground, level, feet.below())) {
				// No ground directly below; allow if there's solid within 2 (small
				// drop OK), otherwise reject. The previous version only checked
				// 1 block below the no-ground case, which would happily path off a
				// 3-block ledge.
				BlockState g2 = level.getBlockState(feet.below(2));
				if (!isObstacle(g2, level, feet.below(2))) return false;
				// Reject lava below directly — drop-1 onto lava is still death.
				if (isLava(g2)) return false;
			} else if (isLava(ground)) {
				return false;
			}
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	private static boolean isPassable(BlockState st, ClientLevel level, BlockPos pos) {
		if (st.isAir()) return true;
		if (st.canBeReplaced()) return true;
		try {
			return st.getCollisionShape(level, pos).isEmpty();
		} catch (Throwable t) {
			return false;
		}
	}

	private static boolean withinReach(BlockPos a, BlockPos b, double reachSq) {
		double dx = a.getX() - b.getX();
		double dy = a.getY() - b.getY();
		double dz = a.getZ() - b.getZ();
		return dx * dx + dy * dy + dz * dz <= reachSq;
	}

	/**
	 * Cheap LoS check: raycast from {@code from} center to {@code to} center; true
	 * if nothing blocks except {@code to} itself. Used to confirm the BFS node we
	 * picked can actually see the target block.
	 *
	 * <p>Raycast origin is at eye height (+1.62 above feet) — not feet-center.
	 * The previous version used +0.5 which is mid-body; a slab one block ahead at
	 * eye level would falsely block the cast even though a real player could mine
	 * the target by leaning over. Eye height gives the same answer the in-game
	 * crosshair raycast uses.
	 */
	private static boolean hasLineOfSight(ClientLevel level, BlockPos from, BlockPos to) {
		try {
			Vec3 fromV = Vec3.atCenterOf(from).add(0, 1.12, 0); // ≈ eye height (-0.5 base + 1.62 eye)
			Vec3 toV = Vec3.atCenterOf(to);
			BlockHitResult hit = level.clip(new ClipContext(fromV, toV,
					ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, (Entity) null));
			return hit == null
					|| hit.getType() == HitResult.Type.MISS
					|| hit.getBlockPos().equals(to);
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * Best horizontal direction to tunnel in. Prefers directions with open air
	 * (no new break needed) over directions that require breaking a wall. Among
	 * equally-feasible options, picks the one closest to "toward target", with
	 * a small stickiness bonus for {@link #lastWalkDir} so micro-changes in
	 * player position can't flip the chosen direction every tick. Directions
	 * that lead directly into lava / a long fall are demoted so the bot picks
	 * a safe sidestep when one exists ("обходной путь").
	 */
	private static Direction bestForwardDir(ClientLevel level, LocalPlayer player, BlockPos target, SearchConfig cfg) {
		BlockPos feet = player.blockPosition();
		double dxT = target.getX() + 0.5 - player.getX();
		double dzT = target.getZ() + 0.5 - player.getZ();

		Direction best = cardinalToward(player, target);
		double bestScore = -Double.MAX_VALUE;
		boolean avoidHazards = cfg != null && cfg.autoMineAvoidHazards;
		int safeFall = cfg != null ? cfg.autoMineSafeFallBlocks : 3;
		for (Direction d : HORIZONTAL) {
			BlockPos fwdFeet = feet.relative(d);
			BlockPos fwdHead = fwdFeet.above();
			boolean clearFeet = isPassable(level.getBlockState(fwdFeet), level, fwdFeet);
			boolean clearHead = isPassable(level.getBlockState(fwdHead), level, fwdHead);
			double dot = d.getStepX() * dxT + d.getStepZ() * dzT;
			double score = dot;
			// Air bonus only when this direction actually makes progress toward the
			// target. Previously the +100 was unconditional, so when the bot was
			// sitting in a 1- or 2-wide tunnel perpendicular to the target it would
			// happily walk back and forth along the tunnel (both open ends were
			// "open + dot≈0 = 100") instead of committing to mining the side wall
			// toward the ore. Requiring dot > 0 means the wall toward the target
			// (small positive score) beats walking sideways (zero score, no bonus).
			if (clearFeet && clearHead && dot > 0) score += 100.0;
			// Stickiness: small bonus for the direction we picked last tick. This
			// only matters when scores are otherwise within ~5 units of each other —
			// not enough to override a real "this side is open / target is over
			// there" signal, but enough to stop direction flapping at intersections
			// where two cardinals look equally good. Only sticky on directions with
			// positive dot so we don't get pinned overshooting past the target.
			if (d == lastWalkDir && dot > 0) score += 5.0;
			// Hazard demotion. A direction that walks straight into lava / off a
			// big drop is much worse than even "have to break a wall here" — we
			// want the bot to prefer punching through a side wall over committing
			// suicide. The penalty is larger than the air-bonus so a clear-air
			// hazardous direction still loses to a wall-blocked safe direction.
			if (avoidHazards && isCardinalDangerous(level, player, d, safeFall)) {
				score -= 300.0;
			}
			if (score > bestScore) {
				bestScore = score;
				best = d;
			}
		}
		lastWalkDir = best;
		return best;
	}

	/**
	 * Direction-flavoured hazard probe: tests whether stepping one block in
	 * direction {@code d} from the player's current block would land in lava
	 * or off a fall bigger than {@code safeFall}.
	 *
	 * <p>Uses {@code player.blockPosition().relative(d)} (block-aligned) rather
	 * than a float lookahead from {@code player.getX/Z()}. The float version
	 * was inconsistent: depending on the player's sub-block offset along the
	 * step axis, a 0.9-block lookahead could sample either the CURRENT block
	 * (safe — we're standing on it) or the block AHEAD (potentially dangerous).
	 * That bounced the probe's answer as the player walked along the axis,
	 * which interacted badly with the blacklist logic and made the autominer
	 * flip between targets. Block-aligned matches what BFS uses
	 * ({@link #canStandAt} / {@link #canStandAtPermissive}) so the two stay in
	 * agreement, eliminating the "BFS says safe / probe says danger" loop.
	 */
	private static boolean isCardinalDangerous(ClientLevel level, LocalPlayer player,
											   Direction d, int safeFall) {
		try {
			BlockPos feetAhead = player.blockPosition().relative(d);
			BlockPos headAhead = feetAhead.above();
			if (isLava(level.getBlockState(feetAhead))) return true;
			if (isLava(level.getBlockState(headAhead))) return true;
			BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(
					feetAhead.getX(), feetAhead.getY() - 1, feetAhead.getZ());
			int floorYAhead = Integer.MIN_VALUE;
			for (int n = 0; n <= safeFall + 1; n++) {
				BlockState s = level.getBlockState(cursor);
				if (isLava(s)) return true;
				if (!s.isAir() && !s.getCollisionShape(level, cursor).isEmpty()) {
					floorYAhead = cursor.getY();
					break;
				}
				cursor.move(0, -1, 0);
			}
			if (floorYAhead == Integer.MIN_VALUE) return true; // nothing solid within safeFall+1
			int drop = feetAhead.getY() - floorYAhead - 1;
			return drop > safeFall;
		} catch (Throwable t) {
			return true; // pessimistic when block lookup fails
		}
	}

	/** True if a block state is something we'd want to break before stepping into it
	 *  (solid collision, not air/replaceable/fluid-only). Passes level+pos so
	 *  position-aware shapes (fences/stairs/iron-bar connections) don't NPE. */
	private static boolean isObstacle(BlockState st, ClientLevel level, BlockPos pos) {
		if (st.isAir()) return false;
		if (st.canBeReplaced()) return false; // tall grass etc. — walk through it
		try {
			if (!st.getCollisionShape(level, pos).isEmpty()) return true;
		} catch (Throwable t) {
			// Some shapes still NPE despite level+pos in edge cases — fall through.
		}
		return st.isSolid();
	}

	/** True if the player can actually break this block (not bedrock / barrier / etc.). */
	private static boolean canMine(BlockState st, ClientLevel level, BlockPos pos) {
		float hardness = st.getDestroySpeed(level, pos);
		return hardness >= 0.0f; // -1.0 = unbreakable
	}

	/** Cardinal direction (N/S/E/W) whose vector best matches the horizontal vector from
	 *  player to target. Used as a fallback when {@link #bestForwardDir} can't make a choice. */
	private static Direction cardinalToward(LocalPlayer player, BlockPos target) {
		double dx = target.getX() + 0.5 - player.getX();
		double dz = target.getZ() + 0.5 - player.getZ();
		if (Math.abs(dx) >= Math.abs(dz)) {
			return dx >= 0 ? Direction.EAST : Direction.WEST;
		}
		return dz >= 0 ? Direction.SOUTH : Direction.NORTH;
	}

	/** Cardinal-aligned yaw for the given direction (degrees, MC convention:
	 *  0=S, 90=W, ±180=N, -90=E). */
	private static float cardinalYaw(Direction d) {
		return switch (d) {
			case SOUTH -> 0f;
			case WEST -> 90f;
			case NORTH -> 180f;
			case EAST -> -90f;
			default -> 0f;
		};
	}

	/* ===== movement ===== */

	/** Rotate to face the cardinal direction, walk forward (jump if blocked by a slab
	 *  / step). Refuses to walk into lava or off cliffs taller than safeFallBlocks. */
	private static void walkTowardTarget(LocalPlayer player, ClientLevel level,
										  BlockPos target, MultiPlayerGameMode gm, SearchConfig cfg) {
		// Target directly above (same XZ column): there's nothing to walk toward.
		// computeMiningStep already tried digging up; if it failed (no obstacle in
		// reach above), the target is on a floating block and we can't reach it
		// without pillaring. Standing still here prevents the bot from oscillating
		// NORTH/SOUTH around the column — the stuck-budget will eventually
		// blacklist the unreachable target and selectTarget picks the next one.
		BlockPos curBlockTop = player.blockPosition();
		if (target.getX() == curBlockTop.getX() && target.getZ() == curBlockTop.getZ()
				&& target.getY() > curBlockTop.getY() + 1) {
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			pendingInput = Input.EMPTY;
			return;
		}

		// Gap-jump lock: while a recent gap commit is still in flight, force the
		// walker to keep moving the SAME direction it committed to. Without this
		// the player's blockPosition() can briefly resolve to the wrong side of the
		// gap mid-jump, BFS recomputes "go back", cardinal flips, and the bot
		// visually walks back-and-forth at the edge of the hole. Locking the
		// cardinal for GAP_JUMP_LOCK_TICKS gives the jump arc time to complete.
		boolean gapLocked = gapJumpLockedDir != null && tickCounter < gapJumpLockedUntilTick;
		if (gapJumpLockedDir != null && tickCounter >= gapJumpLockedUntilTick) {
			gapJumpLockedDir = null;
		}

		// Per-block direction commit. Once we picked a cardinal, hold onto it
		// until the player crosses into the next block. Without this BFS
		// recomputes every tick and on diagonal targets equally-short paths
		// alternate first-step → the bot visibly wobbles for ~1 second before
		// settling. Committing per-block lets the bot complete one cardinal
		// step before reconsidering. The gap-jump lock takes precedence (it
		// covers the in-air arc, not just one block) and bestForwardDir's
		// hazard penalty still applies when we re-plan after a step.
		BlockPos curBlock = player.blockPosition();
		boolean stepCommitValid = stepCommitDir != null
				&& stepCommitStartBlock != null
				&& stepCommitStartBlock.equals(curBlock);

		Direction cardinal;
		if (gapLocked) {
			cardinal = gapJumpLockedDir;
		} else if (stepCommitValid) {
			cardinal = stepCommitDir;
		} else if (pendingBfsWalkDir != null) {
			// If BFS just found an air route to the target, follow ITS first step —
			// not "toward target as the crow flies". A path that bends around a
			// wall makes the walker walk straight into the wall and either stall
			// there or start punching through it ("digging random unnecessary
			// blocks at the corner").
			cardinal = pendingBfsWalkDir;
		} else {
			cardinal = bestForwardDir(level, player, target, cfg);
		}

		// Refresh the commit snapshot whenever we actually re-planned (commit was
		// invalid this tick — either we just crossed a boundary, just started,
		// or some other reset cleared the commit fields).
		if (!stepCommitValid) {
			stepCommitDir = cardinal;
			stepCommitStartBlock = curBlock;
		}
		lastWalkDir = cardinal;
		float wantYaw = cardinalYaw(cardinal);
		applyHumanRotation(player, wantYaw, 0f, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		boolean canWalk = Math.abs(yawErr) <= WALK_AIM_DEG;
		// Important: the "ahead" checks below sample blocks using the CHOSEN
		// cardinal, not the player's current yaw. During the multi-tick yaw
		// rotation toward `cardinal`, player.getYRot() lags behind, and using it
		// to compute the look-ahead position resolves to a block diagonal from
		// where we actually intend to step. That mismatch was the original source
		// of the "glitches at a 1-block hole / false-positive hazard" complaints —
		// even when bestForwardDir picked a safe cardinal, the yaw-based hazard
		// probe still saw the OLD direction's hazard and blacklisted the target.
		boolean blocked = canWalk && isBlockedAheadCardinal(level, player, cardinal);
		// Head-level obstacle in front (1-block-hole-in-wall scenario): the feet
		// space might be open, but a solid block at head level means walking
		// forward just bonks the player into the wall and stalls forever. Treat
		// it as "stop walking this tick" so the next tick's computeMiningStep
		// observes the head obstacle and breaks it. Also invalidate the BFS
		// cache so we don't get pinned to a stale "go forward" decision.
		boolean headBlocked = canWalk && isHeadBlockedAheadCardinal(level, player, cardinal);
		if (headBlocked) {
			bfsCacheDir = null;
			bfsCachePlayerPos = null;
			bfsCacheTarget = null;
		}
		// 1-block gap detection: if there's a hole in the floor directly ahead but
		// a landing spot one block further, jump over it. Bug-3 fix at the walker
		// level — even when BFS isn't driving (no path computed yet), the manual
		// walker now clears a 1-wide hole instead of stalling at the edge.
		boolean grounded = isGrounded(player);
		boolean gapAhead = canWalk && grounded && hasGapAhead(level, player, cardinal);
		// Committing to a new gap jump → snapshot the direction so the next
		// GAP_JUMP_LOCK_TICKS ticks are immune to mid-air cardinal flips.
		if (gapAhead) {
			gapJumpLockedDir = cardinal;
			gapJumpLockedUntilTick = tickCounter + GAP_JUMP_LOCK_TICKS;
		}

		// Hazard probe is against the CHOSEN cardinal, not the player's current
		// yaw — same reason as the blocked/headBlocked checks above. Crucially:
		//   1) When BFS approved the path, SKIP the hazard probe. BFS already
		//      vetted reachable nodes via canStandAt() which rejects spots with
		//      neighbour lava or deep drops. Running a second, looser, float-
		//      lookahead probe was the source of "BFS says safe / probe says
		//      danger" disagreement that blacklisted otherwise-fine ores.
		//   2) When dangerous and BFS is NOT driving, we DON'T blacklist the
		//      target — that caused target oscillation ("ходит туда сюда").
		//      Instead we just sneak in place this tick. If we're truly stuck,
		//      updateActiveTargetBookkeeping's stuck-budget will blacklist the
		//      target after ~stuckBudget ticks of no progress and selectTarget
		//      will pick something else then.
		boolean bfsDriven = pendingBfsWalkDir != null;
		boolean dangerous = !bfsDriven && cfg.autoMineAvoidHazards && canWalk
				&& isCardinalDangerous(level, player, cardinal, cfg.autoMineSafeFallBlocks);
		// If we have a gap to jump and the "danger" we detected is just that 1-block
		// hole (landing is fine), don't bail out — let the jump fire. Without this
		// override, isCardinalDangerous flagged the hole and we entered HAZARD state.
		// Same logic if we're mid-gap-jump-lock: trust the prior gap-detection
		// decision so a mid-air reading doesn't yank us back.
		if (gapAhead || gapLocked) dangerous = false;
		if (dangerous) {
			if (hazardChatCooldown == 0) {
				player.displayClientMessage(
						Component.literal("[AutoMiner] Hazard ahead — pausing"),
						true);
				hazardChatCooldown = NO_PICK_CHAT_COOLDOWN_TICKS;
			}
			pendingInput = new Input(
					false, false, false, false,
					false,
					/* shift */ true,
					false);
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			state = State.HAZARD;
			return;
		}

		// Sprint when canWalk & target is far horizontally (>= 4 blocks) to reach the
		// ore quicker; otherwise plain walk so we don't overshoot into a wall we just
		// punched through. The speed preset can force sprint at the high end (4) or
		// suppress sprint entirely at the low end (0).
		//
		// Exception: a 1-block gap requires sprint+jump for reliable clearance —
		// a plain walking jump barely reaches the far edge and the player often
		// slips back into the hole. So when gapAhead is true (or we're inside the
		// post-commit lock window) force sprint regardless of preset.
		boolean sprint = canWalk && (shouldSprint(player, target) || forceSprintBySpeedPreset(cfg))
				&& !suppressSprintBySpeedPreset(cfg);
		if (gapAhead || gapLocked) sprint = canWalk;
		// Only fire the jump key when actually on the ground — otherwise we either
		// waste the press (vanilla ignores jump while airborne) or, worse, queue
		// it for the next ground tick and end up double-jumping right after
		// landing, which looks like the bot is "hopping in place".
		// Jumping into a head-blocked square is hopeless: we'd just bonk our head
		// repeatedly. So we suppress jump (and forward) when headBlocked and let
		// the mining step on the next tick clear the obstacle.
		boolean wantJump = ((blocked && !headBlocked) && grounded) || gapAhead;
		boolean wantForward = canWalk && !headBlocked;
		if (!wantForward) sprint = false;
		pendingInput = new Input(
				/* forward */ wantForward,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ wantJump,
				/* shift */ false,
				/* sprint */ sprint);

		if (miningTarget != null) {
			gm.stopDestroyBlock();
			miningTarget = null;
		}
	}

	/** Safe wrapper around {@code player.onGround()}; defensive against unexpected
	 *  state lookups in case the player reference is in a weird transition state. */
	private static boolean isGrounded(LocalPlayer player) {
		try {
			return player.onGround();
		} catch (Throwable t) {
			return true; // pessimistic: treat as on-ground so jump still fires
		}
	}

	/** Worth sprinting if the (horizontal) distance to the target is at least 4 blocks. */
	private static boolean shouldSprint(LocalPlayer player, BlockPos target) {
		double dx = target.getX() + 0.5 - player.getX();
		double dz = target.getZ() + 0.5 - player.getZ();
		return (dx * dx + dz * dz) >= 16.0;
	}

	/**
	 * True if there's a 1-block hole directly ahead but a valid landing spot one
	 * block further in the same cardinal. Used by {@link #walkTowardTarget} to
	 * fire a jump when the player would otherwise stall at the edge of a 1-wide
	 * hole that they could trivially leap.
	 */
	private static boolean hasGapAhead(ClientLevel level, LocalPlayer player, Direction cardinal) {
		try {
			BlockPos feet = player.blockPosition();
			BlockPos next = feet.relative(cardinal);
			BlockPos land = feet.relative(cardinal, 2);
			BlockState nextFeet = level.getBlockState(next);
			BlockState nextHead = level.getBlockState(next.above());
			BlockState nextFloor = level.getBlockState(next.below());
			// "Hole" = feet-level passable AND head-level passable AND no floor
			// directly below feet ahead. Landing must be a real walkable position
			// at the same Y as the player.
			if (!isPassable(nextFeet, level, next)) return false;
			if (!isPassable(nextHead, level, next.above())) return false;
			if (isLava(nextFeet) || isLava(nextHead) || isLava(nextFloor)) return false;
			if (isObstacle(nextFloor, level, next.below())) return false; // not a hole, it's flat
			BlockState landFeet = level.getBlockState(land);
			BlockState landHead = level.getBlockState(land.above());
			BlockState landFloor = level.getBlockState(land.below());
			if (!isPassable(landFeet, level, land)) return false;
			if (!isPassable(landHead, level, land.above())) return false;
			if (isLava(landFeet) || isLava(landHead) || isLava(landFloor)) return false;
			return isObstacle(landFloor, level, land.below());
		} catch (Throwable t) {
			return false;
		}
	}

	/* ===== speed presets ===== */

	/**
	 * Map {@link SearchConfig#autoMineSpeedPreset} (0..4) to a yaw-speed multiplier
	 * that overrides the configured {@code autoMineYawSpeed}. Used by
	 * {@link #applyHumanRotation} so the camera rotates slower at preset 0 and
	 * markedly faster at preset 4 without the user having to fiddle with the
	 * fine-tuning slider.
	 */
	private static float speedPresetYaw(SearchConfig cfg) {
		int p = clamp01234(cfg.autoMineSpeedPreset);
		float base = Math.max(0.5f, cfg.autoMineYawSpeed);
		return switch (p) {
			case 0 -> base * 0.35f;   // very slow camera
			case 1 -> base * 0.65f;
			case 2 -> base;            // normal
			case 3 -> base * 1.6f;
			case 4 -> base * 2.6f;     // very fast
			default -> base;
		};
	}

	/** True if the speed preset is high enough that we want to sprint even at short distance. */
	private static boolean forceSprintBySpeedPreset(SearchConfig cfg) {
		return clamp01234(cfg.autoMineSpeedPreset) >= 4;
	}

	/** True if the speed preset is so low we don't want to sprint at all. */
	private static boolean suppressSprintBySpeedPreset(SearchConfig cfg) {
		return clamp01234(cfg.autoMineSpeedPreset) <= 0;
	}

	/**
	 * Map the speed preset to a swing period — at preset 4 we swing every tick
	 * (looks more frantic), at preset 0 only every 12 ticks. Used by
	 * {@link #swingIfDue}.
	 */
	private static int speedPresetSwingPeriod(SearchConfig cfg) {
		int p = clamp01234(cfg.autoMineSpeedPreset);
		return switch (p) {
			case 0 -> 12;
			case 1 -> 8;
			case 2 -> SWING_PERIOD_TICKS; // 6 — vanilla feel
			case 3 -> 3;
			case 4 -> 1;
			default -> SWING_PERIOD_TICKS;
		};
	}

	private static int clamp01234(int v) {
		if (v < 0) return 0;
		if (v > 4) return 4;
		return v;
	}

	/** Aim at the given block and call continueDestroyBlock until it breaks. */
	private static void mineBlock(LocalPlayer player, ClientLevel level,
								  MultiPlayerGameMode gm, BlockPos pos, SearchConfig cfg) {
		Vec3 eye = player.getEyePosition();
		Vec3 blockCenter = Vec3.atCenterOf(pos);
		Direction face = pickFace(level, pos, eye);

		// When the target is (nearly) directly above or below us, the horizontal
		// vector eye→center collapses to ~0 and yawTo returns a wildly fluctuating
		// angle each tick — the bot then spins yaw forever and never satisfies
		// the AIM_OK_DEG gate ("крутится в стороны, не может собрать блок"). When
		// looking straight up/down yaw is irrelevant for mining, so we just
		// freeze it to the current player yaw and only rotate pitch.
		double horizDx = blockCenter.x - eye.x;
		double horizDz = blockCenter.z - eye.z;
		boolean nearlyVertical = (horizDx * horizDx + horizDz * horizDz) < 0.16; // <0.4 blocks horiz
		float wantYaw = nearlyVertical ? player.getYRot() : yawTo(eye, blockCenter);
		float wantPitch = pitchTo(eye, blockCenter);
		applyHumanRotation(player, wantYaw, wantPitch, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		float pitchErr = wantPitch - player.getXRot();
		double distSq = eye.distanceToSqr(blockCenter);
		double reach = cfg.autoMineReach;
		boolean inReach = distSq <= reach * reach;

		if (!inReach) {
			// Block we want to mine is past our reach — close distance while continuing
			// to face it (no cardinal snap here, we're aiming directly at the block).
			boolean canWalk = Math.abs(yawErr) <= WALK_AIM_DEG;
			boolean grounded = isGrounded(player);
			boolean blocked = canWalk && isBlockedAhead(level, player);
			boolean headBlocked = canWalk && isHeadBlockedAhead(level, player);
			boolean dangerous = cfg.autoMineAvoidHazards && canWalk
					&& isStepDangerous(level, player, cfg.autoMineSafeFallBlocks);
			if (dangerous) {
				if (hazardChatCooldown == 0) {
					player.displayClientMessage(
							Component.literal("[AutoMiner] Path blocked by lava / fall"),
							true);
					hazardChatCooldown = NO_PICK_CHAT_COOLDOWN_TICKS;
				}
				pendingInput = new Input(false, false, false, false,
						false, /* shift */ true, false);
				if (miningTarget != null) {
					gm.stopDestroyBlock();
					miningTarget = null;
				}
				state = State.HAZARD;
				return;
			}
			// Same head-block / grounded-jump gating as walkTowardTarget — without
			// these the "approach an out-of-reach mining target" path would queue
			// jumps mid-air and walk into walls that the head doesn't fit through.
			boolean wantForward = canWalk && !headBlocked;
			boolean wantJump = (blocked && !headBlocked) && grounded;
			boolean sprint = wantForward && shouldSprint(player, pos);
			pendingInput = new Input(wantForward, false, false, false,
					wantJump, false, sprint);
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			state = State.WALKING;
			return;
		}

		// In reach — stand still and rotate/mine.
		pendingInput = Input.EMPTY;

		if (Math.abs(yawErr) > AIM_OK_DEG || Math.abs(pitchErr) > AIM_OK_DEG) {
			// Still rotating to face the block — don't start swinging yet.
			state = State.MINING;
			return;
		}

		BlockState live = level.getBlockState(pos);
		if (live.isAir()) {
			// Block already broken (probably by us last tick). Release and re-pick next tick.
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
				miningStuckTracked = null;
			}
			// If the freshly-air block IS the active ore target, drop it immediately
			// so selectTarget picks a new one on the next tick instead of looping for
			// up to 10 ticks while the isStillSelected cache catches up. Without this
			// the autominer visibly idles for ~0.5s after every successful break.
			if (activeOreTarget != null && activeOreTarget.equals(pos)) {
				clearActiveTarget();
			}
			// Open the pickup window: for the next PICKUP_WINDOW_TICKS the autominer
			// will detour to any drop within autoMinePickupRadius before selecting a
			// new ore. Lets the player actually collect what they just dug.
			if (cfg.autoMinePickupItems) {
				pickupUntilTick = tickCounter + PICKUP_WINDOW_TICKS;
				// Fresh window — reset the no-progress watchdog so the very first
				// distance reading on the new drop becomes the baseline.
				pickupBestDistSq = Double.MAX_VALUE;
				pickupBestDistTick = tickCounter;
			}
			if (cfg.autoMineHumanize) {
				pauseTicksRemaining = RNG.nextInt(HUMANIZE_PAUSE_MAX_TICKS + 1);
			}
			state = State.IDLE;
			return;
		}

		// Per-block tool: pick the right tool class for the specific block (pickaxe
		// for ores, axe for wood, shovel for dirt, etc.). When the player hasn't
		// enabled the per-block mode this no-ops; when the right tool isn't found
		// we fall back to whatever pickaxe is available, then bare hands.
		if (cfg.autoMineAutoSwapPick) {
			trySwapToToolFor(player, live, cfg);
		}

		if (miningTarget == null || !miningTarget.equals(pos)) {
			gm.startDestroyBlock(pos, face);
			miningTarget = pos;
			miningFace = face;
			// Reset the mining-stuck timer whenever we switch blocks.
			miningStuckTracked = pos.immutable();
			miningStartTick = tickCounter;
			swingIfDue(player, cfg, true);
		} else {
			gm.continueDestroyBlock(pos, face);
			swingIfDue(player, cfg, false);
		}
		state = State.MINING;
	}

	/**
	 * Swing the main hand for the pickaxe animation. Vanilla's
	 * {@code Minecraft.continueAttack} does the same after every
	 * {@code continueDestroyBlock} call; we replicate that here, throttled to once
	 * every {@link #SWING_PERIOD_TICKS} so we don't oversend Animation packets to
	 * the server. {@code force=true} on first hit so the animation kicks off
	 * immediately.
	 */
	private static void swingIfDue(LocalPlayer player, SearchConfig cfg, boolean force) {
		if (!cfg.autoMineSwingAnimation) return;
		int period = Math.max(1, speedPresetSwingPeriod(cfg));
		if (!force && tickCounter - lastSwingTick < period) return;
		try {
			player.swing(InteractionHand.MAIN_HAND);
			lastSwingTick = tickCounter;
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("swing failed", t);
		}
	}

	/** Restore neutral input + drop any in-progress break. Called on shutdown / idle. */
	private static void releaseControl(LocalPlayer player, MultiPlayerGameMode gm) {
		// Null override = mixin no-ops, so vanilla keyPresses (= real WASD) wins.
		pendingInput = null;
		if (gm != null && miningTarget != null) {
			gm.stopDestroyBlock();
		}
		miningTarget = null;
		// Pick-up window only makes sense while the autominer is actively mining.
		// If we surrendered control (screen opened, player died, toggled off) we
		// shouldn't quietly come back into "PICKUP" state on the next eligible
		// tick — let the next break re-arm it explicitly.
		pickupUntilTick = 0;
		gapJumpLockedDir = null;
		gapJumpLockedUntilTick = 0;
		pendingBfsWalkDir = null;
		stepCommitDir = null;
		stepCommitStartBlock = null;
	}

	/* ===== combat ===== */

	/**
	 * Locate the closest hostile mob that's a real threat to the player. We consider
	 * "hostile" = instance of {@link Enemy}, and "threat" = either within close
	 * proximity OR explicitly targeting the player via {@link Mob#getTarget()}.
	 * Returns {@code null} if no threats found within {@code maxRange}.
	 */
	/**
	 * Find the closest dropped {@link ItemEntity} within {@code maxRange} blocks of
	 * the player. Skips items that are no longer alive (despawned / picked up). Used
	 * by the auto-pickup detour so we can walk over to the drops the autominer just
	 * produced. {@code null} = nothing worth detouring for.
	 */
	private static ItemEntity findNearestDrop(ClientLevel level, LocalPlayer player, float maxRange) {
		double maxSq = maxRange * maxRange;
		ItemEntity best = null;
		double bestSq = Double.MAX_VALUE;
		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof ItemEntity it) || !it.isAlive()) continue;
			double dSq = it.distanceToSqr(player);
			if (dSq > maxSq) continue;
			if (dSq < bestSq) {
				bestSq = dSq;
				best = it;
			}
		}
		return best;
	}

	/**
	 * When {@link #walkTowardEntity} reports the drop is unreachable, check whether
	 * a single mineable head-level block is in the way (the typical "1-tall pocket"
	 * scenario: bot mined a wall block at floor level, the ore dropped into the
	 * hole, but the block ABOVE the hole is still solid so the bot can't step in).
	 * If so, return that head block so the caller can mine it and open a 2-tall
	 * passage. Returns {@code null} when there's nothing helpful to dig (drop in
	 * same column, no head obstacle, hazard ahead, or the obstacle is unbreakable).
	 *
	 * <p>Mines only the head block, never the feet block — digging the feet block
	 * could create deeper holes that strand the bot below the floor.
	 */
	private static BlockPos pickupHeadObstacle(LocalPlayer player, ClientLevel level,
											   Entity drop, SearchConfig cfg) {
		double dx = drop.getX() - player.getX();
		double dz = drop.getZ() - player.getZ();
		// Drop is in our XZ column — nothing horizontal to mine. Vanilla pickup
		// (~1.5 block radius) handles the same-column case automatically.
		if (Math.abs(dx) < 0.6 && Math.abs(dz) < 0.6) return null;
		Direction cardinal;
		if (Math.abs(dx) > Math.abs(dz)) {
			cardinal = dx > 0 ? Direction.EAST : Direction.WEST;
		} else {
			cardinal = dz > 0 ? Direction.SOUTH : Direction.NORTH;
		}
		// Don't break a block on the edge of lava etc. — the bot would step into
		// the hazard the moment the path opens up.
		if (cfg.autoMineAvoidHazards
				&& isCardinalDangerous(level, player, cardinal, cfg.autoMineSafeFallBlocks)) {
			return null;
		}
		BlockPos fwdHead = player.blockPosition().relative(cardinal).above();
		BlockState headSt = level.getBlockState(fwdHead);
		if (isObstacle(headSt, level, fwdHead) && canMine(headSt, level, fwdHead)) {
			return fwdHead;
		}
		return null;
	}

	/**
	 * Walk toward a non-block entity (currently used for dropped items). Picks the
	 * cardinal closest to the entity, rotates toward it, presses forward. Refuses
	 * to step into lava / off cliffs the same way {@link #walkTowardTarget} does.
	 * Doesn't touch mining state — the caller must already have stopped any in-
	 * progress break.
	 *
	 * <p>Returns {@code false} when the drop is unreachable from the current
	 * position (hazard ahead or head blocked) so the caller can abort the pickup
	 * window instead of indefinitely sneaking at the edge of a hazard.
	 */
	private static boolean walkTowardEntity(LocalPlayer player, ClientLevel level,
										   Entity drop, SearchConfig cfg) {
		double dx = drop.getX() - player.getX();
		double dz = drop.getZ() - player.getZ();
		Direction cardinal;
		if (Math.abs(dx) > Math.abs(dz)) {
			cardinal = dx > 0 ? Direction.EAST : Direction.WEST;
		} else {
			cardinal = dz > 0 ? Direction.SOUTH : Direction.NORTH;
		}
		float wantYaw = cardinalYaw(cardinal);
		float wantPitch = pitchTo(player.getEyePosition(), drop.position());
		applyHumanRotation(player, wantYaw, wantPitch, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		boolean facing = Math.abs(yawErr) <= WALK_AIM_DEG;
		// Cardinal-aware hazard / blocked probes, same reasoning as walkTowardTarget.
		boolean dangerous = cfg.autoMineAvoidHazards && facing
				&& isCardinalDangerous(level, player, cardinal, cfg.autoMineSafeFallBlocks);
		boolean blockedFwd = facing && isBlockedAheadCardinal(level, player, cardinal);
		boolean headBlocked = facing && isHeadBlockedAheadCardinal(level, player, cardinal);
		boolean grounded = isGrounded(player);

		boolean wantForward = facing && !dangerous && !headBlocked;
		boolean wantJump = wantForward && blockedFwd && grounded;
		pendingInput = new Input(
				/* forward */ wantForward,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ wantJump,
				/* shift */ dangerous,
				/* sprint */ false);

		// Return false → tell the caller this drop is not reachable from here, so
		// the pickup window gets cancelled and the autominer resumes selecting a
		// new ore target instead of looping forever next to an unreachable drop.
		return !dangerous && !headBlocked;
	}

	private static LivingEntity findThreateningMob(ClientLevel level, LocalPlayer player, float maxRange) {
		double maxSq = maxRange * maxRange;
		LivingEntity best = null;
		double bestSq = Double.MAX_VALUE;
		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof LivingEntity le) || !le.isAlive()) continue;
			if (!(le instanceof Enemy)) continue;
			double dSq = le.distanceToSqr(player);
			if (dSq > maxSq) continue;
			boolean targetingUs = (le instanceof Mob m) && m.getTarget() == player;
			// Within 4 blocks any hostile is a threat regardless of getTarget()
			// (creepers, mob spawners, server-throttled AI all skip the target field
			// but they will damage us if we stand here).
			boolean closeEnough = dSq <= 16.0;
			if (!targetingUs && !closeEnough) continue;
			if (dSq < bestSq) {
				bestSq = dSq;
				best = le;
			}
		}
		return best;
	}

	/**
	 * Combat tick: ensure we have a sword equipped, smoothly rotate toward the mob,
	 * and swing on the regular attack cooldown when in melee reach. Mirrors
	 * vanilla left-click semantics so it behaves like a player would.
	 */
	private static void handleCombat(Minecraft mc, LocalPlayer player, ClientLevel level,
									 MultiPlayerGameMode gm, SearchConfig cfg) {
		LivingEntity mob = combatTarget;
		if (mob == null || !mob.isAlive()) {
			combatTarget = null;
			return;
		}

		// If we were mid-mining, stop — the breaking progress dies the moment we
		// look away anyway, and we don't want server-side break events firing while
		// the player is supposedly swinging at a mob.
		if (miningTarget != null) {
			gm.stopDestroyBlock();
			miningTarget = null;
		}

		// Swap to best sword (if any). We don't bail out if there's no sword —
		// fists are still useful, just slower.
		trySwapToSword(player);

		Vec3 eye = player.getEyePosition();
		Vec3 mobAim = mob.getEyePosition();
		float wantYaw = yawTo(eye, mobAim);
		float wantPitch = pitchTo(eye, mobAim);
		applyHumanRotation(player, wantYaw, wantPitch, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		float pitchErr = wantPitch - player.getXRot();
		double dSq = mob.distanceToSqr(player);
		boolean inMelee = dSq <= MELEE_REACH * MELEE_REACH;

		// Approach with forward impulse if out of reach — but DON'T run into lava
		// or off a cliff chasing the mob. The hazard probe uses the player's
		// current yaw because we're aimed directly at the mob (no cardinal snap).
		boolean facing = Math.abs(yawErr) <= WALK_AIM_DEG;
		boolean combatHazard = cfg.autoMineAvoidHazards && facing
				&& isStepDangerous(level, player, cfg.autoMineSafeFallBlocks);
		boolean wantApproach = !inMelee && facing && !combatHazard;
		pendingInput = new Input(
				/* forward */ wantApproach,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ false,
				/* shift */ combatHazard,
				/* sprint */ false);

		state = State.COMBAT;

		if (!inMelee) return;
		if (Math.abs(yawErr) > AIM_OK_DEG || Math.abs(pitchErr) > AIM_OK_DEG) return;

		// Attack cooldown: only swing when the cooldown bar is full — wasting it
		// halves damage and also looks like a hack-client to most anti-cheats.
		if (player.getAttackStrengthScale(0f) < ATTACK_COOLDOWN_THRESHOLD) return;

		gm.attack(player, mob);
		player.swing(InteractionHand.MAIN_HAND);
		player.resetAttackStrengthTicker();
	}

	/** Switch to the best sword in the hotbar, if any. Returns true if a sword is now selected. */
	private static boolean trySwapToSword(LocalPlayer player) {
		Inventory inv = player.getInventory();
		int currentSlot = inv.getSelectedSlot();
		ItemStack held = inv.getItem(currentSlot);
		if (held != null && !held.isEmpty() && held.is(ItemTags.SWORDS)) return true;

		int bestSlot = -1;
		int bestRemaining = -1;
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.getItem(i);
			if (s == null || s.isEmpty()) continue;
			if (!s.is(ItemTags.SWORDS)) continue;
			int max = s.getMaxDamage();
			int dmg = s.getDamageValue();
			int remaining = max > 0 ? (max - dmg) : Integer.MAX_VALUE;
			if (remaining > bestRemaining) {
				bestRemaining = remaining;
				bestSlot = i;
			}
		}
		if (bestSlot < 0) return false;
		if (bestSlot != currentSlot) selectHotbarSlot(player, bestSlot);
		return true;
	}

	/* ===== hazards ===== */

	/**
	 * True if stepping forward one block would land the player into lava or off a
	 * cliff with more than {@code safeFall} blocks of empty space below. Used to
	 * abort walking before the player commits suicide-on-rails.
	 */
	private static boolean isStepDangerous(ClientLevel level, LocalPlayer player, int safeFall) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw) * STEP_LOOKAHEAD;
		double fz = Math.cos(yaw) * STEP_LOOKAHEAD;
		double px = player.getX() + fx;
		double py = player.getY();
		double pz = player.getZ() + fz;
		try {
			BlockPos feetAhead = BlockPos.containing(px, py + 0.1, pz);
			BlockPos headAhead = BlockPos.containing(px, py + 1.1, pz);
			if (isLava(level.getBlockState(feetAhead))) return true;
			if (isLava(level.getBlockState(headAhead))) return true;
			BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(
					feetAhead.getX(), feetAhead.getY() - 1, feetAhead.getZ());
			int floorYAhead = Integer.MIN_VALUE;
			for (int d = 0; d <= safeFall + 1; d++) {
				BlockState s = level.getBlockState(cursor);
				if (isLava(s)) return true;
				if (!s.isAir() && !s.getCollisionShape(level, cursor).isEmpty()) {
					floorYAhead = cursor.getY();
					break;
				}
				cursor.move(0, -1, 0);
			}
			if (floorYAhead == Integer.MIN_VALUE) return true; // nothing solid within safeFall+1
			int drop = feetAhead.getY() - floorYAhead - 1;
			return drop > safeFall;
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isStepDangerous failed", t);
			return true;
		}
	}

	private static boolean isLava(BlockState s) {
		return !s.getFluidState().isEmpty() && s.getFluidState().is(FluidTags.LAVA);
	}

	/* ===== helpers ===== */

	/**
	 * Try to switch the selected hotbar slot to a pickaxe. Returns true on success.
	 *
	 * <p>When {@code cfg.autoMineUseFullInventory} is on, this also looks in the
	 * main inventory (slots 9..35) and swaps the best pickaxe into the currently
	 * selected hotbar slot via a regular SWAP container click — exactly what
	 * vanilla emits when the player presses a number key while hovering an
	 * inventory slot in the player inventory screen. The previous held item ends
	 * up in the source inv slot, so nothing is lost.
	 */
	private static boolean trySwapToPickaxe(LocalPlayer player) {
		return trySwapToTool(player, ItemTags.PICKAXES, ConfigManager.get().autoMineUseFullInventory);
	}

	/**
	 * Search for the best stack matching {@code tag} in the hotbar (always) and
	 * optionally in the main inventory (slots 9..35). If the best match is already
	 * in the hotbar, switch to that slot. If it's in the main inventory, swap it
	 * into the currently selected hotbar slot using a SWAP container click. Returns
	 * true when a matching stack is selected after this call.
	 */
	private static boolean trySwapToTool(LocalPlayer player, TagKey<Item> tag, boolean searchFullInventory) {
		Inventory inv = player.getInventory();
		int currentSlot = inv.getSelectedSlot();
		// Already holding a matching tool — no swap needed.
		ItemStack held = inv.getItem(currentSlot);
		if (held != null && !held.isEmpty() && held.is(tag)) return true;

		int bestSlot = -1;
		int bestRemaining = -1;
		// Hotbar first: cheaper to select than to swap.
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.getItem(i);
			if (s == null || s.isEmpty()) continue;
			if (!s.is(tag)) continue;
			int remaining = remainingDurability(s);
			if (remaining > bestRemaining) {
				bestRemaining = remaining;
				bestSlot = i;
			}
		}
		if (bestSlot >= 0) {
			if (bestSlot != currentSlot) selectHotbarSlot(player, bestSlot);
			return true;
		}
		// Hotbar miss — optionally look in the main inventory (slots 9..35).
		if (!searchFullInventory) return false;
		int bestInvSlot = -1;
		int bestInvRemaining = -1;
		for (int i = 9; i < 36; i++) {
			ItemStack s = inv.getItem(i);
			if (s == null || s.isEmpty()) continue;
			if (!s.is(tag)) continue;
			int remaining = remainingDurability(s);
			if (remaining > bestInvRemaining) {
				bestInvRemaining = remaining;
				bestInvSlot = i;
			}
		}
		if (bestInvSlot < 0) return false;
		return swapInventorySlotIntoHotbar(player, bestInvSlot, currentSlot);
	}

	/** Remaining durability for {@code s}, treating "no max damage" as +infinity. */
	private static int remainingDurability(ItemStack s) {
		int max = s.getMaxDamage();
		int dmg = s.getDamageValue();
		return max > 0 ? (max - dmg) : Integer.MAX_VALUE;
	}

	/**
	 * Swap the stack at main-inventory slot {@code invSlot} with the stack at hotbar
	 * slot {@code hotbarSlot}. Uses the same SWAP container click vanilla emits
	 * when the player presses a number key while pointing at an inventory slot in
	 * the player-inventory screen. Returns true on success, false if the click
	 * couldn't be sent (no game-mode handler / network).
	 */
	private static boolean swapInventorySlotIntoHotbar(LocalPlayer player, int invSlot, int hotbarSlot) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null || mc.gameMode == null || player.inventoryMenu == null) return false;
			mc.gameMode.handleInventoryMouseClick(
					player.inventoryMenu.containerId,
					invSlot,           // slot in inventory menu — main inv 9..35 maps 1:1
					hotbarSlot,        // button index = hotbar slot 0..8
					ClickType.SWAP,
					player);
			// The tool is now in the hotbarSlot; make sure that's the active slot.
			if (hotbarSlot != player.getInventory().getSelectedSlot()) {
				selectHotbarSlot(player, hotbarSlot);
			}
			return true;
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("inventory swap failed", t);
			return false;
		}
	}

	/**
	 * Pick the best matching tool for a given block: pickaxe for mineral/stone,
	 * axe for wood/leaves, shovel for dirt/sand/snow, shears for cobweb/leaves
	 * (when shears are present), otherwise fall back to whatever pickaxe is
	 * available. Returns true if the held item is now appropriate (or no better
	 * tool exists — we still mine bare-handed in that case rather than refuse).
	 */
	private static boolean trySwapToToolFor(LocalPlayer player, BlockState st, SearchConfig cfg) {
		boolean fullInv = cfg.autoMineUseFullInventory;
		if (!cfg.autoMinePerBlockTool) {
			return trySwapToTool(player, ItemTags.PICKAXES, fullInv);
		}
		try {
			// Shears for cobweb specifically — fastest mine, also drops the item.
			if (st.is(BlockTags.WOOL) || isCobweb(st)) {
				if (trySwapToTool(player, ItemTags.AXES, fullInv)) return true;
			}
			if (st.is(BlockTags.LEAVES)) {
				if (trySwapToTool(player, ItemTags.HOES, fullInv)) return true;
			}
			if (st.is(BlockTags.MINEABLE_WITH_AXE)) {
				if (trySwapToTool(player, ItemTags.AXES, fullInv)) return true;
			}
			if (st.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
				if (trySwapToTool(player, ItemTags.SHOVELS, fullInv)) return true;
			}
			if (st.is(BlockTags.MINEABLE_WITH_HOE)) {
				if (trySwapToTool(player, ItemTags.HOES, fullInv)) return true;
			}
		} catch (Throwable t) {
			// Tags lookup failed (resources reloading etc.) — fall back to pickaxe.
		}
		// Default: pickaxe. Covers MINEABLE_WITH_PICKAXE and anything we didn't
		// have a tag for.
		return trySwapToTool(player, ItemTags.PICKAXES, fullInv);
	}

	/** Best-effort cobweb test that does not require a specific block class import. */
	private static boolean isCobweb(BlockState st) {
		try {
			return net.minecraft.core.registries.BuiltInRegistries.BLOCK
					.getKey(st.getBlock()).toString().equals("minecraft:cobweb");
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * Switch hotbar slot AND notify the server. Bare {@code inv.setSelectedSlot()}
	 * only updates the client field — the server still thinks the player is holding
	 * the previous item, so {@code startDestroyBlock}/{@code attack} on the server
	 * side use the wrong tool (slower mining, wrong damage). Vanilla does the same
	 * pair of calls in {@code Minecraft.handleKeybinds()} when the player presses a
	 * number key.
	 */
	private static void selectHotbarSlot(LocalPlayer player, int slot) {
		Inventory inv = player.getInventory();
		inv.setSelectedSlot(slot);
		try {
			if (player.connection != null) {
				player.connection.send(new ServerboundSetCarriedItemPacket(slot));
			}
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("Failed to notify server of hotbar swap", t);
		}
	}

	/** Pick the face of the block that's most facing the eye and has air on that side. */
	private static Direction pickFace(ClientLevel level, BlockPos pos, Vec3 eye) {
		Direction best = Direction.UP;
		double bestDot = -Double.MAX_VALUE;
		double cx = pos.getX() + 0.5;
		double cy = pos.getY() + 0.5;
		double cz = pos.getZ() + 0.5;
		double dx = eye.x - cx;
		double dy = eye.y - cy;
		double dz = eye.z - cz;
		for (Direction d : DIRS) {
			BlockPos neighbor = pos.relative(d);
			try {
				BlockState ns = level.getBlockState(neighbor);
				if (!ns.isAir() && !ns.canBeReplaced()) {
					// Penalize hidden faces but keep them as fallback.
					double dot = dx * d.getStepX() + dy * d.getStepY() + dz * d.getStepZ();
					if (dot - 1.0 > bestDot) {
						bestDot = dot - 1.0;
						best = d;
					}
					continue;
				}
			} catch (Throwable t) {
				// Ignore — fallthrough to best-by-dot scoring.
			}
			double dot = dx * d.getStepX() + dy * d.getStepY() + dz * d.getStepZ();
			if (dot > bestDot) {
				bestDot = dot;
				best = d;
			}
		}
		return best;
	}

	private static float yawTo(Vec3 from, Vec3 to) {
		double dx = to.x - from.x;
		double dz = to.z - from.z;
		return (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
	}

	private static float pitchTo(Vec3 from, Vec3 to) {
		double dx = to.x - from.x;
		double dy = to.y - from.y;
		double dz = to.z - from.z;
		double horiz = Math.sqrt(dx * dx + dz * dz);
		return (float) -Math.toDegrees(Math.atan2(dy, horiz));
	}

	/** Wrap an angle delta into [-180, 180]. */
	private static float wrapDeg(float d) {
		while (d <= -180f) d += 360f;
		while (d > 180f) d -= 360f;
		return d;
	}

	/**
	 * Smooth-rotation step. Easing-out approach to the target so the final arrival
	 * doesn't snap; per-tick cap to keep the rotation rate believable. Optional
	 * jitter (humanize) is only applied while we still have meaningful error to
	 * close — once on-target, the rotation freezes, so the camera no longer shakes.
	 */
	private static void applyHumanRotation(LocalPlayer player, float wantYaw, float wantPitch, SearchConfig cfg) {
		// The speed preset (0..4) is the user-facing knob. The autoMineYawSpeed
		// number stays as a fine-tuning override but the slider in the GUI
		// effectively writes to the preset.
		float yawCap = Math.max(0.5f, speedPresetYaw(cfg));
		float pitchCap = Math.max(0.4f, yawCap * 0.7f);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		float pitchErr = wantPitch - player.getXRot();

		// On-target dead zone: don't write a new rotation every tick if we're
		// already within ~half AIM_OK_DEG; this is what kills the camera shake
		// when humanize is on AND it stabilizes the view when humanize is off.
		boolean yawSettled = Math.abs(yawErr) <= AIM_OK_DEG * 0.5f;
		boolean pitchSettled = Math.abs(pitchErr) <= AIM_OK_DEG * 0.5f;
		if (yawSettled && pitchSettled) return;

		// Ease-out: take a fraction of the error so the final approach is smooth.
		// Keep the per-tick cap as a ceiling.
		float yawStep = clamp(yawErr * 0.55f, -yawCap, yawCap);
		float pitchStep = clamp(pitchErr * 0.55f, -pitchCap, pitchCap);

		if (cfg.autoMineHumanize) {
			yawStep += (RNG.nextFloat() * 2f - 1f) * HUMANIZE_JITTER_DEG;
			pitchStep += (RNG.nextFloat() * 2f - 1f) * HUMANIZE_JITTER_DEG;
		}

		player.setYRot(player.getYRot() + yawStep);
		player.setXRot(clamp(player.getXRot() + pitchStep, -90f, 90f));
	}

	private static float clamp(float v, float lo, float hi) {
		if (v < lo) return lo;
		if (v > hi) return hi;
		return v;
	}

	/** True if the block directly in front of the player at feet level is solid (needs a jump). */
	private static boolean isBlockedAhead(ClientLevel level, LocalPlayer player) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw);
		double fz = Math.cos(yaw);
		BlockPos feet = BlockPos.containing(player.getX() + fx, player.getY() + 0.2, player.getZ() + fz);
		try {
			BlockState s = level.getBlockState(feet);
			if (s.isAir()) return false;
			return !s.getCollisionShape(level, feet).isEmpty();
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isBlockedAhead failed", t);
			return false;
		}
	}

	/**
	 * Cardinal-aware variant of {@link #isBlockedAhead}: samples the feet-level
	 * block one step in {@code cardinal} from the player's current position
	 * instead of using the player's (possibly mid-rotation) yaw. This is the
	 * authoritative probe when the walker has a known cardinal goal — using yaw
	 * during the rotation transient can sample a block diagonal from where we
	 * intend to step.
	 */
	private static boolean isBlockedAheadCardinal(ClientLevel level, LocalPlayer player, Direction cardinal) {
		BlockPos feet = BlockPos.containing(
				player.getX() + cardinal.getStepX(),
				player.getY() + 0.2,
				player.getZ() + cardinal.getStepZ());
		try {
			BlockState s = level.getBlockState(feet);
			if (s.isAir()) return false;
			return !s.getCollisionShape(level, feet).isEmpty();
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isBlockedAheadCardinal failed", t);
			return false;
		}
	}

	/**
	 * True if the block directly in front of the player at HEAD level is solid.
	 * This is the "1-block hole in a wall" detector: if the feet square is open
	 * but the head square is blocked, the player physically can't enter that
	 * tile (their 2-block-tall hitbox doesn't fit). Walking forward there just
	 * stalls them at the edge until the head obstacle is mined.
	 */
	private static boolean isHeadBlockedAhead(ClientLevel level, LocalPlayer player) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw);
		double fz = Math.cos(yaw);
		BlockPos head = BlockPos.containing(player.getX() + fx, player.getY() + 1.2, player.getZ() + fz);
		try {
			BlockState s = level.getBlockState(head);
			if (s.isAir()) return false;
			return !s.getCollisionShape(level, head).isEmpty();
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isHeadBlockedAhead failed", t);
			return false;
		}
	}

	/**
	 * Cardinal-aware variant of {@link #isHeadBlockedAhead}: samples the
	 * head-level block one step in {@code cardinal} from the player's current
	 * position. Same rationale as {@link #isBlockedAheadCardinal}.
	 */
	private static boolean isHeadBlockedAheadCardinal(ClientLevel level, LocalPlayer player, Direction cardinal) {
		BlockPos head = BlockPos.containing(
				player.getX() + cardinal.getStepX(),
				player.getY() + 1.2,
				player.getZ() + cardinal.getStepZ());
		try {
			BlockState s = level.getBlockState(head);
			if (s.isAir()) return false;
			return !s.getCollisionShape(level, head).isEmpty();
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isHeadBlockedAheadCardinal failed", t);
			return false;
		}
	}

	/** Used by other code paths (e.g. {@code SearchModClient} key handler) to flip the toggle. */
	public static void toggle() {
		SearchConfig cfg = ConfigManager.get();
		cfg.autoMine = !cfg.autoMine;
		ConfigManager.save();
		// Clear stale state when toggling off so a future re-enable starts clean.
		if (!cfg.autoMine) {
			clearActiveTarget();
			blacklist.clear();
		}
	}
}
