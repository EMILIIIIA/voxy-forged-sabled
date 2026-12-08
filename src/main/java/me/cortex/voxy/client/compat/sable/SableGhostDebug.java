package me.cortex.voxy.client.compat.sable;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;

import java.util.List;

/**
 * Diagnostic overlay: draws a wireframe box around every captured ghost.
 *
 * <p>It exists to answer one question without a debugger: is a missing airship missing from the
 * <em>data</em> (no box at all) or is it in Voxy's store but not drawn by the LOD pipeline (box
 * present, no ship)? Boxes are drawn from the exact cell bounds the bake produced, so a box means the
 * cells are there.</p>
 */
public final class SableGhostDebug {

    private SableGhostDebug() {}

    public static void render(final PoseStack poseStack, final MultiBufferSource buffers, final double cameraX,
                       final double cameraY, final double cameraZ, final float partialTick) {
        if (!VoxyConfig.CONFIG.sableGhostDebugBoxes) {
            return;
        }
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }
        final List<SableBaker.GhostBox> boxes;
        try {
            boxes = SableBaker.ghostBoxes();
        } catch (final Throwable t) {
            return;
        }
        if (boxes.isEmpty()) {
            return;
        }
        final VertexConsumer lines = buffers.getBuffer(RenderType.lines());
        poseStack.pushPose();
        // Camera-relative rendering: everything is translated by -camera, we are already in world space.
        poseStack.translate(-cameraX, -cameraY, -cameraZ);
        final Matrix4f matrix = poseStack.last().pose();
        for (final SableBaker.GhostBox box : boxes) {
            final AABB aabb = new AABB(box.minX() - 0.05, box.minY() - 0.05, box.minZ() - 0.05,
                    box.maxX() + 1.05, box.maxY() + 1.05, box.maxZ() + 1.05);
            if (box.ghost()) {
                LevelRenderer.renderLineBox(poseStack, lines, aabb, 1.0f, 0.25f, 0.25f, 1.0f);
            } else {
                LevelRenderer.renderLineBox(poseStack, lines, aabb, 0.25f, 0.8f, 1.0f, 1.0f);
            }
        }
        poseStack.popPose();
    }
}
