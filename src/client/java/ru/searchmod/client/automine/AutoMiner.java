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
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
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

import java.util.Random;

/**
 * Client-side AutoMiner for AFK ore farming.
 *
 * <h2>What it does</h2>
 * <ul>
 *   <li>Reads the nearest selected block from {@link SearchScanner} and digs a tunnel to it.</li>
 *   <li>Breaks intervening blocks (stone/dirt/etc.) so it can actually reach the ore — not
 *       just stare at it through a wall like the previous greedy implementation did.</li>
 *   <li>Cuts a 1:1 staircase down when the target is below the player.</li>
 *   <li>Yaw is snapped to the cardinal direction nearest the target (N/S/E/W) so tunnels
 *       come out as clean 1x2 straight lines instead of zig-zagging.</li>
 *   <li>Auto-swaps to the best pickaxe in the hotbar; falls back to bare hands if absent.</li>
 *   <li>Pauses mining to fight nearby hostile mobs (sword preferred), then resumes.</li>
 *   <li>Refuses to step into lava or off ledges taller than {@code autoMineSafeFallBlocks}.</li>
 * </ul>
 *
 * <h2>State machine</h2>
 * <pre>
 *   IDLE        — no target / module off
 *   MINING      — rotating toward a block and breaking it (the "block to mine" may be the
 *                 actual ore OR an intermediate stone/dirt that's in the way; the tunneling
 *                 routine in {@link #computeMiningStep} picks which one each tick)
 *   WALKING     — path forward is clear, walking in cardinal direction toward the target
 *   COMBAT      — a hostile mob entered combat range, fighting before we resume mining
 *   NO_PICK     — no pickaxe in hotbar (paused, chat warned)
 *   HAZARD      — lava / drop ahead (paused, sneaking, chat warned)
 * </pre>
 *
 * <h2>Why it was rewritten</h2>
 * <p>The previous implementation only ever drove the player toward the scanned ore
 * coordinates and called {@code gameMode.continueDestroyBlock(orePos, ...)} on the ore
 * itself — so if any stone was in the way the player would just stare at the ore and
 * stutter-sneak (because the "below me" sneak heuristic triggered) without ever clearing
 * a path. The new {@link #computeMiningStep} resolves this by raycasting toward the
 * target first; if the raycast hits a different block than the ore, that obstacle becomes
 * the mining target for this tick. When the target is out of reach entirely, a 1x2 tunnel
 * step is mined in the player's cardinal forward direction.
 *
 * <p>Movement is applied via {@link ClientInput#keyPresses} (an {@link Input} record),
 * which is exactly what the vanilla camera/keyboard handler writes to — input is restored
 * to {@link Input#EMPTY} the moment the autominer is idle so it doesn't fight WASD.
 *
 * <p>Designed for survival-mode autominer use on singleplayer / friendly servers.
 * Does not bypass anti-cheats — it's input emulation, identical in shape to any
 * autoclicker. Rotations are speed-capped to keep them human-paced and (optionally)
 * jittered for additional plausibility.
 */
public final class AutoMiner {
	/** Yaw/pitch error (deg) below which we accept aim as "on target". */
	private static final float AIM_OK_DEG = 4.0f;
	/** Yaw error (deg) below which we are willing to walk forward toward the target. */
	private static final float WALK_AIM_DEG = 30.0f;
	/** Cooldown ticks between repeated "no pickaxe" chat warnings. */
	private static final int NO_PICK_CHAT_COOLDOWN_TICKS = 20 * 6;
	/** Pause distribution before/after a block: uniform 0..N ticks (humanize on). */
	private static final int HUMANIZE_PAUSE_MAX_TICKS = 2;
	/** Per-tick micro-jitter on yaw/pitch (deg, +/-) when humanize is on. */
	private static final float HUMANIZE_JITTER_DEG = 0.3f;

	/** Min attack scale (0..1) before we'll launch a melee hit. <1 wastes the cooldown. */
	private static final float ATTACK_COOLDOWN_THRESHOLD = 0.95f;
	/** Melee reach — keep slightly under 3.0 so we don't get rejected by server-side reach check. */
	private static final double MELEE_REACH = 2.9;
	/** Cache Direction.values() once — the JDK clones the backing array on every call. */
	private static final Direction[] DIRS = Direction.values();

