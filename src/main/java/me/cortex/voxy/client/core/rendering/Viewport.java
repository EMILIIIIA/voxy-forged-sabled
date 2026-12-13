package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.gl.GlBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.HiZBuffer;
// TODO: FogParameters removed in Sodium 0.6.x - fog rendering disabled for now
// import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.util.Mth;
import org.joml.*;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;

public abstract class Viewport <A extends Viewport<A>> {
    //public final HiZBuffer2 hiZBuffer = new HiZBuffer2();
    public final HiZBuffer hiZBuffer = new HiZBuffer();
    public int sableVanillaDepthTexture;
    public final SableViewRegion sableRegion = new SableViewRegion();
    public static final int NO_WATER_SECTION = Integer.MIN_VALUE;
    public int distantWaterSection = NO_WATER_SECTION;

    // The dimension sea level is not the waterline of custom flat worlds. Use the
    // loaded camera column only. Never request a chunk or scan a column for this.
    public void updateDistantWater() {
        this.distantWaterSection = NO_WATER_SECTION;
        if (this.modelView.m12() < 0.98f) return;
        var mc = Minecraft.getInstance();
        var level = mc.level;
        if (level == null) return;
        float distance = ChunkBoundRenderer.VANILLA_CULL_DISTANCE;
        if (distance < 0) distance = java.lang.Math.max(mc.options.getEffectiveRenderDistance() * 16 - 16, 16);
        if (this.cameraY < level.getMinBuildHeight() + 17 + distance) return;
        int x = Mth.floor(this.cameraX), z = Mth.floor(this.cameraZ);
        var chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
        if (chunk == null || !chunk.hasPrimedHeightmap(Heightmap.Types.MOTION_BLOCKING)) return;
        int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15);
        if (y < level.getMinBuildHeight() || !beyondWaterSection(this.cameraY, y, distance)) return;
        if (chunk.getFluidState(x, y, z).is(FluidTags.WATER)) this.distantWaterSection = y >> 5;
    }

    static boolean beyondWaterSection(double cameraY, int y, float distance) {
        // Same upper face + 1 margin as Sodium's isWithinRenderDistance and outline.vsh.
        return cameraY >= (y & ~15) + 17 + distance;
    }
    public final org.joml.Vector4i sableSourceViewport = new org.joml.Vector4i();
    public final DepthFramebuffer depthBoundingBuffer = new DepthFramebuffer();

    private static final Field planesField;
    static {
        try {
            planesField = FrustumIntersection.class.getDeclaredField("planes");
            planesField.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    public int width;
    public int height;
    public int frameId;
    public Matrix4f vanillaProjection = new Matrix4f();
    public Matrix4f projection = new Matrix4f();
    public Matrix4f modelView = new Matrix4f();
    public final FrustumIntersection frustum = new FrustumIntersection();
    public final Vector4f[] frustumPlanes;
    public double cameraX;
    public double cameraY;
    public double cameraZ;
    // Disabled for Sodium 0.6.x compatibility - FogParameters no longer exists
    // @Nullable public FogParameters fogParameters;

    public final Matrix4f MVP = new Matrix4f();
    public final Vector3i section = new Vector3i();
    public final Vector3f innerTranslation = new Vector3f();

    protected Viewport() {
        Vector4f[] planes = null;
        try {
             planes = (Vector4f[]) planesField.get(this.frustum);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
        this.frustumPlanes = planes;
    }

    public final void delete() {
        this.delete0();
    }

    protected void delete0() {
        this.hiZBuffer.free();
        this.depthBoundingBuffer.free();
    }

    public A setVanillaProjection(Matrix4fc projection) {
        this.vanillaProjection.set(projection);
        return (A) this;
    }

    public A setProjection(Matrix4f projection) {
        this.projection = projection;
        return (A) this;
    }

    public A setModelView(Matrix4f modelView) {
        this.modelView = modelView;
        return (A) this;
    }

    public A setCamera(double x, double y, double z) {
        this.cameraX = x;
        this.cameraY = y;
        this.cameraZ = z;
        return (A) this;
    }

    public A setScreenSize(int width, int height) {
        this.width = width;
        this.height = height;
        return (A) this;
    }

    // Disabled for Sodium 0.6.x compatibility - FogParameters no longer exists
    /*
    public A setFogParameters(FogParameters fogParameters) {
        this.fogParameters = fogParameters;
        return (A) this;
    }
    */

    public A update() {
        //MVP
        this.projection.mul(this.modelView, this.MVP);

        //Update the frustum
        this.frustum.set(this.MVP, false);

        //Translation vectors
        int sx = Mth.floor(this.cameraX)>>5;
        int sy = Mth.floor(this.cameraY)>>5;
        int sz = Mth.floor(this.cameraZ)>>5;
        this.section.set(sx, sy, sz);

        this.innerTranslation.set(
                (float) (this.cameraX-(sx<<5)),
                (float) (this.cameraY-(sy<<5)),
                (float) (this.cameraZ-(sz<<5)));

        if (this.depthBoundingBuffer.resize(this.width, this.height)) {
            this.depthBoundingBuffer.clear(0.0f);
        }

        return (A) this;
    }

    public abstract GlBuffer getRenderList();
}
