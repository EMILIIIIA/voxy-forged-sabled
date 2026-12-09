package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.common.Logger;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Method;

/**
 * Lets Voxy's LOD store see what a block entity actually looks like.
 *
 * <p>Voxy bakes block <em>states</em>; a block whose appearance lives in its block entity is baked as
 * the generic block (or not at all). The clearest case is Create's copycat family: the block is a
 * "copycat" and the material it pretends to be is only in the block entity, so distant copies of a
 * ship lose every camouflaged panel.</p>
 *
 * <p>Everything here is reflective and self-disabling, the same pattern as
 * {@code me.cortex.voxy.common.compat.LittleTilesLodCompat}: Voxy gains no compile dependency on
 * Create, and the hook is inert when the mod is absent.</p>
 */
public final class SableBlockEntityLodCompat {
    /** {@code CopycatBlockEntity#getMaterial()} and {@code #hasCustomMaterial()}. */
    private static final Class<?> COPYCAT_BE;
    private static final Method GET_MATERIAL;
    private static final Method HAS_CUSTOM_MATERIAL;
    public static final boolean PRESENT;

    static {
        Class<?> copycat = null;
        Method material = null;
        Method custom = null;
        try {
            copycat = Class.forName("com.simibubi.create.content.decoration.copycat.CopycatBlockEntity");
            material = copycat.getMethod("getMaterial");
            custom = copycat.getMethod("hasCustomMaterial");
        } catch (final Throwable t) {
            copycat = null;
            material = null;
            custom = null;
        }
        COPYCAT_BE = copycat;
        GET_MATERIAL = material;
        HAS_CUSTOM_MATERIAL = custom;
        PRESENT = copycat != null;
        if (PRESENT) {
            Logger.info("[Voxy] Create copycat blocks will keep their camouflage in the LOD store");
        }
    }

    private SableBlockEntityLodCompat() {}

    /**
     * @return the block state a block entity should be baked as, or {@code null} when its appearance is
     *         already fully described by the block state (or the mod is absent).
     */
    public static BlockState overrideFor(final BlockEntity blockEntity) {
        if (!PRESENT || blockEntity == null || !COPYCAT_BE.isInstance(blockEntity)) {
            return null;
        }
        try {
            if (!(boolean) HAS_CUSTOM_MATERIAL.invoke(blockEntity)) {
                return null;
            }
            final Object material = GET_MATERIAL.invoke(blockEntity);
            if (material instanceof BlockState state && !state.isAir()) {
                return state;
            }
        } catch (final Throwable ignored) {
        }
        return null;
    }
}
