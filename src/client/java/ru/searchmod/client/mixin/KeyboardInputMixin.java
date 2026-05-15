package ru.searchmod.client.mixin;

import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.searchmod.client.automine.AutoMiner;

/**
 * Overrides the freshly-built {@link Input} on {@link KeyboardInput} once vanilla has
 * finished reading the physical keyboard. AutoMiner publishes its desired input via
 * {@link AutoMiner#getDriveInput()}; if non-null, we replace both the {@code keyPresses}
 * record and the derived {@code moveVector} so the player actually walks/jumps/sneaks
 * the way AutoMiner wants on this very tick.
 *
 * <p>Without this mixin, AutoMiner's writes to {@code player.input.keyPresses} got
 * stomped on the next tick because {@code KeyboardInput.tick()} rebuilds the record
 * from the keymap before the player's {@code aiStep()} runs. That's why "AutoMiner
 * just aims at the ore and never walks" — the input never reached the movement code.
 */
@Mixin(KeyboardInput.class)
public abstract class KeyboardInputMixin extends ClientInput {
	@Inject(method = "tick", at = @At("TAIL"))
	private void searchmod$overrideAutoMinerInput(CallbackInfo ci) {
		Input override = AutoMiner.getDriveInput();
		if (override == null) return;

		this.keyPresses = override;

		// moveVector layout per ClientInput / KeyboardInput: x = strafe, y = forward.
		float fwd = impulse(override.forward(), override.backward());
		float strafe = impulse(override.left(), override.right());
		((ClientInputAccessor) this).searchmod$setMoveVector(new Vec2(strafe, fwd));
	}

	private static float impulse(boolean pos, boolean neg) {
		if (pos == neg) return 0f;
		return pos ? 1f : -1f;
	}
}
