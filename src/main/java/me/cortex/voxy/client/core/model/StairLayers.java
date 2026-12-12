package me.cortex.voxy.client.core.model;

import net.minecraft.resources.ResourceLocation;

/** Orthographic views of a stair can contain two disjoint planes facing the same way. */
final class StairLayers {
    private StairLayers() {}

    static boolean matches(ResourceLocation key) {
        String name = key.getPath();
        return switch (key.getNamespace()) {
            case "copycats" -> name.equals("copycat_stairs") || name.equals("copycat_vertical_stairs");
            case "sim_copycats" -> name.endsWith("_copycat_stairs");
            default -> false;
        };
    }

    // The orthographic capture maps one block to half the 24-bit depth range.
    // Keep the outer pixels on the normal face. Return only the recessed treads/risers.
    static ColourDepthTextureData[] split(ColourDepthTextureData[] outer, int mode) {
        ColourDepthTextureData[] inset = null;
        for (int face = 0; face < 6; face++) {
            var src = outer[face];
            int[] depth = src.depth();
            int count = 0, recessed = 0;
            boolean compatible = true;
            for (int i = 0; i < depth.length; i++) {
                if (!TextureUtils.wasPixelWritten(src, mode, i)) continue;
                int d = depth[i] >>> 8;
                count++;
                if (Math.abs(d - (1 << 22)) <= (1 << 18)) recessed++;
                else if (d > (1 << 18)) {
                    compatible = false;
                    break;
                }
            }
            // A single plane already has an unambiguous depth. Leave unusual resource packs alone.
            if (!compatible || recessed == 0 || recessed == count) continue;
            if (inset == null) inset = new ColourDepthTextureData[6];
            int[] front = src.colour().clone(), frontZ = depth.clone();
            int[] back = new int[depth.length], backZ = new int[depth.length];
            for (int i = 0; i < depth.length; i++) {
                if (TextureUtils.wasPixelWritten(src, mode, i) && (depth[i] >>> 8) > (1 << 21)) {
                    back[i] = front[i];
                    backZ[i] = depth[i];
                    front[i] = frontZ[i] = 0;
                }
            }
            // Construct after masking: the texture records cache the hash used by the model atlas.
            outer[face] = new ColourDepthTextureData(front, frontZ, src.width(), src.height());
            inset[face] = new ColourDepthTextureData(back, backZ, src.width(), src.height());
        }
        if (inset != null) {
            for (int face = 0; face < 6; face++) {
                if (inset[face] != null) continue;
                var src = outer[face];
                int size = src.colour().length;
                inset[face] = new ColourDepthTextureData(new int[size], new int[size], src.width(), src.height());
            }
        }
        return inset;
    }
}
