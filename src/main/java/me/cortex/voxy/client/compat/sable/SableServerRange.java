package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.SableConfig;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;

/**
 * Optional server-side reach for the Sable LOD bridge.
 *
 * <p>Sable only streams a sub-level to players inside {@code sub_level_tracking_range}, so without this
 * the LOD bridge can only bake what the client has already been sent. When
 * {@code sableServerRangeBlocks} is set, the range is raised for as long as a world is loaded (the
 * integrated server's value is changed in memory only - the config file is untouched and the original
 * value is restored on world exit), which lets Sable stream structures out to that distance so the
 * client can bake them.</p>
 *
 * <p>Costs are Sable's: a larger range means more loaded sub-levels, more physics and more network
 * traffic. That is why the default is {@code 0} (off, keep Sable's own setting).</p>
 */
final class SableServerRange {
    private static boolean applied;
    private static double original;

    private SableServerRange() {}

    static void tick(final Minecraft minecraft) {
        final int configured = VoxyConfig.CONFIG.sableServerRangeBlocks;
        if (configured <= 0 || minecraft.getSingleplayerServer() == null || minecraft.level == null) {
            restore();
            return;
        }
        try {
            final double current = SableConfig.SUB_LEVEL_TRACKING_RANGE.getAsDouble();
            if (!applied) {
                original = current;
                applied = true;
            }
            final double wanted = Math.max(original, configured);
            if (current != wanted) {
                SableConfig.SUB_LEVEL_TRACKING_RANGE.set(wanted);
                Logger.info("[Voxy] Sable sub-level tracking range raised to " + wanted
                        + " blocks for the LOD bridge (was " + original + ")");
            }
        } catch (final Throwable t) {
            Logger.warn("[Voxy] Could not raise Sable's sub-level tracking range: " + t);
        }
    }

    static void restore() {
        if (!applied) {
            return;
        }
        applied = false;
        try {
            SableConfig.SUB_LEVEL_TRACKING_RANGE.set(original);
        } catch (final Throwable ignored) {
        }
    }

    /** Sable's current sub-level tracking range, or a sane fallback when it cannot be read. */
    static double trackingRange() {
        try {
            return SableConfig.SUB_LEVEL_TRACKING_RANGE.getAsDouble();
        } catch (final Throwable t) {
            return 320.0;
        }
    }
}
