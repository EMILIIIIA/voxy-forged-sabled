package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelObserver;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import me.cortex.voxy.common.compat.BlockEntityLodOverrides;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.joml.Matrix4x3d;
import org.joml.Vector3d;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
    private static final Map<UUID, Attachment> ATTACHMENTS = new HashMap<>();
    private static final LinkedHashSet<UUID> PENDING_SWIVELS = new LinkedHashSet<>();
    private static final int ATTACHMENT_LIMIT = 128;
    private static final int ATTACHMENT_BLOCK_LIMIT = 8192;
    private static long nextAttachmentScan;

    private static WorldEngine engine;
    private static int biomeId = -1;
    private static long lastScanTick = -1_000_000L;
    private static int cursor;
    private static int scanAttempts;
    private static int scanSuccesses;
    private static long totalAttempts;
    private static long totalSuccesses;
    private static boolean warnedNoPlot;
    // Sable 2.0.6 has addObserver but no removeObserver. Never retain an old world here.
    private static final java.util.Set<ClientSubLevelContainer> OBSERVED =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static ClientSubLevelContainer activeContainer;
    private static final LinkedHashSet<UUID> manualCaptures = new LinkedHashSet<>();
    private static final Map<UUID, LinkedHashSet<UUID>> detachedAttachments = new HashMap<>();
    private static long unloadAttempts, unloadSuccesses;
    private static SableUnloadWriter unloadWriter;
    private static String loadedWorldId;
    private static SableGhostStore store;
    private static long lastPersistTick = -1_000_000L;
    private static boolean dirtyGhostFile;
    private static SableSnapshotWriter snapshotWriter;

    private SableBaker() {}

    private static final class Attachment {
        final UUID id;
        final UUID parent;
        final Entity entity;
        ClientSubLevel parentView;
        final net.minecraft.core.BlockPos controller;
        List<SableAttachments.Cell> cells;
        Matrix4x3d transform;
        Matrix4x3d lastOwnerPlot;
        int missingTicks;
        long nextSnapshot;
        long nextLodUpdate;
        Matrix4x3d publishedTransform;
        boolean cellsChanged;
        boolean sampledFrame;

        Attachment(UUID parent, Entity entity, net.minecraft.core.BlockPos controller, List<SableAttachments.Cell> cells, long now) {
            this.id = entity.getUUID();
            this.parent = parent;
            this.entity = entity;
            this.controller = controller;
            this.cells = cells;
            this.nextSnapshot = now + 40;
        }
    }

    private static final class Tracked {
        final UUID id;
        double[] pose;
        boolean baked;
        UUID attachmentParent;
        boolean legacySnapshot;
        boolean swivel;
        List<SableAttachments.Cell> swivelCells;
        Matrix4x3d latestSwivelTransform;
        double[] latestSwivelPose;
        boolean present = true;
        double offsetX;
        double offsetZ;
        boolean offsetKnown;
        double alternateX;
        double alternateZ;
        boolean tooBig;
        boolean errorLogged;
        boolean plotReadFailed;
        int offsetFailures;
        double lastError;
        // Null until a live capture succeeds, including after a disk restore or manual rebake.
        Map<Long, ChunkStamp> capturedChunks;
        // Plot-relative coordinates survive plot relocation. Only require previously occupied chunks.
        long[] occupiedChunks;
        long[] publishedChunks;
        int bakes;
        /** Latest bake, kept in memory while the structure is still known to the client. */
        SableGhostRegistry.ShipBake cachedBake;
        double[] cachedPose;
        /** Bumped on every successful bake, compared with {@link #flushedVersion} to know when to write. */
        int cacheVersion;
        int flushedVersion = -1;
        /** Exact published cells, which can differ from the most recent in-memory capture. */
        SableGhostRegistry.ShipBake publishedBake;
        /** Ticks spent close to the player while Sable did not know the structure. */
        long goneTicks;
        /** Game time of the last scan that still had the structure. */
        long lastSeenTick;
        long lastBakeTick;
        double[] bakeVelocity;
        /** Sable still renders this structure itself right now. */
        boolean sableDrawing = true;
        int missingRenderDataTicks;
        /** Distance at which Sable last stopped drawing this structure (learned, used as a guard). */
        double sableCutoff = -1;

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

    // Stop-tracking packets use REMOVED too. Capture while the plot still exists,
    // before SubLevel.onRemove disposes of its chunks and render data.
    private static final SubLevelObserver UNLOAD_OBSERVER = new SubLevelObserver() {
        @Override public void onSubLevelAdded(SubLevel raw) {
            if (raw instanceof ClientSubLevel live) handleEvent(live, false);
        }

        @Override public void onSubLevelRemoved(SubLevel raw, SubLevelRemovalReason reason) {
            if (raw instanceof ClientSubLevel live) handleEvent(live, true);
        }
    };

    private static SableUnloadWriter writer() {
        if (unloadWriter == null) unloadWriter = new SableUnloadWriter(engine, store);
        return unloadWriter;
    }

    private static boolean pending(UUID id) {
        return unloadWriter != null && unloadWriter.pending(id);
    }

    private static void removePublished(UUID id) {
        if (VoxyConfig.CONFIG.sablePeriodicRefresh && unloadWriter == null) {
            SableGhostRegistry.of(engine).dropShip(id);
        } else {
            // Restored ships can return before the first unload creates the writer.
            writer().remove(id);
        }
        SableGhostRenderer.drop(id);
    }

    private static void collectWrites() {
        if (unloadWriter == null) return;
        unloadWriter.drain(result -> {
            var tracked = TRACKED.get(result.id());
            if (tracked == null) return;
            tracked.cachedBake = tracked.publishedBake = result.bake();
            tracked.publishedChunks = tracked.occupiedChunks;
            tracked.cachedPose = tracked.pose = result.pose();
            tracked.flushedVersion = tracked.cacheVersion;
            tracked.baked = true;
            dirtyGhostFile = true;
            SableGhostRenderer.build(result.id(), result.bake().cellsBySection(), engine.getMapper());
        });
    }

    private static void finishWrites() {
        if (unloadWriter == null) return;
        try {
            unloadWriter.close();
            collectWrites();
        } finally {
            unloadWriter = null;
        }
    }

    private static void handleEvent(ClientSubLevel live, boolean leaving) {
        try {
            if (activeContainer == null || engine == null || !engine.isLive()
                    || !VoxyConfig.CONFIG.sableCompat || VoxyConfig.CONFIG.sablePeriodicRefresh) return;
            var mc = Minecraft.getInstance();
            if (!mc.isSameThread() || mc.level == null || live.getLevel() != mc.level
                    || SubLevelContainer.getContainer(mc.level) != activeContainer
                    || live.getUniqueId() == null) return;
            UUID id = live.getUniqueId();
            var tracked = TRACKED.computeIfAbsent(id, Tracked::new);
            tracked.lastSeenTick = mc.level.getGameTime();
            tracked.goneTicks = 0;
            if (!leaving) {
                tracked.present = tracked.sableDrawing = true;
                tracked.tooBig = tracked.offsetKnown = false;
                tracked.offsetFailures = 0;
                if (tracked.baked || pending(id)) {
                    removePublished(id);
                    tracked.baked = false;
                    tracked.publishedBake = null;
                    dirtyGhostFile = true;
                }
                var previous = detachedAttachments.remove(id);
                if (previous != null) previous.forEach(SableBaker::dropAttachmentGhost);
                return;
            }

            manualCaptures.remove(id);
            tracked.present = tracked.sableDrawing = false;
            unloadAttempts++;
            boolean captured = captureOnDemand(mc, live, tracked);
            if (captured) unloadSuccesses++;
            tracked.bakeVelocity = null;
            // A valid unload capture is already queued. Only fall back to a previous
            // snapshot if Sable could no longer supply any chunk data.
            if (!captured && tracked.cachedBake != null) flushCache(tracked, true);
            var it = ATTACHMENTS.values().iterator();
            while (it.hasNext()) {
                var attachment = it.next();
                if (!attachment.parent.equals(id)) continue;
                it.remove();
                if (attachment.transform != null && !SableAttachments.isDisassembled(attachment.entity)) {
                    publishAttachment(attachment);
                }
            }
            tracked.capturedChunks = null;
            if (!captured && !tracked.baked && tracked.cachedBake == null) TRACKED.remove(id);
        } catch (RuntimeException | LinkageError failure) {
            Logger.error("[Voxy] Could not update Sable LOD during tracking change", failure);
        }
    }

    private static boolean captureOnDemand(Minecraft mc, ClientSubLevel live, Tracked tracked) {
        var pose = live.renderPose();
        if (pose == null) return false;
        double max = VoxyConfig.CONFIG.sableBakeMaxChunks * 16.0;
        if (max > 0 && horizontalDistanceSq(mc, pose) > max * max) return false;
        tracked.tooBig = false;
        int failures = tracked.offsetFailures;
        if (bakeToCache(live, pose, tracked)) return true;
        // A coordinate mismatch selects an alternate offset. At unload there is no next scan.
        return tracked.offsetFailures > failures && !tracked.tooBig && bakeToCache(live, pose, tracked);
    }

    private static void tickUnloadMode(Minecraft mc, ClientSubLevelContainer container, long now, int interval) {
        if (activeContainer != container) {
            if (!OBSERVED.contains(container)) {
                container.addObserver(UNLOAD_OBSERVER);
                OBSERVED.add(container);
            }
            activeContainer = container;
            for (var raw : container.getAllSubLevels()) UNLOAD_OBSERVER.onSubLevelAdded(raw);
            // Legacy snapshots lack parent IDs. The entity may have joined before
            // this world opened. Check once, then rely on entity join events.
            if (TRACKED.values().stream().anyMatch(t -> t.legacySnapshot && t.baked)
                    && SableAttachments.entityType() != null) {
                for (var entity : mc.level.entitiesForRendering()) onAttachmentJoin(entity);
            }
        }
        if (!manualCaptures.isEmpty()) {
            int budget = VoxyConfig.CONFIG.sableMaxBakesPerScan;
            var it = manualCaptures.iterator();
            while (it.hasNext() && budget-- > 0) {
                var id = it.next();
                it.remove();
                var raw = container.getSubLevel(id);
                if (raw instanceof ClientSubLevel live && !live.isRemoved()) {
                    var tracked = TRACKED.computeIfAbsent(id, Tracked::new);
                    if (captureOnDemand(mc, live, tracked)) updateHandover(mc, live, tracked);
                }
            }
        }
        if (VoxyConfig.CONFIG.sableGhostPruneTicks > 0 && now - lastScanTick >= interval) {
            lastScanTick = now;
            pruneProvenGoneGhosts(mc, interval);
        }
    }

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
        if (currentEngine != engine) {
            closeWorld(true);
            if (currentEngine == null) return;
            String worldId = WorldIdentifier.of(minecraft.level).getWorldId();
            // Publish the final world once, never the transient empty recovery state.
            try (var batch = new SableGhostRegistry.RefreshBatch(currentEngine)) {
                store = SableGhostStore.open(currentEngine, worldId, batch);
                engine = currentEngine;
                loadedWorldId = worldId;
                restoreGhosts(worldId, batch);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException("Unable to recover Sable LOD sections", e);
            }
        }
        if (engine == null) return;
        if (VoxyConfig.CONFIG.sablePeriodicRefresh) finishWrites();
        else collectWrites();
        maybePersistGhosts(minecraft);

        final long gameTime = minecraft.level.getGameTime();
        final int interval = Math.max(1, VoxyConfig.CONFIG.sableBakeIntervalTicks);
        if (!VoxyConfig.CONFIG.sablePeriodicRefresh) {
            if (container != null) tickUnloadMode(minecraft, container, gameTime, interval);
            return;
        }
        activeContainer = null;
        final List<? extends SubLevel> subLevels = container == null ? List.of() : container.getAllSubLevels();
        final Map<UUID, ClientSubLevel> byId = new HashMap<>(subLevels.size());
        for (final SubLevel raw : subLevels) {
            if (raw instanceof ClientSubLevel client && !client.isRemoved() && client.getUniqueId() != null) {
                byId.put(client.getUniqueId(), client);
            }
        }

        // Hand over the moment Sable stops sending a structure, checked on EVERY tick. Waiting for
        // the next bake scan made the ghost appear up to one interval late, which at flight speed is
        // exactly the "ten blocks of nothing" seen in game.
        for (final Tracked tracked : TRACKED.values()) {
            final ClientSubLevel live = byId.get(tracked.id);
            if (live != null) {
                tracked.present = true;
                try {
                    updateHandover(minecraft, live, tracked);
                } catch (final Throwable ignored) {
                }
                continue;
            }
            if (!tracked.present) {
                continue;
            }
            tracked.sableDrawing = false;
            tracked.present = false;
            flushCache(tracked, !tracked.baked || tracked.swivel);
            SableGhostRegistry.of(engine).markRemoved(tracked.id);
        }


        final int maxBakes = Math.max(1, VoxyConfig.CONFIG.sableMaxBakesPerScan);
        if (gameTime - lastScanTick < interval) {
            // Capture newly discovered bearings promptly if this scan still has budget.
            if (scanAttempts < maxBakes) captureNewSwivel(byId);
            tickAttachments(minecraft, byId, gameTime);
            return;
        }
        lastScanTick = gameTime;
        scanAttempts = scanSuccesses = 0;
        captureNewSwivel(byId);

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
            final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
            tracked.present = true;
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
                handleStructure(minecraft, subLevel, pose, tracked, maxBakes);
            } catch (final Throwable t) {
                if (!tracked.errorLogged) {
                    tracked.errorLogged = true;
                    Logger.error("[Voxy] Sable LOD: structure " + id + " could not be baked, skipping it", t);
                }
            }
        }

        // The owner can publish a new bake in handleStructure above. Sync its attachments
        // in this same tick, after iterating TRACKED, since publishing adds entries to it.
        tickAttachments(minecraft, byId, gameTime);
        pruneProvenGoneGhosts(minecraft, interval);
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
            if (tracked.present || ATTACHMENTS.containsKey(tracked.id) || pending(tracked.id)
                    || tracked.cachedBake == null || tracked.cachedPose == null) {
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
                removePublished(tracked.id);
                dirtyGhostFile = true;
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

    /**
     * Per-tick hand-over watchdog. In game, Sable stops drawing a structure well before the
     * vanilla/LOD boundary, and at a different distance for every structure (its culling follows the
     * plot chunks). The compiled-section count also reacts to camera visibility, so debounce
     * the transition before publishing the cached snapshot.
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
        // In Sable 2.0.6 the "visible" count is either the allocated section count or
        // a constant 1. It is not a render handoff signal. Actual removal is handled in tick.
        if (!subLevel.isRemoved() && subLevel.getRenderData() != null) {
            tracked.missingRenderDataTicks = 0;
            tracked.sableDrawing = true;
            tracked.sableCutoff = -1;
        } else if (tracked.missingRenderDataTicks < 3 && ++tracked.missingRenderDataTicks == 3) {
            // Debounce transient renderer rebuilds. Remember only the transition distance.
            tracked.sableDrawing = false;
            tracked.sableCutoff = Math.sqrt(horizontalDistanceSq(minecraft, pose));
        }
        if (tracked.swivel && tracked.offsetKnown) {
            tracked.latestSwivelTransform = SableAttachments.plotTransform(pose, tracked.offsetX, tracked.offsetZ);
            tracked.latestSwivelPose = poseArray(pose);
        }
        syncPublication(tracked, minecraft, pose);
    }

    private static void handleStructure(final Minecraft minecraft, final ClientSubLevel subLevel,
                                           final Pose3dc pose, final Tracked tracked,
                                           final int maxBakes) {
        final double distance = horizontalDistanceSq(minecraft, pose);
        final double maxDistance = VoxyConfig.CONFIG.sableBakeMaxChunks > 0
                ? (double) VoxyConfig.CONFIG.sableBakeMaxChunks * 16.0
                : Double.MAX_VALUE;
        // In periodic mode keep a snapshot ready for a render handoff before tracking ends.
        if (!tracked.tooBig && scanAttempts < maxBakes && distance <= maxDistance * maxDistance) {
            if (tracked.capturedChunks == null || !samePose(tracked.cachedPose, pose)
                    || plotChanged(subLevel.getPlot(), tracked.capturedChunks)) {
                bakeToCache(subLevel, pose, tracked);
            }
        }

        syncPublication(tracked, minecraft, pose);
    }

    private static void syncPublication(Tracked tracked, Minecraft minecraft, Pose3dc pose) {
        if (!tracked.sableDrawing) {
            flushCache(tracked, !tracked.baked);
            return;
        }
        // An explicit distance limit retains the old far-distance publishing override.
        int configured = VoxyConfig.CONFIG.sableBakeMinChunks;
        double overrideDistance = configured * 16.0;
        if (configured > 0 && horizontalDistanceSq(minecraft, pose) >= overrideDistance * overrideDistance) {
            flushCache(tracked, !tracked.baked);
            return;
        }
        if (tracked.baked) {
            removePublished(tracked.id);
            tracked.baked = false;
            tracked.publishedBake = null;
            dirtyGhostFile = true;
        }
    }

    /** @param force write even when this cache version was already flushed */
    private static void flushCache(final Tracked tracked, final boolean force) {
        if (tracked.cachedBake == null || (!force && !tracked.cacheIsFresh())) {
            return;
        }
        SableGhostRegistry.ShipBake bake = tracked.cachedBake;
        double[] pose = tracked.cachedPose;
        if (tracked.swivelCells != null && tracked.latestSwivelTransform != null) {
            var latest = SableAttachments.voxelize(tracked.swivelCells, tracked.latestSwivelTransform, resolveBiomeId(engine.getMapper()), engine.getMapper());
            if (latest.cellCount() > 0) {
                bake = latest;
                tracked.cachedBake = latest;
                if (tracked.latestSwivelPose != null) {
                    pose = tracked.latestSwivelPose;
                    tracked.cachedPose = pose;
                }
            }
        }
        // The capture can be up to one bake interval old, which at flight speed is exactly the
        // "ten blocks of nothing" seen in game: Sable stops drawing, the ghost appears where the ship
        // was a moment ago. Extrapolate the capture along its last velocity so the ghost lands where
        // Sable last showed it.
        final double[] shift = tracked.swivel ? null : predictedShift(tracked);
        if (shift != null) {
            bake = shiftBake(bake, shift);
            pose = new double[]{pose[0] + shift[0], pose[1] + shift[1], pose[2] + shift[2],
                    pose[3], pose[4], pose[5], pose[6]};
        }
        if (!VoxyConfig.CONFIG.sablePeriodicRefresh) {
            var snapshot = bake;
            writer().submit(tracked.id, pose, () -> snapshot);
            return;
        }
        if (!recordSections(bake)) return;
        SableGhostRegistry.of(engine).setShipBlocks(tracked.id, bake, pose, tracked.present);
        SableGhostRenderer.build(tracked.id, bake.cellsBySection(), engine.getMapper());
        tracked.flushedVersion = tracked.cacheVersion;
        tracked.baked = true;
        tracked.publishedBake = bake;
        tracked.publishedChunks = tracked.occupiedChunks;
        tracked.pose = pose;
        dirtyGhostFile = true;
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

    private static double horizontalDistanceSq(final Minecraft minecraft, final Pose3dc pose) {
        if (minecraft.player == null) {
            return Double.MAX_VALUE;
        }
        final double dx = pose.position().x() - minecraft.player.getX();
        final double dz = pose.position().z() - minecraft.player.getZ();
        return dx * dx + dz * dz;
    }

    private static boolean poseChanged(final double[] previous, final Pose3dc pose) {
        if (previous == null || previous.length < 7) {
            return true;
        }
        final double dx = previous[0] - pose.position().x();
        final double dy = previous[1] - pose.position().y();
        final double dz = previous[2] - pose.position().z();
        // 1 block of movement: anything smaller is invisible at LOD range, rebaking it is wasted work.
        final double moved = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(moved) || moved > 1.0) {
            return true;
        }
        final double dot = Math.abs(previous[3] * pose.orientation().x()
                + previous[4] * pose.orientation().y()
                + previous[5] * pose.orientation().z()
                + previous[6] * pose.orientation().w());
        // q and -q represent the same orientation.
        return !Double.isFinite(dot) || dot < 0.9995;
    }

    // ---------------------------------------------------------------------------------------------
    // Bake
    // ---------------------------------------------------------------------------------------------

    private static void clearTracking() {
        TRACKED.clear();
        ATTACHMENTS.clear();
        nextAttachmentScan = 0;
        cursor = scanAttempts = scanSuccesses = 0;
        totalAttempts = totalSuccesses = 0;
        lastScanTick = lastPersistTick = -1_000_000L;
        activeContainer = null;
        manualCaptures.clear();
        detachedAttachments.clear();
        unloadAttempts = unloadSuccesses = 0;
        PENDING_SWIVELS.clear();
        dirtyGhostFile = false;
    }

    private static void registerBearings(Tracked owner, List<BlockEntity> bearings) {
        for (BlockEntity bearing : bearings) {
            if (SableAttachments.isBearing(bearing, "SwivelBearingBlockEntity")
                    && bearing instanceof BlockEntitySubLevelActor actor) {
                try {
                    var children = actor.sable$getConnectionDependencies();
                    if (children == null) continue;
                    for (SubLevel child : children) {
                        if (!(child instanceof ClientSubLevel) || child.isRemoved() || child.getUniqueId() == null
                                || owner.id.equals(child.getUniqueId())) continue;
                        var tracked = TRACKED.computeIfAbsent(child.getUniqueId(), Tracked::new);
                        if (!tracked.swivel) {
                            tracked.swivel = true;
                            PENDING_SWIVELS.add(tracked.id);
                        }
                    }
                } catch (RuntimeException | LinkageError e) {
                    SableAttachments.report(e);
                }
            }
        }
    }

    private static void captureNewSwivel(Map<UUID, ClientSubLevel> live) {
        var iterator = PENDING_SWIVELS.iterator();
        if (!iterator.hasNext()) return;
        UUID id = iterator.next();
        iterator.remove();
        var child = live.get(id);
        var tracked = TRACKED.get(id);
        if (child == null || tracked == null || tracked.tooBig || tracked.swivelCells != null) return;
        try {
            bakeToCache(child, child.renderPose(), tracked);
        } catch (RuntimeException | LinkageError e) {
            SableAttachments.report(e);
        }
    }

    private static int discoverAttachments(Iterable<? extends Entity> entities, ClientSubLevel expectedOwner, long now, int limit, boolean refresh) {
        var type = SableAttachments.entityType();
        if (type == null || engine == null) return 0;
        // Periodic discovery can continue next tick. On unload this is our
        // last opportunity to read every contraption and its final transform.
        boolean finalCapture = expectedOwner != null && !VoxyConfig.CONFIG.sablePeriodicRefresh;
        int attempted = 0;
        for (Entity entity : entities) {
            if (!type.isInstance(entity) || entity.isRemoved()) continue;
            var id = entity.getUUID();
            var current = ATTACHMENTS.get(id);
            if (!finalCapture && current != null && current.entity == entity && (!refresh || now < current.nextSnapshot)) continue;
            if (current == null && refresh) continue;
            if (current == null && ATTACHMENTS.size() >= ATTACHMENT_LIMIT) continue;

            var controller = SableAttachments.controller(entity);
            var parent = SableAttachments.owner(entity, controller);
            if (parent == null || parent.isRemoved() || parent.getUniqueId() == null
                    || (expectedOwner != null && parent != expectedOwner)) continue;
            Tracked owner = TRACKED.get(parent.getUniqueId());
            if (owner == null || !owner.offsetKnown) continue;
            if (attempted++ >= limit) return limit;

            var cells = SableAttachments.snapshot(entity, engine.getMapper(), ATTACHMENT_BLOCK_LIMIT);
            if (current != null) current.nextSnapshot = now + 40;
            if (cells.isEmpty()) continue;
            if (!finalCapture && current != null && current.entity == entity && current.parent.equals(parent.getUniqueId())) {
                current.cellsChanged |= !current.cells.equals(cells);
                current.cells = cells;
                continue;
            }
            var attachment = new Attachment(parent.getUniqueId(), entity, controller, cells, now);
            attachment.parentView = parent;
            updateAttachmentPose(attachment, parent, owner, 1.0f);
            if (attachment.transform == null) continue;
            ATTACHMENTS.put(id, attachment);
            dropAttachmentGhost(id);
            if (controller != null && SableAttachments.isPropeller(entity)) {
                dropAttachmentGhost(SableAttachments.oldRotorId(parent.getUniqueId(), controller));
            }
        }
        return attempted;
    }

    private static void discoverPlotAttachments(ClientSubLevel parent, long now) {
        if (SableAttachments.entityType() == null) return;
        var min = parent.getPlot().getChunkMin();
        var max = parent.getPlot().getChunkMax();
        if (min == null || max == null) return;
        var level = parent.getLevel();
        var bounds = new net.minecraft.world.phys.AABB(min.getMinBlockX(), level.getMinBuildHeight(),
                min.getMinBlockZ(), max.getMaxBlockX() + 1.0, level.getMaxBuildHeight(), max.getMaxBlockZ() + 1.0);
        // Sable owns the entity storage for plots; the plot query covers entities outside the ordinary visible iterator.
        try {
            int limit = VoxyConfig.CONFIG.sablePeriodicRefresh ? 2 : ATTACHMENT_LIMIT;
            discoverAttachments(level.getEntitiesOfClass(SableAttachments.entityType(), bounds), parent, now, limit, false);
        } catch (RuntimeException | LinkageError e) {
            SableAttachments.report(e);
        }
    }

    static void onAttachmentJoin(Entity entity) {
        if (engine == null || !engine.isLive() || VoxyConfig.CONFIG.sablePeriodicRefresh) return;
        UUID id = entity.getUUID();
        Tracked previous = TRACKED.get(id);
        if (previous == null || !previous.legacySnapshot || !previous.baked || previous.present) return;
        var type = SableAttachments.entityType();
        if (type != null && type.isInstance(entity)) dropAttachmentGhost(id);
    }

    private static void linkAttachment(Tracked tracked, UUID parent) {
        tracked.attachmentParent = parent;
        detachedAttachments.computeIfAbsent(parent, ignored -> new LinkedHashSet<>()).add(tracked.id);
    }

    private static void dropAttachmentGhost(UUID id) {
        Tracked previous = TRACKED.remove(id);
        if (previous == null && !pending(id)) return;
        if (previous != null && previous.attachmentParent != null) {
            var ids = detachedAttachments.get(previous.attachmentParent);
            if (ids != null) {
                ids.remove(id);
                if (ids.isEmpty()) detachedAttachments.remove(previous.attachmentParent);
            }
        }
        removePublished(id);
        dirtyGhostFile = true;
    }

    private static void updateAttachmentPose(Attachment attachment, ClientSubLevel parent, Tracked owner, float partialTick) {
        var transform = SableAttachments.renderTransform(parent, attachment.entity, owner.offsetX, owner.offsetZ, partialTick);
        if (transform != null) {
            attachment.transform = transform;
            attachment.lastOwnerPlot = SableAttachments.plotTransform(parent.renderPose(), owner.offsetX, owner.offsetZ);
        }
    }

    static void sampleAttachmentFrame(float partialTick) {
        for (Attachment attachment : ATTACHMENTS.values()) {
            var parent = attachment.parentView;
            var owner = TRACKED.get(attachment.parent);
            if (owner == null || parent == null || parent.isRemoved() || attachment.entity.isRemoved()) continue;
            updateAttachmentPose(attachment, parent, owner, partialTick);
            attachment.sampledFrame = true;
        }
    }

    private static void tickAttachments(Minecraft minecraft, Map<UUID, ClientSubLevel> live, long now) {
        if (!live.isEmpty() && now >= nextAttachmentScan) {
            nextAttachmentScan = now + 5;
            var entities = minecraft.level.entitiesForRendering();
            discoverAttachments(entities, null, now, 2, false);
            if (!ATTACHMENTS.isEmpty()) discoverAttachments(entities, null, now, 1, true);
        }
        var iterator = ATTACHMENTS.values().iterator();
        while (iterator.hasNext()) {
            Attachment attachment = iterator.next();
            var parent = live.get(attachment.parent);
            var owner = TRACKED.get(attachment.parent);
            if (attachment.entity.isRemoved() && SableAttachments.isDisassembled(attachment.entity)) {
                dropAttachmentGhost(attachment.id);
                iterator.remove();
                continue;
            }
            if (parent != null && owner != null && !attachment.entity.isRemoved()) {
                attachment.parentView = parent;
                if (!attachment.sampledFrame) updateAttachmentPose(attachment, parent, owner, 1.0f);
                attachment.sampledFrame = false;
                attachment.missingTicks = 0;
                syncLiveAttachment(attachment, owner, now);
                continue;
            }
            if (parent != null && ++attachment.missingTicks < 6) continue;
            BlockEntity controller = parent != null && attachment.controller != null
                    ? parent.getLevel().getBlockEntity(attachment.controller) : null;
            if (parent != null && owner != null
                    && (SableAttachments.isStopped(controller) || returnedToPlot(attachment, parent))) {
                dropAttachmentGhost(attachment.id);
            } else if (attachment.transform != null) {
                publishAttachment(attachment);
            }
            iterator.remove();
        }
    }

    private static void syncLiveAttachment(Attachment attachment, Tracked owner, long now) {
        // A live contraption can outlast its parent's transition to LOD. Follow the actual
        // published state, including the configured distance override, not entity lifetime.
        var previous = TRACKED.get(attachment.id);
        if (!owner.baked) {
            if (previous != null && attachment.parent.equals(previous.attachmentParent)) {
                dropAttachmentGhost(attachment.id);
            }
            attachment.publishedTransform = null;
            return;
        }
        if (attachment.transform == null) return;
        if (attachment.publishedTransform != null) {
            if (now < attachment.nextLodUpdate) return;
            if (!attachment.cellsChanged && attachment.publishedTransform.equals(attachment.transform, 1e-6)) return;
        }
        if (publishAttachment(attachment)) {
            attachment.publishedTransform = new Matrix4x3d(attachment.transform);
            attachment.cellsChanged = false;
            attachment.nextLodUpdate = now + Math.max(1, VoxyConfig.CONFIG.sableBakeIntervalTicks);
        }
    }

    private static boolean returnedToPlot(Attachment attachment, ClientSubLevel parent) {
        if (attachment.lastOwnerPlot == null || Math.abs(attachment.lastOwnerPlot.determinant()) < 1e-8) return false;
        var local = new Matrix4x3d(attachment.lastOwnerPlot).invert().mul(attachment.transform);
        var point = new Vector3d();
        var level = parent.getLevel();
        var mapper = engine.getMapper();
        int step = Math.max(1, attachment.cells.size() / 12);
        int sampled = 0;
        int returned = 0;
        for (int i = 0; i < attachment.cells.size() && sampled < 12; i += step) {
            var cell = attachment.cells.get(i);
            var pos = cell.pos();
            local.transformPosition(point.set(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
            if (!point.isFinite()) continue;
            var localPos = net.minecraft.core.BlockPos.containing(point.x, point.y, point.z);
            if (dev.ryanhcode.sable.Sable.HELPER.getContaining(level, localPos) != parent) continue;
            sampled++;
            if (level.getBlockState(localPos).is(mapper.getBlockStateFromBlockId(cell.id()).getBlock())) returned++;
        }
        return sampled >= Math.min(3, attachment.cells.size()) && returned * 4 >= sampled * 3;
    }

    private static boolean publishAttachment(Attachment attachment) {
        var mapper = engine.getMapper();
        boolean propeller = SableAttachments.isPropeller(attachment.entity);
        var transform = propeller ? SableAttachments.alignPropeller(attachment.transform,
                SableAttachments.propellerAxis(attachment.entity)) : attachment.transform;
        var bake = SableAttachments.voxelize(attachment.cells, transform, resolveBiomeId(mapper), mapper);
        if (bake.cellCount() == 0) return false;
        var tracked = new Tracked(attachment.id);
        tracked.cachedBake = bake;
        tracked.cachedPose = new double[]{transform.m30(), transform.m31(), transform.m32(), 0, 0, 0, 1};
        tracked.present = false;
        tracked.sableDrawing = false;
        flushCache(tracked, true);
        if (VoxyConfig.CONFIG.sablePeriodicRefresh && !tracked.baked) return false;
        TRACKED.put(attachment.id, tracked);
        linkAttachment(tracked, attachment.parent);
        return true;
    }

    private static void reportPlotFailure(Tracked tracked, Throwable failure) {
        if (!tracked.plotReadFailed) {
            tracked.plotReadFailed = true;
            Logger.warn("[Voxy] Sable LOD: incomplete plot read for " + tracked.id + " (" + failure + ")");
        }
    }

    private static boolean bakeToCache(final ClientSubLevel subLevel, final Pose3dc pose, final Tracked tracked) {
        // Charge work before touching the plot, including exceptions and rejected captures.
        scanAttempts++;
        totalAttempts++;
        final LevelPlot plot;
        final BoundingBox3dc bounds;
        final ChunkPos min, max;
        try {
            plot = subLevel.getPlot();
            bounds = subLevel.boundingBox();
            min = plot == null ? null : plot.getChunkMin();
            max = plot == null ? null : plot.getChunkMax();
        } catch (RuntimeException | LinkageError failure) {
            reportPlotFailure(tracked, failure);
            return false;
        }
        if (plot == null) {
            if (!warnedNoPlot) {
                warnedNoPlot = true;
                Logger.warn("[Voxy] Sable sub-level has no plot, skipping LOD bake");
            }
            return false;
        }
        final Mapper mapper = engine.getMapper();
        final int biome = resolveBiomeId(mapper);

        if (bounds == null || !bounds.center(new Vector3d()).isFinite()
                || bounds.minX() > bounds.maxX() || bounds.minY() > bounds.maxY() || bounds.minZ() > bounds.maxZ()) {
            return false;
        }
        if (min == null || max == null) return false;
        if (!tracked.offsetKnown) {
            resolvePlotOffset(min, max, pose, bounds, tracked);
            if (!tracked.offsetKnown) return false;
        }

        final int maxBlocks = Math.clamp(VoxyConfig.CONFIG.sableMaxBlocksPerShip, 1024, VoxyConfig.MAX_SABLE_BLOCKS);
        final BakeCursor cursor = new BakeCursor(mapper, pose, tracked, maxBlocks);
        if (!tracked.present && !VoxyConfig.CONFIG.sablePeriodicRefresh) {
            cursor.snapshot = new SableUnloadWriter.Snapshot(pose, tracked.offsetX, tracked.offsetZ, biome);
        }

        final LongOpenHashSet seen = new LongOpenHashSet();
        final LongOpenHashSet occupied = new LongOpenHashSet();
        final boolean complete;
        try {
            complete = visitPlotChunks(plot, min, max, chunk -> {
                var pos = chunk.getPos();
                long key = ChunkPos.asLong(pos.x - min.x, pos.z - min.z);
                if (!seen.add(key)) return false;
                int before = cursor.blocks;
                if (!bakeChunk(chunk, cursor)) return false;
                if (cursor.blocks > before) occupied.add(key);
                return true;
            });
        } catch (RuntimeException | LinkageError failure) {
            reportPlotFailure(tracked, failure);
            return false;
        }

        final int blocks = cursor.blocks;
        final boolean overflow = cursor.overflow;

        if (overflow) {
            tracked.tooBig = true;
            Logger.warn("[Voxy] Sable structure " + tracked.id + " exceeds sableMaxBlocksPerShip ("
                    + maxBlocks + ") - LOD bake skipped. Raise the limit in voxy-config.json.");
            return false;
        }
        if (!complete) return false;
        if (tracked.occupiedChunks != null) {
            for (long key : tracked.occupiedChunks) if (!seen.contains(key)) return false;
        }
        tracked.plotReadFailed = false;
        if (blocks == 0) {
            // Without any readable chunks, an unloading plot is indistinguishable from an empty one.
            if (!seen.isEmpty() && (tracked.occupiedChunks != null || (!tracked.baked && tracked.cachedBake == null))) {
                if (tracked.baked) {
                    removePublished(tracked.id);
                    dirtyGhostFile = true;
                }
                tracked.baked = false;
                tracked.publishedBake = tracked.cachedBake = null;
                tracked.cachedPose = poseArray(pose);
                tracked.capturedChunks = cursor.stamps;
                tracked.occupiedChunks = tracked.publishedChunks = null;
                tracked.swivelCells = null;
            }
            if (tracked.bakes == 0 && (seen.isEmpty() || VoxyConfig.CONFIG.sablePeriodicRefresh)) {
                Logger.warn("[Voxy] Sable LOD: no blocks found for " + tracked.id
                        + " (chunks read=" + seen.size()
                        + ", non-empty sections=" + cursor.sections
                        + ", plotChunks=" + min + ".." + max + ")");
            }
            return false;
        }
        if (!validateBounds(bounds, cursor, tracked)) {
            return false;
        }

        if (cursor.snapshot != null) {
            discoverPlotAttachments(subLevel, subLevel.getLevel().getGameTime());
            writer().submit(tracked.id, poseArray(pose), cursor.snapshot);
            tracked.occupiedChunks = occupied.toLongArray();
            tracked.cachedBake = null;
            tracked.cacheVersion++;
            tracked.bakes++;
            totalSuccesses++;
            return true;
        }

        final SableGhostRegistry.ShipBake bake = cursor.voxels.build(biome);
        if (bake.cellCount() == 0) return false;

        if (VoxyConfig.CONFIG.sablePeriodicRefresh) registerBearings(tracked, cursor.bearings);
        discoverPlotAttachments(subLevel, subLevel.getLevel().getGameTime());
        if (cursor.swivelCells != null) {
            tracked.swivelCells = cursor.swivelCells;
            tracked.latestSwivelTransform = SableAttachments.plotTransform(pose, tracked.offsetX, tracked.offsetZ);
            tracked.latestSwivelPose = poseArray(pose);
        }
        double[] previousPose = tracked.cachedPose;
        tracked.cachedBake = bake;
        tracked.cachedPose = poseArray(pose);
        tracked.capturedChunks = cursor.stamps;
        tracked.occupiedChunks = occupied.toLongArray();
        tracked.bakeVelocity = null;
        if (previousPose != null && tracked.lastBakeTick > 0) {
            final long dt = Minecraft.getInstance().level == null ? 0
                    : Minecraft.getInstance().level.getGameTime() - tracked.lastBakeTick;
            if (dt > 0 && dt < 40) {
                tracked.bakeVelocity = new double[]{
                        (pose.position().x() - previousPose[0]) / dt * 20.0,
                        (pose.position().y() - previousPose[1]) / dt * 20.0,
                        (pose.position().z() - previousPose[2]) / dt * 20.0};
            }
        }
        tracked.lastBakeTick = Minecraft.getInstance().level == null ? 0 : Minecraft.getInstance().level.getGameTime();
        tracked.cacheVersion++;
        tracked.bakes++;
        scanSuccesses++;
        totalSuccesses++;
        return true;
    }

    /**
     * Safety net for the plot-coordinate-space guess: the baked voxels must land on the structure's
     * real, Sable-provided bounding box. A mismatch means the pose was applied in the wrong space;
     * the bake is thrown away (nothing is written to the LOD store) and the other candidate offset is
     * tried next scan.
     */
    private static boolean validateBounds(final BoundingBox3dc bounds, final BakeCursor cursor, final Tracked tracked) {
        final double spanX = cursor.maxX - cursor.minX + 1.0;
        final double spanY = cursor.maxY - cursor.minY + 1.0;
        final double spanZ = cursor.maxZ - cursor.minZ + 1.0;
        final double centerX = cursor.minX + spanX * 0.5;
        final double centerY = cursor.minY + spanY * 0.5;
        final double centerZ = cursor.minZ + spanZ * 0.5;

        boolean invalid = spanX > 8192 || spanY > 8192 || spanZ > 8192;
        if (!invalid) {
            final Vector3d expected = bounds.center(new Vector3d());
            final double dx = centerX - expected.x;
            final double dy = centerY - expected.y;
            final double dz = centerZ - expected.z;
            final double error = Math.sqrt(dx * dx + dy * dy + dz * dz);
            final double tolerance = Math.max(48.0,
                    Math.max(bounds.width(), Math.max(bounds.height(), bounds.length())) * 1.5 + 16.0);
            invalid = error > tolerance;
            if (invalid) {
                tracked.lastError = error;
            }
        }
        if (!invalid) {
            tracked.offsetFailures = 0;
            tracked.lastError = 0;
            return true;
        }
        tracked.offsetFailures++;
        if (tracked.offsetFailures >= 3) {
            tracked.tooBig = true;
            Logger.error("[Voxy] Sable LOD: giving up on structure " + tracked.id
                    + " - baked voxels do not line up with its bounding box (transform mismatch)");
            return false;
        }
        // The two coordinate spaces differ by the plot origin, not a sign change.
        final double oldX = tracked.offsetX, oldZ = tracked.offsetZ;
        tracked.offsetX = tracked.alternateX;
        tracked.offsetZ = tracked.alternateZ;
        tracked.alternateX = oldX;
        tracked.alternateZ = oldZ;
        Logger.warn("[Voxy] Sable LOD: structure " + tracked.id + " baked to the wrong place ("
                + String.format(java.util.Locale.ROOT, "%.1f", tracked.lastError)
                + " blocks off) - retrying with the other plot offset");
        return false;
    }

    /** Shared state for converting a structure's plot chunks into a single baked snapshot. */
    private static final class BakeCursor {
        final Map<Long, ChunkStamp> stamps = new HashMap<>();
        final SableVoxelizer voxels = new SableVoxelizer();
        final SableBlockRotation rotation;
        SableUnloadWriter.Snapshot snapshot;
        final Mapper mapper;
        final Pose3dc pose;
        final double offsetX;
        final double offsetZ;
        final int maxBlocks;
        final List<BlockEntity> bearings = new ArrayList<>();
        final List<SableAttachments.Cell> swivelCells;
        final Vector3d center = new Vector3d();
        int blocks;
        int sections;
        boolean overflow;
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        BakeCursor(Mapper mapper, Pose3dc pose, Tracked tracked, int maxBlocks) {
            this.mapper = mapper;
            this.pose = pose;
            this.offsetX = tracked.offsetX;
            this.offsetZ = tracked.offsetZ;
            this.maxBlocks = maxBlocks;
            this.rotation = new SableBlockRotation(mapper, SableAttachments.plotTransform(pose, offsetX, offsetZ));
            this.swivelCells = tracked.swivel ? new ArrayList<>() : null;
        }

        void addBlock(int x, int y, int z, int blockId) {
            this.center.set(x + this.offsetX + 0.5, y + 0.5, z + this.offsetZ + 0.5);
            this.pose.transformPosition(this.center, this.center);
            if (!this.center.isFinite()) return;
            // Resolve IDs on the capture thread. Swivel cells above retain their local IDs.
            blockId = this.rotation.apply(blockId);
            if (this.snapshot != null) this.snapshot.add(x, y, z, blockId);
            else this.voxels.add(this.center, blockId);

            int wx = Mth.floor(this.center.x);
            int wy = Mth.floor(this.center.y);
            int wz = Mth.floor(this.center.z);
            this.minX = Math.min(this.minX, wx);
            this.minY = Math.min(this.minY, wy);
            this.minZ = Math.min(this.minZ, wz);
            this.maxX = Math.max(this.maxX, wx);
            this.maxY = Math.max(this.maxY, wy);
            this.maxZ = Math.max(this.maxZ, wz);
        }
    }

    /** @return {@code false} when the structure is larger than the configured block budget. */
    private record ChunkStamp(Object[] revisions, Map<?, ?> appearances) {
        ChunkStamp(LevelChunkSection[] sections, Map<?, ?> appearances) {
            this(new Object[sections.length], appearances);
            for (int i = 0; i < sections.length; i++) revisions[i] = revision(sections[i]);
        }

        private static Object revision(LevelChunkSection section) {
            return section == null ? null : ((SableSectionChanges) section).voxy$sableRevision();
        }

        boolean matches(LevelChunk chunk) {
            var sections = chunk.getSections();
            if (sections.length != revisions.length) return false;
            for (int i = 0; i < sections.length; i++) {
                if (revision(sections[i]) != revisions[i]) return false;
            }
            // Copycat materials can change without a block state update.
            return appearances.equals(BlockEntityLodOverrides.collect(chunk));
        }
    }

    // A registered holder must be readable. Only a sparse rectangle can have empty slots.
    private static boolean visitPlotChunks(LevelPlot plot, ChunkPos min, ChunkPos max,
                                           java.util.function.Predicate<LevelChunk> visit) {
        var holders = plot.getLoadedChunks();
        if (holders != null && !holders.isEmpty()) {
            int expected = holders.size();
            int visited = 0;
            for (var holder : holders) {
                var chunk = holder == null ? null : holder.getChunk();
                if (chunk == null || !visit.test(chunk)) return false;
                visited++;
            }
            return visited == expected && expected == holders.size();
        }
        // Some Sable builds only expose chunks by position. Never commit a truncated walk.
        long width = (long) max.x - min.x + 1;
        long depth = (long) max.z - min.z + 1;
        if (width <= 0 || depth <= 0 || width > 8192L / depth) return false;
        for (int x = 0; x < width; x++) {
            for (int z = 0; z < depth; z++) {
                var pos = new ChunkPos(min.x + x, min.z + z);
                var chunk = plot.getChunk(pos);
                if (chunk != null && (!pos.equals(chunk.getPos()) || !visit.test(chunk))) return false;
            }
        }
        return true;
    }

    private static boolean plotChanged(LevelPlot plot, Map<Long, ChunkStamp> stamps) {
        if (plot == null) return false;
        try {
            var min = plot.getChunkMin();
            var max = plot.getChunkMax();
            if (min == null || max == null) return false;
            int[] count = {0};
            boolean unchanged = visitPlotChunks(plot, min, max, chunk -> {
                var stamp = stamps.get(chunk.getPos().toLong());
                count[0]++;
                return stamp != null && stamp.matches(chunk);
            });
            return !unchanged || count[0] != stamps.size();
        } catch (RuntimeException | LinkageError unavailable) {
            // Leave the last capture intact until the plot is readable again.
            return false;
        }
    }

    private static boolean bakeChunk(final LevelChunk chunk, final BakeCursor cursor) {
        final LevelChunkSection[] sections = chunk.getSections();
        final int minSection = chunk.getLevel().getMinSection();
        final int chunkBlockX = chunk.getPos().x << 4;
        final int chunkBlockZ = chunk.getPos().z << 4;
        final var appearance = BlockEntityLodOverrides.collect(chunk);
        if (VoxyConfig.CONFIG.sablePeriodicRefresh) {
            cursor.stamps.put(chunk.getPos().toLong(), new ChunkStamp(sections, appearance));
        }
        for (var be : chunk.getBlockEntities().values()) {
            if (!be.isRemoved() && SableAttachments.isBearing(be, "SwivelBearingBlockEntity")) {
                cursor.bearings.add(be);
            }
        }

        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            final LevelChunkSection section = sections[sectionIndex];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            cursor.sections++;
            final int sectionCoord = minSection + sectionIndex;
            final int sectionY = sectionCoord << 4;
            final var overrides = appearance.get(sectionCoord);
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
                        int index = (y << 8) | (z << 4) | x;
                        var dynamicAppearance = overrides == null ? null : overrides.get(index);
                        int blockId = dynamicAppearance == null ? cursor.mapper.getIdForBlockState(state)
                                : cursor.mapper.getIdForAppearance(dynamicAppearance);
                        int bx = chunkBlockX + x, by = sectionY + y, bz = chunkBlockZ + z;
                        if (cursor.swivelCells != null) cursor.swivelCells.add(new SableAttachments.Cell(new net.minecraft.core.BlockPos(bx, by, bz), blockId));
                        cursor.addBlock(bx, by, bz, blockId);
                    }
                }
            }
        }
        return true;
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
    private static void resolvePlotOffset(final ChunkPos min, final ChunkPos max, final Pose3dc pose,
                                          final BoundingBox3dc worldBounds, final Tracked tracked) {
        if (min == null || max == null || min.x > max.x || min.z > max.z) {
            return;
        }
        final int maxX = max.x;
        final int maxZ = max.z;
        final double centerX = ((min.getMinBlockX() + (maxX << 4) + 15) * 0.5);
        final double centerZ = ((min.getMinBlockZ() + (maxZ << 4) + 15) * 0.5);
        final Vector3d boundsCenter = worldBounds.center(new Vector3d());

        final double globalError = horizontalError(pose, centerX, centerZ, 0.0, 0.0, boundsCenter);
        final double localError = horizontalError(pose, centerX, centerZ,
                -min.getMinBlockX(), -min.getMinBlockZ(), boundsCenter);

        if (!Double.isFinite(localError) || !Double.isFinite(globalError)) return;
        tracked.offsetKnown = true;
        tracked.alternateX = localError < globalError ? 0.0 : -min.getMinBlockX();
        tracked.alternateZ = localError < globalError ? 0.0 : -min.getMinBlockZ();
        if (localError < globalError) {
            tracked.offsetX = -min.getMinBlockX();
            tracked.offsetZ = -min.getMinBlockZ();
            Logger.info("[Voxy] Sable LOD: plot at " + min + " uses plot-local block coordinates");
        } else {
            tracked.offsetX = 0.0;
            tracked.offsetZ = 0.0;
        }
    }

    private static double horizontalError(final Pose3dc pose, final double x, final double z,
                                          final double offsetX, final double offsetZ,
                                          final Vector3d expected) {
        final Vector3d point = new Vector3d(x + offsetX, 0.0, z + offsetZ);
        final Vector3d world = pose.transformPosition(point, point);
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
        final double dz = pose[2] - minecraft.player.getZ();
        final double distance = Math.sqrt(dx * dx + dz * dz);
        // The hull only exists for the band between "Sable stopped drawing" and "Voxy starts
        // drawing" (the vanilla render distance). Outside the band one of the two owns the ship:
        // inside, Sable draws the real thing; beyond, Voxy draws the LOD ghost.
        final double lodStart = Math.max(32.0, minecraft.options.getEffectiveRenderDistance() * 16.0 - 8.0);
        if (distance >= lodStart) {
            return false;
        }
        // Guard against a stale "Sable is not drawing" flag on the way back: Sable resumes drawing
        // around the distance at which it stopped, so once the player is clearly inside that distance
        // the hull must be gone even if the render data has not caught up yet.
        if (tracked.sableCutoff > 0 && distance < tracked.sableCutoff - 12.0) {
            return false;
        }
        return true;
    }

    static void appendStatus(final List<String> out) {
        if (VoxyConfig.CONFIG.sablePeriodicRefresh) {
            out.add("Refresh: periodic change check every " + VoxyConfig.CONFIG.sableBakeIntervalTicks + " ticks");
        } else {
            out.add("Refresh: unload only | Unload captures (success/attempts): " + unloadSuccesses + "/" + unloadAttempts);
            out.add(unloadWriter == null ? "Async LOD: pending 0, written 0, failed 0" : unloadWriter.status());
        }
        out.add("Bakes (success/attempts): " + totalSuccesses + "/" + totalAttempts
                + (VoxyConfig.CONFIG.sablePeriodicRefresh ? ", last scan: " + scanSuccesses + "/" + scanAttempts
                + ", budget: " + Math.max(1, VoxyConfig.CONFIG.sableMaxBakesPerScan) : ""));
        if (snapshotWriter != null) out.add("Snapshot: " + snapshotWriter.status());
        out.add("Client structures: " + TRACKED.size() + ", live Create attachments: " + ATTACHMENTS.size());
        if (engine != null) {
            out.addAll(SableGhostRegistry.of(engine).describe());
        }
    }

    static int clearGhosts() {
        finishWrites();
        // No earlier save may replace the file after clear returns.
        if (snapshotWriter != null) {
            snapshotWriter.awaitIdle();
            snapshotWriter = null;
        }
        final int sections = engine == null ? 0 : SableGhostRegistry.of(engine).sectionCount();
        if (engine != null) {
            SableGhostRegistry.of(engine).clear();
        }
        // Keep the active observer and live IDs so a manual rebake can still find them.
        TRACKED.values().removeIf(tracked -> !tracked.present);
        TRACKED.replaceAll((id, previous) -> new Tracked(id));
        ATTACHMENTS.clear();
        manualCaptures.clear();
        detachedAttachments.clear();
        PENDING_SWIVELS.clear();
        nextAttachmentScan = 0;
        SableGhostRenderer.clear();
        // Do not leave stale ghosts recoverable until the next autosave. Keep the terrain journal.
        dirtyGhostFile = true;
        try {
            if (store != null && store.snapshot != null) Files.deleteIfExists(store.snapshot);
            dirtyGhostFile = false;
        } catch (java.io.IOException failure) {
            Logger.error("[Voxy] Sable LOD: failed to remove saved ghosts", failure);
            return -1;
        }
        return sections;
    }

    static void forceRebake() {
        for (Tracked tracked : TRACKED.values()) {
            if (!tracked.present) continue;
            if (!VoxyConfig.CONFIG.sablePeriodicRefresh) manualCaptures.add(tracked.id);
            tracked.tooBig = false;
            tracked.offsetFailures = 0;
            tracked.offsetKnown = false;
            tracked.capturedChunks = null;
        }
        lastScanTick = -1_000_000L;
        nextAttachmentScan = 0;
        for (Attachment attachment : ATTACHMENTS.values()) attachment.nextSnapshot = 0;
    }

    // ---------------------------------------------------------------------------------------------
    // Persistence: the ghost table survives world reloads
    // ---------------------------------------------------------------------------------------------

    static final int GHOST_FORMAT = 2;
    private static final int MAX_PERSIST_SHIPS = 64;
    private static final long DEFAULT_PERSIST_CELLS = 2_000_000L;

    private static long snapshotCellBudget() {
        return Math.max(DEFAULT_PERSIST_CELLS,
                Math.min(VoxyConfig.CONFIG.sableMaxBlocksPerShip, VoxyConfig.MAX_SABLE_BLOCKS));
    }

    private static List<Tracked> snapshotsToSave(long budget) {
        // Stable order across saves. Keep a published structure and its linked attachments together.
        var groups = new java.util.TreeMap<UUID, List<Tracked>>();
        for (var tracked : TRACKED.values()) {
            if (!tracked.baked || tracked.publishedBake == null) continue;
            UUID root = tracked.attachmentParent == null ? tracked.id : tracked.attachmentParent;
            groups.computeIfAbsent(root, ignored -> new ArrayList<>()).add(tracked);
        }
        var selected = new ArrayList<Tracked>();
        int skipped = 0;
        for (var group : groups.values()) {
            long cells = 0;
            for (var tracked : group) cells += tracked.publishedBake.cellCount();
            if (cells > budget || selected.size() + group.size() > MAX_PERSIST_SHIPS) {
                skipped += group.size();
                continue;
            }
            budget -= cells;
            selected.addAll(group);
        }
        if (skipped > 0) {
            Logger.warn("[Voxy] Sable LOD: save budget exceeded, " + skipped + " records kept in memory only");
        }
        return selected;
    }

    private static final int PERSIST_INTERVAL_TICKS = 600;

    private static boolean recordSections(SableGhostRegistry.ShipBake bake) {
        try {
            store.record(bake);
            return true;
        } catch (java.io.IOException e) {
            Logger.error("[Voxy] Sable LOD: cannot record affected sections, skipping publication", e);
            return false;
        }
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
        persistGhosts();
    }

    /** Publish an immutable view of the selected bakes. No cell traversal or file I/O here. */
    static void persistGhosts() {
        if (engine == null || loadedWorldId == null || store == null || store.snapshot == null
                || !VoxyConfig.CONFIG.sableGhostPersist) return;
        if (!dirtyGhostFile && (snapshotWriter == null || !snapshotWriter.needsRetry())) return;
        try {
            if (snapshotWriter == null) {
                snapshotWriter = new SableSnapshotWriter(store.snapshot, loadedWorldId, engine.getMapper());
            }
            var ships = new ArrayList<SableSnapshotWriter.Ship>();
            for (var tracked : snapshotsToSave(snapshotCellBudget())) {
                // Published bakes and coverage arrays are replaced wholesale, never edited in place.
                ships.add(new SableSnapshotWriter.Ship(tracked.id, tracked.attachmentParent,
                        tracked.pose.clone(), tracked.publishedChunks, tracked.publishedBake));
            }
            snapshotWriter.submit(List.copyOf(ships));
            dirtyGhostFile = false;
        } catch (RuntimeException | LinkageError failure) {
            dirtyGhostFile = true;
            Logger.error("[Voxy] Sable LOD: failed to queue snapshot", failure);
        }
    }

    private static void finishSnapshots() {
        persistGhosts();
        if (snapshotWriter == null) return;
        snapshotWriter.awaitIdle();
        // One last attempt for a failure that occurred during close. Never retry indefinitely.
        if (snapshotWriter.needsRetry()) {
            persistGhosts();
            snapshotWriter.awaitIdle();
        }
        snapshotWriter = null;
    }

    private static void restoreGhosts(final String worldId, SableGhostRegistry.RefreshBatch batch) {
        if (engine == null || worldId == null || store.snapshot == null || !VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        final Path file = store.snapshot;
        if (!Files.exists(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            final CompoundTag root = NbtIo.readCompressed(in, NbtAccounter.create(64L * 1024 * 1024));
            if (root.getInt("format") != GHOST_FORMAT) {
                Logger.warn("[Voxy] Sable LOD: ignoring saved ghosts, format " + root.getInt("format") + " is not " + GHOST_FORMAT);
                return;
            }
            if (!worldId.equals(root.getString("world"))) return;
            final ListTag ships = root.getList("ships", Tag.TAG_COMPOUND);
            final Mapper mapper = engine.getMapper();
            final int[] palette = SableGhostStore.Palette.resolve(root.getList("palette", Tag.TAG_COMPOUND), mapper);
            final int biome = resolveBiomeId(mapper);
            long restoredCells = 0;
            // A lower current capture limit must not truncate a previously valid file.
            shipLoop:
            for (int i = 0; i < Math.min(ships.size(), MAX_PERSIST_SHIPS) && restoredCells < VoxyConfig.MAX_SABLE_BLOCKS; i++) {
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
                if (!java.util.Arrays.stream(pose).allMatch(Double::isFinite) || TRACKED.containsKey(id)) continue;
                final Map<Long, Long2LongOpenHashMap> cellsBySection = new HashMap<>();
                long count = 0;
                final ListTag sections = ship.getList("sections", Tag.TAG_COMPOUND);
                for (int j = 0; j < sections.size(); j++) {
                    final CompoundTag section = sections.getCompound(j);
                    final int[] indices = section.getIntArray("i");
                    final int[] slots = section.getIntArray("v");
                    if (indices.length == 0 || indices.length > 4096 || indices.length != slots.length) {
                        continue;
                    }
                    final Long2LongOpenHashMap cells = new Long2LongOpenHashMap(indices.length);
                    for (int k = 0; k < indices.length; k++) {
                        int slot = slots[k];
                        if (indices[k] >= 0 && indices[k] < 4096 && slot >= 0 && slot < palette.length && palette[slot] > 0) {
                            cells.put(indices[k], SableGhostRegistry.voxelId(mapper, palette[slot], biome));
                        }
                    }
                    if (cells.isEmpty()) continue;
                    long key = section.getLong("k");
                    if (cellsBySection.containsKey(key)) continue;
                    if (count + cells.size() > VoxyConfig.MAX_SABLE_BLOCKS - restoredCells) continue shipLoop;
                    cellsBySection.put(key, cells);
                    count += cells.size();
                }
                if (cellsBySection.isEmpty()) {
                    continue;
                }
                restoredCells += count;
                final SableGhostRegistry.ShipBake bake = new SableGhostRegistry.ShipBake(cellsBySection, count);
                if (!recordSections(bake)) continue;
                SableGhostRegistry.of(engine).setShipBlocks(id, bake, pose, false, batch);
                SableGhostRenderer.build(id, bake.cellsBySection(), engine.getMapper());
                final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
                if (ship.hasUUID("attachmentParent") && !id.equals(ship.getUUID("attachmentParent"))) {
                    linkAttachment(tracked, ship.getUUID("attachmentParent"));
                } else {
                    tracked.legacySnapshot = true;
                }
                var coverage = ship.getLongArray("plotChunks");
                if (coverage.length > 0 && coverage.length <= VoxyConfig.MAX_SABLE_BLOCKS) {
                    tracked.occupiedChunks = tracked.publishedChunks = coverage;
                }
                tracked.cachedBake = bake;
                tracked.cachedPose = pose;
                tracked.cacheVersion++;
                tracked.flushedVersion = tracked.cacheVersion;
                tracked.publishedBake = bake;
                tracked.pose = pose;
                tracked.baked = true;
                tracked.present = false;
                tracked.sableDrawing = false;
            }
        } catch (final Throwable t) {
            Logger.error("[Voxy] Sable LOD: failed to read saved ghosts", t);
        }
    }

    private static void closeWorld(boolean refreshRenderer) {
        try {
            try {
                finishWrites();
            } finally {
                // Drain all work before releasing this world's mapper or opening another store.
                finishSnapshots();
            }
            if (engine != null) SableGhostRegistry.detach(engine, refreshRenderer);
        } finally {
            SableGhostRenderer.clear();
            clearTracking();
            engine = null;
            store = null;
            biomeId = -1;
            loadedWorldId = null;
        }
    }

    static void onLevelUnload(boolean refreshRenderer) {
        try {
            closeWorld(refreshRenderer);
        } finally {
            SableServerRange.restore();
        }
    }
}
