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

import java.util.List;

public final class SearchRenderer {
	/** Behind-camera margin: a block whose projection along the camera-forward axis
	 *  is less than this many blocks is treated as "behind" and culled. Keeps a small
	 *  grace zone so targets right next to the player aren't dropped on jitter. */
	private static final float BEHIND_MARGIN = 1.5f;

	/** Distance (blocks) ahead of the camera at which tracer lines begin. The MC perspective
	 *  near-clip plane is ~0.05, so a line starting exactly at the camera (view-space origin)
	 *  gets clipped before it even reaches the pixel shader and the tracer is invisible. */
	private static final double TRACER_START_OFFSET = 0.2;

	/** Re-used per frame to avoid allocating Vector3f / Quaternionf on the hot path.
	 *  Render is only ever called on the main render thread, so a single static
	 *  instance is fine here. */
	private static final Vector3f FORWARD_SCRATCH = new Vector3f();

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

		// Squared max render distance — anything farther than this from the camera is
		// dropped before being submitted to vertex buffers. Catches two real cases the
		// scanner can't catch by itself: (1) player teleported between scan and frame,
		// (2) freshness probe missed for any reason.
		double renderDistance = cfg.renderDistanceBlocks > 0
				? cfg.renderDistanceBlocks
				: (cfg.scanRadius > 0 ? cfg.scanRadius : 8) * 16.0 + 8.0;
		double renderDistSq = renderDistance * renderDistance;

		PoseStack ps = ctx.matrices();
		Vec3 camPos = cam.pos;

		// Camera-forward vector in world space: orientation * (0, 0, -1). Re-uses a
		// shared scratch instance to keep this code path allocation-free per frame.
		// Unpack into local floats so the hot loop never touches the Vector3f again.
		boolean haveForward = false;
		float fwdX = 0f, fwdY = 0f, fwdZ = 0f;
		Quaternionf orient = cam.orientation;
		if (orient != null) {
			FORWARD_SCRATCH.set(0f, 0f, -1f);
			orient.transform(FORWARD_SCRATCH);
			fwdX = FORWARD_SCRATCH.x;
			fwdY = FORWARD_SCRATCH.y;
			fwdZ = FORWARD_SCRATCH.z;
			haveForward = true;
		}

		ps.pushPose();
		ps.translate(-camPos.x, -camPos.y, -camPos.z);

		RenderType renderType = SearchRenderTypes.lines(cfg.xray);
		VertexConsumer lineConsumer = consumers.getBuffer(renderType);
		Matrix4f mat = ps.last().pose();

		// After the ps.translate() above, world coords become camera-relative. The
		// camera itself sits at (camPos - camPos) = (0,0,0). For tracers we offset the
		// start by TRACER_START_OFFSET along the camera-forward vector so the very first
		// vertex sits in front of the near clip plane (~0.05) — otherwise the line is
		// entirely clipped and the user sees no tracer at all.
		double ex = camPos.x + (haveForward ? fwdX * TRACER_START_OFFSET : 0.0);
		double ey = camPos.y + (haveForward ? fwdY * TRACER_START_OFFSET : 0.0) - 0.1;
		double ez = camPos.z + (haveForward ? fwdZ * TRACER_START_OFFSET : 0.0);

		boolean drawBoxes = cfg.boxes;
		boolean drawTracers = cfg.tracers;

		if (drawBoxes || drawTracers) {
			float tickDelta = drawTracers
					? Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true)
					: 0f;

			List<ScanResult.BlockTarget> blocks = result.blocks;
			int nBlocks = blocks.size();
			for (int i = 0; i < nBlocks; i++) {
				ScanResult.BlockTarget bt = blocks.get(i);
				net.minecraft.core.BlockPos pos = bt.pos();
				double cx = pos.getX() + 0.5;
				double cy = pos.getY() + 0.5;
				double cz = pos.getZ() + 0.5;
				double dxR = cx - ex;
				double dyR = cy - ey;
				double dzR = cz - ez;
				// Distance cap first — cheap, kills the targets that scan radius shouldn't have included.
				if (dxR * dxR + dyR * dyR + dzR * dzR > renderDistSq) continue;
				// Behind camera — reuses dxR/dyR/dzR, no extra math.
				if (haveForward && fwdX * dxR + fwdY * dyR + fwdZ * dzR < -BEHIND_MARGIN) continue;
				// Freshness probe — single getBlockState call covers both "chunk not loaded"
				// (returns air) and "block mined / replaced". A separate hasChunkAt would
				// just be a redundant second chunk lookup.
				if (clientLevel != null) {
					BlockState live = clientLevel.getBlockState(pos);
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

			List<ScanResult.EntityTarget> entTargets = result.entities;
			int nEnts = entTargets.size();
			for (int i = 0; i < nEnts; i++) {
				ScanResult.EntityTarget et = entTargets.get(i);
				Entity e = et.entity();
				if (e == null || !e.isAlive()) continue;
				AABB entBox = e.getBoundingBox().inflate(0.02);
				double ecX = (entBox.minX + entBox.maxX) * 0.5;
				double ecY = (entBox.minY + entBox.maxY) * 0.5;
				double ecZ = (entBox.minZ + entBox.maxZ) * 0.5;
				double dxR = ecX - ex;
				double dyR = ecY - ey;
				double dzR = ecZ - ez;
				if (dxR * dxR + dyR * dyR + dzR * dzR > renderDistSq) continue;
				if (haveForward && fwdX * dxR + fwdY * dyR + fwdZ * dzR < -BEHIND_MARGIN) continue;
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
