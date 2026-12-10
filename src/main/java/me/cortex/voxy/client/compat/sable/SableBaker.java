package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.render.SubLevelRenderData;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Vector3d;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bakes Sable physics sub-levels into Voxy's LOD store.
 *
 * <p>Every bake converts the structure's plot chunks into world-space voxels (using Sable's
 * {@link Pose3dc}, the same transform its own renderer uses) and hands them to
 * {@link SableGhostRegistry}, which owns the Voxy-side bookkeeping. Once baked, the structure is
 * ordinary Voxy geometry: it renders far past the normal view distance, it is stored in Voxy's
 * world DB, and - the point of the exercise - it stays visible after Sable stops tracking or
 * unloads it.</p>
 *
 * <p>Loaded with {@code Class.forName} semantics: only touched from {@link SableBridge} when Sable
 * is actually installed, so Voxy keeps loading on installs without it.</p>
 */
final class SableBaker {
    /** Per-structure state, only on the client thread. */
    private static final Map<UUID, Tracked> TRACKED = new HashMap<>();
    private static final Vector3d TMP = new Vector3d();
    private static final Vector3d[] CORNERS = new Vector3d[8];

    static {
        for (int i = 0; i < CORNERS.length; i++) {
            CORNERS[i] = new Vector3d();
        }
    }

    private static WorldEngine engine;
    private static int biomeId = -1;
    private static long lastScanTick = -1_000_000L;
    private static long lastNodeSweepTick;
    private static int cursor;
    private static boolean warnedNoPlot;
    private static String loadedWorldId;
    private static long lastPersistTick = -1_000_000L;
    private static long bakeNanos;
    /** Top-level node keys that must exist in the renderer for a freshly written ghost. */
    private static final java.util.Queue<Long> PENDING_NODES = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Nodes removed this frame, re-added on the next one (remove+add in one frame cancels out). */
    private static final java.util.Queue<Long> NEXT_FRAME_ADDS = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Per-ghost summary of how many of its sections Voxy actually watches (filled on the render thread). */
    private static final Map<UUID, String> WATCH_SUMMARY = new java.util.concurrent.ConcurrentHashMap<>();
    private static long bakeMaxNanos;
    private static int bakeCount;

    private SableBaker() {}

    private static final class Tracked {
        final UUID id;
        double[] pose;
        boolean baked;
        boolean present = true;
        int missingScans;
        double offsetX;
        double offsetY;
        double offsetZ;
        boolean offsetKnown;
        boolean tooBig;
        boolean errorLogged;
        int offsetFailures;
        double lastError;
        long nextForcedBake;
        int bakes;
        /** Latest bake, kept in memory while the structure is still known to the client. */
        SableGhostRegistry.ShipBake cachedBake;
        double[] cachedPose;
        /** Bumped on every successful bake, compared with {@link #flushedVersion} to know when to write. */
        int cacheVersion;
        int flushedVersion = -1;
        /** Version written to disk, so an unchanged ghost is not rewritten every 30 s. */
        int savedVersion = -1;
        /** Ticks spent close to the player while Sable did not know the structure. */
        long goneTicks;
        /** Game time of the last scan that still had the structure. */
        long lastSeenTick;
        int flushes;
        long hullUntil;
        long lastBakeTick;
        long lastNodeRequestTick;
        long lastForcedChildTick;
        int remeshAttempts;
        long lastRemeshTick;
        double[] bakeVelocity;
        /** Sable still renders this structure itself right now. */
        boolean sableDrawing = true;
        int notDrawingScans;
        /** Distance at which Sable last stopped drawing this structure (learned, used as a guard). */
        double sableCutoff = -1;
        int minBX, minBY, minBZ, maxBX, maxBY, maxBZ;

        Tracked(final UUID id) {
            this.id = id;
        }

