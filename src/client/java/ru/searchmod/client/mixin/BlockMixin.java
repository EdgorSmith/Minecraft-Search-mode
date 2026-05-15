package ru.searchmod.client.mixin;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.searchmod.client.render.xray.XRayHider;

/**
 * Implements the "X-Ray Hide" toggle: while {@link XRayHider#active()} is true, every
 * face whose owning state is not in the user-selected set returns {@code false} from
 * {@link Block#shouldRenderFace(BlockState, BlockState, Direction)}. The chunk mesher
 * then emits no geometry for those faces, so non-target blocks become invisible and
 * the world reads like a true X-Ray view onto only the selected ores / blocks.
 *
 * <p>This is a HEAD-cancellable inject, so the early-out is the only branch taken when
 * X-Ray Hide is off (one volatile read, no extra work in the hot path).
 */
@Mixin(Block.class)
public class BlockMixin {
	@Inject(method = "shouldRenderFace", at = @At("HEAD"), cancellable = true)
	private static void searchmod$xrayHide(BlockState state, BlockState neighbor, Direction face,
										   CallbackInfoReturnable<Boolean> cir) {
		if (!XRayHider.active()) return;
		// Faces belonging to a selected block stay visible (so the user actually sees
		// the highlight'ed ore). Everything else is culled.
		if (XRayHider.isTarget(state)) return;
		cir.setReturnValue(false);
	}
}
