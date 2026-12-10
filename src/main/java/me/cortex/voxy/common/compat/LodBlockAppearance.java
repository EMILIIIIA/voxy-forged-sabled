package me.cortex.voxy.common.compat;

import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;

/** Immutable client-side appearance snapshot. A null material denotes an ordinary block state. */
public record LodBlockAppearance(BlockState shape, BlockState material, Map<String, BlockState> parts) {
    public LodBlockAppearance {
        parts = Map.copyOf(parts);
    }

    public static LodBlockAppearance ordinary(BlockState state) {
        return new LodBlockAppearance(state, null, Map.of());
    }
}
