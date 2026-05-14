package ru.searchmod.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.state.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;
import ru.searchmod.client.scan.ScanResult;
import ru.searchmod.client.scan.SearchScanner;

public final class SearchRenderer {
	/** Behind-camera margin: a target whose projection along the camera-forward axis
	 *  is less than this many blocks is treated as "behind" and culled. Keeps a small
	 *  grace zone so targets right next to the player aren't dropped on jitter. */
	private static final float BEHIND_MARGIN = 1.5f;
	/** Distance (squared) within which we always render regardless of FOV cone —
	 *  blocks right next to the player should never be culled even if they are at
	 *  90° to the side. */
	private static final double ALWAYS_RENDER_DIST_SQ = 16.0; // 4 blocks
	/** cos² of the cone half-angle used as a conservative FOV approximation.
	 *  A real frustum would account for aspect ratio + actual FOV; 75° half-angle
	 *  (cos² ≈ 0.067) safely covers any FOV up to ~150° on widescreen displays. */
	private static final double FOV_CONE_COS_SQ = 0.067;

	/** Scratch vector reused every frame for the camera-forward direction so we
	 *  don't allocate a {@code Vector3f} on each render call. Accessed only on the
	 *  client render thread. */
	private static final Vector3f SCRATCH_FORWARD = new Vector3f();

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

		// Live client level for the freshness check. Always on by design: a block that
		// was mined / replaced (or whose chunk unloaded) must drop from the ESP the
		// instant it changes, without waiting for the next 1-second scan. If the level
		// is unavailable for any reason we skip the freshness check rather than risk
		// hiding all targets.
		ClientLevel clientLevel = Minecraft.getInstance().level;

		PoseStack ps = ctx.matrices();
		Vec3 camPos = cam.pos;

		// Camera-forward vector in world space: orientation * (0, 0, -1).
		// Used for a cheap FOV-cone cull: skip targets that are behind the camera
		// AND skip targets that are too far off to the side. A proper frustum isn't
		// exposed via WorldRenderContext in 1.21.10's Fabric API, so we approximate
		// it with a conservative cone (FOV_CONE_COS_SQ).
		Vector3f forward = null;
		Quaternionf orient = cam.orientation;
		if (orient != null) {
			SCRATCH_FORWARD.set(0f, 0f, -1f);
			orient.transform(SCRATCH_FORWARD);
			forward = SCRATCH_FORWARD;
		}

		ps.pushPose();
		ps.translate(-camPos.x, -camPos.y, -camPos.z);

		RenderType renderType = SearchRenderTypes.lines(cfg.xray);
		VertexConsumer lineConsumer = consumers.getBuffer(renderType);
		Matrix4f mat = ps.last().pose();

		// After the ps.translate() above, world coords become camera-relative. The
		// camera itself sits at (camPos - camPos) = (0,0,0), but we still need the
		// world-space camera origin to build tracer lines.
		double ex = camPos.x;
		double ey = camPos.y;
		double ez = camPos.z;

		boolean drawBoxes = cfg.boxes;
		boolean drawTracers = cfg.tracers;

		if (drawBoxes || drawTracers) {
			float tickDelta = drawTracers
					? Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true)
					: 0f;

			for (ScanResult.BlockTarget bt : result.blocks) {
				double cx = bt.pos().getX() + 0.5;
				double cy = bt.pos().getY() + 0.5;
				double cz = bt.pos().getZ() + 0.5;
				if (forward != null && isOutsideViewCone(forward, cx, cy, cz, ex, ey, ez)) continue;
				// Mined / replaced block? Drop it immediately — even if the scanner
				// still has the stale entry. Always on, no toggle.
				if (clientLevel != null) {
					BlockState live = clientLevel.getBlockState(bt.pos());
					if (live.getBlock() != bt.block()) continue;
				}
				if (drawBoxes) {
					ShapeRenderer.renderLineBox(ps.last(), lineConsumer, bt.box(),
							bt.r(), bt.g(), bt.b(), 1.0f);
				}
				if (drawTracers) {
					drawLine(lineConsumer, mat, ex, ey, ez, cx, cy, cz,
							bt.r(), bt.g(), bt.b(), 1.0f);
				}
			}

			for (ScanResult.EntityTarget et : result.entities) {
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				// Compute the entity center from its live position directly, no
				// allocation — only build the inflated AABB after we know we're
				// actually going to draw the box.
				double bbHalfH = e.getBbHeight() * 0.5;
				double ecX = e.getX();
				double ecY = e.getY() + bbHalfH;
				double ecZ = e.getZ();
				if (forward != null && isOutsideViewCone(forward, ecX, ecY, ecZ, ex, ey, ez)) continue;
				if (drawBoxes) {
					AABB entBox = e.getBoundingBox().inflate(0.02);
					ShapeRenderer.renderLineBox(ps.last(), lineConsumer, entBox,
							et.r(), et.g(), et.b(), 1.0f);
				}
				if (drawTracers) {
					double tx = lerp(tickDelta, e.xOld, e.getX());
					double ty = lerp(tickDelta, e.yOld, e.getY()) + bbHalfH;
					double tz = lerp(tickDelta, e.zOld, e.getZ());
					drawLine(lineConsumer, mat, ex, ey, ez, tx, ty, tz,
							et.r(), et.g(), et.b(), 1.0f);
				}
			}
		}

		ps.popPose();

		// Eagerly flush our pass so depth state from later passes can't affect it.
		if (consumers instanceof MultiBufferSource.BufferSource buffer) {
			buffer.endBatch(renderType);
		}
	}

	/**
	 * View-cone cull. Returns true when the world point at (wx,wy,wz) is either
	 * behind the camera at (cx,cy,cz) or outside a conservative FOV cone around
	 * the camera-forward vector. Targets very close to the camera are always
	 * kept regardless of angle, so a block right at the player's feet is never
	 * dropped just because it's to the side.
	 */
	private static boolean isOutsideViewCone(Vector3f forward,
											  double wx, double wy, double wz,
											  double cx, double cy, double cz) {
		double dx = wx - cx;
		double dy = wy - cy;
		double dz = wz - cz;
		double dot = forward.x * dx + forward.y * dy + forward.z * dz;
		if (dot < -BEHIND_MARGIN) return true; // behind camera
		double d2 = dx * dx + dy * dy + dz * dz;
		if (d2 <= ALWAYS_RENDER_DIST_SQ) return false; // close — always render
		if (dot <= 0) return true; // behind/grace zone but not close — cull
		// cos(angle)² = (forward · v)² / |v|²; skip if below the cone threshold.
		return (dot * dot) < FOV_CONE_COS_SQ * d2;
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
