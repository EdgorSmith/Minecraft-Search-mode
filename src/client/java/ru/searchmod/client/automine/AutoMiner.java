package ru.searchmod.client.automine;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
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
 * Client-side AutoMiner: drives the local player toward the nearest selected block
 * and breaks it, with human-paced rotation, auto-jump, and hotbar pickaxe swap.
 *
 * <h2>State machine</h2>
 * <pre>
 *   IDLE
 *     -> if cfg.autoMine && cfg.singleMode && target != null  -> ROTATE
 *   ROTATE
 *     -> rotate yaw/pitch toward target with cap (deg/tick), human jitter when humanize=true
 *     -> when yaw/pitch error within ~3deg AND distance <= reach  -> MINE
 *     -> when yaw error within ~30deg AND distance > reach        -> APPROACH
 *   APPROACH
 *     -> set forward input, jump when blocked, sneak when target is below feet
 *     -> when distance <= reach  -> ROTATE (re-aim) -> MINE
 *   MINE
 *     -> gameMode.continueDestroyBlock(pos, face)
 *     -> on block-changed (live state != target block)  -> IDLE (rescan next tick)
 *     -> if main-hand not a pickaxe  -> SWAP_PICK
 *   SWAP_PICK
 *     -> find next *_pickaxe in hotbar; selectedSlot = slot
 *     -> if no pickaxe in hotbar  -> NO_PICK (paused, chat once)
 * </pre>
 *
 * <h2>Notes</h2>
 * <ul>
 *   <li>Reads the nearest block from {@link SearchScanner} which already returns one
 *       closest target in single-block mode.</li>
 *   <li>"Pathfinding" is intentionally greedy: walk toward the target and dig
 *       whatever is in the way. A* over a walkable-cell grid is a bigger change and
 *       can come later if greedy is not enough.</li>
 *   <li>Rotation is applied via {@link LocalPlayer#setYRot(float)} / {@link LocalPlayer#setXRot(float)}
 *       on the main thread. Per-tick cap keeps it human-paced (default ~8°/tick =
 *       160°/s at 20tps, matching typical mouse turn rates).</li>
 *   <li>Movement is applied via {@link ClientInput#keyPresses} (an {@link Input}
 *       record), which is what the vanilla camera/keyboard handler writes to.
 *       Player input is restored to {@link Input#EMPTY} when the autominer is idle
 *       so we don't fight WASD.</li>
 * </ul>
 *
 * <p>Designed for survival-mode autominer use on singleplayer / friendly servers.
 * Does not bypass anti-cheats — it's input emulation, identical in shape to any
 * autoclicker.
 */
public final class AutoMiner {
	/** Yaw/pitch error (deg) below which we accept aim as "on target". */
	private static final float AIM_OK_DEG = 3.0f;
	/** Yaw error (deg) below which we are willing to walk forward toward the target. */
	private static final float WALK_AIM_DEG = 30.0f;
	/** Cooldown ticks between repeated "no pickaxe" chat warnings. */
	private static final int NO_PICK_CHAT_COOLDOWN_TICKS = 20 * 6;
	/** Pause distribution before/after a block: uniform 0..N ticks (humanize on). */
	private static final int HUMANIZE_PAUSE_MAX_TICKS = 3;
	/** Per-tick micro-jitter on yaw/pitch (deg, +/-) when humanize is on. */
	private static final float HUMANIZE_JITTER_DEG = 0.4f;

	/** Min attack scale (0..1) before we'll launch a melee hit. <1 wastes the cooldown. */
	private static final float ATTACK_COOLDOWN_THRESHOLD = 0.95f;
	/** Melee reach — keep slightly under 3.0 so we don't get rejected by server-side reach check. */
	private static final double MELEE_REACH = 2.9;
	/** Cache Direction.values() once — the JDK clones the backing array on every call. */
	private static final Direction[] DIRS = Direction.values();
	/**
	 * Number of ticks the player's actual look-vector raycast must hit the same
	 * target before we start (or restart) mining it. Acts as a small "settle"
	 * window so a rotation-mid-tick that happens to swing past the target does
	 * NOT immediately punch the block. Also protects against the "toggled on,
	 * mines whatever was in front of me" scenario: even if hitResult points at
	 * the right block on tick 1, we still wait for tick 2 to confirm.
	 */
	private static final int LEGIT_AIM_CONFIRM_TICKS = 2;

	/** BlockPos that {@link Minecraft#hitResult} pointed at on the previous tick,
	 *  or null if it didn't point at any block. Used to count consecutive
	 *  confirm-frames before we'll press the dig button. */
	private static BlockPos lastLookBlock = null;
	/** How many consecutive ticks {@link #lastLookBlock} stayed the same. */
	private static int lookBlockStableTicks = 0;

	private static final Random RNG = new Random();

	private enum State { IDLE, ROTATE, APPROACH, MINE, SWAP_PICK, NO_PICK, PAUSE, COMBAT }

	/** Last value of {@link SearchConfig#autoMine} observed in {@link #onClientTick}.
	 *  Used to edge-detect the OFF->ON transition so we can reset the look tracker
	 *  on enable, guaranteeing the {@link #LEGIT_AIM_CONFIRM_TICKS} stabilisation
	 *  window starts from scratch every time the user presses the toggle. */
	private static boolean prevAutoMineFlag = false;

	private static State state = State.IDLE;
	private static BlockPos currentTarget = null;
	private static BlockPos miningTarget = null;
	private static Direction currentFace = Direction.UP;
	private static int pauseTicksRemaining = 0;
	private static int noPickChatCooldown = 0;
	private static int hazardChatCooldown = 0;
	/** Ticks the player has been stuck without moving toward the target during APPROACH.
	 *  When this exceeds {@link #STUCK_TICKS_THRESHOLD}, we switch to digging the block
	 *  directly in the player's path instead of trying to walk through it. */
	private static int stuckTicks = 0;
	private static double lastDistToTarget = Double.POSITIVE_INFINITY;
	/** While non-null, AutoMiner is mining a path obstacle instead of the actual
	 *  target. Mining continues until the obstacle is gone, then we re-evaluate. */
	private static BlockPos pathObstacle = null;
	private static Direction pathObstacleFace = Direction.UP;
	/** Player position the last time we ran a path raycast. We only re-raycast
	 *  when the player has moved more than {@link #RAYCAST_MOVE_EPS} blocks or
	 *  enough ticks have passed — see {@code shouldRaycast()}. This keeps the
	 *  walking/digging behavior responsive without doing a fresh raycast every tick. */
	private static double lastRayPlayerX = Double.NaN;
	private static double lastRayPlayerY = Double.NaN;
	private static double lastRayPlayerZ = Double.NaN;
	private static BlockPos lastRayTarget = null;
	private static int ticksSinceRaycast = 0;
	/** Published intent for {@link ru.searchmod.client.mixin.KeyboardInputMixin}.
	 *  Set every tick when AutoMiner wants to drive movement; cleared (null) when
	 *  AutoMiner is idle or paused so vanilla key handling fully owns the input. */
	private static volatile net.minecraft.world.entity.player.Input driveInput = null;

	/** APPROACH/no-progress threshold before we treat the path as blocked. Smaller
	 *  values dig more eagerly through caves; larger values prefer walking around. */
	private static final int STUCK_TICKS_THRESHOLD = 4;
	/** Minimum per-tick distance drop (blocks) that counts as "making progress". */
	private static final double PROGRESS_EPS = 0.02;
	/** Movement (blocks) above which the cached raycast is considered stale. */
	private static final double RAYCAST_MOVE_EPS_SQ = 0.5 * 0.5;
	/** Tick budget between raycasts even if the player didn't move much (safety). */
	private static final int RAYCAST_MAX_INTERVAL_TICKS = 10;
	/** Currently-targeted hostile mob (set when in combat). Reset to null whenever combat ends. */
	private static LivingEntity combatTarget = null;
	/** Set to true while the autominer is actively writing the player's input record.
	 *  Used by other tick handlers (if any) to avoid stomping our input. */
	private static volatile boolean drivingInput = false;

	private AutoMiner() {}

	/**
	 * Published every client tick when AutoMiner wants to control the local player's
	 * movement. {@code null} means "hands off, vanilla keyboard owns the input".
	 *
	 * <p>Read on the client thread by {@link ru.searchmod.client.mixin.KeyboardInputMixin},
	 * which runs at the tail of {@link net.minecraft.client.player.KeyboardInput#tick()},
	 * so the override survives long enough for {@code LocalPlayer.aiStep()} to actually
	 * see it. Storing the most-recent value here (instead of mutating {@code player.input}
	 * directly) avoids the stomp where vanilla rebuilds the input from the keymap on
	 * each tick.
	 */
	public static net.minecraft.world.entity.player.Input getDriveInput() {
		return driveInput;
	}

	private static void setDrive(net.minecraft.world.entity.player.Input in) {
		driveInput = in;
		drivingInput = in != null;
	}

	/**
	 * Returns the current frame's block hit result if (and only if) the player's
	 * crosshair raycast actually intersects a block. Returns {@code null} for
	 * entity hits, miss results, or null/stale states. This is the same value
	 * vanilla uses to decide what a left-click does.
	 */
	private static BlockHitResult lookBlockHit(Minecraft mc) {
		HitResult h = mc.hitResult;
		if (h == null || h.getType() != HitResult.Type.BLOCK) return null;
		if (!(h instanceof BlockHitResult bhr)) return null;
		return bhr;
	}

	/**
	 * Track how many consecutive ticks the player's look-ray has landed on the
	 * same block. The {@link #LEGIT_AIM_CONFIRM_TICKS} constant gates startDestroyBlock
	 * so a one-frame flicker through a target doesn't trigger a dig.
	 */
	private static void updateLookTracker(Minecraft mc) {
		BlockHitResult bhr = lookBlockHit(mc);
		BlockPos pos = bhr == null ? null : bhr.getBlockPos();
		if (pos == null) {
			lastLookBlock = null;
			lookBlockStableTicks = 0;
		} else if (pos.equals(lastLookBlock)) {
			if (lookBlockStableTicks < Integer.MAX_VALUE) lookBlockStableTicks++;
		} else {
			lastLookBlock = pos;
			lookBlockStableTicks = 1;
		}
	}

	/** Called every client tick from {@code SearchModClient}. */
	public static void onClientTick(Minecraft mc) {
		SearchConfig cfg = ConfigManager.get();
		LocalPlayer player = mc.player;
		ClientLevel level = mc.level;
		MultiPlayerGameMode gm = mc.gameMode;

		// Edge-detect the autoMine flag so we can mark this tick as "just enabled".
		// On that tick the bot will rotate / walk but refuses to send any
		// startDestroyBlock — the legit-aim confirm timer always starts from zero.
		boolean autoNow = cfg.autoMine;
		if (autoNow && !prevAutoMineFlag) {
			// Force the legit-aim window to require {@link #LEGIT_AIM_CONFIRM_TICKS}
			// fresh frames before any startDestroyBlock fires. Without this, holding
			// the B key while crosshair-on-a-block punches it on tick 1.
			lastLookBlock = null;
			lookBlockStableTicks = 0;
		}
		prevAutoMineFlag = autoNow;

		// Toggling off / unavailable conditions -> stop, restore neutral input.
		if (!autoNow || player == null || level == null || gm == null
				|| mc.screen != null /* GUI open -> don't drive */) {
			setDrive(null);
			if (gm != null && miningTarget != null) {
				gm.stopDestroyBlock();
			}
			state = State.IDLE;
			currentTarget = null;
			miningTarget = null;
			pauseTicksRemaining = 0;
			pathObstacle = null;
			stuckTicks = 0;
			lastDistToTarget = Double.POSITIVE_INFINITY;
			lastLookBlock = null;
			lookBlockStableTicks = 0;
			return;
		}

		// Update the legit-aim tracker every tick (cheap; just reads mc.hitResult
		// which the game refreshes once per frame already). Used to gate
		// startDestroyBlock so we only mine when the player's actual look ray
		// hits the block we intend to break — same way a real player has to
		// aim at a block before holding left-click does anything.
		updateLookTracker(mc);

		if (noPickChatCooldown > 0) noPickChatCooldown--;
		if (hazardChatCooldown > 0) hazardChatCooldown--;

		// Self-defense — if a hostile mob is close, drop everything and fight first.
		// We refresh the threat target every tick so a closer / more threatening mob
		// takes priority over the current one.
		if (cfg.autoMineFight) {
			LivingEntity threat = findThreateningMob(level, player, cfg.autoMineCombatRange);
			if (threat != null) {
				combatTarget = threat;
				handleCombat(mc, player, level, gm, cfg);
				return;
			}
			// Threat passed — drop the combat target and fall through to normal mining.
			combatTarget = null;
		}

		// Acquire target every tick from the scanner. We always re-pick the latest
		// nearest match — if a closer one becomes available mid-mining, we'd rather
		// keep mining the current pos than thrash between targets, so we only
		// switch when the current pos is no longer a valid match.
		ScanResult result = SearchScanner.getResult();
		ScanResult.BlockTarget nearest = (result != null && !result.blocks.isEmpty())
				? result.blocks.get(0)  // scanner already sorts by distance
				: null;

		// In multi-mode there's no obvious "the target" so we still operate on
		// blocks[0] (nearest), but make sure the user knows single-mode is the
		// intended path. We don't refuse to run — that would be more annoying.
		boolean validCurrent = currentTarget != null
				&& level.getBlockState(currentTarget).getBlock()
						== (nearest != null ? nearest.block() : null)
				&& nearest != null
				&& currentTarget.equals(nearest.pos());
		if (!validCurrent) {
			// Switch target (or release it).
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			currentTarget = nearest == null ? null : nearest.pos();
			if (cfg.autoMineHumanize && currentTarget != null) {
				// Brief pause when picking a new target — mimics a human noticing it.
				pauseTicksRemaining = Math.max(pauseTicksRemaining,
						RNG.nextInt(HUMANIZE_PAUSE_MAX_TICKS + 1));
			}
			state = currentTarget == null ? State.IDLE : State.ROTATE;
			pathObstacle = null;
			stuckTicks = 0;
			lastDistToTarget = Double.POSITIVE_INFINITY;
			// Invalidate cached raycast so APPROACH does a fresh one immediately.
			lastRayPlayerX = Double.NaN;
			lastRayTarget = null;
			ticksSinceRaycast = RAYCAST_MAX_INTERVAL_TICKS;
		}

		if (currentTarget == null) {
			// Nothing to do — restore neutral input.
			setDrive(null);
			pathObstacle = null;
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
					setDrive(null);
					if (miningTarget != null) {
						gm.stopDestroyBlock();
						miningTarget = null;
					}
					state = State.NO_PICK;
					return;
				}
			}
		}

		if (pauseTicksRemaining > 0) {
			pauseTicksRemaining--;
			setDrive(null);
			return;
		}

		// Aim at the visible face center.
		Vec3 eye = player.getEyePosition();
		Vec3 blockCenter = new Vec3(
				currentTarget.getX() + 0.5,
				currentTarget.getY() + 0.5,
				currentTarget.getZ() + 0.5);
		currentFace = pickFace(level, currentTarget, eye);

		float wantYaw = yawTo(eye, blockCenter);
		float wantPitch = pitchTo(eye, blockCenter);

		applyHumanRotation(player, wantYaw, wantPitch, cfg);

		float yawErr = wrapDeg(wantYaw - player.getYRot());
		float pitchErr = wantPitch - player.getXRot();
		double distSq = eye.distanceToSqr(blockCenter);
		double reach = cfg.autoMineReach;
		boolean inReach = distSq <= reach * reach;

		if (!inReach) {
			// === Proactive path-clear: every few ticks, raycast from eye to ore and
			// pre-emptively mine the first solid block on the path. This is how the
			// bot "digs to the ore through a cave" rather than walking into a wall
			// and standing there. The raycast is cached and only re-run when the
			// player has moved, the target changed, or RAYCAST_MAX_INTERVAL_TICKS
			// passed — see shouldRaycast().
			double distNow = Math.sqrt(distSq);
			if (distNow < lastDistToTarget - PROGRESS_EPS) {
				stuckTicks = 0;
			} else {
				stuckTicks++;
			}
			lastDistToTarget = distNow;
			ticksSinceRaycast++;

			// If we have a cached obstacle but it's gone (we mined it, chunk
			// changed, someone else dug it), invalidate the cache.
			if (pathObstacle != null && !isPathObstacleStillSolid(level, pathObstacle)) {
				if (miningTarget != null && miningTarget.equals(pathObstacle)) {
					gm.stopDestroyBlock();
					miningTarget = null;
				}
				pathObstacle = null;
				stuckTicks = 0;
				// Force an immediate re-raycast on the next branch — there might
				// be another obstacle right behind the one we just broke.
				ticksSinceRaycast = RAYCAST_MAX_INTERVAL_TICKS;
			}

			// Decide whether we need to (re-)raycast. We do NOT raycast every tick
			// — player position barely changes tick-to-tick so the result would
			// be identical. We re-raycast when: target changed, player moved >
			// RAYCAST_MOVE_EPS, RAYCAST_MAX_INTERVAL_TICKS elapsed, or we just
			// invalidated the cached obstacle. This costs <100 lookups/sec at the
			// p99 of normal play, vs. millions/sec the vanilla chunk mesher does.
			boolean targetChanged = !currentTarget.equals(lastRayTarget);
			boolean playerMoved = Double.isNaN(lastRayPlayerX) ||
					(sqr(player.getX() - lastRayPlayerX)
						+ sqr(player.getY() - lastRayPlayerY)
						+ sqr(player.getZ() - lastRayPlayerZ)) > RAYCAST_MOVE_EPS_SQ;
			boolean timeoutDue = ticksSinceRaycast >= RAYCAST_MAX_INTERVAL_TICKS;
			boolean shouldRaycast = pathObstacle == null && (targetChanged || playerMoved || timeoutDue);

			if (shouldRaycast) {
				BlockPos obstacle = findPathObstacle(level, player, currentTarget);
				lastRayPlayerX = player.getX();
				lastRayPlayerY = player.getY();
				lastRayPlayerZ = player.getZ();
				lastRayTarget = currentTarget;
				ticksSinceRaycast = 0;
				if (obstacle != null) {
					pathObstacle = obstacle;
					pathObstacleFace = pickFace(level, obstacle, eye);
					if (miningTarget != null) {
						gm.stopDestroyBlock();
						miningTarget = null;
					}
				} else if (stuckTicks >= STUCK_TICKS_THRESHOLD) {
					// No line-of-sight obstacle but we're stuck — try the foot-level
					// block ahead (e.g. fence, slab) as a fallback so we don't freeze.
					BlockPos near = blockDirectlyInFrontFeet(level, player);
					if (near != null) {
						pathObstacle = near;
						pathObstacleFace = pickFace(level, near, eye);
					}
				}
			}

			if (pathObstacle != null) {
				// Aim at the obstacle.
				Vec3 obstCenter = new Vec3(pathObstacle.getX() + 0.5,
						pathObstacle.getY() + 0.5, pathObstacle.getZ() + 0.5);
				float oYaw = yawTo(eye, obstCenter);
				float oPitch = pitchTo(eye, obstCenter);
				applyHumanRotation(player, oYaw, oPitch, cfg);
				float oYawErr = wrapDeg(oYaw - player.getYRot());
				float oPitchErr = oPitch - player.getXRot();
				double obstDistSq = eye.distanceToSqr(obstCenter);
				boolean obstInReach = obstDistSq <= reach * reach;

				if (obstInReach) {
					// In reach — stand still and mine.
					setDrive(Input.EMPTY);
					if (Math.abs(oYawErr) <= AIM_OK_DEG && Math.abs(oPitchErr) <= AIM_OK_DEG) {
						// Legit-aim gate: only press dig if the player's REAL look
						// ray is hitting the obstacle. Avoids "mining through walls"
						// and "fires on toggle-on".
						BlockHitResult hr = lookBlockHit(mc);
						if (hr != null && pathObstacle.equals(hr.getBlockPos())
								&& lookBlockStableTicks >= LEGIT_AIM_CONFIRM_TICKS) {
							Direction realFace = hr.getDirection();
							pathObstacleFace = realFace; // keep cached face in sync
							if (miningTarget == null || !miningTarget.equals(pathObstacle)) {
								gm.startDestroyBlock(pathObstacle, realFace);
								miningTarget = pathObstacle;
							} else {
								gm.continueDestroyBlock(pathObstacle, realFace);
							}
						} else if (miningTarget != null) {
							// We were mining but aim drifted off — release immediately
							// so we don't keep punching the wrong block.
							gm.stopDestroyBlock();
							miningTarget = null;
						}
					} else if (miningTarget != null) {
						gm.stopDestroyBlock();
						miningTarget = null;
					}
					state = State.MINE;
				} else {
					// Out of reach — walk toward the obstacle. Releases any in-progress
					// mining since we're no longer aiming at the same block.
					if (miningTarget != null) {
						gm.stopDestroyBlock();
						miningTarget = null;
					}
					boolean canWalk = Math.abs(oYawErr) <= WALK_AIM_DEG;
					boolean blockedFeet = canWalk && isBlockedAhead(level, player);
					setDrive(new Input(
							/* forward */ canWalk,
							/* backward */ false,
							/* left */ false,
							/* right */ false,
							/* jump */ blockedFeet,
							/* shift */ false,
							/* sprint */ false));
					state = State.APPROACH;
				}
				return;
			}

			// === Normal APPROACH (walk forward + jump on small obstacles) ===
			boolean canWalk = Math.abs(yawErr) <= WALK_AIM_DEG;
			boolean blocked = canWalk && isBlockedAhead(level, player);
			// Sneak when target is below us *and* directly under us (mining straight down).
			boolean sneakDown = currentTarget.getY() < Math.floor(eye.y) - 0.5
					&& Math.abs(currentTarget.getX() + 0.5 - player.getX()) < 0.8
					&& Math.abs(currentTarget.getZ() + 0.5 - player.getZ()) < 0.8;

			boolean dangerousForward = cfg.autoMineAvoidHazards
					&& canWalk && !sneakDown
					&& isStepDangerous(level, player, cfg.autoMineSafeFallBlocks);
			if (dangerousForward) {
				if (hazardChatCooldown == 0) {
					player.displayClientMessage(
							Component.literal("[AutoMiner] Path blocked by lava / fall"),
							true);
					hazardChatCooldown = NO_PICK_CHAT_COOLDOWN_TICKS;
				}
				setDrive(new Input(
						false, false, false, false,
						false, /* shift */ true, false));
				if (miningTarget != null) {
					gm.stopDestroyBlock();
					miningTarget = null;
				}
				state = State.APPROACH;
				return;
			}

			setDrive(new Input(
					/* forward */ canWalk && !sneakDown,
					/* backward */ false,
					/* left */ false,
					/* right */ false,
					/* jump */ blocked,
					/* shift */ sneakDown,
					/* sprint */ false));

			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			state = State.APPROACH;
			return;
		}

		// In reach: stand still and start/continue mining once aim is close enough.
		setDrive(Input.EMPTY);
		// Reset stuck tracking once we're in reach — next time we walk we want a
		// fresh baseline distance.
		stuckTicks = 0;
		lastDistToTarget = Double.POSITIVE_INFINITY;
		pathObstacle = null;
		lastRayPlayerX = Double.NaN;
		lastRayTarget = null;

		if (Math.abs(yawErr) > AIM_OK_DEG || Math.abs(pitchErr) > AIM_OK_DEG) {
			state = State.ROTATE;
			return;
		}

		// MINE.
		BlockState live = level.getBlockState(currentTarget);
		if (live.isAir()) {
			// Block already gone — release & let next tick pick the new nearest.
			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			state = State.IDLE;
			currentTarget = null;
			if (cfg.autoMineHumanize) {
				pauseTicksRemaining = RNG.nextInt(HUMANIZE_PAUSE_MAX_TICKS + 1);
			}
			return;
		}
		// Legit-aim gate: same as obstacle mining — only press dig if the player's
		// real look-vector raycast lands on currentTarget. Vanilla mining is gated
		// by `mc.hitResult` for the exact same reason; without this we can punch
		// blocks behind/in-front-of the intended ore and look like a cheat.
		BlockHitResult hr = lookBlockHit(mc);
		if (hr != null && currentTarget.equals(hr.getBlockPos())
				&& lookBlockStableTicks >= LEGIT_AIM_CONFIRM_TICKS) {
			Direction realFace = hr.getDirection();
			currentFace = realFace;
			if (miningTarget == null || !miningTarget.equals(currentTarget)) {
				gm.startDestroyBlock(currentTarget, realFace);
				miningTarget = currentTarget;
			} else {
				gm.continueDestroyBlock(currentTarget, realFace);
			}
		} else if (miningTarget != null) {
			// Aim drifted off the ore — release; ROTATE will re-aim next tick.
			gm.stopDestroyBlock();
			miningTarget = null;
		}
		state = State.MINE;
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

		// Stand still, brief sneak so we don't sprint-knockback ourselves into lava
		// or off a ledge while flailing. Approach with forward impulse if out of reach.
		setDrive(new Input(
				/* forward */ !inMelee && Math.abs(yawErr) <= WALK_AIM_DEG,
				/* backward */ false,
				/* left */ false,
				/* right */ false,
				/* jump */ false,
				/* shift */ false,
				/* sprint */ false));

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
		if (bestSlot != currentSlot) inv.setSelectedSlot(bestSlot);
		return true;
	}

	/* ===== hazards ===== */

	/**
	 * True if stepping forward one block would land the player into lava or off a
	 * cliff with more than {@code safeFall} blocks of empty space below. Used to
	 * abort APPROACH walking before the player commits suicide-on-rails.
	 */
	private static boolean isStepDangerous(ClientLevel level, LocalPlayer player, int safeFall) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw);
		double fz = Math.cos(yaw);
		double px = player.getX() + fx;
		double py = player.getY();
		double pz = player.getZ() + fz;
		try {
			BlockPos feetAhead = BlockPos.containing(px, py + 0.1, pz);
			BlockPos headAhead = BlockPos.containing(px, py + 1.1, pz);
			// Lava in either feet or head cell ahead = no-go.
			if (isLava(level.getBlockState(feetAhead))) return true;
			if (isLava(level.getBlockState(headAhead))) return true;
			// Fall check: scan downward from the cell *below* feetAhead. If we see
			// a solid block within `safeFall` levels we're fine; otherwise it's
			// a long drop.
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
			// On any read failure, prefer caution — don't step into the unknown.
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
		if (bestSlot != currentSlot) inv.setSelectedSlot(bestSlot);
		return true;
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
		// Among the 6 faces, prefer one with air on the outside (so the breaking
		// animation isn't hidden) and whose normal best matches the eye direction.
		for (Direction d : DIRS) {
			// Skip face if neighbor in that direction isn't passable (we can't see it).
			BlockPos neighbor = pos.relative(d);
			try {
				if (!level.getBlockState(neighbor).isAir()
						&& !level.getBlockState(neighbor).canBeReplaced()) {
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
		float yawStep = clamp(yawErr * 0.35f, -yawCap, yawCap);
		float pitchStep = clamp(pitchErr * 0.35f, -pitchCap, pitchCap);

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

	private static double sqr(double v) { return v * v; }

	/**
	 * Cheaply re-check that a cached path obstacle still has collision (i.e. wasn't
	 * mined or replaced with air/water). Pulled out of the APPROACH branch so the
	 * fast-path doesn't have to read state when {@code pathObstacle == null}.
	 */
	private static boolean isPathObstacleStillSolid(ClientLevel level, BlockPos pos) {
		try {
			BlockState s = level.getBlockState(pos);
			if (s.isAir()) return false;
			return !s.getCollisionShape(level, pos).isEmpty();
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * The block right in front of the player's feet, used as a fallback when the
	 * line-of-sight raycast finds nothing (e.g. a fence post blocking forward motion
	 * but with a clear line over its top). Returns null if the block ahead is air /
	 * has no collision.
	 */
	private static BlockPos blockDirectlyInFrontFeet(ClientLevel level, net.minecraft.client.player.LocalPlayer player) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw);
		double fz = Math.cos(yaw);
		BlockPos pos = BlockPos.containing(
				player.getX() + fx * 0.7,
				player.getY() + 0.1,
				player.getZ() + fz * 0.7);
		try {
			BlockState s = level.getBlockState(pos);
			if (s.isAir()) return null;
			if (s.getCollisionShape(level, pos).isEmpty()) return null;
			return pos;
		} catch (Throwable t) {
			return null;
		}
	}

	/**
	 * Walk a fixed-step ray from the player's eye toward the target's center and return
	 * the first solid (collision-non-empty, non-fluid) block on that line. Used by
	 * APPROACH proactively (with caching) so the bot digs through obstacles between
	 * itself and the ore instead of standing against a wall.
	 *
	 * <p>Returns {@code null} when nothing solid lies between the player and the
	 * target (in which case the player is probably stuck on something unfixable
	 * like a fence or partial-collision shape, and APPROACH will keep retrying).
	 */
	private static BlockPos findPathObstacle(ClientLevel level, LocalPlayer player, BlockPos target) {
		Vec3 from = player.getEyePosition();
		Vec3 to = new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
		double dx = to.x - from.x;
		double dy = to.y - from.y;
		double dz = to.z - from.z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len < 0.1) return null;
		// Step every 0.25 blocks — small enough to find the first obstacle even
		// for thin slices like trapdoors, large enough to keep iteration count low.
		int steps = Math.max(2, (int) Math.ceil(len / 0.25));
		double sx = dx / steps, sy = dy / steps, sz = dz / steps;
		BlockPos prev = null;
		for (int i = 1; i <= steps; i++) {
			double x = from.x + sx * i;
			double y = from.y + sy * i;
			double z = from.z + sz * i;
			BlockPos p = BlockPos.containing(x, y, z);
			if (p.equals(target)) return null; // Reached target without obstacle
			if (p.equals(prev)) continue;
			prev = p;
			try {
				BlockState s = level.getBlockState(p);
				if (s.isAir()) continue;
				if (!s.getFluidState().isEmpty()) continue; // water/lava are not "obstacles" — hazard check handles lava
				if (s.getCollisionShape(level, p).isEmpty()) continue;
				return p;
			} catch (Throwable t) {
				// Unloaded / racing chunk — skip this step.
			}
		}
		return null;
	}

	/** True if the block directly in front of the player at feet level is solid (needs a jump). */
	private static boolean isBlockedAhead(ClientLevel level, LocalPlayer player) {
		double yaw = Math.toRadians(player.getYRot());
		double fx = -Math.sin(yaw);
		double fz = Math.cos(yaw);
		// One block ahead at feet height.
		BlockPos feet = BlockPos.containing(player.getX() + fx, player.getY() + 0.2, player.getZ() + fz);
		try {
			BlockState s = level.getBlockState(feet);
			if (s.isAir()) return false;
			// Treat anything with a non-empty collision shape at feet as "needs to jump".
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
