package ru.searchmod.client.mixin;

import net.minecraft.client.player.ClientInput;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor for {@link ClientInput#moveVector}, which is {@code protected} in vanilla.
 * The {@link KeyboardInputMixin} writes a fresh {@code moveVector} after it forces
 * a synthesized {@link net.minecraft.world.entity.player.Input} onto the local player,
 * because vanilla movement code reads {@code moveVector} (not {@code keyPresses}) for
 * forward / strafe impulses.
 */
@Mixin(ClientInput.class)
public interface ClientInputAccessor {
	@Accessor("moveVector")
	void searchmod$setMoveVector(Vec2 v);
}