        boolean cacheIsFresh() {
            return this.cachedBake != null && this.flushedVersion != this.cacheVersion;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tick
    // ---------------------------------------------------------------------------------------------

    static void tick(final Minecraft minecraft) {
        if (minecraft.level == null) {
            return;
        }
        SableServerRange.tick(minecraft);
        ClientSubLevelContainer container;
        try {
            container = SubLevelContainer.getContainer(minecraft.level);
        } catch (final Throwable t) {
            container = null;
        }
        final WorldEngine currentEngine = WorldIdentifier.ofEngineNullable(minecraft.level);
        final String worldId = currentWorldId(minecraft);
        if (currentEngine != engine || !java.util.Objects.equals(worldId, loadedWorldId)) {
            // Dimension change / world switch: the previous ghost table belongs to the old engine.
            persistGhosts();
            TRACKED.clear();
            engine = currentEngine;
            biomeId = -1;
            loadedWorldId = worldId;
            restoreGhosts(worldId);
        }
        if (engine != null) {
            maybePersistGhosts(minecraft);
        }
        if (container == null || engine == null) {
            return;
        }

        final long gameTime = minecraft.level.getGameTime();
        final int interval = Math.max(1, VoxyConfig.CONFIG.sableBakeIntervalTicks);
        final List<? extends SubLevel> subLevels = container.getAllSubLevels();
        final Set<UUID> seen = new HashSet<>(subLevels.size());
        final Map<UUID, ClientSubLevel> byId = new HashMap<>(subLevels.size());
        for (final SubLevel raw : subLevels) {
            if (raw instanceof ClientSubLevel client && client.getUniqueId() != null) {
                seen.add(client.getUniqueId());
                byId.put(client.getUniqueId(), client);
            }
        }

        // Hand over the moment Sable stops sending a structure, checked on EVERY tick. Waiting for
        // the next bake scan made the ghost appear up to one interval late, which at flight speed is
        // exactly the "ten blocks of nothing" seen in game.
        for (final Tracked tracked : TRACKED.values()) {
            if (seen.contains(tracked.id)) {
                final ClientSubLevel live = byId.get(tracked.id);
                if (live != null) {
                    try {
                        updateHandover(minecraft, live, tracked);
                    } catch (final Throwable ignored) {
                    }
                }
                continue;
            }
            if (!tracked.present) {
                continue;
            }
            flushCache(tracked, !tracked.baked);
            SableGhostRegistry.of(engine).markRemoved(tracked.id);
            if (!tracked.baked && tracked.cachedBake != null) {
                // It was published once but then dropped (near field, or Sable briefly drew it):
                // put it back, otherwise the ship is invisible until it is re-captured.
                flushCache(tracked, true);
            }
            tracked.sableDrawing = false;
            tracked.present = false;
            Logger.info("[Voxy] Sable structure " + tracked.id + " left the client"
                    + (tracked.cachedBake == null ? " (nothing was baked yet - no ghost)" : " - its LOD stays as a ghost"));
        }

        if (gameTime - lastScanTick < interval) {
            return;
        }
        lastScanTick = gameTime;
        int bakesThisScan = 0;
        final int maxBakes = Math.max(1, VoxyConfig.CONFIG.sableMaxBakesPerScan);

        // Round-robin so one huge fleet cannot starve the others.
        final int start = subLevels.isEmpty() ? 0 : Math.floorMod(cursor++, subLevels.size());
        for (int i = 0; i < subLevels.size(); i++) {
            final SubLevel raw = subLevels.get((start + i) % subLevels.size());
            if (!(raw instanceof ClientSubLevel subLevel) || subLevel.isRemoved()) {
                continue;
            }
            final UUID id = subLevel.getUniqueId();
            if (id == null) {
                continue;
            }
            seen.add(id);
            final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
            tracked.present = true;
            tracked.missingScans = 0;
            tracked.lastSeenTick = gameTime;

            final Pose3dc pose;
            try {
                pose = subLevel.renderPose();
            } catch (final Throwable t) {
                continue;
            }
            if (pose == null) {
                continue;
            }
            try {
                if (handleStructure(minecraft, subLevel, pose, tracked, id, maxBakes, bakesThisScan)) {
                    bakesThisScan++;
                }
            } catch (final Throwable t) {
                if (!tracked.errorLogged) {
                    tracked.errorLogged = true;
                    Logger.error("[Voxy] Sable LOD: structure " + id + " could not be baked, skipping it", t);
                }
            }
        }

        pruneProvenGoneGhosts(minecraft, interval);
        auditGhosts(minecraft);
    }

    /**
     * Drops ghosts that are provably stale ("proven gone", the same idea the Xaero's-map Sable addon
     * uses): when the player stands well inside Sable's own tracking range and Sable still does not
     * know the structure, the structure is not merely out of sync - it is gone, so keeping a floating
     * copy of it in the world is wrong. Terrain underneath is restored, so a removed ship does not
     * leave an indestructible hull behind.
     */
    private static void pruneProvenGoneGhosts(final Minecraft minecraft, final int interval) {
        if (engine == null || minecraft.player == null) {
            return;
        }
        final int graceTicks = VoxyConfig.CONFIG.sableGhostPruneTicks;
        if (graceTicks <= 0) {
            return;
        }
        final double radius = provenGoneRadius();
        if (radius <= 0) {
            return;
        }
        final long now = minecraft.level.getGameTime();
        final java.util.Iterator<Map.Entry<UUID, Tracked>> iterator = TRACKED.entrySet().iterator();
        while (iterator.hasNext()) {
            final Tracked tracked = iterator.next().getValue();
            if (tracked.present || tracked.cachedBake == null || tracked.cachedPose == null) {
                tracked.goneTicks = 0;
                continue;
            }
            final double[] pose = tracked.cachedPose;
            final double dx = pose[0] - minecraft.player.getX();
            final double dy = pose[1] - minecraft.player.getY();
            final double dz = pose[2] - minecraft.player.getZ();
            final double distanceSq = dx * dx + dy * dy + dz * dz;
            if (distanceSq > radius * radius) {
                tracked.goneTicks = 0;
                continue;
            }
            // "Proof" requires looking at the place: it only counts as gone when the chunk it was
            // left in is actually loaded on the client. Sable routinely drops a structure from the
            // client for a moment while it is still perfectly alive (its own streaming is not
            // distance-only), so distance alone would delete live ships - which it did.
            if (!minecraft.level.getChunkSource().hasChunk((int) Math.floor(pose[0]) >> 4, (int) Math.floor(pose[2]) >> 4)) {
                tracked.goneTicks = 0;
                continue;
            }
            // And it must have been absent for the whole grace period, not merely "not sent right now".
            if (now - tracked.lastSeenTick < graceTicks) {
                tracked.goneTicks = 0;
                continue;
            }
            tracked.goneTicks += interval;
            if (tracked.goneTicks >= graceTicks) {
                SableGhostRegistry.of(engine).dropShip(tracked.id);
                SableGhostRenderer.drop(tracked.id);
                iterator.remove();
                Logger.info("[Voxy] Sable LOD: ghost " + tracked.id + " is gone from where it was left ("
                        + (int) Math.sqrt(distanceSq) + " blocks away, chunk loaded, no Sable structure for "
                        + (graceTicks / 20) + " s) - removed");
            }
        }
    }

    /** How close the player must be for "Sable does not know it" to mean "it is gone". */
    private static double provenGoneRadius() {
        final int configured = VoxyConfig.CONFIG.sableGhostPruneBlocks;
        if (configured > 0) {
            return configured;
        }
        // Default: comfortably inside Sable's own tracking range, so a structure that still existed
        // would certainly have been re-sent by now.
        return Math.max(32.0, Math.min(96.0, SableServerRange.trackingRange() - 32.0));
    }

    /** @return true when a bake happened (so the per-scan budget is consumed). */
    /**
     * Per-tick hand-over watchdog. In game, Sable stops drawing a structure well before the
     * vanilla/LOD boundary, and at a different distance for every structure (its culling follows the
     * plot chunks, not the vanilla view distance). The only reliable signal is Sable's own render
     * data: when it reports no visible compiled sections, the bridge takes over - the hull fills the
     * band where neither Sable nor Voxy draws, and Voxy draws the ghost past its own boundary.
     */
    private static void updateHandover(final Minecraft minecraft, final ClientSubLevel subLevel, final Tracked tracked) {
        final Pose3dc pose;
        try {
            pose = subLevel.renderPose();
        } catch (final Throwable t) {
            return;
        }
        if (pose == null || minecraft.player == null) {
            return;
        }
        final boolean drawing;
        try {
            final SubLevelRenderData renderData = subLevel.getRenderData();
            drawing = renderData != null && renderData.getVisibleSectionCount() > 0;
        } catch (final Throwable t) {
            return;
        }
        final double dx = pose.position().x() - minecraft.player.getX();
        final double dy = pose.position().y() - minecraft.player.getY();
        final double dz = pose.position().z() - minecraft.player.getZ();
        final double distanceSq = dx * dx + dy * dy + dz * dz;
        if (drawing) {
            tracked.notDrawingScans = 0;
            tracked.sableDrawing = true;
        } else if (++tracked.notDrawingScans >= 3) {
            tracked.sableDrawing = false;
            tracked.sableCutoff = Math.sqrt(distanceSq);
        }
        if (!tracked.sableDrawing && tracked.cachedBake != null && distanceSq > 48.0 * 48.0) {
            flushCache(tracked, !tracked.baked);
        }
    }

    private static boolean handleStructure(final Minecraft minecraft, final ClientSubLevel subLevel,
                                           final Pose3dc pose, final Tracked tracked, final UUID id,
                                           final int maxBakes, final int bakesThisScan) {
        final double distance = horizontalDistanceSq(minecraft, pose);
        final double minChunks = effectiveMinChunks(minecraft);
        final double minDistance = minChunks * 16.0;
        final double dropDistance = Math.max(1.0, minChunks - 2.0) * 16.0;
        final double maxDistance = VoxyConfig.CONFIG.sableBakeMaxChunks > 0
                ? (double) VoxyConfig.CONFIG.sableBakeMaxChunks * 16.0
                : Double.MAX_VALUE;
        final long now = minecraft.level.getGameTime();

        // 1) Always keep a fresh bake in memory while the client still knows the structure. This is
        //    the part that makes the bridge work at all: Sable deletes the client-side sub-level the
        //    moment it leaves the player's range, so baking only "out there" would always be too
        //    late. The bake is NOT written to the world yet - that only happens once the structure
        //    is handed over (or disappears), which is what keeps it from double-drawing at close
        //    range.
        boolean didWork = false;
        if (!tracked.tooBig && bakesThisScan < maxBakes && distance <= maxDistance * maxDistance) {
            final boolean due = tracked.cachedBake == null
                    || !samePose(tracked.cachedPose, pose)
                    || now >= tracked.nextForcedBake;
            if (due && bakeToCache(subLevel, pose, tracked)) {
                tracked.nextForcedBake = now + Math.max(200L, VoxyConfig.CONFIG.sableBakeIntervalTicks * 10L);
                didWork = true;
            }
        }

        // 2) Near field: Sable's own renderer draws it, so there must be no ghost. Two chunks of
        //    hysteresis so a structure hovering on the boundary does not flicker in and out.
        if (distance < dropDistance * dropDistance) {
            if (tracked.baked) {
                SableGhostRegistry.of(engine).dropShip(id);
                SableGhostRenderer.drop(id);
                tracked.baked = false;
            }
            return didWork;
        }

        // 3) Past the hand-over point: show the cached bake as LOD.
        if (distance >= minDistance * minDistance) {
            flushCache(tracked, !tracked.baked);
        }
        return didWork;
    }

    /** Writes the cached bake into Voxy's world storage (idempotent until the next bake). */
    private static void flushCache(final Tracked tracked) {
        flushCache(tracked, false);
    }

    /** @param force write even when the cache was already flushed for this version */
    private static void flushCache(final Tracked tracked, final boolean force) {

        if (!force && !tracked.cacheIsFresh()) {
            return;
        }
        SableGhostRegistry.ShipBake bake = tracked.cachedBake;
        logGhostComposition(tracked, bake);
        double[] pose = tracked.cachedPose;
        // The capture can be up to one bake interval old, which at flight speed is exactly the
        // "ten blocks of nothing" seen in game: Sable stops drawing, the ghost appears where the ship
        // was a moment ago. Extrapolate the capture along its last velocity so the ghost lands where
        // Sable last showed it.
        final double[] shift = predictedShift(tracked);
        if (shift != null) {
            bake = shiftBake(bake, shift);
            pose = new double[]{pose[0] + shift[0], pose[1] + shift[1], pose[2] + shift[2],
                    pose[3], pose[4], pose[5], pose[6]};
        }
        SableGhostRegistry.of(engine).setShipBlocks(tracked.id, bake, pose, tracked.present);
        SableGhostRenderer.build(tracked.id, bake.cellsBySection(), engine.getMapper());
        requestNodes(tracked);
        tracked.remeshAttempts = 0;
        if (tracked.maxBX >= tracked.minBX && pose != null) {
            final double cx = (tracked.minBX + tracked.maxBX) * 0.5;
            final double cz = (tracked.minBZ + tracked.maxBZ) * 0.5;
            final double off = Math.sqrt((cx - pose[0]) * (cx - pose[0]) + (cz - pose[2]) * (cz - pose[2]));
            if (off > 48.0) {
                Logger.warn("[Voxy] Sable LOD: ghost " + tracked.id + " is " + (int) off
                        + " blocks away from its pose - the capture or its transform is wrong");
            }
        }
        tracked.flushedVersion = tracked.cacheVersion;
        tracked.baked = true;
        tracked.pose = pose;
        tracked.flushes++;
        if (tracked.flushes == 1 || tracked.flushes % 60 == 0) {
            Logger.info("[Voxy] Sable LOD: ghost " + tracked.id + " written ("
                    + bake.cellCount() + " cells, "
                    + bake.cellsBySection().size() + " sections) at "
                    + String.format(java.util.Locale.ROOT, "%.1f/%.1f/%.1f", pose[0], pose[1], pose[2])
                    + (shift == null ? "" : String.format(java.util.Locale.ROOT, " (extrapolated %.1f/%.1f/%.1f)",
                    shift[0], shift[1], shift[2]))
                    + (tracked.present ? " [tracked]" : " [gone]"));
        }
    }

    /** Where the structure has moved since the last bake, or null when it is not moving. */
    private static double[] predictedShift(final Tracked tracked) {
        final Minecraft minecraft = Minecraft.getInstance();
        if (tracked.bakeVelocity == null || tracked.lastBakeTick <= 0 || minecraft.level == null) {
            return null;
        }
        final long dt = minecraft.level.getGameTime() - tracked.lastBakeTick;
        if (dt <= 0 || dt > 40) {
            return null;
        }
        final double seconds = dt / 20.0;
        final double dx = Math.clamp(tracked.bakeVelocity[0] * seconds, -64.0, 64.0);
        final double dy = Math.clamp(tracked.bakeVelocity[1] * seconds, -32.0, 32.0);
        final double dz = Math.clamp(tracked.bakeVelocity[2] * seconds, -64.0, 64.0);
        if (Math.abs(dx) < 0.6 && Math.abs(dy) < 0.6 && Math.abs(dz) < 0.6) {
            return null;
        }
        return new double[]{dx, dy, dz};
    }

    /** Moves a captured bake by whole blocks (used for the extrapolated hand-over). */
    private static SableGhostRegistry.ShipBake shiftBake(final SableGhostRegistry.ShipBake bake, final double[] shift) {
        final int dx = (int) Math.round(shift[0]);
        final int dy = (int) Math.round(shift[1]);
        final int dz = (int) Math.round(shift[2]);
        if (dx == 0 && dy == 0 && dz == 0) {
            return bake;
        }
        final Map<Long, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> newSections = new HashMap<>();
        for (final Map.Entry<Long, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> section : bake.cellsBySection().entrySet()) {
            final long key = section.getKey();
            final int sx = sign21((int) (key & 0x1FFFFF));
            final int sy = sign21((int) ((key >> 42) & 0x1FFFFF));
            final int sz = sign21((int) ((key >> 21) & 0x1FFFFF));
            for (final it.unimi.dsi.fastutil.longs.Long2LongMap.Entry cell : section.getValue().long2LongEntrySet()) {
                final int idx = (int) cell.getLongKey();
                final int wx = sx * 16 + (idx & 15) + dx;
                final int wz = sz * 16 + ((idx >> 4) & 15) + dz;
                final int wy = sy * 16 + ((idx >> 8) & 15) + dy;
                final long newKey = ((long) ((wy >> 4) & 0x1FFFFF) << 42)
                        | ((long) ((wz >> 4) & 0x1FFFFF) << 21) | ((wx >> 4) & 0x1FFFFF);
                final int newIdx = ((wy & 15) << 8) | ((wz & 15) << 4) | (wx & 15);
                newSections.computeIfAbsent(newKey, k -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap())
                        .put(newIdx, cell.getLongValue());
            }
        }
        return new SableGhostRegistry.ShipBake(newSections, bake.cellCount());
    }

    private static int sign21(final int v) {
        return (v & 0x100000) != 0 ? v - 0x200000 : v;
    }

    private static boolean samePose(final double[] previous, final Pose3dc pose) {
        return !poseChanged(previous, pose);
    }

    private static double effectiveMinChunks(final Minecraft minecraft) {
        final int configured = VoxyConfig.CONFIG.sableBakeMinChunks;
        if (configured > 0) {
            return configured;
        }
        // Sable's own renderer draws sub-levels inside the client render distance, so that is also
        // the hand-over point: closer than this Sable draws the real thing, farther Voxy draws the
        // baked ghost.
        // Hand over well BEFORE Sable stops drawing: Sable culls a structure as soon as its plot
        // chunks fall out of the client view, which happens at the render distance, while Voxy only
        // picks the ghost up a little later. Flushing at renderDistance - 4 closes that gap: the
        // ghost already exists when Sable disappears, instead of leaving a dead zone where neither
        // renderer draws the ship.
        return Math.max(2, minecraft.options.getEffectiveRenderDistance() - 4);
    }

    private static double horizontalDistanceSq(final Minecraft minecraft, final Pose3dc pose) {
        if (minecraft.player == null) {
            return Double.MAX_VALUE;
        }
        final double dx = pose.position().x() - minecraft.player.getX();
        final double dy = pose.position().y() - minecraft.player.getY();
        final double dz = pose.position().z() - minecraft.player.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean poseChanged(final double[] previous, final Pose3dc pose) {
        if (previous == null) {
            return true;
        }
        final double dx = previous[0] - pose.position().x();
        final double dy = previous[1] - pose.position().y();
        final double dz = previous[2] - pose.position().z();
        // 1 block of movement: anything smaller is invisible at LOD range, rebaking it is wasted work.
        if (dx * dx + dy * dy + dz * dz > 1.0) {
            return true;
        }
        if (previous.length >= 8) {
            final double dot = Math.abs(previous[3] * pose.orientation().x()
                    + previous[4] * pose.orientation().y()
                    + previous[5] * pose.orientation().z()
                    + previous[6] * pose.orientation().w());
            // dot ~ 1 means no rotation; 0.9995 is roughly 3.6 degrees.
            return dot < 0.9995;
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Bake
    // ---------------------------------------------------------------------------------------------

    private static boolean bakeToCache(final ClientSubLevel subLevel, final Pose3dc pose, final Tracked tracked) {
        final LevelPlot plot = subLevel.getPlot();
        if (plot == null) {
            if (!warnedNoPlot) {
                warnedNoPlot = true;
                Logger.warn("[Voxy] Sable sub-level has no plot, skipping LOD bake");
            }
            return false;
        }
        final Mapper mapper = engine.getMapper();
        final int biome = resolveBiomeId(mapper);
        final SableGhostRegistry.ShipBakeBuilder builder = new SableGhostRegistry.ShipBakeBuilder();

        if (!tracked.offsetKnown) {
            resolvePlotOffset(plot, pose, subLevel.boundingBox(), tracked);
        }

        final int maxBlocks = Math.max(1024, VoxyConfig.CONFIG.sableMaxBlocksPerShip);
        final long start = System.nanoTime();
        final BakeCursor cursor = new BakeCursor(builder, mapper, biome, pose, tracked, maxBlocks);

        int chunksRead = 0;
        int holdersSeen = 0;
        java.util.Collection<PlotChunkHolder> holders;
        try {
            holders = plot.getLoadedChunks();
        } catch (final Throwable t) {
            holders = java.util.Collections.emptyList();
        }
        if (holders != null) {
            holdersSeen = holders.size();
            for (final PlotChunkHolder holder : holders) {
                final LevelChunk chunk;
                try {
                    chunk = holder.getChunk();
                } catch (final Throwable t) {
                    continue;
                }
                if (chunk == null) {
                    continue;
                }
                chunksRead++;
                try {
                    if (!bakeChunk(chunk, cursor)) {
                        break;
                    }
                } catch (final Throwable t) {
                    Logger.warn("[Voxy] Sable LOD: could not read a plot chunk (" + t + ")");
                }
            }
        }

        // Some Sable builds keep the holder list server-side only, so fall back to walking the plot's
        // chunk rectangle and asking for chunks directly (bounded, most lookups return null).
        if (chunksRead == 0) {
            final ChunkPos min = plot.getChunkMin();
            final ChunkPos max = plot.getChunkMax();
            if (min != null && max != null) {
                int budget = 8192;
                walk:
                for (int cx = min.x; cx <= max.x; cx++) {
                    for (int cz = min.z; cz <= max.z; cz++) {
                        if (--budget < 0) {
                            break walk;
                        }
                        final LevelChunk chunk;
                        try {
                            chunk = plot.getChunk(new ChunkPos(cx, cz));
                        } catch (final Throwable t) {
                            continue;
                        }
                        if (chunk == null) {
                            continue;
                        }
                        chunksRead++;
                        try {
                            if (!bakeChunk(chunk, cursor)) {
                                break walk;
                            }
                        } catch (final Throwable t) {
                            Logger.warn("[Voxy] Sable LOD: could not read a plot chunk (" + t + ")");
                        }
                    }
                }
            }
        }

        final int blocks = cursor.blocks;
        final boolean overflow = cursor.overflow;

        if (overflow) {
            tracked.tooBig = true;
            Logger.warn("[Voxy] Sable structure " + tracked.id + " exceeds sableMaxBlocksPerShip ("
                    + maxBlocks + ") - LOD bake skipped. Raise the limit in voxy-config.json.");
            return false;
        }
        if (blocks == 0) {
            if (tracked.bakes == 0) {
                Logger.warn("[Voxy] Sable LOD: no blocks found for " + tracked.id
                        + " (plot holders=" + holdersSeen + ", chunks read=" + chunksRead
                        + ", non-empty sections=" + cursor.sections
                        + ", plotChunks=" + plot.getChunkMin() + ".." + plot.getChunkMax() + ")");
            }
            return false;
        }
        if (!validateBounds(subLevel, cursor, tracked)) {
            return false;
        }

        final SableGhostRegistry.ShipBake bake = builder.build();
        tracked.cachedBake = bake;
        tracked.cachedPose = poseArray(pose);
        tracked.minBX = cursor.minX;
        tracked.minBY = cursor.minY;
        tracked.minBZ = cursor.minZ;
        tracked.maxBX = cursor.maxX;
        tracked.maxBY = cursor.maxY;
        tracked.maxBZ = cursor.maxZ;
        if (tracked.cachedPose != null && tracked.lastBakeTick > 0) {
            final long dt = Minecraft.getInstance().level == null ? 0
                    : Minecraft.getInstance().level.getGameTime() - tracked.lastBakeTick;
            if (dt > 0 && dt < 40) {
                tracked.bakeVelocity = new double[]{
                        (tracked.cachedPose[0] - pose.position().x()) / dt * 20.0,
                        (tracked.cachedPose[1] - pose.position().y()) / dt * 20.0,
                        (tracked.cachedPose[2] - pose.position().z()) / dt * 20.0};
            }
        }
        tracked.lastBakeTick = Minecraft.getInstance().level == null ? 0 : Minecraft.getInstance().level.getGameTime();
        tracked.cacheVersion++;
        tracked.bakes++;
        if (tracked.bakes == 1 || tracked.bakes % 50 == 0) {
            Logger.info("[Voxy] Sable LOD: baked " + blocks + " blocks of " + tracked.id
                    + " into " + bake.cellsBySection().size() + " sections in "
                    + ((System.nanoTime() - start) / 1_000_000) + " ms"
                    + (tracked.baked ? " (live ghost)" : " (cached, ghost not shown yet)"));
        }
        return true;
    }

    /**
     * Safety net for the plot-coordinate-space guess: the baked voxels must land on the structure's
     * real, Sable-provided bounding box. A mismatch means the pose was applied in the wrong space;
     * the bake is thrown away (nothing is written to the LOD store) and the other candidate offset is
     * tried next scan.
     */
    private static boolean validateBounds(final ClientSubLevel subLevel, final BakeCursor cursor, final Tracked tracked) {
        final double spanX = cursor.maxX - cursor.minX + 1.0;
        final double spanY = cursor.maxY - cursor.minY + 1.0;
        final double spanZ = cursor.maxZ - cursor.minZ + 1.0;
        final double centerX = cursor.minX + spanX * 0.5;
        final double centerY = cursor.minY + spanY * 0.5;
        final double centerZ = cursor.minZ + spanZ * 0.5;

        boolean invalid = spanX > 8192 || spanY > 8192 || spanZ > 8192;
        final BoundingBox3dc bounds = subLevel.boundingBox();
        if (!invalid && bounds != null) {
            final Vector3d expected = bounds.center(new Vector3d());
            final double dx = centerX - expected.x;
            final double dy = centerY - expected.y;
            final double dz = centerZ - expected.z;
            final double error = Math.sqrt(dx * dx + dy * dy + dz * dz);
            final double tolerance = Math.max(48.0,
                    Math.max(bounds.width(), Math.max(bounds.height(), bounds.width())) * 1.5 + 16.0);
            invalid = error > tolerance;
            if (invalid) {
                tracked.lastError = error;
            }
        }
        if (!invalid) {
            return true;
        }
        tracked.offsetFailures++;
        if (tracked.offsetFailures >= 3) {
            tracked.tooBig = true;
            Logger.error("[Voxy] Sable LOD: giving up on structure " + tracked.id
                    + " - baked voxels do not line up with its bounding box (transform mismatch)");
            return false;
        }
        // Flip the candidate offset and let the next scan try again.
        tracked.offsetX = -tracked.offsetX;
        tracked.offsetZ = -tracked.offsetZ;
        tracked.offsetKnown = true;
        Logger.warn("[Voxy] Sable LOD: structure " + tracked.id + " baked to the wrong place ("
                + String.format(java.util.Locale.ROOT, "%.1f", tracked.lastError)
                + " blocks off) - retrying with the flipped plot offset");
        return false;
    }

    /** Shared mutable state for one structure bake, so the per-chunk work stays allocation free. */
    private static final class BakeCursor {        final SableGhostRegistry.ShipBakeBuilder builder;
        final Mapper mapper;
        final int biomeId;
        final Pose3dc pose;
        final Tracked tracked;
        final int maxBlocks;
        int blocks;
        int sections;
        boolean overflow;
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        final org.joml.Vector3d posePos;
        final org.joml.Vector3d rotPoint;
        final org.joml.Vector3d scale;
        final org.joml.Quaterniond invOrientation;
        final boolean axisAligned;
        final org.joml.Vector3d scratch = new org.joml.Vector3d();
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        BakeCursor(final SableGhostRegistry.ShipBakeBuilder builder, final Mapper mapper, final int biomeId,
                   final Pose3dc pose, final Tracked tracked, final int maxBlocks) {
            this.builder = builder;
            this.mapper = mapper;
            this.biomeId = biomeId;
            this.pose = pose;
            this.tracked = tracked;
            this.maxBlocks = maxBlocks;
            this.posePos = new org.joml.Vector3d(pose.position());
            this.rotPoint = new org.joml.Vector3d(pose.rotationPoint());
            this.scale = new org.joml.Vector3d(pose.scale());
            this.invOrientation = new org.joml.Quaterniond(pose.orientation()).invert();
            this.axisAligned = Math.abs(this.invOrientation.w) > 0.9999;
        }

        void track(final int x, final int y, final int z) {
            if (x < this.minX) this.minX = x;
            if (y < this.minY) this.minY = y;
            if (z < this.minZ) this.minZ = z;
            if (x > this.maxX) this.maxX = x;
            if (y > this.maxY) this.maxY = y;
            if (z > this.maxZ) this.maxZ = z;
        }

        /**
         * Tests a world-space point against the block's real (rotated) volume in plot space.
         * Inverse of the render transform: local = rotationPoint + R^-1 * (world - position) / scale.
         */
        boolean insideBlock(final double wx, final double wy, final double wz,
                            final double blockX, final double blockY, final double blockZ) {
            final org.joml.Vector3d v = this.scratch.set(wx - this.posePos.x, wy - this.posePos.y, wz - this.posePos.z);
            this.invOrientation.transform(v);
            final double sx = this.scale.x == 0.0 ? 1.0 : this.scale.x;
            final double sy = this.scale.y == 0.0 ? 1.0 : this.scale.y;
            final double sz = this.scale.z == 0.0 ? 1.0 : this.scale.z;
            final double lx = this.rotPoint.x + v.x / sx;
            final double ly = this.rotPoint.y + v.y / sy;
            final double lz = this.rotPoint.z + v.z / sz;
            final double eps = 1.0E-4;
            return lx >= blockX - eps && lx <= blockX + 1.0 + eps
                    && ly >= blockY - eps && ly <= blockY + 1.0 + eps
                    && lz >= blockZ - eps && lz <= blockZ + 1.0 + eps;
        }
    }

    /** @return {@code false} when the structure is larger than the configured block budget. */
    private static boolean bakeChunk(final LevelChunk chunk, final BakeCursor cursor) {
        final LevelChunkSection[] sections = chunk.getSections();
        final int minSection = chunk.getLevel().getMinSection();
        final int chunkBlockX = chunk.getPos().x << 4;
        final int chunkBlockZ = chunk.getPos().z << 4;

        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final LevelChunkSection section = sections[sectionIndex];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            cursor.sections++;
            final int sectionY = (minSection + sectionIndex) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final BlockState state = section.getBlockState(x, y, z);
                        if (state.isAir()) {
                            continue;
                        }
                        if (++cursor.blocks > cursor.maxBlocks) {
                            cursor.overflow = true;
                            return false;
                        }
                        emitBlock(cursor, chunkBlockX + x, sectionY + y, chunkBlockZ + z,
                                cursor.mapper.getIdForBlockState(state));
                    }
                }
            }
        }
        return true;
    }

