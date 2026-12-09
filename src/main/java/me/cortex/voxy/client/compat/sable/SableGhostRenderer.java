package me.cortex.voxy.client.compat.sable;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Draws ghost structures directly, instead of hoping Voxy's LOD section pipeline picks them up.
 *
 * <p>In-game reports showed the captured ghosts sitting in Voxy's store (a wireframe box drawn from
 * the captured cells is visible) while the ships themselves never appear, and only the structure Sable
 * still tracks renders. Rather than fight the LOD renderer, the ghost hull is meshed once from the
 * captured cells (exposed faces only, flat map colours) and drawn in the translucent stage with normal
 * depth testing, so terrain still occludes it and distant ghosts stay visible.</p>
 */
public final class SableGhostRenderer {
    private static final Map<UUID, Mesh> MESHES = new HashMap<>();
    private static final Map<Integer, float[]> COLOURS = new HashMap<>();

    private SableGhostRenderer() {}

    /** Built once per ghost; flat float array of quads, 4 vertices of (x,y,z) each. */
    record Mesh(float[] vertices, float r, float g, float b) {}

    /** (Re)meshes one ghost. Called when its cells are written, on the client thread. */
    static void build(final UUID id, final Map<Long, Long2LongOpenHashMap> cellsBySection, final Mapper mapper) {
        try {
            final LongOpenHashSet occupied = new LongOpenHashSet();
            for (final Map.Entry<Long, Long2LongOpenHashMap> section : cellsBySection.entrySet()) {
                final int[] sec = sectionCoords(section.getKey());
                for (final Long2LongMap.Entry cell : section.getValue().long2LongEntrySet()) {
                    final int idx = (int) cell.getLongKey();
                    final int x = sec[0] * 16 + (idx & 15);
                    final int z = sec[2] * 16 + ((idx >> 4) & 15);
                    final int y = sec[1] * 16 + ((idx >> 8) & 15);
                    occupied.add(pack(x, y, z));
                }
            }
            if (occupied.isEmpty()) {
                MESHES.remove(id);
                return;
            }

            final List<float[]> quads = new ArrayList<>(Math.min(4096, occupied.size() * 3));
            final float[] colour = averageColour(cellsBySection, mapper);
            for (final long key : occupied) {
                final int x = unpackX(key);
                final int y = unpackY(key);
                final int z = unpackZ(key);
                // six neighbours; only the faces that point at air are worth drawing
                if (!occupied.contains(pack(x + 1, y, z))) quads.add(quad(x + 1, y, z, Face.EAST));
                if (!occupied.contains(pack(x - 1, y, z))) quads.add(quad(x, y, z, Face.WEST));
                if (!occupied.contains(pack(x, y + 1, z))) quads.add(quad(x, y + 1, z, Face.UP));
                if (!occupied.contains(pack(x, y - 1, z))) quads.add(quad(x, y, z, Face.DOWN));
                if (!occupied.contains(pack(x, y, z + 1))) quads.add(quad(x, y, z + 1, Face.SOUTH));
                if (!occupied.contains(pack(x, y, z - 1))) quads.add(quad(x, y, z, Face.NORTH));
            }
            if (quads.isEmpty()) {
                MESHES.remove(id);
                return;
            }
            final float[] vertices = new float[quads.size() * 12];
            int i = 0;
            for (final float[] q : quads) {
                System.arraycopy(q, 0, vertices, i, 12);
                i += 12;
            }
            MESHES.put(id, new Mesh(vertices, colour[0], colour[1], colour[2]));
        } catch (final Throwable t) {
            MESHES.remove(id);
        }
    }

    static void drop(final UUID id) {
        MESHES.remove(id);
    }

    static void clear() {
        MESHES.clear();
        COLOURS.clear();
    }

