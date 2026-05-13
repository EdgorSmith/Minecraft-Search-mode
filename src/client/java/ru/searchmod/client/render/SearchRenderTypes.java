package ru.searchmod.client.render;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.MappingResolver;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import ru.searchmod.SearchMod;
import ru.searchmod.client.mixin.RenderPipelinesAccessor;

import java.lang.reflect.Method;
import java.util.OptionalDouble;

/**
 * Custom render type / pipeline used for the "X-Ray" highlight mode where lines must be
 * visible through walls. This is a copy of vanilla {@code RenderPipelines.LINES} with
 * the depth-test function set to {@code NO_DEPTH_TEST} and depth writes disabled.
 *
 * <p>The pipeline is registered through {@link RenderPipelinesAccessor} so Mojang's
 * pipeline registry picks it up at startup and precompiles the shaders.
 *
 * <p>The {@link RenderType} itself is built through reflection (with Fabric's
 * {@link MappingResolver} translating intermediary → named) because the relevant
 * factory + builder methods on {@code RenderType.CompositeState.CompositeStateBuilder}
 * and {@code RenderType.create(...)} are package-private and would require fragile
 * mixin invokers (whose annotation values don't always survive Loom's remap step).
 */
public final class SearchRenderTypes {
	private SearchRenderTypes() {}

	private static final ResourceLocation LINES_NO_DEPTH_LOC =
			ResourceLocation.fromNamespaceAndPath(SearchMod.MOD_ID, "pipeline/lines_no_depth");

	public static final RenderPipeline LINES_NO_DEPTH_PIPELINE = RenderPipelinesAccessor.searchmod$register(
			RenderPipeline.builder()
					.withLocation(LINES_NO_DEPTH_LOC)
					.withVertexShader("core/rendertype_lines")
					.withFragmentShader("core/rendertype_lines")
					.withBlend(BlendFunction.TRANSLUCENT)
					.withCull(false)
					.withDepthTestFunction(DepthTestFunction.NO_DEPTH_TEST)
					.withDepthWrite(false)
					.withVertexFormat(DefaultVertexFormat.POSITION_COLOR_NORMAL, VertexFormat.Mode.LINES)
					.withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
					.withUniform("Projection", UniformType.UNIFORM_BUFFER)
					.withUniform("Fog", UniformType.UNIFORM_BUFFER)
					.withUniform("Globals", UniformType.UNIFORM_BUFFER)
					.build()
	);

	/** Through-walls equivalent of {@link RenderType#LINES}. Null if reflection setup failed. */
	public static final RenderType LINES_NO_DEPTH = tryCreateLinesNoDepth();

	private static RenderType tryCreateLinesNoDepth() {
		// Intermediary names (stable across Mojang remappings):
		//   class_1921                  = RenderType
		//   class_1921$class_4688       = RenderType.CompositeState
		//   class_1921$class_4688$class_4689 = RenderType.CompositeState.CompositeStateBuilder
		//   class_4668$class_4677       = RenderStateShard.LineStateShard
		//   class_1921.method_24048     = RenderType.create(String, int, RenderPipeline, CompositeState)
		//   class_4688.method_23598     = CompositeState.builder()
		//   class_4689.method_23609     = CompositeStateBuilder.setLineState(LineStateShard)
		//   class_4689.method_23617     = CompositeStateBuilder.createCompositeState(boolean)
		try {
			MappingResolver mr = FabricLoader.getInstance().getMappingResolver();

			Class<?> renderTypeClass = Class.forName(
					mr.mapClassName("intermediary", "net.minecraft.class_1921"));
			Class<?> compositeStateClass = Class.forName(
					mr.mapClassName("intermediary", "net.minecraft.class_1921$class_4688"));
			Class<?> csBuilderClass = Class.forName(
					mr.mapClassName("intermediary", "net.minecraft.class_1921$class_4688$class_4689"));

			String builderName = mr.mapMethodName(
					"intermediary", "net.minecraft.class_1921$class_4688",
					"method_23598", "()Lnet/minecraft/class_1921$class_4688$class_4689;");
			Method builderMethod = compositeStateClass.getDeclaredMethod(builderName);
			builderMethod.setAccessible(true);
			Object builder = builderMethod.invoke(null);

			String setLineStateName = mr.mapMethodName(
					"intermediary", "net.minecraft.class_1921$class_4688$class_4689",
					"method_23609",
					"(Lnet/minecraft/class_4668$class_4677;)Lnet/minecraft/class_1921$class_4688$class_4689;");
			Method setLineState = findMethod(csBuilderClass, setLineStateName,
					m -> m.getParameterCount() == 1
							&& m.getParameterTypes()[0] == RenderStateShard.LineStateShard.class);
			setLineState.setAccessible(true);
			RenderStateShard.LineStateShard lineShard =
					new RenderStateShard.LineStateShard(OptionalDouble.empty());
			setLineState.invoke(builder, lineShard);

			String createStateName = mr.mapMethodName(
					"intermediary", "net.minecraft.class_1921$class_4688$class_4689",
					"method_23617", "(Z)Lnet/minecraft/class_1921$class_4688;");
			Method createCompositeState = findMethod(csBuilderClass, createStateName,
					m -> m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class);
			createCompositeState.setAccessible(true);
			Object compositeState = createCompositeState.invoke(builder, false);

			String createName = mr.mapMethodName(
					"intermediary", "net.minecraft.class_1921",
					"method_24048",
					"(Ljava/lang/String;ILcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/class_1921$class_4688;)Lnet/minecraft/class_1921$class_4687;");
			Method createMethod = findMethod(renderTypeClass, createName,
					m -> {
						if (m.getParameterCount() != 4) return false;
						Class<?>[] pts = m.getParameterTypes();
						return pts[0] == String.class
								&& pts[1] == int.class
								&& pts[2] == RenderPipeline.class
								&& pts[3] == compositeStateClass;
					});
			createMethod.setAccessible(true);
			Object rt = createMethod.invoke(null,
					SearchMod.MOD_ID + ":lines_no_depth",
					RenderType.SMALL_BUFFER_SIZE,
					LINES_NO_DEPTH_PIPELINE,
					compositeState);
			return (RenderType) rt;
		} catch (Throwable t) {
			SearchMod.LOGGER.error("[SearchMod] failed to build no-depth LINES render type; x-ray disabled", t);
			return null;
		}
	}

	private interface MethodMatcher {
		boolean matches(Method m);
	}

	private static Method findMethod(Class<?> cls, String name, MethodMatcher matcher) throws NoSuchMethodException {
		for (Method m : cls.getDeclaredMethods()) {
			if (m.getName().equals(name) && matcher.matches(m)) return m;
		}
		throw new NoSuchMethodException(name + " on " + cls.getName());
	}

	/** Touch the class to trigger static-init (pipeline registration). */
	public static void touch() {
		// no-op — class load triggers the static initializer.
	}

	/** Pick the right render type depending on whether x-ray rendering is requested. */
	public static RenderType lines(boolean xray) {
		if (xray && LINES_NO_DEPTH != null) return LINES_NO_DEPTH;
		return RenderType.LINES;
	}
}