    private static void emitBlock(final BakeCursor cursor, final int blockX, final int blockY, final int blockZ,
                                  final int blockId) {
        final SableGhostRegistry.ShipBakeBuilder builder = cursor.builder;
        final int biomeId = cursor.biomeId;
        final Pose3dc pose = cursor.pose;
        final Tracked tracked = cursor.tracked;
        final double ox = tracked.offsetX;
        final double oy = tracked.offsetY;
        final double oz = tracked.offsetZ;

        // World-space bounds of the rotated block cube.
        int i = 0;
        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    TMP.set(blockX + ox + dx, blockY + oy + dy, blockZ + oz + dz);
                    pose.transformPosition(TMP, CORNERS[i++]);
                }
            }
        }
        double minX = Double.MAX_VALUE;
        double minY = Double.MAX_VALUE;
        double minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        double maxZ = -Double.MAX_VALUE;
        for (final Vector3d corner : CORNERS) {
            minX = Math.min(minX, corner.x);
            minY = Math.min(minY, corner.y);
            minZ = Math.min(minZ, corner.z);
            maxX = Math.max(maxX, corner.x);
            maxY = Math.max(maxY, corner.y);
            maxZ = Math.max(maxZ, corner.z);
        }
        final int x0 = Mth.floor(minX);
        final int y0 = Mth.floor(minY);
        final int z0 = Mth.floor(minZ);
        final int x1 = Mth.floor(maxX - 1.0E-7);
        final int y1 = Mth.floor(maxY - 1.0E-7);
        final int z1 = Mth.floor(maxZ - 1.0E-7);
        final long volume = (long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1);
        cursor.track(x0, y0, z0);
        cursor.track(x1, y1, z1);
        if (volume <= 1) {
            // Axis aligned (or rotated by a multiple of 90 degrees): the block covers exactly one
            // cell, no dilation at all.
            builder.add(x0, y0, z0, blockId, biomeId);
            return;
        }
        if (cursor.axisAligned) {
            // Nearly axis aligned: one cell, at the block's centre. Filling the whole bounding box
            // here is what made one-block-thick wings render two cells thick.
            builder.add(Mth.floor((minX + maxX) * 0.5), Mth.floor((minY + maxY) * 0.5),
                    Mth.floor((minZ + maxZ) * 0.5), blockId, biomeId);
            return;
        }
        // Rotated: test the candidate cells against the block's real (rotated) volume instead of
        // filling its bounding box. A thin wing then becomes a one-cell-thick diagonal instead of
        // a two-cell-thick slab.
        if (volume > 27) {
            builder.add(Mth.floor((minX + maxX) * 0.5), Mth.floor((minY + maxY) * 0.5),
                    Mth.floor((minZ + maxZ) * 0.5), blockId, biomeId);
            return;
        }
        int emitted = 0;
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    if (cursor.insideBlock(x + 0.5, y + 0.5, z + 0.5,
                            blockX + ox, blockY + oy, blockZ + oz)) {
                        builder.add(x, y, z, blockId, biomeId);
                        emitted++;
                    }
                }
            }
        }
        if (emitted == 0) {
            // Fully covered by no cell centre (very thin sliver): fall back to the closest cell so
            // the block is not dropped.
            builder.add(Mth.floor((minX + maxX) * 0.5), Mth.floor((minY + maxY) * 0.5),
                    Mth.floor((minZ + maxZ) * 0.5), blockId, biomeId);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Plot coordinate space detection
    // ---------------------------------------------------------------------------------------------

    /**
     * Sable's plot levels live on a huge chunk grid, and whether the pose expects plot-global or
     * plot-local block coordinates depends on internals we cannot see from the API. Both candidates
     * are cheap to test: transform the plot's bounding box both ways and keep the one that lands on
     * the structure's real (already known, world-space) bounding box.
     */
    private static void resolvePlotOffset(final LevelPlot plot, final Pose3dc pose,
                                          final BoundingBox3dc worldBounds, final Tracked tracked) {
        tracked.offsetKnown = true;
        if (worldBounds == null) {
            return;
        }
        final ChunkPos min = plot.getChunkMin();
        final ChunkPos max = plot.getChunkMax();
        if (min == null) {
            return;
        }
        final int maxX = max == null ? min.x : max.x;
        final int maxZ = max == null ? min.z : max.z;
        final double centerX = ((min.getMinBlockX() + (maxX << 4) + 15) * 0.5);
        final double centerZ = ((min.getMinBlockZ() + (maxZ << 4) + 15) * 0.5);
        final Vector3d boundsCenter = worldBounds.center(new Vector3d());

        final double globalError = horizontalError(pose, centerX, centerZ, 0.0, 0.0, boundsCenter);
        final double localError = horizontalError(pose, centerX, centerZ,
                -min.getMinBlockX(), -min.getMinBlockZ(), boundsCenter);

        if (localError < globalError) {
            tracked.offsetX = -min.getMinBlockX();
            tracked.offsetY = 0.0;
            tracked.offsetZ = -min.getMinBlockZ();
            Logger.info("[Voxy] Sable LOD: plot at " + min + " uses plot-local block coordinates");
        } else {
            tracked.offsetX = 0.0;
            tracked.offsetY = 0.0;
            tracked.offsetZ = 0.0;
        }
    }

    private static double horizontalError(final Pose3dc pose, final double x, final double z,
                                          final double offsetX, final double offsetZ,
                                          final Vector3d expected) {
        TMP.set(x + offsetX, 0.0, z + offsetZ);
        final Vector3d world = pose.transformPosition(TMP, new Vector3d());
        final double dx = world.x - expected.x;
        final double dz = world.z - expected.z;
        return Math.sqrt(dx * dx + dz * dz);
    }

    // ---------------------------------------------------------------------------------------------
    // Misc
    // ---------------------------------------------------------------------------------------------

    private static int resolveBiomeId(final Mapper mapper) {
        if (biomeId >= 0) {
            return biomeId;
        }
        int id = 0;
        try {
            final Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.level != null) {
                final Holder<Biome> plains = minecraft.level.registryAccess()
                        .registryOrThrow(Registries.BIOME)
                        .getHolderOrThrow(Biomes.PLAINS);
                id = mapper.getIdForBiome(plains);
            }
        } catch (final Throwable t) {
            id = 0;
        }
        biomeId = id;
        return id;
    }

    private static double[] poseArray(final Pose3dc pose) {
        return new double[]{pose.position().x(), pose.position().y(), pose.position().z(),
                pose.orientation().x(), pose.orientation().y(), pose.orientation().z(), pose.orientation().w()};
    }

    private static long lastAuditTick = -1_000_000L;

    /**
     * Periodic self-audit: how much of each ghost is still in the LOD store, how far away it is and
     * whether it sits below the terrain surface (a buried ghost can never be seen, no matter how
     * well the bridge works). Logged once a minute so a report can be answered without commands.
     */
    private static void auditGhosts(final Minecraft minecraft) {
        if (engine == null || minecraft.level == null) {
            return;
        }
        final long now = minecraft.level.getGameTime();
        if (now - lastAuditTick < 1200) {
            return;
        }
        lastAuditTick = now;
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null) {
                continue;
            }
            final long present = SableGhostRegistry.of(engine).countCellsPresent(tracked.cachedBake.cellsBySection());
            final double[] pose = tracked.cachedPose;
            if (pose == null || minecraft.player == null) {
                continue;
            }
            final int surface = minecraft.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
                    Mth.floor(pose[0]), Mth.floor(pose[2]));
            final double distance = Math.sqrt(Math.pow(pose[0] - minecraft.player.getX(), 2)
                    + Math.pow(pose[1] - minecraft.player.getY(), 2)
                    + Math.pow(pose[2] - minecraft.player.getZ(), 2));
            Logger.info("[Voxy] Sable LOD: audit " + tracked.id + (tracked.present ? " [tracked]" : " [ghost]")
                    + " cells=" + present + "/" + tracked.cachedBake.cellCount()
                    + " sections=" + tracked.cachedBake.cellsBySection().size()
                    + " dist=" + (int) distance
                    + " y=" + String.format(java.util.Locale.ROOT, "%.0f", pose[1])
                    + " surface=" + surface
                    + (pose[1] < surface - 2 ? " BURIED" : ""));
        }
    }

    /** Bounds of one captured ghost, for the diagnostic overlay. */
    record GhostBox(boolean ghost, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {}

    /** Whether the bridge's own hull should be drawn for this ghost right now. */
    static boolean hullVisible(final UUID id) {
        if (!VoxyConfig.CONFIG.sableGhostHull) {
            return false;
        }
        final Tracked tracked = TRACKED.get(id);
        if (tracked == null || tracked.sableDrawing) {
            return false;
        }
        final Minecraft minecraft = Minecraft.getInstance();
        final double[] pose = tracked.cachedPose;
        if (pose == null || minecraft.player == null) {
            return false;
        }
        final double dx = pose[0] - minecraft.player.getX();
        final double dy = pose[1] - minecraft.player.getY();
        final double dz = pose[2] - minecraft.player.getZ();
        final double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        // The hull only exists for the band between "Sable stopped drawing" and "Voxy starts
        // drawing" (the vanilla render distance). Outside the band one of the two owns the ship:
        // inside, Sable draws the real thing; beyond, Voxy draws the LOD ghost.
        final int configuredMax = VoxyConfig.CONFIG.sableGhostHullMaxBlocks;
        final double lodStart = configuredMax > 0
                ? configuredMax
                : Math.max(32.0, minecraft.options.getEffectiveRenderDistance() * 16.0 + 16.0);
        if (distance >= lodStart) {
            return false;
        }
        // Guard against a stale "Sable is not drawing" flag on the way back: Sable resumes drawing
        // around the distance at which it stopped, so once the player is clearly inside that distance
        // the hull must be gone even if the visible-section count has not caught up yet.
        if (tracked.sableCutoff > 0 && distance < tracked.sableCutoff - 12.0) {
            return false;
        }
        return true;
    }

    static List<GhostBox> ghostBoxes() {
        final List<GhostBox> out = new java.util.ArrayList<>();
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null || tracked.maxBX < tracked.minBX) {
                continue;
            }
            out.add(new GhostBox(!tracked.present, tracked.minBX, tracked.minBY, tracked.minBZ,
                    tracked.maxBX, tracked.maxBY, tracked.maxBZ));
        }
        return out;
    }

    /** Write-path probe: how many of each structure's cells are really in Voxy's store right now. */
    /** Asks the renderer to own every top-level node the ghost touches (render thread drains these). */
    /** Same as requestNodes but without the rate limit; returns how many keys were queued. */
    private static int requestNodesNow(final Tracked tracked) {
        if (tracked.maxBX < tracked.minBX) {
            return 0;
        }
        int count = 0;
        for (int x = tracked.minBX >> 9; x <= tracked.maxBX >> 9; x++) {
            for (int y = tracked.minBY >> 9; y <= tracked.maxBY >> 9; y++) {
                for (int z = tracked.minBZ >> 9; z <= tracked.maxBZ >> 9; z++) {
                    PENDING_NODES.add(me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(4, x, y, z));
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * The renderer watches 32-block level-0 sections, not the 16-block sectors the bake uses, so the
     * watch state has to be sampled on these keys.
     */
    /** Recomputes the block bounds of a capture (restored ghosts have no bake cursor to do it). */
    /**
     * Dumps what a ghost is actually made of: the ship cells only, not the terrain around them. Which
     * blocks win the level-0 mesh is the difference between "the LOD shows the ship" and "the LOD shows
     * the ground the ship stands on".
     */
    private static void logGhostComposition(final Tracked tracked, final SableGhostRegistry.ShipBake bake) {
        try {
            final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap counts = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
            for (final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap cells : bake.cellsBySection().values()) {
                for (final it.unimi.dsi.fastutil.longs.Long2LongMap.Entry entry : cells.long2LongEntrySet()) {
                    final int blockId = Mapper.getBlockId(entry.getLongValue());
                    if (blockId != 0) {
                        counts.addTo(blockId, 1);
                    }
                }
            }
            final java.util.List<it.unimi.dsi.fastutil.ints.Int2IntMap.Entry> list =
                    new java.util.ArrayList<>(counts.int2IntEntrySet());
            list.sort((a, b2) -> Integer.compare(b2.getIntValue(), a.getIntValue()));
            final StringBuilder sb = new StringBuilder("[Voxy] Sable ghost composition " + tracked.id + ": ");
            int shown = 0;
            for (final it.unimi.dsi.fastutil.ints.Int2IntMap.Entry entry : list) {
                if (shown++ >= 10) {
                    break;
                }
                String name = "?";
                try {
                    final var state = engine.getMapper().getBlockStateFromBlockId(entry.getIntKey());
                    name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                } catch (final Throwable ignored) {
                }
                sb.append(name).append("=").append(entry.getIntValue()).append(" ");
            }
            Logger.info(sb.toString());
        } catch (final Throwable t) {
            Logger.warn("[Voxy] Sable ghost composition failed", t);
        }
    }

    private static void updateBounds(final Tracked tracked, final SableGhostRegistry.ShipBake bake) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (final java.util.Map.Entry<Long, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> section
                : bake.cellsBySection().entrySet()) {
            final long key = section.getKey();
            final int sx = sign21((int) (key & 0x1FFFFF)) * 16;
            final int sy = sign21((int) ((key >> 42) & 0x1FFFFF)) * 16;
            final int sz = sign21((int) ((key >> 21) & 0x1FFFFF)) * 16;
            for (final Long cell : section.getValue().keySet()) {
                final int index = (int) (long) cell;
                final int wx = sx + (index & 15);
                final int wz = sz + ((index >> 4) & 15);
                final int wy = sy + ((index >> 8) & 15);
                minX = Math.min(minX, wx);
                minY = Math.min(minY, wy);
                minZ = Math.min(minZ, wz);
                maxX = Math.max(maxX, wx);
                maxY = Math.max(maxY, wy);
                maxZ = Math.max(maxZ, wz);
            }
        }
        if (minX <= maxX) {
            tracked.minBX = minX;
            tracked.minBY = minY;
            tracked.minBZ = minZ;
            tracked.maxBX = maxX;
            tracked.maxBY = maxY;
            tracked.maxBZ = maxZ;
        }
    }

    /**
     * Pushes the child-existence bits for the ghost itself, one level at a time. The engine's own masks
     * can be stale (data restored from disk), and a top-level request that is told "no children" is
     * finished as an empty leaf - the ghost then has no node chain to be rendered from at all.
     */
    private static void pushGhostMasks(final me.cortex.voxy.client.core.VoxyRenderSystem vrs, final Tracked tracked) {
        final java.util.Map<Long, Integer> masks = new java.util.HashMap<>();
        for (final Long l0 : lvl0Keys(tracked)) {
            final int x = sign21((int) (l0 & 0x1FFFFF));
            final int y = sign21((int) ((l0 >> 42) & 0x1FFFFF));
            final int z = sign21((int) ((l0 >> 21) & 0x1FFFFF));
            for (int lvl = 1; lvl <= me.cortex.voxy.common.world.WorldEngine.MAX_LOD_LAYER; lvl++) {
                final int shift = lvl - 1;
                final int bit = ((x >> shift) & 1) | (((y >> shift) & 1) << 2) | (((z >> shift) & 1) << 1);
                final long key = me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(lvl,
                        x >> lvl, y >> lvl, z >> lvl);
                masks.merge(key, 1 << bit, (a, b) -> a | b);
            }
        }
        for (final java.util.Map.Entry<Long, Integer> entry : masks.entrySet()) {
            int mask = entry.getValue();
            try {
                final long key = entry.getKey();
                final int lvl = me.cortex.voxy.common.world.WorldEngine.getLevel(key);
                final var section = engine.acquire(lvl, me.cortex.voxy.common.world.WorldEngine.getX(key),
                        me.cortex.voxy.common.world.WorldEngine.getY(key), me.cortex.voxy.common.world.WorldEngine.getZ(key));
                try {
                    mask |= section.getNonEmptyChildren() & 0xFF;
                } finally {
                    section.release();
                }
            } catch (final Throwable ignored) {
            }
            vrs.forceSableChildChangeRaw(entry.getKey(), mask);
        }
    }

    private static java.util.List<Long> lvl0Keys(final Tracked tracked) {
        final java.util.List<Long> keys = new java.util.ArrayList<>();
        if (tracked.maxBX < tracked.minBX) {
            return keys;
        }
        for (int x = tracked.minBX >> 5; x <= tracked.maxBX >> 5; x++) {
            for (int y = tracked.minBY >> 5; y <= tracked.maxBY >> 5; y++) {
                for (int z = tracked.minBZ >> 5; z <= tracked.maxBZ >> 5; z++) {
                    keys.add(me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(0, x, y, z));
                }
            }
        }
        return keys;
    }

    private static void requestNodes(final Tracked tracked) {
        for (final Long l0 : lvl0Keys(tracked)) {
            SableGhostRegistry.markInteresting(l0);
        }
        final Minecraft minecraft = Minecraft.getInstance();
        final long now = minecraft.level == null ? 0 : minecraft.level.getGameTime();
        if (now - tracked.lastNodeRequestTick < 100) {
            return;
        }
        tracked.lastNodeRequestTick = now;
        if (tracked.maxBX < tracked.minBX) {
            return;
        }
        for (int x = tracked.minBX >> 9; x <= tracked.maxBX >> 9; x++) {
            for (int y = tracked.minBY >> 9; y <= tracked.maxBY >> 9; y++) {
                for (int z = tracked.minBZ >> 9; z <= tracked.maxBZ >> 9; z++) {
                    PENDING_NODES.add(me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(4, x, y, z));
                }
            }
        }
    }

    /** Render thread: forwards the pending node requests to Voxy. */
    static void drainNodeRequests() {
        final var vrs = me.cortex.voxy.client.core.IGetVoxyRenderSystem.getNullable();
        if (vrs == null) {
            return;
        }
        // Sample the watch state every frame, before the early exit: the queues are empty in the
        // steady state, which is exactly when the diagnostics are interesting.
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null) {
                continue;
            }
            int watched = 0;
            int total = 0;
            for (final Long section : lvl0Keys(tracked)) {
                total++;
                if (vrs.sableWatchState(section) != 0) {
                    watched++;
                }
            }
            WATCH_SUMMARY.put(tracked.id, watched + "/" + total + " sections watched");
        }
        // Sections whose events the router drops (never watched because they were empty when the
        // node was built) still have to reach the node tree. Push the change at the TOP-LEVEL node
        // only: NodeManager then works its way down on its own, reading each child's own mask from
        // the engine - which is exactly what happens for a block written into a fresh section.
        final long now = Minecraft.getInstance().level == null ? 0 : Minecraft.getInstance().level.getGameTime();
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null || !tracked.baked || now - tracked.lastForcedChildTick < 20) {
                continue;
            }
            tracked.lastForcedChildTick = now;
            for (int x = tracked.minBX >> 9; x <= tracked.maxBX >> 9; x++) {
                for (int y = tracked.minBY >> 9; y <= tracked.maxBY >> 9; y++) {
                    for (int z = tracked.minBZ >> 9; z <= tracked.maxBZ >> 9; z++) {
                        try {
                            final var node = engine.acquire(me.cortex.voxy.common.world.WorldEngine.MAX_LOD_LAYER, x, y, z);
                            try {
                                vrs.forceSableChildChange(node);
                            } finally {
                                node.release();
                            }
                        } catch (final Throwable ignored) {
                        }
                    }
                }
            }
        }
        Long key;
        // AsyncNodeManager.insertTopLevelNode rebuilds a node that already exists, so one ensure
        // call per node is enough; no remove/add pair and no frame straddling needed.
        // The node rebuild only recreates the tree: a section whose mesh was baked while it was
        // still empty keeps returning that empty mesh from the geometry cache. Feed a world event
        // for each of the ghost's level-0 sections (a few times, a second apart) so the cache entry
        // is dropped and a real mesh is built from the data that is in the store right now.
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null || !tracked.baked || tracked.remeshAttempts >= 5
                    || now - tracked.lastRemeshTick < 20) {
                continue;
            }
            tracked.lastRemeshTick = now;
            tracked.remeshAttempts++;
            for (final Long l0 : lvl0Keys(tracked)) {
                final int sx = sign21((int) (l0 & 0x1FFFFF));
                final int sy = sign21((int) ((l0 >> 42) & 0x1FFFFF));
                final int sz = sign21((int) ((l0 >> 21) & 0x1FFFFF));
                try {
                    final var section = engine.acquire(0, sx, sy, sz);
                    try {
                        vrs.forceSableWorldEvent(section);
                    } finally {
                        section.release();
                    }
                } catch (final Throwable ignored) {
                }
            }
        }
        while ((key = PENDING_NODES.poll()) != null) {
            // Unconditional: insertTopLevelNode rebuilds a node that already exists.
            vrs.forceSableNode(key);
        }
        NEXT_FRAME_ADDS.clear();
        // Periodic self-heal: the very first request can be lost while the renderer is still starting
        // up, and a ghost that missed its node never renders until the ring happens to reach it.
        if (now - lastNodeSweepTick >= 100) {
            lastNodeSweepTick = now;
            for (final Tracked tracked : TRACKED.values()) {
                if (tracked.cachedBake == null || !tracked.baked) {
                    continue;
                }
                requestNodesNow(tracked);
                int dumped = 0;
                for (final Long l0 : lvl0Keys(tracked)) {
                    if (dumped++ >= 4) {
                        break;
                    }
                    vrs.dumpSableChain(l0);
                }
            }
        }
    }

    /**
     * Debug: writes a 16^3 block of gold through the normal ghost path about 96 blocks ahead, above
     * the ground, so it can be checked whether Voxy draws a ghost inside the vanilla render distance
     * at all. Not tied to any Sable structure.
     */
    static java.util.List<String> testBlob() {
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) {
            return java.util.List.of("blob: no player");
        }
        final var player = minecraft.player;
        final double dirX = -Math.sin(Math.toRadians(player.getYRot()));
        final double dirZ = Math.cos(Math.toRadians(player.getYRot()));
        return testBlobAt(16, (int) Math.floor(player.getX() + dirX * 96.0),
                (int) Math.floor(player.getY()) + 6, (int) Math.floor(player.getZ() + dirZ * 96.0));
    }

    /** Debug: same blob, but at the location of the first ghost (to separate data from location). */
    /** Debug: blob 10 blocks beside the first ghost, at the same height (does that Y band render?). */
    static java.util.List<String> testBlobSide() {
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedPose == null) {
                continue;
            }
            final double[] pose = tracked.cachedPose;
            return testBlobAt(8, (int) Math.floor(pose[0]) + 10, (int) Math.floor(pose[1]) + 1,
                    (int) Math.floor(pose[2]));
        }
        return java.util.List.of("blobside: no ghost");
    }

    static java.util.List<String> testBlobAtGhost() {
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedPose == null) {
                continue;
            }
            final double[] pose = tracked.cachedPose;
            return testBlobAt(8, (int) Math.floor(pose[0]) - 4, (int) Math.floor(pose[1]) + 20,
                    (int) Math.floor(pose[2]) - 4);
        }
        return java.util.List.of("blobhere: no ghost to place it at");
    }

    private static java.util.List<String> testBlobAt(final int size, final int cx0, final int cy0, final int cz0) {
        final java.util.List<String> out = new java.util.ArrayList<>();
        final Minecraft minecraft = Minecraft.getInstance();
        if (engine == null || minecraft.level == null) {
            out.add("blob: no engine");
            return out;
        }
        final int cx = cx0 - (cx0 & 15);
        final int cy = cy0 - (cy0 & 15);
        final int cz = cz0 - (cz0 & 15);
        final int blockId = engine.getMapper().getIdForBlockState(
                net.minecraft.world.level.block.Blocks.GOLD_BLOCK.defaultBlockState());
        final Map<Long, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> cells = new HashMap<>();
        long count = 0;
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                for (int z = 0; z < size; z++) {
                    final int wx = cx0 + x;
                    final int wy = cy0 + y;
                    final int wz = cz0 + z;
                    final long key = ((long) ((wy >> 4) & 0x1FFFFF) << 42)
                            | ((long) ((wz >> 4) & 0x1FFFFF) << 21) | ((wx >> 4) & 0x1FFFFF);
                    final int idx = ((wy & 15) << 8) | ((wz & 15) << 4) | (wx & 15);
                    cells.computeIfAbsent(key, k -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap())
                            .put(idx, me.cortex.voxy.common.world.other.Mapper.composeMappingId(
                                    SableGhostRegistry.GHOST_LIGHT, blockId, Math.max(0, biomeId)));
                    count++;
                }
            }
        }
        final UUID id = java.util.UUID.nameUUIDFromBytes("voxy-sable-test-blob".getBytes());
        final SableGhostRegistry.ShipBake bake = new SableGhostRegistry.ShipBake(cells, count);
        final double[] pose = {cx0 + size * 0.5, cy0 + size * 0.5, cz0 + size * 0.5, 0.0, 0.0, 0.0, 1.0};
        SableGhostRegistry.of(engine).setShipBlocks(id, bake, pose, false);
        SableGhostRenderer.build(id, cells, engine.getMapper());
        final Tracked tracked = new Tracked(id);
        tracked.cachedBake = bake;
        tracked.cachedPose = pose;
        tracked.present = false;
        tracked.sableDrawing = false;
        tracked.baked = true;
        tracked.minBX = cx0;
        tracked.minBY = cy0;
        tracked.minBZ = cz0;
        tracked.maxBX = cx0 + size - 1;
        tracked.maxBY = cy0 + size - 1;
        tracked.maxBZ = cz0 + size - 1;
        TRACKED.put(id, tracked);
        requestNodes(tracked);
        out.add("blob: " + count + " cells at " + cx0 + " " + cy0 + " " + cz0
                + " (sections start " + cx + " " + cy + " " + cz + ")");
        return out;
    }

    /** Diagnostics: per-ghost router watch state, i.e. whether Voxy would react to its sections. */
    /** Forces a rebuild of every node a ghost touches (remove now, add next frame). */
    /** Queues a node-chain dump for every level-0 section a ghost touches. */
    static java.util.List<String> dumpChains() {
        final java.util.List<String> out = new java.util.ArrayList<>();
        final var vrs = me.cortex.voxy.client.core.IGetVoxyRenderSystem.getNullable();
        if (vrs == null) {
            out.add("chain: no renderer");
            return out;
        }
        int n = 0;
        for (final Tracked tracked : TRACKED.values()) {
            for (final Long l0 : lvl0Keys(tracked)) {
                vrs.dumpSableChain(l0);
                n++;
            }
        }
        out.add("chain: " + n + " section(s) queued, see the log");
        return out;
    }

    static java.util.List<String> rebuildGhostNodes() {
        final java.util.List<String> out = new java.util.ArrayList<>();
        int nodes = 0;
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake == null) {
                continue;
            }
            tracked.lastNodeRequestTick = 0;
            nodes += requestNodesNow(tracked);
        }
        out.add("rebuild: " + nodes + " node(s) queued, wait a second and check again");
        return out;
    }

    static java.util.List<String> why() {
        final java.util.List<String> out = new java.util.ArrayList<>();
        final var vrs = me.cortex.voxy.client.core.IGetVoxyRenderSystem.getNullable();
        out.add("missed child changes: " + (vrs == null ? "no renderer" : vrs.sableMissedChildChanges()));
        if (TRACKED.isEmpty()) {
            out.add("why: no ghosts tracked");
            return out;
        }
        for (final Tracked tracked : TRACKED.values()) {
            String node = "?";
            if (vrs != null && tracked.cachedBake != null && !tracked.cachedBake.cellsBySection().isEmpty()) {
                final long first = tracked.cachedBake.cellsBySection().keySet().stream().findFirst().orElse(0L);
                final int nx = sign21((int) (first & 0x1FFFFF));
                final int ny = sign21((int) ((first >> 42) & 0x1FFFFF));
                final int nz = sign21((int) ((first >> 21) & 0x1FFFFF));
                final long nodeKey = me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(4,
                        nx >> 5, ny >> 5, nz >> 5);
                node = vrs.isSableNodeKnown(nodeKey) ? "known" : "unknown";
            }
            out.add("    node=" + node);
            if (vrs != null) {
                int l0Watched = 0;
                final java.util.List<Long> keys = lvl0Keys(tracked);
                for (final Long k : keys) {
                    if (vrs.sableWatchState(k) != 0) {
                        l0Watched++;
                    }
                }
                out.add("    lvl0 sections watched: " + l0Watched + "/" + keys.size());
            }
            out.add(tracked.id + (tracked.present ? " [tracked]" : " [ghost]") + ": "
                    + WATCH_SUMMARY.getOrDefault(tracked.id, "not sampled yet (wait a frame)")
                    + ", baked=" + tracked.baked
                    + ", sections=" + (tracked.cachedBake == null ? 0 : tracked.cachedBake.cellsBySection().size()));
        }
        return out;
    }

    static void appendStatus(final List<String> out) {
        out.add("bakes: " + bakeCount + ", avg " + String.format(java.util.Locale.ROOT, "%.2f", bakeCount == 0 ? 0.0 : bakeNanos / 1.0e6 / bakeCount)
                + " ms, max " + String.format(java.util.Locale.ROOT, "%.2f", bakeMaxNanos / 1.0e6) + " ms");
        out.add("tracked structures: " + TRACKED.size() + " (client side)");
        if (engine != null) {
            out.addAll(SableGhostRegistry.of(engine).describe());
        }
    }

    static void appendProbe(final List<String> out) {
        if (engine == null) {
            out.add("probe: no Voxy engine for this level");
            return;
        }
        if (TRACKED.isEmpty()) {
            out.add("probe: nothing tracked yet (no Sable structure has been seen)");
            return;
        }
        final Minecraft minecraft = Minecraft.getInstance();
        for (final Tracked tracked : TRACKED.values()) {
            final double[] pose = tracked.cachedPose;
            final double distance = (pose == null || minecraft.player == null) ? -1 : Math.sqrt(
                    (pose[0] - minecraft.player.getX()) * (pose[0] - minecraft.player.getX())
                            + (pose[1] - minecraft.player.getY()) * (pose[1] - minecraft.player.getY())
                            + (pose[2] - minecraft.player.getZ()) * (pose[2] - minecraft.player.getZ()));
            final String where = distance < 0 ? "" : String.format(java.util.Locale.ROOT, ", dist=%.0f", distance);
            final String bbox = tracked.maxBX < tracked.minBX ? "" : String.format(java.util.Locale.ROOT,
                    ", bbox=%d..%d/%d..%d/%d..%d", tracked.minBX, tracked.maxBX, tracked.minBY,
                    tracked.maxBY, tracked.minBZ, tracked.maxBZ);
            final String flags = ", sable=" + (tracked.sableDrawing ? "drawing" : "idle")
                    + ", hull=" + (hullVisible(tracked.id) ? "on" : "off")
                    + ", baked=" + tracked.baked + ", versions=" + tracked.cacheVersion + "/" + tracked.flushedVersion;
            if (tracked.cachedBake == null) {
                out.add("  " + tracked.id + ": never captured (bakes=" + tracked.bakes + flags + where + ")");
                continue;
            }
            final String state;
            if (tracked.present && !tracked.baked) {
                state = "suppressed near field (" + tracked.cachedBake.cellCount() + " cells cached, nothing written)";
            } else if (!tracked.baked) {
                state = "cached, waiting for the hand-over";
            } else {
                final long present = SableGhostRegistry.of(engine).countCellsPresent(tracked.cachedBake.cellsBySection());
                state = present + "/" + tracked.cachedBake.cellCount() + " cells in the LOD store"
                        + (present == 0 ? "  <-- written earlier but no longer there" : "");
            }
            out.add("  " + tracked.id + (tracked.present ? " [tracked]" : " [ghost]") + ": " + state
                    + ", sections=" + tracked.cachedBake.cellsBySection().size() + flags + bbox + where);
        }
        out.add("tracked structures: " + TRACKED.size() + " (client side)");
        if (engine != null) {
            out.addAll(SableGhostRegistry.of(engine).describe());
        }
    }
    /**
     * Dumps everything needed to tell why a structure is or is not baking: the pose, Sable's own
     * world-space bounds, the plot chunk range, which coordinate space was chosen and the last
     * validation error.
     */
    static void appendDebug(final List<String> out) {
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            out.add("debug: no level loaded");
            return;
        }
        final ClientSubLevelContainer container;
        try {
            container = SubLevelContainer.getContainer(minecraft.level);
        } catch (final Throwable t) {
            out.add("debug: Sable container unavailable (" + t + ")");
            return;
        }
        if (container == null) {
            out.add("debug: Sable has no container for this level");
            return;
        }
        final List<? extends SubLevel> subLevels = container.getAllSubLevels();
        out.add("debug: client sub-levels = " + subLevels.size()
                + ", engine = " + (engine == null ? "none" : "ok")
                + ", min chunks = " + String.format(java.util.Locale.ROOT, "%.1f", effectiveMinChunks(minecraft)));
        final java.util.ArrayList<ClientSubLevel> nearest = new java.util.ArrayList<>();
        for (final SubLevel raw : subLevels) {
            if (raw instanceof ClientSubLevel client) {
                nearest.add(client);
            }
        }
        nearest.sort(java.util.Comparator.comparingDouble(s -> minDistanceSq(minecraft, s)));
        for (int i = 0; i < Math.min(5, nearest.size()); i++) {
            final ClientSubLevel subLevel = nearest.get(i);
            final Tracked tracked = TRACKED.get(subLevel.getUniqueId());
            final Pose3dc pose = subLevel.renderPose();
            final BoundingBox3dc bounds = subLevel.boundingBox();
            final LevelPlot plot = subLevel.getPlot();
            final StringBuilder line = new StringBuilder("  ").append(subLevel.getUniqueId());
            line.append(" dist=").append(String.format(java.util.Locale.ROOT, "%.0f", Math.sqrt(minDistanceSq(minecraft, subLevel))));
            if (pose != null) {
                line.append(" pose=").append(String.format(java.util.Locale.ROOT, "%.1f/%.1f/%.1f",
                        pose.position().x(), pose.position().y(), pose.position().z()));
            } else {
                line.append(" pose=null");
            }
            if (bounds != null) {
                line.append(" bbox=").append(String.format(java.util.Locale.ROOT, "%.0f..%.0f/%.0f..%.0f/%.0f..%.0f",
                        bounds.minX(), bounds.maxX(), bounds.minY(), bounds.maxY(), bounds.minZ(), bounds.maxZ()));
            }
            if (plot != null) {
                final ChunkPos min = plot.getChunkMin();
                final ChunkPos max = plot.getChunkMax();
                line.append(" plotChunks=").append(min).append("..").append(max);
                try {
                    line.append(" loaded=").append(plot.getLoadedChunks().size());
                } catch (final Throwable ignored) {
                }
            }
            if (tracked != null) {
                line.append(" baked=").append(tracked.baked)
                        .append(" present=").append(tracked.present)
                        .append(" cached=").append(tracked.cachedBake != null
                                ? tracked.cachedBake.cellCount() + " cells"
                                : "none")
                        .append(" versions=").append(tracked.cacheVersion).append("/").append(tracked.flushedVersion)
                        .append(" offset=").append(String.format(java.util.Locale.ROOT, "%.0f/%.0f", tracked.offsetX, tracked.offsetZ))
                        .append(" bakes=").append(tracked.bakes);
                if (tracked.offsetFailures > 0) {
                    line.append(" offsetFailures=").append(tracked.offsetFailures)
                            .append(" lastError=").append(String.format(java.util.Locale.ROOT, "%.1f", tracked.lastError));
                }
            } else {
                line.append(" (not tracked yet)");
            }
            out.add(line.toString());
        }

        // Ghosts: structures Sable no longer sends, but whose bake is still in the LOD store.
        int ghosts = 0;
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.present || ghosts++ >= 5) {
                continue;
            }
            out.add("  ghost " + tracked.id
                    + " cached=" + (tracked.cachedBake != null ? tracked.cachedBake.cellCount() + " cells" : "none")
                    + " versions=" + tracked.cacheVersion + "/" + tracked.flushedVersion
                    + " bakes=" + tracked.bakes
                    + (tracked.cachedBake == null ? "  <-- nothing was captured before it left" : ""));
        }
    }

    private static double minDistanceSq(final Minecraft minecraft, final SubLevel subLevel) {
        if (minecraft.player == null) {
            return Double.MAX_VALUE;
        }
        final Pose3dc pose = subLevel.logicalPose();
        final double dx = pose.position().x() - minecraft.player.getX();
        final double dy = pose.position().y() - minecraft.player.getY();
        final double dz = pose.position().z() - minecraft.player.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    static int clearGhosts() {
        final int sections = engine == null ? 0 : SableGhostRegistry.of(engine).sectionCount();
        if (engine != null) {
            SableGhostRegistry.of(engine).clear();
        }
        for (final Tracked tracked : TRACKED.values()) {
            tracked.baked = false;
            tracked.flushedVersion = tracked.cacheVersion;
        }
        SableGhostRenderer.clear();
        return sections;
    }

    static void forceRebake() {
        for (final Tracked tracked : TRACKED.values()) {
            tracked.baked = false;
            tracked.pose = null;
            tracked.tooBig = false;
            tracked.offsetFailures = 0;
            tracked.cachedBake = null;
            tracked.cachedPose = null;
            tracked.flushedVersion = -1;
        }
        lastScanTick = -1_000_000L;
    }

    /**
     * Bakes every structure the client currently knows, ignoring the distance gate - a diagnostic
     * that separates "the bake pipeline is broken" from "the structure was simply too close to be
     * baked". Returns the number of structures baked.
     */
    static int forceBakeNow() {
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || engine == null) {
            return 0;
        }
        final ClientSubLevelContainer container;
        try {
            container = SubLevelContainer.getContainer(minecraft.level);
        } catch (final Throwable t) {
            return 0;
        }
        if (container == null) {
            return 0;
        }
        int baked = 0;
        for (final SubLevel raw : container.getAllSubLevels()) {
            if (!(raw instanceof ClientSubLevel subLevel) || subLevel.isRemoved()) {
                continue;
            }
            final UUID id = subLevel.getUniqueId();
            if (id == null) {
                continue;
            }
            final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
            try {
                final Pose3dc pose = subLevel.renderPose();
                if (pose != null && bakeToCache(subLevel, pose, tracked)) {
                    flushCache(tracked);
                    baked++;
                }
            } catch (final Throwable t) {
                Logger.error("[Voxy] Sable LOD: forced bake of " + id + " failed", t);
            }
        }
        Logger.info("[Voxy] Sable LOD: forced bake of " + baked + " structure(s)");
        return baked;
    }

    // ---------------------------------------------------------------------------------------------
    // Persistence: the ghost table survives world reloads
    // ---------------------------------------------------------------------------------------------

    private static final int GHOST_FORMAT = 1;
    private static final int MAX_PERSIST_SHIPS = 64;
    private static final long MAX_PERSIST_CELLS = 2_000_000L;
    private static final int PERSIST_INTERVAL_TICKS = 600;

    private static String currentWorldId(final Minecraft minecraft) {
        try {
            final WorldIdentifier identifier = WorldIdentifier.of(minecraft.level);
            return identifier == null ? null : identifier.getWorldId();
        } catch (final Throwable t) {
            return null;
        }
    }

    private static Path ghostsFile(final String worldId) {
        final String safe = worldId == null ? "unknown" : worldId.replaceAll("[^A-Za-z0-9._-]", "_");
        return Minecraft.getInstance().gameDirectory.toPath().resolve("voxysable").resolve("ghosts-" + safe + ".nbt");
    }

    private static void maybePersistGhosts(final Minecraft minecraft) {
        if (!VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        final long now = minecraft.level.getGameTime();
        if (now - lastPersistTick < PERSIST_INTERVAL_TICKS) {
            return;
        }
        lastPersistTick = now;
        if (hasPersistableGhosts()) {
            persistGhosts();
        }
    }

    private static boolean hasPersistableGhosts() {
        for (final Tracked tracked : TRACKED.values()) {
            if (tracked.cachedBake != null && tracked.baked) {
                return true;
            }
        }
        return false;
    }

    /** Writes every live ghost's captured cells to {@code <gameDir>/voxysable/ghosts-<world>.nbt}. */
    static void persistGhosts() {
        if (engine == null || loadedWorldId == null || !VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        if (!hasPersistableGhosts()) {
            return;
        }
        long start = System.nanoTime();
        try {
            final CompoundTag root = new CompoundTag();
            root.putInt("format", GHOST_FORMAT);
            root.putString("world", loadedWorldId);
            final ListTag ships = new ListTag();
            long cellsWritten = 0;
            int written = 0;
            for (final Tracked tracked : TRACKED.values()) {
                if (tracked.cachedBake == null || !tracked.baked
                        || tracked.flushedVersion != tracked.cacheVersion
                        || tracked.savedVersion == tracked.flushedVersion) {
                    continue;
                }
                if (written >= MAX_PERSIST_SHIPS || cellsWritten > MAX_PERSIST_CELLS) {
                    Logger.warn("[Voxy] Sable LOD: ghost persist budget reached, the rest only lasts this session");
                    break;
                }
                final CompoundTag ship = new CompoundTag();
                ship.putUUID("id", tracked.id);
                final double[] pose = tracked.cachedPose == null ? new double[7] : tracked.cachedPose;
                ship.putDouble("x", pose[0]);
                ship.putDouble("y", pose[1]);
                ship.putDouble("z", pose[2]);
                ship.putDouble("qx", pose.length > 3 ? pose[3] : 0.0);
                ship.putDouble("qy", pose.length > 4 ? pose[4] : 0.0);
                ship.putDouble("qz", pose.length > 5 ? pose[5] : 0.0);
                ship.putDouble("qw", pose.length > 6 ? pose[6] : 1.0);
                final ListTag sections = new ListTag();
                for (final Map.Entry<Long, Long2LongOpenHashMap> entry : tracked.cachedBake.cellsBySection().entrySet()) {
                    final Long2LongOpenHashMap cells = entry.getValue();
                    if (cells.isEmpty()) {
                        continue;
                    }
                    final int[] indices = new int[cells.size()];
                    final long[] ids = new long[cells.size()];
                    int i = 0;
                    for (final it.unimi.dsi.fastutil.longs.Long2LongMap.Entry cell : cells.long2LongEntrySet()) {
                        indices[i] = (int) cell.getLongKey();
                        ids[i] = cell.getLongValue();
                        i++;
                    }
                    final CompoundTag section = new CompoundTag();
                    section.putLong("k", entry.getKey());
                    section.putIntArray("i", indices);
                    section.putLongArray("v", ids);
                    sections.add(section);
                    cellsWritten += indices.length;
                }
                ship.put("sections", sections);
                ships.add(ship);
                tracked.savedVersion = tracked.flushedVersion;
                written++;
            }
            if (written == 0) {
                return;
            }
            root.put("ships", ships);
            final Path file = ghostsFile(loadedWorldId);
            Files.createDirectories(file.getParent());
            try (OutputStream out = Files.newOutputStream(file)) {
                NbtIo.writeCompressed(root, out);
            }
            Logger.info("[Voxy] Sable LOD: saved " + written + " ghost structure(s), " + cellsWritten
                    + " cells in " + ((System.nanoTime() - start) / 1_000_000) + " ms -> " + file.getFileName());
        } catch (final Throwable t) {
            Logger.error("[Voxy] Sable LOD: failed to save ghosts", t);
        }
    }

    /** Restores previously saved ghosts of this world into the LOD store. */
    private static void restoreGhosts(final String worldId) {
        if (engine == null || worldId == null || !VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        final Path file = ghostsFile(worldId);
        if (!Files.exists(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            final CompoundTag root = NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap());
            if (root.getInt("format") != GHOST_FORMAT) {
                Logger.warn("[Voxy] Sable LOD: ignoring saved ghosts, format " + root.getInt("format") + " is not " + GHOST_FORMAT);
                return;
            }
            final ListTag ships = root.getList("ships", Tag.TAG_COMPOUND);
            int restored = 0;
            for (int i = 0; i < ships.size(); i++) {
                final CompoundTag ship = ships.getCompound(i);
                final UUID id;
                try {
                    id = ship.getUUID("id");
                } catch (final Throwable t) {
                    continue;
                }
                final double[] pose = new double[]{
                        ship.getDouble("x"), ship.getDouble("y"), ship.getDouble("z"),
                        ship.getDouble("qx"), ship.getDouble("qy"), ship.getDouble("qz"), ship.getDouble("qw")};
                final Map<Long, Long2LongOpenHashMap> cellsBySection = new HashMap<>();
                long count = 0;
                final ListTag sections = ship.getList("sections", Tag.TAG_COMPOUND);
                for (int j = 0; j < sections.size(); j++) {
                    final CompoundTag section = sections.getCompound(j);
                    final int[] indices = section.getIntArray("i");
                    final long[] ids = section.getLongArray("v");
                    if (indices.length == 0 || indices.length != ids.length) {
                        continue;
                    }
                    final Long2LongOpenHashMap cells = new Long2LongOpenHashMap(indices.length);
                    for (int k = 0; k < indices.length; k++) {
                        cells.put(indices[k], ids[k]);
                    }
                    cellsBySection.put(section.getLong("k"), cells);
                    count += indices.length;
                }
                if (cellsBySection.isEmpty()) {
                    continue;
                }
                final SableGhostRegistry.ShipBake bake = new SableGhostRegistry.ShipBake(cellsBySection, count);
                SableGhostRegistry.of(engine).setShipBlocks(id, bake, pose, false);
                SableGhostRenderer.build(id, bake.cellsBySection(), engine.getMapper());
                final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
                tracked.cachedBake = bake;
                updateBounds(tracked, bake);
                tracked.cachedPose = pose;
                tracked.cacheVersion++;
                tracked.flushedVersion = tracked.cacheVersion;
                tracked.savedVersion = tracked.flushedVersion;
                tracked.baked = true;
                tracked.present = false;
                restored++;
                tracked.sableDrawing = false;
                // Restored ghosts need the same publishing as freshly captured ones, otherwise
                // nothing asks the renderer for their nodes.
                requestNodes(tracked);
            }
            if (restored > 0) {
                Logger.info("[Voxy] Sable LOD: restored " + restored + " ghost structure(s) from " + file.getFileName());
            }
        } catch (final Throwable t) {
            Logger.error("[Voxy] Sable LOD: failed to read saved ghosts", t);
        }
    }

    static void onLevelUnload() {
        SableGhostRenderer.clear();
        persistGhosts();
        SableServerRange.restore();
        TRACKED.clear();
        engine = null;
        biomeId = -1;
        loadedWorldId = null;
        lastScanTick = -1_000_000L;
        lastPersistTick = -1_000_000L;
    }
}
