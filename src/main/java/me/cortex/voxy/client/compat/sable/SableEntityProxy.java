package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.lang.reflect.Method;

/**
 * Stand-in geometry for block entities that are drawn by a renderer instead of being blocks.
 *
 * <p>Sable's propellers are the case that matters: the blades are a {@code BlockEntityRenderer} model
 * that spins every frame, so there is no block to bake and Voxy can never show them at LOD range. The
 * best a voxel LOD store can do is put a small flat disc of a solid block where the propeller is, so a
 * distant ship keeps a recognisable silhouette instead of a hole.</p>
 *
 * <p>Opt-in ({@code sableGhostEntityProxy}) and configurable (block, radius), because the disc is an
 * approximation, not the real thing.</p>
 */
public final class SableEntityProxy {
    private static final Class<?> PROPELLER_BE;
    private static final Method GET_DIRECTION;

    static {
        Class<?> propeller = null;
        Method direction = null;
        try {
            propeller = Class.forName("dev.ryanhcode.sable.api.block.propeller.BlockEntityPropeller");
            direction = propeller.getMethod("getBlockDirection");
        } catch (final Throwable t) {
            propeller = null;
            direction = null;
        }
        PROPELLER_BE = propeller;
        GET_DIRECTION = direction;
    }

    private SableEntityProxy() {}

    public static boolean isPropeller(final BlockEntity blockEntity) {
        return PROPELLER_BE != null && blockEntity != null && PROPELLER_BE.isInstance(blockEntity);
    }

    /** Axis the propeller disc lies in, or null when it cannot be read. */
    public static Direction.Axis discAxis(final BlockEntity blockEntity) {
        try {
            final Object value = GET_DIRECTION.invoke(blockEntity);
            if (value instanceof Direction direction) {
                return direction.getAxis();
            }
        } catch (final Throwable ignored) {
        }
        return null;
    }

    /** The block used for the stand-in disc, resolved from the config string. */
    public static BlockState proxyState() {
        try {
            ResourceLocation id = ResourceLocation.tryParse(VoxyConfig.CONFIG.sableGhostProxyBlock);
            if (id == null) {
                id = ResourceLocation.parse("minecraft:iron_block");
            }
            return BuiltInRegistries.BLOCK.get(id).defaultBlockState();
        } catch (final Throwable t) {
            return null;
        }
    }
}
