package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.WorldEngine;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4i;

/** Conservative screen bounds for the optional Sable near pass. One scratch object per viewport. */
public final class SableViewRegion {
    private final Vector4f corner = new Vector4f();
    private float left, bottom, right, top;
    private boolean full;
    private int lodWidth, lodHeight;

    public boolean update(WorldEngine engine, Viewport<?> view, int radius, boolean curved) {
        var sections = SableGhostRegistry.sectionPositions(engine);
        if (!sections.hasNearby(view.cameraX, view.cameraZ, radius)) return false;
        return project(sections, view.MVP, view.cameraX, view.cameraY, view.cameraZ,
                radius, view.width, view.height, curved);
    }

    boolean project(SableGhostRegistry.SectionPositions sections, Matrix4fc m,
                    double x, double y, double z, int radius, int width, int height, boolean curved) {
        // Curvature moves vertices in the shader. Straight AABBs could clip a bent wing.
        full = curved || width <= 0 || height <= 0 || !m.isFinite();
        if (full) return true;
        left = bottom = 1;
        right = top = -1;
        lodWidth = width;
        lodHeight = height;
        int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
        boolean nearVisible = false;
        for (int i = 0; i < sections.size(); i++) {
            int sx = sections.x(i), sy = sections.y(i), sz = sections.z(i);
            boolean near = Math.abs(sx - cx) <= radius && Math.abs(sz - cz) <= radius;
            // The near switch applies to the entire draw list. Include distant
            // sections in the depth rectangle too, but never let them enable it.
            if (include(m, (float) (sx * 16.0 - x), (float) (sy * 16.0 - y), (float) (sz * 16.0 - z))) {
                nearVisible |= near;
                if (full && nearVisible) break;
            }
        }
        return nearVisible;
    }

    private boolean include(Matrix4fc m, float x, float y, float z) {
        // Section boundaries align with all mip cell sizes through LOD 4.
        // Expand for mesh insets and give TAA jitter a few LOD pixels of guard space.
        float limitX = 1 + 8f / lodWidth, limitY = 1 + 8f / lodHeight;
        int outside = 63;
        boolean crossesEye = false;
        float x0 = 1, y0 = 1, x1 = -1, y1 = -1;
        for (int k = 0; k < 8; ++k) {
            Vector4f v = m.transform(x + ((k & 1) == 0 ? -1 : 17),
                    y + ((k & 2) == 0 ? -1 : 17), z + ((k & 4) == 0 ? -1 : 17), 1, corner);
            if (!v.isFinite()) { full = true; return true; }
            int mask = (v.x < -limitX * v.w ? 1 : 0) | (v.x > limitX * v.w ? 2 : 0)
                    | (v.y < -limitY * v.w ? 4 : 0) | (v.y > limitY * v.w ? 8 : 0)
                    | (v.z < -v.w ? 16 : 0) | (v.z > v.w ? 32 : 0);
            outside &= mask;
            if (v.w <= 0.001f) { crossesEye = true; continue; }
            float u = v.x / v.w, t = v.y / v.w;
            x0 = Math.min(x0, u);
            x1 = Math.max(x1, u);
            y0 = Math.min(y0, t);
            y1 = Math.max(y1, t);
        }
        if (outside != 0) return false;
        if (crossesEye) full = true;
        left = Math.min(left, x0);
        bottom = Math.min(bottom, y0);
        right = Math.max(right, x1);
        top = Math.max(top, y1);
        return true;
    }

    /** Convert NDC bounds after Iris has selected the actual scene viewport. */
    public void rectangle(Vector4i source, Vector4i result) {
        if (full) { result.set(source); return; }
        int w = source.z, h = source.w;
        int dx = 1 + (int) Math.ceil(4.0 * w / lodWidth);
        int dy = 1 + (int) Math.ceil(4.0 * h / lodHeight);
        int x0 = Math.max(0, (int) Math.floor((left + 1) * 0.5 * w) - dx);
        int y0 = Math.max(0, (int) Math.floor((bottom + 1) * 0.5 * h) - dy);
        int x1 = Math.min(w, (int) Math.ceil((right + 1) * 0.5 * w) + dx);
        int y1 = Math.min(h, (int) Math.ceil((top + 1) * 0.5 * h) + dy);
        result.set(source.x + x0, source.y + y0, x1 - x0, y1 - y0);
    }
}