	/** How far ahead {@link #isStepDangerous} samples lava / drops. */
	private static final double STEP_LOOKAHEAD = 0.9;

	private static final Random RNG = new Random();

	private enum State { IDLE, MINING, WALKING, COMBAT, NO_PICK, HAZARD }

	private static State state = State.IDLE;
	private static BlockPos miningTarget = null;
	private static Direction miningFace = Direction.UP;
	private static int pauseTicksRemaining = 0;
	private static int noPickChatCooldown = 0;
	private static int hazardChatCooldown = 0;
	/** Currently-targeted hostile mob (set when in combat). Reset to null whenever combat ends. */
	private static LivingEntity combatTarget = null;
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
		SearchConfig cfg = ConfigManager.get();
		LocalPlayer player = mc.player;
		ClientLevel level = mc.level;
		MultiPlayerGameMode gm = mc.gameMode;

		// Toggling off / unavailable conditions -> stop, restore neutral input.
		if (!cfg.autoMine || player == null || level == null || gm == null
				|| mc.screen != null /* GUI open -> don't drive */) {
			releaseControl(player, gm);
			state = State.IDLE;
			pauseTicksRemaining = 0;
			return;
		}

		if (noPickChatCooldown > 0) noPickChatCooldown--;
		if (hazardChatCooldown > 0) hazardChatCooldown--;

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

		// Acquire scanner target every tick.
		ScanResult result = SearchScanner.getResult();
		ScanResult.BlockTarget nearest = (result != null && !result.blocks.isEmpty())
				? result.blocks.get(0)
				: null;
		BlockPos targetPos = nearest == null ? null : nearest.pos();

