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
                Logger.info("[Voxy] Sable detected - sub-level LOD bridge available (/voxy sable)");
            }
        }
        return present;
    }

    /** Queues a node-chain dump for every ghost section (diagnostics). */
    public static java.util.List<String> dumpChains() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("chain: Sable bridge is not active");
        }
        try {
            return SableBaker.dumpChains();
        } catch (final Throwable t) {
            return java.util.List.of("chain failed: " + t);
        }
    }

    /** Forces a rebuild of the nodes the ghosts live in. */
    public static java.util.List<String> rebuildGhostNodes() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("rebuild: Sable bridge is not active");
        }
        try {
            return SableBaker.rebuildGhostNodes();
        } catch (final Throwable t) {
            return java.util.List.of("rebuild failed: " + t);
        }
    }

    /** Diagnostics: whether Voxy watches the ghosts'' sections. */
    public static java.util.List<String> why() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("why: Sable bridge is not active");
        }
        try {
            return SableBaker.why();
        } catch (final Throwable t) {
            return java.util.List.of("why failed: " + t);
        }
    }

    /** Debug: writes the blob at the first ghost''s position, to separate data from location. */
    /** Debug: blob beside the first ghost, at the same height. */
    public static java.util.List<String> testBlobSide() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("blobside: Sable bridge is not active");
        }
        try {
            return SableBaker.testBlobSide();
        } catch (final Throwable t) {
            return java.util.List.of("blobside failed: " + t);
        }
    }

    public static java.util.List<String> testBlobAtGhost() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("blobhere: Sable bridge is not active");
        }
        try {
            return SableBaker.testBlobAtGhost();
        } catch (final Throwable t) {
            return java.util.List.of("blobhere failed: " + t);
        }
    }

    /** Debug: writes a 16^3 gold block through the ghost path ~96 blocks ahead. */
    public static java.util.List<String> testBlob() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return java.util.List.of("blob: Sable bridge is not active");
        }
        try {
            return SableBaker.testBlob();
        } catch (final Throwable t) {
            return java.util.List.of("blob failed: " + t);
        }
    }

    /** Render thread: hands Voxy the node keys of ghosts written since the last frame. */
    public static void drainNodeRequests() {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) {
            return;
        }
        try {
            SableBaker.drainNodeRequests();
        } catch (final Throwable t) {
            if (!failureLogged) {
                failureLogged = true;
                Logger.error("[Voxy] Sable LOD: node request failed, bridge disabled", t);
            }
            disabledAfterFailure = true;
        }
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
        out.add("bake distance: > " + VoxyConfig.CONFIG.sableBakeMinChunks + " chunks"
                + (VoxyConfig.CONFIG.sableBakeMaxChunks > 0 ? " up to " + VoxyConfig.CONFIG.sableBakeMaxChunks + " chunks" : "")
                + ", interval " + VoxyConfig.CONFIG.sableBakeIntervalTicks + " ticks");
        try {
            SableBaker.appendStatus(out);
        } catch (final Throwable t) {
            out.add("  (status unavailable: " + t + ")");
        }
        return out;
    }

    /** Diagnostic dump: pose, bounds, plot range, chosen coordinate space and validation error. */
    public static List<String> debug() {
        final List<String> out = new ArrayList<>();
        if (!isPresent()) {
            out.add("Sable: not installed");
            return out;
        }
        try {
            SableBaker.appendDebug(out);
        } catch (final Throwable t) {
            out.add("debug failed: " + t);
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

    /** Diagnostic: bake every known structure once, ignoring the distance gate. */
    public static int forceBakeNow() {
        if (!isPresent()) {
            return 0;
        }
        try {
            return SableBaker.forceBakeNow();
        } catch (final Throwable t) {
            Logger.error("[Voxy] Forced Sable bake failed", t);
            return 0;
        }
    }

    /** Write-path probe: is each structure's ghost actually in Voxy's store (renderer not involved)? */
    public static List<String> probe() {
        final List<String> out = new ArrayList<>();
        if (!isPresent()) {
            out.add("Sable: not installed");
            return out;
        }
        try {
            SableBaker.appendProbe(out);
        } catch (final Throwable t) {
            out.add("probe failed: " + t);
        }
        return out;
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
