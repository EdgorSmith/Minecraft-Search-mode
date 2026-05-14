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
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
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

	private static final Random RNG = new Random();

	private enum State { IDLE, ROTATE, APPROACH, MINE, SWAP_PICK, NO_PICK, PAUSE }

	private static State state = State.IDLE;
	private static BlockPos currentTarget = null;
	private static BlockPos miningTarget = null;
	private static Direction currentFace = Direction.UP;
	private static int pauseTicksRemaining = 0;
	private static int noPickChatCooldown = 0;
	/** Set to true while the autominer is actively writing the player's input record.
	 *  Used by other tick handlers (if any) to avoid stomping our input. */
	private static volatile boolean drivingInput = false;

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
			if (drivingInput && player != null && player.input != null) {
				player.input.keyPresses = Input.EMPTY;
			}
			if (gm != null && miningTarget != null) {
				gm.stopDestroyBlock();
			}
			drivingInput = false;
			state = State.IDLE;
			currentTarget = null;
			miningTarget = null;
			pauseTicksRemaining = 0;
			return;
		}

		if (noPickChatCooldown > 0) noPickChatCooldown--;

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
		}

		if (currentTarget == null) {
			// Nothing to do — restore neutral input.
			if (drivingInput) {
				player.input.keyPresses = Input.EMPTY;
				drivingInput = false;
			}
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
					if (drivingInput) {
						player.input.keyPresses = Input.EMPTY;
						drivingInput = false;
					}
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
			if (drivingInput) {
				player.input.keyPresses = Input.EMPTY;
				drivingInput = false;
			}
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
			// APPROACH — walk toward target. Allow walking even while still aiming, but
			// only when the yaw error is within WALK_AIM_DEG (don't strafe sideways).
			boolean canWalk = Math.abs(yawErr) <= WALK_AIM_DEG;
			boolean blocked = canWalk && isBlockedAhead(level, player);
			// Sneak when target is below us *and* directly under us (mining straight down).
			boolean sneakDown = currentTarget.getY() < Math.floor(eye.y) - 0.5
					&& Math.abs(currentTarget.getX() + 0.5 - player.getX()) < 0.8
					&& Math.abs(currentTarget.getZ() + 0.5 - player.getZ()) < 0.8;

			player.input.keyPresses = new Input(
					/* forward */ canWalk && !sneakDown,
					/* backward */ false,
					/* left */ false,
					/* right */ false,
					/* jump */ blocked,
					/* shift */ sneakDown,
					/* sprint */ false);
			drivingInput = true;

			if (miningTarget != null) {
				gm.stopDestroyBlock();
				miningTarget = null;
			}
			state = State.APPROACH;
			return;
		}

		// In reach: stand still and start/continue mining once aim is close enough.
		player.input.keyPresses = Input.EMPTY;
		drivingInput = true;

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
		if (miningTarget == null || !miningTarget.equals(currentTarget)) {
			gm.startDestroyBlock(currentTarget, currentFace);
			miningTarget = currentTarget;
		} else {
			gm.continueDestroyBlock(currentTarget, currentFace);
		}
		state = State.MINE;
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
		for (Direction d : Direction.values()) {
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
