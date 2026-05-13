package ru.searchmod.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.state.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;
import ru.searchmod.client.scan.ScanResult;
import ru.searchmod.client.scan.SearchScanner;

public final class SearchRenderer {
	private SearchRenderer() {}

	public static void register() {
		// Force-load custom render type class so its pipeline is registered before MC compiles pipelines.
		SearchRenderTypes.touch();
		WorldRenderEvents.AFTER_ENTITIES.register(SearchRenderer::render);
	}

	private static void render(WorldRenderContext ctx) {
		SearchConfig cfg = ConfigManager.get();
		if (!cfg.enabled) return;

		ScanResult result = SearchScanner.getResult();
		if (result.blocks.isEmpty() && result.entities.isEmpty()) return;

		LevelRenderState state = ctx.worldState();
		if (state == null) return;
		CameraRenderState cam = state.cameraRenderState;
		if (cam == null || cam.pos == null) return;

		MultiBufferSource consumers = ctx.consumers();
		if (consumers == null) return;

		PoseStack ps = ctx.matrices();
		Vec3 camPos = cam.pos;

		ps.pushPose();
		ps.translate(-camPos.x, -camPos.y, -camPos.z);

		RenderType renderType = SearchRenderTypes.lines(cfg.xray);
		VertexConsumer lineConsumer = consumers.getBuffer(renderType);
		Matrix4f mat = ps.last().pose();

		// Camera-space eye position is (0,0,0) after the translate above? No — we translated so world coords become camera-relative.
		// So the camera itself is at camPos in world coords, i.e. (camPos - camPos) = (0,0,0) in this transformed space.
		double ex = camPos.x;
		double ey = camPos.y;
		double ez = camPos.z;

		if (cfg.boxes) {
			for (ScanResult.BlockTarget bt : result.blocks) {
				AABB box = new AABB(bt.pos()).inflate(0.002); // tiny inflate so it sits outside the block faces
				ShapeRenderer.renderLineBox(ps.last(), lineConsumer, box,
						bt.r(), bt.g(), bt.b(), 1.0f);
			}
			for (ScanResult.EntityTarget et : result.entities) {
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				AABB box = e.getBoundingBox().inflate(0.02);
				ShapeRenderer.renderLineBox(ps.last(), lineConsumer, box,
						et.r(), et.g(), et.b(), 1.0f);
			}
		}

		if (cfg.tracers) {
			Minecraft mc = Minecraft.getInstance();
			float tickDelta = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);

			for (ScanResult.BlockTarget bt : result.blocks) {
				double tx = bt.pos().getX() + 0.5;
				double ty = bt.pos().getY() + 0.5;
				double tz = bt.pos().getZ() + 0.5;
				drawLine(lineConsumer, mat, ex, ey, ez, tx, ty, tz,
						bt.r(), bt.g(), bt.b(), 1.0f);
			}
			for (ScanResult.EntityTarget et : result.entities) {
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				double tx = lerp(tickDelta, e.xOld, e.getX());
				double ty = lerp(tickDelta, e.yOld, e.getY()) + e.getBbHeight() * 0.5;
				double tz = lerp(tickDelta, e.zOld, e.getZ());
				drawLine(lineConsumer, mat, ex, ey, ez, tx, ty, tz,
						et.r(), et.g(), et.b(), 1.0f);
			}
		}

		ps.popPose();

		// Eagerly flush our pass so depth state from later passes can't affect it.
		if (consumers instanceof MultiBufferSource.BufferSource buffer) {
			buffer.endBatch(renderType);
		}
	}

	private static double lerp(float t, double a, double b) {
		return a + (b - a) * t;
	}

	private static void drawLine(VertexConsumer vc, Matrix4f mat,
								 double x1, double y1, double z1,
								 double x2, double y2, double z2,
								 float r, float g, float b, float a) {
		float nx = (float) (x2 - x1);
		float ny = (float) (y2 - y1);
		float nz = (float) (z2 - z1);
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		if (len < 0.0001f) return;
		nx /= len; ny /= len; nz /= len;

		vc.addVertex(mat, (float) x1, (float) y1, (float) z1)
				.setColor(r, g, b, a)
				.setNormal(nx, ny, nz);
		vc.addVertex(mat, (float) x2, (float) y2, (float) z2)
				.setColor(r, g, b, a)
				.setNormal(nx, ny, nz);
	}
}
