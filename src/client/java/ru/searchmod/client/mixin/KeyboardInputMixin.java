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
 * Lets the AutoMiner inject synthetic key presses AFTER the vanilla keyboard scan
 * has already run for this tick. Without this hook anything written to
 * {@code player.input.keyPresses} from a client-tick callback is wiped by
 * {@link KeyboardInput#tick()} on the next tick before the movement code reads it,
 * which is why the previous AutoMiner build "stood still and stared" instead of
 * actually walking toward the target ore.
 *
 * <p>The hook is at TAIL, so vanilla still gets to read the keyboard first. When
 * the user is at the keyboard and AutoMiner is off, {@link AutoMiner#getInputOverride()}
 * returns {@code null} and this method is effectively a no-op — manual WASD is
 * untouched.
 */
@Mixin(KeyboardInput.class)
public abstract class KeyboardInputMixin extends ClientInput {
	@Inject(method = "tick", at = @At("TAIL"))
	private void searchmod$applyAutoMinerOverride(CallbackInfo ci) {
		Input override = AutoMiner.getInputOverride();
		if (override == null) return;
		this.keyPresses = override;
		float fwd = impulse(override.forward(), override.backward());
		float lr  = impulse(override.left(), override.right());
		this.moveVector = new Vec2(lr, fwd);
	}

	private static float impulse(boolean positive, boolean negative) {
		if (positive == negative) return 0f;
		return positive ? 1f : -1f;
	}
}