    /** Draws every ghost hull. Camera-relative, straight into the translucent batch. */
    public static void render(final PoseStack poseStack, final MultiBufferSource buffers,
                       final double cameraX, final double cameraY, final double cameraZ) {
        final String mode = VoxyConfig.CONFIG.sableGhostRenderMode;
        if (MESHES.isEmpty() || mode.equals("voxy")) {
            return;
        }
        final VertexConsumer consumer = buffers.getBuffer(RenderType.debugQuads());
        poseStack.pushPose();
        poseStack.translate(-cameraX, -cameraY, -cameraZ);
        final Matrix4f matrix = poseStack.last().pose();
        for (final Map.Entry<UUID, Mesh> entry : MESHES.entrySet()) {
            if (!SableBaker.hullVisible(entry.getKey())) {
                continue;
            }
            final Mesh mesh = entry.getValue();
            final int R = (int) (mesh.r() * 255);
            final int G = (int) (mesh.g() * 255);
            final int B = (int) (mesh.b() * 255);
            final float[] v = mesh.vertices();
            for (int i = 0; i + 11 < v.length; i += 12) {
                consumer.addVertex(matrix, v[i], v[i + 1], v[i + 2]).setColor(R, G, B, 217);
                consumer.addVertex(matrix, v[i + 3], v[i + 4], v[i + 5]).setColor(R, G, B, 217);
                consumer.addVertex(matrix, v[i + 6], v[i + 7], v[i + 8]).setColor(R, G, B, 217);
                consumer.addVertex(matrix, v[i + 9], v[i + 10], v[i + 11]).setColor(R, G, B, 217);
            }
        }
        poseStack.popPose();

    }

    // ---------------------------------------------------------------------------------------------

    private enum Face { EAST, WEST, UP, DOWN, SOUTH, NORTH }

    /** Four corners of one cell face, in world space (block coordinates). */
    private static float[] quad(final int x, final int y, final int z, final Face face) {
        return switch (face) {
            case EAST -> new float[]{x, y, z, x, y, z + 1, x, y + 1, z + 1, x, y + 1, z};
            case WEST -> new float[]{x, y, z, x, y + 1, z, x, y + 1, z + 1, x, y, z + 1};
            case UP -> new float[]{x, y, z, x, y, z + 1, x + 1, y, z + 1, x + 1, y, z};
            case DOWN -> new float[]{x, y, z, x + 1, y, z, x + 1, y, z + 1, x, y, z + 1};
            case SOUTH -> new float[]{x, y, z, x + 1, y, z, x + 1, y + 1, z, x, y + 1, z};
            case NORTH -> new float[]{x, y, z, x, y + 1, z, x + 1, y + 1, z, x + 1, y, z};
        };
    }

    private static int[] sectionCoords(final long key) {
        final int sx = sign21((int) (key & 0x1FFFFF));
        final int sy = sign21((int) ((key >> 42) & 0x1FFFFF));
        final int sz = sign21((int) ((key >> 21) & 0x1FFFFF));
        return new int[]{sx, sy, sz};
    }

    private static int sign21(final int v) {
        return (v & 0x100000) != 0 ? v - 0x200000 : v;
    }

    private static long pack(final int x, final int y, final int z) {
        return ((long) (x & 0x1FFFFF) << 42) | ((long) (z & 0x1FFFFF) << 21) | (y & 0x1FFFFF);
    }

    private static int unpackX(final long key) {
        return sign21((int) ((key >> 42) & 0x1FFFFF));
    }

    private static int unpackY(final long key) {
        return sign21((int) (key & 0x1FFFFF));
    }

    private static int unpackZ(final long key) {
        return sign21((int) ((key >> 21) & 0x1FFFFF));
    }

    /** Average map colour of the structure's blocks, sampled so a big ship stays cheap. */
    private static float[] averageColour(final Map<Long, Long2LongOpenHashMap> cellsBySection, final Mapper mapper) {
        float r = 0.0f;
        float g = 0.0f;
        float b = 0.0f;
        int samples = 0;
        try {
            outer:
            for (final Long2LongOpenHashMap cells : cellsBySection.values()) {
                for (final Long2LongMap.Entry cell : cells.long2LongEntrySet()) {
                    final int blockId = Mapper.getBlockId(cell.getLongValue());
                    if (blockId <= 0) {
                        continue;
                    }
                    final BlockState state = mapper.getBlockStateFromBlockId(blockId);
                    final int col = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                            net.minecraft.core.BlockPos.ZERO).col;
                    r += ((col >> 16) & 0xFF) / 255.0f;
                    g += ((col >> 8) & 0xFF) / 255.0f;
                    b += (col & 0xFF) / 255.0f;
                    if (++samples >= 512) {
                        break outer;
                    }
                }
            }
        } catch (final Throwable ignored) {
        }
        if (samples == 0) {
            return new float[]{0.62f, 0.62f, 0.62f};
        }
        return new float[]{r / samples, g / samples, b / samples};
    }
}
