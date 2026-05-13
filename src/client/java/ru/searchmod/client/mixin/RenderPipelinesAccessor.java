package ru.searchmod.client.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes the private {@link RenderPipelines#register(RenderPipeline)} so we can register
 * our own no-depth-test LINES pipeline at static-init time, which is required for the
 * engine to precompile its shaders during startup.
 */
@Mixin(RenderPipelines.class)
public interface RenderPipelinesAccessor {
	@Invoker("register")
	static RenderPipeline searchmod$register(RenderPipeline pipeline) {
		throw new AssertionError();
	}
}
