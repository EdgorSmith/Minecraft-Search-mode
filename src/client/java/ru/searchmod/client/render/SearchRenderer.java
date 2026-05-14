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
	/** Behind-camera margin: a block whose projection along the camera-forward axis
	 *  is less than this many blocks is treated as "behind" and culled. Keeps a small
	 *  grace zone so targets right next to the player aren't dropped on jitter. */
	private static final float BEHIND_MARGIN = 1.5f;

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

		// Squared max render distance — anything farther than this from the camera (XZ-plane)
		// is dropped before being submitted to vertex buffers. Acts as a safety net for two
		// real cases the scanner can't catch by itself:
		//   1) Player teleported between the off-thread scan and this render frame; old
		//      targets are still in latestResult and would otherwise render until the next
		//      scan tick.
		//   2) The freshness probe (clientLevel.getBlockState) on a chunk that just
		//      unloaded returns void air which DOES filter — but if the chunk is in some
		//      intermediate state we drop on distance alone.
		double renderDistance = cfg.renderDistanceBlocks > 0
				? cfg.renderDistanceBlocks
				: (cfg.scanRadius > 0 ? cfg.scanRadius : 8) * 16.0 + 8.0;
		double renderDistSq = renderDistance * renderDistance;

		PoseStack ps = ctx.matrices();
		Vec3 camPos = cam.pos;

		// Camera-forward vector in world space: orientation * (0, 0, -1).
		// Used for a cheap "is target behind the camera" cull. A real frustum cull
		// would also clip the sides, but the bulk of the savings come from skipping
		// the half of all targets that are behind the player.
		Vector3f forward = null;
		Quaternionf orient = cam.orientation;
		if (orient != null) {
			forward = new Vector3f(0f, 0f, -1f);
			orient.transform(forward);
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
				if (forward != null && isBehindCamera(forward, cx, cy, cz, ex, ey, ez)) continue;
				// Distance cap: drop ghost outlines from chunks that were valid when scanned
				// but are now far away from the camera (player teleported / sprinted between scans).
				double dxR = cx - ex;
				double dyR = cy - ey;
				double dzR = cz - ez;
				if (dxR * dxR + dyR * dyR + dzR * dzR > renderDistSq) continue;
				// Chunk loaded? An unloaded chunk's getBlockState returns void air which
				// the freshness check below would also catch — but doing hasChunkAt first
				// is cheaper and avoids touching the unloaded-chunk code path entirely.
				if (clientLevel != null && !clientLevel.hasChunkAt(bt.pos())) continue;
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
				AABB entBox = e.getBoundingBox().inflate(0.02);
				double ecX = (entBox.minX + entBox.maxX) * 0.5;
				double ecY = (entBox.minY + entBox.maxY) * 0.5;
				double ecZ = (entBox.minZ + entBox.maxZ) * 0.5;
				if (forward != null && isBehindCamera(forward, ecX, ecY, ecZ, ex, ey, ez)) continue;
				if (drawBoxes) {
					ShapeRenderer.renderLineBox(ps.last(), lineConsumer, entBox,
							et.r(), et.g(), et.b(), 1.0f);
				}
				if (drawTracers) {
					double tx = lerp(tickDelta, e.xOld, e.getX());
					double ty = lerp(tickDelta, e.yOld, e.getY()) + e.getBbHeight() * 0.5;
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

	private static boolean isBehindCamera(Vector3f forward,
										   double wx, double wy, double wz,
										   double cx, double cy, double cz) {
		double dx = wx - cx;
		double dy = wy - cy;
		double dz = wz - cz;
		double dot = forward.x * dx + forward.y * dy + forward.z * dz;
		return dot < -BEHIND_MARGIN;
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
