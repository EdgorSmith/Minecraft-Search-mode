package ru.searchmod.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.state.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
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
		if (!cfg.boxes && !cfg.tracers) return;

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
		PoseStack.Pose pose = ps.last();

		// Tracer origin: project the camera forward by 0.6 blocks along its look vector
		// so the line doesn't start at / behind the near clip plane (which makes it
		// disappear in many GPU drivers). The end point is the target's world position.
		Camera mcCam = Minecraft.getInstance().gameRenderer.getMainCamera();
		Vector3f look = mcCam.getLookVector();
		float lx = look.x();
		float ly = look.y();
		float lz = look.z();
		double sx = camPos.x + lx * 0.6;
		double sy = camPos.y + ly * 0.6;
		double sz = camPos.z + lz * 0.6;

		// Cone half-angle for "is this target on-screen"; ~75° is a bit wider than the
		// default Minecraft FOV (~70°) so things near the edges still show. cos(75°) ≈ 0.26.
		final double coneCos = 0.20;

		if (cfg.boxes) {
			for (ScanResult.BlockTarget bt : result.blocks) {
				int rgb = cfg.colorForBlock(bt.id());
				float r = ((rgb >> 16) & 0xFF) / 255f;
				float g = ((rgb >>  8) & 0xFF) / 255f;
				float b = ( rgb        & 0xFF) / 255f;
				AABB box = new AABB(bt.pos()).inflate(0.002);
				ShapeRenderer.renderLineBox(pose, lineConsumer, box, r, g, b, 1.0f);
			}
			for (ScanResult.EntityTarget et : result.entities) {
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				int rgb = cfg.colorForEntity(et.id());
				float r = ((rgb >> 16) & 0xFF) / 255f;
				float g = ((rgb >>  8) & 0xFF) / 255f;
				float b = ( rgb        & 0xFF) / 255f;
				AABB box = e.getBoundingBox().inflate(0.02);
				ShapeRenderer.renderLineBox(pose, lineConsumer, box, r, g, b, 1.0f);
			}
		}

		if (cfg.tracers) {
			Minecraft mc = Minecraft.getInstance();
			float tickDelta = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);

			for (ScanResult.BlockTarget bt : result.blocks) {
				double tx = bt.pos().getX() + 0.5;
				double ty = bt.pos().getY() + 0.5;
				double tz = bt.pos().getZ() + 0.5;
				if (cfg.cullTracers && !inLookCone(camPos, lx, ly, lz, tx, ty, tz, coneCos)) continue;
				int rgb = cfg.colorForBlock(bt.id());
				float r = ((rgb >> 16) & 0xFF) / 255f;
				float g = ((rgb >>  8) & 0xFF) / 255f;
				float b = ( rgb        & 0xFF) / 255f;
				drawLine(lineConsumer, pose, sx, sy, sz, tx, ty, tz, r, g, b, 1.0f);
			}
			for (ScanResult.EntityTarget et : result.entities) {
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				double tx = lerp(tickDelta, e.xOld, e.getX());
				double ty = lerp(tickDelta, e.yOld, e.getY()) + e.getBbHeight() * 0.5;
				double tz = lerp(tickDelta, e.zOld, e.getZ());
				if (cfg.cullTracers && !inLookCone(camPos, lx, ly, lz, tx, ty, tz, coneCos)) continue;
				int rgb = cfg.colorForEntity(et.id());
				float r = ((rgb >> 16) & 0xFF) / 255f;
				float g = ((rgb >>  8) & 0xFF) / 255f;
				float b = ( rgb        & 0xFF) / 255f;
				drawLine(lineConsumer, pose, sx, sy, sz, tx, ty, tz, r, g, b, 1.0f);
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

	/**
	 * Returns true if the target point is roughly in front of the camera — i.e. the
	 * unit vector from camera to target has a dot product with the camera's look vector
	 * greater than {@code coneCos}. This is a cheap stand-in for true frustum culling
	 * and is exactly what the user asked for: skip tracers to things "behind" the player.
	 */
	private static boolean inLookCone(Vec3 cam, float lx, float ly, float lz,
									  double tx, double ty, double tz, double coneCos) {
		double dx = tx - cam.x;
		double dy = ty - cam.y;
		double dz = tz - cam.z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len < 1.5) return true; // very close targets — always show
		double dot = (dx * lx + dy * ly + dz * lz) / len;
		return dot >= coneCos;
	}

	/**
	 * Draws a single 3-D line from (x1,y1,z1) to (x2,y2,z2) into a LINES VertexConsumer.
	 *
	 * <p>The {@code pose}-taking overloads of {@code addVertex} / {@code setNormal} are
	 * required here — the line shader uses the transformed normal to compute screen-space
	 * line width, and passing a raw (unrotated) normal makes the line collapse to nothing
	 * for certain camera orientations.
	 */
	private static void drawLine(VertexConsumer vc, PoseStack.Pose pose,
								 double x1, double y1, double z1,
								 double x2, double y2, double z2,
								 float r, float g, float b, float a) {
		float nx = (float) (x2 - x1);
		float ny = (float) (y2 - y1);
		float nz = (float) (z2 - z1);
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		if (len < 0.0001f) return;
		nx /= len; ny /= len; nz /= len;

		vc.addVertex(pose, (float) x1, (float) y1, (float) z1)
				.setColor(r, g, b, a)
				.setNormal(pose, nx, ny, nz);
		vc.addVertex(pose, (float) x2, (float) y2, (float) z2)
				.setColor(r, g, b, a)
				.setNormal(pose, nx, ny, nz);
	}
}
