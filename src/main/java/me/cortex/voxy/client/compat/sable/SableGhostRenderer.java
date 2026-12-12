package me.cortex.voxy.client.compat.sable;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Draws ghost structures directly, instead of hoping Voxy's LOD section pipeline picks them up.
 *
 * <p>In-game reports showed the captured ghosts sitting in Voxy's store while the ships themselves
 * never appear, and only the structure Sable still tracks renders. Rather than fight the LOD renderer,
 * the ghost hull is meshed once from the captured cells (exposed faces only) and drawn in the
 * translucent stage with normal depth testing, so terrain still occludes it.</p>
 *
 * <p>Every quad keeps its own block colour plus a per-face shade (top bright, sides darker, bottom
 * darkest), which is what makes the hull read as a shape instead of a flat silhouette.</p>
 */
public final class SableGhostRenderer {
    /** Per-quad layout: 12 floats of position (4 corners) + 3 floats of colour. */
    private static final int QUAD_STRIDE = 15;

    private static final Map<UUID, Mesh> MESHES = new HashMap<>();
    private static final Map<Integer, float[]> COLOURS = new HashMap<>();

    private static final float SHADE_TOP = 1.00f;
    private static final float SHADE_SIDE_X = 0.80f;
    private static final float SHADE_SIDE_Z = 0.68f;
    private static final float SHADE_BOTTOM = 0.55f;

    private SableGhostRenderer() {}

    /** Built once per ghost; a flat array of quads, see {@link #QUAD_STRIDE}. */
    record Mesh(float[] quads, int quadCount) {}

    /** (Re)meshes one ghost. Called when its cells are written, on the client thread. */
    static void build(final UUID id, final Map<Long, Long2LongOpenHashMap> cellsBySection, final Mapper mapper) {
        if (!VoxyConfig.CONFIG.sableGhostHull) return;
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

            final float[] quads = new float[occupied.size() * 6 * QUAD_STRIDE];
            int at = 0;
            for (final long key : occupied) {
                final int x = unpackX(key);
                final int y = unpackY(key);
                final int z = unpackZ(key);
                final float[] colour = colourOf(blockIdAt(cellsBySection, x, y, z), mapper);
                if (!occupied.contains(pack(x + 1, y, z))) {
                    at = putQuad(quads, at, x + 1, y, z, Face.EAST, colour, SHADE_SIDE_X);
                }
                if (!occupied.contains(pack(x - 1, y, z))) {
                    at = putQuad(quads, at, x, y, z, Face.WEST, colour, SHADE_SIDE_X);
                }
                if (!occupied.contains(pack(x, y + 1, z))) {
                    at = putQuad(quads, at, x, y + 1, z, Face.UP, colour, SHADE_TOP);
                }
                if (!occupied.contains(pack(x, y - 1, z))) {
                    at = putQuad(quads, at, x, y, z, Face.DOWN, colour, SHADE_BOTTOM);
                }
                if (!occupied.contains(pack(x, y, z + 1))) {
                    at = putQuad(quads, at, x, y, z + 1, Face.SOUTH, colour, SHADE_SIDE_Z);
                }
                if (!occupied.contains(pack(x, y, z - 1))) {
                    at = putQuad(quads, at, x, y, z, Face.NORTH, colour, SHADE_SIDE_Z);
                }
            }
            if (at == 0) {
                MESHES.remove(id);
                return;
            }
            MESHES.put(id, new Mesh(quads, at / QUAD_STRIDE));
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
        if (!VoxyConfig.CONFIG.sableCompat || MESHES.isEmpty() || !VoxyConfig.CONFIG.sableGhostHull) {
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
            final float[] q = entry.getValue().quads();
            for (int i = 0; i + QUAD_STRIDE - 1 < q.length; i += QUAD_STRIDE) {
                final int r = (int) (q[i + 12] * 255.0f);
                final int g = (int) (q[i + 13] * 255.0f);
                final int b = (int) (q[i + 14] * 255.0f);
                consumer.addVertex(matrix, q[i], q[i + 1], q[i + 2]).setColor(r, g, b, 255);
                consumer.addVertex(matrix, q[i + 3], q[i + 4], q[i + 5]).setColor(r, g, b, 255);
                consumer.addVertex(matrix, q[i + 6], q[i + 7], q[i + 8]).setColor(r, g, b, 255);
                consumer.addVertex(matrix, q[i + 9], q[i + 10], q[i + 11]).setColor(r, g, b, 255);
            }
        }
        poseStack.popPose();
    }

    // ---------------------------------------------------------------------------------------------

    private enum Face { EAST, WEST, UP, DOWN, SOUTH, NORTH }

    private static int putQuad(final float[] out, final int at, final int x, final int y, final int z,
                               final Face face, final float[] colour, final float shade) {
        final float[] corners = switch (face) {
            case EAST -> new float[]{x, y, z, x, y, z + 1, x, y + 1, z + 1, x, y + 1, z};
            case WEST -> new float[]{x, y, z, x, y + 1, z, x, y + 1, z + 1, x, y, z + 1};
            case UP -> new float[]{x, y, z, x, y, z + 1, x + 1, y, z + 1, x + 1, y, z};
            case DOWN -> new float[]{x, y, z, x + 1, y, z, x + 1, y, z + 1, x, y, z + 1};
            case SOUTH -> new float[]{x, y, z, x + 1, y, z, x + 1, y + 1, z, x, y + 1, z};
            case NORTH -> new float[]{x, y, z, x, y + 1, z, x + 1, y + 1, z, x + 1, y, z};
        };
        System.arraycopy(corners, 0, out, at, 12);
        out[at + 12] = colour[0] * shade;
        out[at + 13] = colour[1] * shade;
        out[at + 14] = colour[2] * shade;
        return at + QUAD_STRIDE;
    }

    /** Block id of one occupied cell, resolved from the section it belongs to. */
    private static int blockIdAt(final Map<Long, Long2LongOpenHashMap> cellsBySection, final int x, final int y, final int z) {
        final Long2LongOpenHashMap section = cellsBySection.get(sectionKey(x >> 4, y >> 4, z >> 4));
        if (section == null) {
            return 0;
        }
        final long value = section.getOrDefault(((y & 15) << 8) | ((z & 15) << 4) | (x & 15), 0L);
        return Mapper.getBlockId(value);
    }

    /** Map colour of a block id, cached: ships are built from a handful of block types. */
    private static float[] colourOf(final int blockId, final Mapper mapper) {
        return COLOURS.computeIfAbsent(blockId, id -> {
            try {
                if (id > 0) {
                    final BlockState state = mapper.getBlockStateFromBlockId(id);
                    final int col = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                            net.minecraft.core.BlockPos.ZERO).col;
                    return new float[]{((col >> 16) & 0xFF) / 255.0f, ((col >> 8) & 0xFF) / 255.0f,
                            (col & 0xFF) / 255.0f};
                }
            } catch (final Throwable ignored) {
            }
            return new float[]{0.62f, 0.62f, 0.62f};
        });
    }

    private static long sectionKey(final int sx, final int sy, final int sz) {
        return ((long) (sy & 0x1FFFFF) << 42) | ((long) (sz & 0x1FFFFF) << 21) | (sx & 0x1FFFFF);
    }

    private static int[] sectionCoords(final long key) {
        return new int[]{sign21((int) (key & 0x1FFFFF)), sign21((int) ((key >> 42) & 0x1FFFFF)),
                sign21((int) ((key >> 21) & 0x1FFFFF))};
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
}
