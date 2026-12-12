package me.cortex.voxy.client.core.model;

import net.minecraft.resources.ResourceLocation;

/** Neighbours in the face plane. The two axes are XZ (Y faces), XY (Z) and YZ (X). */
public final class ConnectedTextures {
    private ConnectedTextures() {}

    public static boolean supports(ResourceLocation id) {
        if (!id.getNamespace().equals("create")) return false;
        return switch (id.getPath()) {
            case "brass_casing", "andesite_casing", "copper_casing", "railway_casing",
                    "creative_casing", "refined_radiance_casing", "shadow_steel_casing",
                    "framed_glass", "horizontal_framed_glass", "vertical_framed_glass" -> true;
            default -> false;
        };
    }

    // Each diagonal matters only if both adjoining edges are connected (47 unique masks).
    public static int normalize(int mask) {
        int sides = mask & 15;
        int corners = sides & ((sides >>> 1) | (sides << 3));
        return sides | (mask & (corners << 4));
    }

    public static int bit(int u, int v) {
        if (v == 0) return u < 0 ? 1 : 4;
        if (u == 0) return v < 0 ? 2 : 8;
        if (v < 0) return u < 0 ? 16 : 32;
        return u < 0 ? 128 : 64;
    }

    public static boolean occupied(int axis, int mask, int x, int y, int z) {
        if (x == 0 && y == 0 && z == 0) return true;
        if ((axis == 0 ? y : axis == 1 ? z : x) != 0) return false;
        int u = axis == 2 ? y : x;
        int v = axis == 1 ? y : z;
        return Math.abs(u) <= 1 && Math.abs(v) <= 1 && (mask & bit(u, v)) != 0;
    }
}
