package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.common.Logger;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets Voxy's LOD store see what a block entity actually looks like.
 *
 * <p>Voxy bakes block <em>states</em>; a block whose appearance lives in its block entity is baked as the
 * generic block (or not at all). That is the whole copycat family: Create's copycats and Copycats+
 * (which is what "camouflage walls" usually come from) both keep the material they pretend to be in the
 * block entity, so distant copies of a ship lose every camouflaged panel.</p>
 *
 * <p>Supported contracts, all reflective so Voxy gains no compile dependency:</p>
 * <ul>
 *   <li>{@code com.copycatsplus.copycats.foundation.copycat.ICopycatBlockEntity} (Copycats+)</li>
 *   <li>{@code com.simibubi.create.content.decoration.copycat.CopycatBlockEntity} (Create)</li>
 *   <li>any block entity exposing {@code hasCustomMaterial()} / {@code getMaterial()} returning a
 *       {@link BlockState} - which covers both of the above and likely other ports</li>
 * </ul>
 */
public final class SableBlockEntityLodCompat {
    private record MaterialAccess(Method getMaterial, Method hasCustomMaterial, Method getConsumedItem) {}

    /** Method handles per block-entity class; null entries mean "not a copycat". */
    private static final Map<Class<?>, MaterialAccess> CACHE = new ConcurrentHashMap<>();
    private static volatile boolean logged;

    private SableBlockEntityLodCompat() {}

    private static MaterialAccess resolve(final Class<?> type) {
        try {
            final Method material = type.getMethod("getMaterial");
            Method custom = null;
            try {
                custom = type.getMethod("hasCustomMaterial");
            } catch (final NoSuchMethodException ignored) {
            }
            Method consumed = null;
            try {
                consumed = type.getMethod("getConsumedItem");
            } catch (final NoSuchMethodException ignored) {
            }
            if (material.getReturnType() == BlockState.class) {
                return new MaterialAccess(material, custom, consumed);
            }
        } catch (final Throwable ignored) {
        }
        return null;
    }

    /**
     * @return the block state a block entity should be baked as, or {@code null} when its appearance is
     *         already fully described by the block state (or no supported copycat API is present).
     */
    public static BlockState overrideFor(final BlockEntity blockEntity) {
        if (blockEntity == null) {
            return null;
        }
        final MaterialAccess access = CACHE.computeIfAbsent(blockEntity.getClass(), SableBlockEntityLodCompat::resolve);
        if (access == null) {
            return null;
        }
        try {
            if (access.hasCustomMaterial() != null && !(boolean) access.hasCustomMaterial().invoke(blockEntity)) {
                return null;
            }
            final Object material = access.getMaterial().invoke(blockEntity);
            if (material instanceof BlockState direct && !direct.isAir()) {
                final BlockState state = direct;
                if (!logged) {
                    logged = true;
                    Logger.info("[Voxy] Copycat block entities will keep their camouflage in the LOD store ("
                            + blockEntity.getClass().getSimpleName() + ")");
                }
                return state;
            }
            // Some copycats only carry an item (the material stack) rather than a state.
            if (access.getConsumedItem() != null) {
                final Object stack = access.getConsumedItem().invoke(blockEntity);
                if (stack instanceof net.minecraft.world.item.ItemStack itemStack && !itemStack.isEmpty()
                        && itemStack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem) {
                    final BlockState state = blockItem.getBlock().defaultBlockState();
                    if (!state.isAir()) {
                        return state;
                    }
                }
            }
        } catch (final Throwable ignored) {
        }
        return null;
    }
}