		if (targetPos == null) {
			// No target — idle. The scanner runs every ~1s so we'll re-evaluate soon.
			releaseControl(player, gm);
			state = State.IDLE;
			return;
		}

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
			// Path forward is clear — walk in the cardinal direction toward target.
			walkTowardTarget(player, level, targetPos, gm, cfg);
			state = State.WALKING;
			return;
		}

		mineBlock(player, level, gm, toMine, cfg);
	}

	/**
	 * Decide which block the player should be breaking this tick. Logic in priority order:
	 * <ol>
	 *   <li>If the ore target is in reach <em>and</em> a raycast from the eye reaches it
	 *       without hitting a different block first, mine the ore directly.</li>
	 *   <li>If the raycast hits a different (breakable) block first, mine that obstacle.</li>
	 *   <li>Otherwise the target is far away — mine the next 1x2 tunnel step (head, then
	 *       feet) in the cardinal direction toward the target.</li>
	 *   <li>If the target is more than 1 block below us, also mine the floor square in front
	 *       so we can step down — this produces a clean 1:1 staircase.</li>
	 * </ol>
	 * Returns {@code null} if there's nothing solid in the path; caller should then walk
	 * forward to close distance.
	 */
	private static BlockPos computeMiningStep(ClientLevel level, LocalPlayer player,
											  BlockPos target, SearchConfig cfg) {
		Vec3 eye = player.getEyePosition();
		Vec3 targetCenter = Vec3.atCenterOf(target);
		double distSq = eye.distanceToSqr(targetCenter);
		double reach = cfg.autoMineReach;

		// (1) and (2) — target in reach: check if there's a clear line of sight to it.
		if (distSq <= reach * reach) {
			BlockHitResult hit;
			try {
				hit = level.clip(new ClipContext(eye, targetCenter,
						ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
			} catch (Throwable t) {
				// Unlikely but defensive — fall through to tunnel logic on raycast failure.
				SearchMod.LOGGER.debug("AutoMiner raycast failed", t);
				hit = null;
			}
			if (hit == null || hit.getType() == HitResult.Type.MISS
					|| hit.getBlockPos().equals(target)) {
				return target;
			}
			// Raycast hit a different block — that's our obstacle.
			BlockPos obstacle = hit.getBlockPos();
			BlockState obState = level.getBlockState(obstacle);
			if (canMine(obState, level, obstacle)) {
				return obstacle;
			}
			// Unbreakable (bedrock etc.) — fall through to tunnel-step logic which will
			// usually find a different breakable obstacle adjacent to the player.
		}

		// (3) Tunnel step in cardinal direction toward target.
		Direction cardinal = cardinalToward(player, target);
		BlockPos feet = player.blockPosition();
		BlockPos forwardFeet = feet.relative(cardinal);
		BlockPos forwardHead = forwardFeet.above();

		// Head first so we can stand up without bonking after the step.
		BlockState headSt = level.getBlockState(forwardHead);
		if (isObstacle(headSt, level, forwardHead) && canMine(headSt, level, forwardHead)) {
			return forwardHead;
		}
		BlockState feetSt = level.getBlockState(forwardFeet);
		if (isObstacle(feetSt, level, forwardFeet) && canMine(feetSt, level, forwardFeet)) {
			return forwardFeet;
		}

		// (4) Staircase: target meaningfully below us and the forward 2x1 is clear → cut
		// the floor block ahead so we descend one step per cycle. Bounded by the configured
		// max descent so a runaway scan can't dig us to bedrock.
		if (cfg.autoMineTunnel) {
			int dy = target.getY() - feet.getY();
			if (dy <= -2 && dy >= -Math.abs(cfg.autoMineMaxDescent)) {
				BlockPos belowFwd = forwardFeet.below();
				BlockState belowSt = level.getBlockState(belowFwd);
				if (isObstacle(belowSt, level, belowFwd) && canMine(belowSt, level, belowFwd)) {
					return belowFwd;
				}
			}
		}

		// Nothing to mine in the immediate path → caller will walk forward.
		return null;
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
	 *  player to target. Used so tunnels come out as clean 1x2 straight lines instead of
	 *  zig-zagging on every yaw change. */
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

	/** Rotate to face the cardinal direction, walk forward (jump if blocked by a slab
	 *  / step). Refuses to walk into lava or off cliffs taller than safeFallBlocks. */
	private static void walkTowardTarget(LocalPlayer player, ClientLevel level,
										  BlockPos target, MultiPlayerGameMode gm, SearchConfig cfg) {
		Direction cardinal = cardinalToward(player, target);
		float wantYaw = cardinalYaw(cardinal);
		applyHumanRotation(player, wantYaw, 0f, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		boolean canWalk = Math.abs(yawErr) <= WALK_AIM_DEG;
		boolean blocked = canWalk && isBlockedAhead(level, player);

		boolean dangerous = cfg.autoMineAvoidHazards && canWalk
				&& isStepDangerous(level, player, cfg.autoMineSafeFallBlocks);
		if (dangerous) {
			if (hazardChatCooldown == 0) {
				player.displayClientMessage(
						Component.literal("[AutoMiner] Path blocked by lava / fall"),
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
		// punched through.
		boolean sprint = canWalk && shouldSprint(player, target);
		pendingInput = new Input(
				/* forward */ canWalk,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ blocked,
				/* shift */ false,
				/* sprint */ sprint);

		if (miningTarget != null) {
			gm.stopDestroyBlock();
			miningTarget = null;
		}
	}

	/** Worth sprinting if the (horizontal) distance to the target is at least 4 blocks. */
	private static boolean shouldSprint(LocalPlayer player, BlockPos target) {
		double dx = target.getX() + 0.5 - player.getX();
		double dz = target.getZ() + 0.5 - player.getZ();
		return (dx * dx + dz * dz) >= 16.0;
	}

	/** Aim at the given block and call continueDestroyBlock until it breaks. */
	private static void mineBlock(LocalPlayer player, ClientLevel level,
								  MultiPlayerGameMode gm, BlockPos pos, SearchConfig cfg) {
		Vec3 eye = player.getEyePosition();
		Vec3 blockCenter = Vec3.atCenterOf(pos);
		Direction face = pickFace(level, pos, eye);

		float wantYaw = yawTo(eye, blockCenter);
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
			boolean blocked = canWalk && isBlockedAhead(level, player);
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
			boolean sprint = canWalk && shouldSprint(player, pos);
			pendingInput = new Input(canWalk, false, false, false,
					blocked, false, sprint);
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
			}
			if (cfg.autoMineHumanize) {
				pauseTicksRemaining = RNG.nextInt(HUMANIZE_PAUSE_MAX_TICKS + 1);
			}
			state = State.IDLE;
			return;
		}

		if (miningTarget == null || !miningTarget.equals(pos)) {
			gm.startDestroyBlock(pos, face);
			miningTarget = pos;
			miningFace = face;
		} else {
			gm.continueDestroyBlock(pos, face);
		}
		state = State.MINING;
	}

	/** Restore neutral input + drop any in-progress break. Called on shutdown / idle. */
	private static void releaseControl(LocalPlayer player, MultiPlayerGameMode gm) {
		// Null override = mixin no-ops, so vanilla keyPresses (= real WASD) wins.
		pendingInput = null;
		if (gm != null && miningTarget != null) {
			gm.stopDestroyBlock();
		}
		miningTarget = null;
	}

	/* ===== combat ===== */

	/**
	 * Locate the closest hostile mob that's a real threat to the player. We consider
	 * "hostile" = instance of {@link Enemy}, and "threat" = either within close
	 * proximity OR explicitly targeting the player via {@link Mob#getTarget()}.
	 * Returns {@code null} if no threats found within {@code maxRange}.
	 */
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

		// Stand still, no sneak. Approach with forward impulse if out of reach.
		pendingInput = new Input(
				/* forward */ !inMelee && Math.abs(yawErr) <= WALK_AIM_DEG,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ false,
				/* shift */ false,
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
			int floorYAhead = -1;
			for (int d = 0; d <= safeFall + 1; d++) {
				BlockState s = level.getBlockState(cursor);
				if (isLava(s)) return true;
				if (!s.isAir() && !s.getCollisionShape(level, cursor).isEmpty()) {
					floorYAhead = cursor.getY();
					break;
				}
				cursor.move(0, -1, 0);
			}
			if (floorYAhead < 0) return true; // nothing solid within safeFall+1 -> abyss
			int drop = feetAhead.getY() - floorYAhead - 1;
			return drop > safeFall;
		} catch (Throwable t) {
			SearchMod.LOGGER.debug("isStepDangerous failed", t);
			return true;
		}
	}

	private static boolean isLava(BlockState s) {
		return !s.getFluidState().isEmpty()
				&& s.getFluidState().is(net.minecraft.tags.FluidTags.LAVA);
	}

	/* ===== helpers ===== */

	/** Try to switch the selected hotbar slot to a pickaxe. Returns true on success. */
	private static boolean trySwapToPickaxe(LocalPlayer player) {
		Inventory inv = player.getInventory();
		int currentSlot = inv.getSelectedSlot();
		// Prefer pickaxes with the most remaining durability — keeps the player
		// from cycling through a broken stack on every tick.
		int bestSlot = -1;
		int bestRemaining = -1;
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.getItem(i);
			if (s == null || s.isEmpty()) continue;
			if (!s.is(ItemTags.PICKAXES)) continue;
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
					// Allow it as a fallback anyway, just penalize.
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

	private static void applyHumanRotation(LocalPlayer player, float wantYaw, float wantPitch, SearchConfig cfg) {
		float yawCap = Math.max(0.5f, cfg.autoMineYawSpeed);
		float pitchCap = Math.max(0.4f, yawCap * 0.7f);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		float pitchErr = wantPitch - player.getXRot();

		// Ease-out: take a smaller fraction of the error when close, so the final
		// approach feels less robotic. Keep the per-tick cap as a ceiling.
		float yawStep = clamp(yawErr * 0.45f, -yawCap, yawCap);
		float pitchStep = clamp(pitchErr * 0.45f, -pitchCap, pitchCap);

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

	/** Used by other code paths (e.g. {@code SearchModClient} key handler) to flip the toggle. */
	public static void toggle() {
		SearchConfig cfg = ConfigManager.get();
		cfg.autoMine = !cfg.autoMine;
		ConfigManager.save();
	}
}
