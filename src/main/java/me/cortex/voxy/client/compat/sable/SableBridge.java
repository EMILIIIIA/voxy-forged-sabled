package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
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
@EventBusSubscriber(modid = "voxy", value = Dist.CLIENT)
public final class SableBridge {
    private static Boolean present;
    private static boolean failureLogged;
    private static boolean disabledAfterFailure;
    private static ClientLevel activeLevel;
    private static ClientLevel checkedInactiveLevel;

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
        ClientLevel level = minecraft.level;
        boolean enabled = isPresent() && !disabledAfterFailure && VoxyConfig.CONFIG.sableCompat;
        if (activeLevel != null && (level != activeLevel || !enabled)) detach(level == activeLevel);
        if (level == null) {
            checkedInactiveLevel = null;
            return;
        }
        if (!enabled) {
            // A crash can leave tagged voxels even when the next launch has Sable switched off.
            if (checkedInactiveLevel != level) {
                try {
                    var engine = WorldIdentifier.ofEngineNullable(level);
                    if (engine == null) return;
                    checkedInactiveLevel = level;
                    SableGhostStore.open(engine, WorldIdentifier.of(level).getWorldId());
                } catch (Exception e) {
                    Logger.error("[Voxy] Failed to recover inactive Sable ghosts", e);
                }
            }
            return;
        }
        checkedInactiveLevel = null;
        activeLevel = level;
        try {
            SableBaker.tick(minecraft);
        } catch (final LinkageError e) {
            // NoClassDefFoundError / NoSuchMethodError / IncompatibleClassChangeError: Sable was
            // removed or its API moved under us, so the bridge can never work - stand down.
            disabledAfterFailure = true;
            detach(true);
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

    @SubscribeEvent
    public static void onEntityJoin(EntityJoinLevelEvent event) {
        if (activeLevel == null || event.getLevel() != activeLevel || !Minecraft.getInstance().isSameThread()
                || !VoxyConfig.CONFIG.sableCompat || VoxyConfig.CONFIG.sablePeriodicRefresh) return;
        try {
            SableBaker.onAttachmentJoin(event.getEntity());
        } catch (RuntimeException | LinkageError failure) {
            if (!failureLogged) {
                failureLogged = true;
                Logger.error("[Voxy] Failed to retire a restored Sable attachment", failure);
            }
        }
    }

    public static void sampleAttachmentFrame(float partialTick) {
        if (!isPresent() || disabledAfterFailure || !VoxyConfig.CONFIG.sableCompat) return;
        SableBaker.sampleAttachmentFrame(partialTick);
    }

    // Restore terrain before the disconnect hook shuts down Voxy. Also covers dimension changes.
    @SubscribeEvent
    public static void onUnload(LevelEvent.Unload event) {
        if (event.getLevel() == activeLevel) onLevelUnload();
        if (event.getLevel() == checkedInactiveLevel) checkedInactiveLevel = null;
    }

    public static void onLevelUnload() {
        detach(false);
    }

    private static void detach(boolean refreshRenderer) {
        if (activeLevel == null) return;
        activeLevel = null;
        try {
            SableBaker.onLevelUnload(refreshRenderer);
        } catch (final Throwable t) {
            Logger.error("[Voxy] Failed to detach Sable ghosts", t);
        }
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
            return -1;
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
