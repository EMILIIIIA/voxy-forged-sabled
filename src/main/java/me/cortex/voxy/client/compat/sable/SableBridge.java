package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;

import java.util.ArrayList;
import java.util.List;

/**
 * Optional-entry point for the Sable (physics sub-level) LOD bridge.
 *
 * <p>This class deliberately references no Sable types: it only decides whether the bridge should
 * run, isolates failures, and forwards to {@link SableBaker}, which is loaded on first use and only
 * ever executed when Sable is installed. That keeps Voxy completely Sable-free when the mod is
 * absent, without a runtime "no such class" risk.</p>
 */
public final class SableBridge {
    private static Boolean present;
    private static boolean failureLogged;
    private static boolean disabledAfterFailure;
    private static boolean levelLoaded;

    private SableBridge() {}

    public static boolean isPresent() {
        if (present == null) {
            boolean loaded = false;
            try {
                loaded = ModList.get() != null && ModList.get().isLoaded("sable");
            } catch (final Throwable t) {
                loaded = false;
            }
            present = loaded;
            if (loaded) {
                Logger.info("[Voxy] Sable LOD bridge enabled");
            }
        }
        return present;
    }

    public static void tick(final Minecraft minecraft) {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return;
        }
        if (minecraft.level == null) {
            if (levelLoaded) {
                levelLoaded = false;
                onLevelUnload();
            }
            return;
        }
        levelLoaded = true;
        try {
            SableBaker.tick(minecraft);
        } catch (final LinkageError e) {
            // NoClassDefFoundError / NoSuchMethodError / IncompatibleClassChangeError: Sable was
            // removed or its API moved under us, so the bridge can never work - stand down.
            disabledAfterFailure = true;
            Logger.warn("[Voxy] Sable integration disabled - Sable's API does not match (" + e + ")");
        } catch (final Throwable t) {
            // A one-off failure (odd structure, chunk being replaced, ...) must not kill the bridge;
            // the failing structure is skipped and retried on a later scan.
            if (!failureLogged) {
                failureLogged = true;
                Logger.error("[Voxy] Sable LOD bridge hit an error (will keep trying)", t);
            }
        }
    }

    public static void sampleAttachmentFrame(float partialTick) {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) return;
        SableBaker.sampleAttachmentFrame(partialTick);
    }

    /** Called when the client leaves a world so the per-world ghost table is released. */
    public static void onLevelUnload() {
        if (!isPresent()) {
            return;
        }
        try {
            SableBaker.onLevelUnload();
        } catch (final Throwable ignored) {
        }
        SableGhostRegistry.discardAll();
    }

    public static List<String> status() {
        final List<String> out = new ArrayList<>();
        if (!isPresent()) {
            out.add("Sable: not installed (bridge inactive)");
            return out;
        }
        out.add("Sable: installed, bridge " + (VoxyConfig.CONFIG.sableCompat ? "enabled" : "disabled")
                + (disabledAfterFailure ? " (disabled after an error, check the log)" : ""));
        out.add("Bake interval: " + VoxyConfig.CONFIG.sableBakeIntervalTicks + " ticks"
                + (VoxyConfig.CONFIG.sableBakeMinChunks > 0 ? ", publish override " + VoxyConfig.CONFIG.sableBakeMinChunks + " chunks" : "")
                + (VoxyConfig.CONFIG.sableBakeMaxChunks > 0 ? " up to " + VoxyConfig.CONFIG.sableBakeMaxChunks + " chunks" : "")
                + ".");
        try {
            SableBaker.appendStatus(out);
        } catch (final Throwable t) {
            out.add("  (status unavailable: " + t + ")");
        }
        return out;
    }

    public static int clearGhosts() {
        if (!isPresent()) {
            return 0;
        }
        try {
            return SableBaker.clearGhosts();
        } catch (final Throwable t) {
            Logger.error("[Voxy] Failed to clear Sable ghosts", t);
            return 0;
        }
    }

    public static void forceRebake() {
        if (!isPresent()) {
            return;
        }
        try {
            SableBaker.forceRebake();
        } catch (final Throwable t) {
            Logger.error("[Voxy] Failed to force a Sable rebake", t);
        }
    }

    /** Writes the captured ghosts of this world to disk right now. */
    public static void saveGhosts() {
        if (!isPresent()) {
            return;
        }
        try {
            SableBaker.persistGhosts();
        } catch (final Throwable t) {
            Logger.error("[Voxy] Failed to save Sable ghosts", t);
        }
    }
}
