package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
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
import java.io.OutputStream;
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
    private static int cursor;
    private static boolean warnedNoPlot;
    private static String loadedWorldId;
    private static long lastPersistTick = -1_000_000L;
    private static boolean dirtyGhostFile;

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
        boolean swivel;
        List<SableAttachments.Cell> swivelCells;
        Matrix4x3d latestSwivelTransform;
        double[] latestSwivelPose;
        boolean present = true;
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
        int notDrawingScans;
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
            clearTracking();
            engine = currentEngine;
            biomeId = -1;
            loadedWorldId = worldId;
            restoreGhosts(worldId);
        }
        if (engine != null) {
            maybePersistGhosts(minecraft);
        }
        if (engine == null) {
            return;
        }

        final long gameTime = minecraft.level.getGameTime();
        final int interval = Math.max(1, VoxyConfig.CONFIG.sableBakeIntervalTicks);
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

        tickAttachments(minecraft, byId, gameTime);
        captureNewSwivel(byId, gameTime);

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
                if (handleStructure(minecraft, subLevel, pose, tracked, maxBakes, bakesThisScan)) {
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
        final boolean drawing;
        try {
            final SubLevelRenderData renderData = subLevel.getRenderData();
            drawing = !subLevel.isRemoved() && renderData != null && renderData.getVisibleSectionCount() > 0;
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
        if (tracked.swivel && tracked.offsetKnown) {
            tracked.latestSwivelTransform = SableAttachments.plotTransform(pose, tracked.offsetX, tracked.offsetZ);
            tracked.latestSwivelPose = poseArray(pose);
        }
        syncPublication(tracked, minecraft, pose);
    }

    private static boolean handleStructure(final Minecraft minecraft, final ClientSubLevel subLevel,
                                           final Pose3dc pose, final Tracked tracked,
                                           final int maxBakes, final int bakesThisScan) {
        final double distance = horizontalDistanceSq(minecraft, pose);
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

        syncPublication(tracked, minecraft, pose);
        return didWork;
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
            SableGhostRegistry.of(engine).dropShip(tracked.id);
            SableGhostRenderer.drop(tracked.id);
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
        SableGhostRegistry.of(engine).setShipBlocks(tracked.id, bake, pose, tracked.present);
        SableGhostRenderer.build(tracked.id, bake.cellsBySection(), engine.getMapper());
        tracked.flushedVersion = tracked.cacheVersion;
        tracked.baked = true;
        tracked.publishedBake = bake;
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

    private static void clearTracking() {
        TRACKED.clear();
        ATTACHMENTS.clear();
        nextAttachmentScan = 0;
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

    private static void captureNewSwivel(Map<UUID, ClientSubLevel> live, long now) {
        var iterator = PENDING_SWIVELS.iterator();
        if (!iterator.hasNext()) return;
        UUID id = iterator.next();
        iterator.remove();
        var child = live.get(id);
        var tracked = TRACKED.get(id);
        if (child == null || tracked == null || tracked.tooBig) return;
        try {
            if (bakeToCache(child, child.renderPose(), tracked)) {
                tracked.nextForcedBake = now + 200;
            }
        } catch (RuntimeException | LinkageError e) {
            SableAttachments.report(e);
        }
    }

    private static int discoverAttachments(Iterable<? extends Entity> entities, ClientSubLevel expectedOwner, long now, int limit, boolean refresh) {
        var type = SableAttachments.entityType();
        if (type == null || engine == null) return 0;
        int attempted = 0;
        for (Entity entity : entities) {
            if (!type.isInstance(entity) || entity.isRemoved()) continue;
            var id = entity.getUUID();
            var current = ATTACHMENTS.get(id);
            if (current != null && current.entity == entity && (!refresh || now < current.nextSnapshot)) continue;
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
            if (current != null && current.entity == entity && current.parent.equals(parent.getUniqueId())) {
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
            discoverAttachments(level.getEntitiesOfClass(SableAttachments.entityType(), bounds), parent, now, 2, false);
        } catch (RuntimeException | LinkageError e) {
            SableAttachments.report(e);
        }
    }

    private static void dropAttachmentGhost(UUID id) {
        Tracked previous = TRACKED.remove(id);
        if (previous == null) return;
        SableGhostRegistry.of(engine).dropShip(id);
        SableGhostRenderer.drop(id);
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
                iterator.remove();
                continue;
            }
            if (parent != null && owner != null && !attachment.entity.isRemoved()) {
                attachment.parentView = parent;
                if (!attachment.sampledFrame) updateAttachmentPose(attachment, parent, owner, 1.0f);
                attachment.sampledFrame = false;
                attachment.missingTicks = 0;
                continue;
            }
            if (parent != null && ++attachment.missingTicks < 6) continue;
            BlockEntity controller = parent != null && attachment.controller != null
                    ? parent.getLevel().getBlockEntity(attachment.controller) : null;
            if (attachment.transform != null
                    && (parent == null || owner == null || !owner.sableDrawing
                    || (!SableAttachments.isStopped(controller) && !returnedToPlot(attachment, parent)))) {
                publishAttachment(attachment);
            }
            iterator.remove();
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

    private static void publishAttachment(Attachment attachment) {
        var mapper = engine.getMapper();
        boolean propeller = SableAttachments.isPropeller(attachment.entity);
        var transform = propeller ? SableAttachments.alignPropeller(attachment.transform,
                SableAttachments.propellerAxis(attachment.entity)) : attachment.transform;
        var bake = SableAttachments.voxelize(attachment.cells, transform, resolveBiomeId(mapper), mapper);
        if (bake.cellCount() == 0) return;
        var tracked = new Tracked(attachment.id);
        tracked.cachedBake = bake;
        tracked.cachedPose = new double[]{transform.m30(), transform.m31(), transform.m32(), 0, 0, 0, 1};
        tracked.present = false;
        tracked.sableDrawing = false;
        TRACKED.put(attachment.id, tracked);
        flushCache(tracked, true);
    }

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

        registerBearings(tracked, cursor.bearings);
        discoverPlotAttachments(subLevel, subLevel.getLevel().getGameTime());
        if (cursor.swivelCells != null) {
            tracked.swivelCells = cursor.swivelCells;
            tracked.latestSwivelTransform = SableAttachments.plotTransform(pose, tracked.offsetX, tracked.offsetZ);
            tracked.latestSwivelPose = poseArray(pose);
        }
        final SableGhostRegistry.ShipBake bake = builder.build();
        double[] previousPose = tracked.cachedPose;
        tracked.cachedBake = bake;
        tracked.cachedPose = poseArray(pose);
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
    private static final class BakeCursor {
        final SableGhostRegistry.ShipBakeBuilder builder;
        final Mapper mapper;
        final int biomeId;
        final Pose3dc pose;
        final Tracked tracked;
        final int maxBlocks;
        int blocks;
        int sections;
        boolean overflow;
        final List<BlockEntity> bearings = new ArrayList<>();
        final List<SableAttachments.Cell> swivelCells;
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
            this.swivelCells = tracked.swivel ? new ArrayList<>() : null;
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
        final var appearance = BlockEntityLodOverrides.collect(chunk);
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
                        emitBlock(cursor, bx, by, bz, blockId);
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
        final double lodStart = Math.max(32.0, minecraft.options.getEffectiveRenderDistance() * 16.0 - 8.0);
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

    static void appendStatus(final List<String> out) {
        out.add("Client structures: " + TRACKED.size() + ", live Create attachments: " + ATTACHMENTS.size());
        if (engine != null) {
            out.addAll(SableGhostRegistry.of(engine).describe());
        }
    }

    static int clearGhosts() {
        final int sections = engine == null ? 0 : SableGhostRegistry.of(engine).sectionCount();
        if (engine != null) {
            SableGhostRegistry.of(engine).clear();
        }
        for (final Tracked tracked : TRACKED.values()) {
            tracked.baked = false;
            tracked.publishedBake = null;
            tracked.flushedVersion = tracked.cacheVersion;
        }
        SableGhostRenderer.clear();
        dirtyGhostFile = true;
        return sections;
    }

    static void forceRebake() {
        for (Tracked tracked : TRACKED.values()) {
            if (!tracked.present) continue;
            tracked.tooBig = false;
            tracked.offsetFailures = 0;
            tracked.nextForcedBake = 0;
        }
        lastScanTick = -1_000_000L;
        nextAttachmentScan = 0;
        for (Attachment attachment : ATTACHMENTS.values()) attachment.nextSnapshot = 0;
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
        if (dirtyGhostFile) persistGhosts();
    }

    /** Writes every live ghost's captured cells to {@code <gameDir>/voxysable/ghosts-<world>.nbt}. */
    static void persistGhosts() {
        if (engine == null || loadedWorldId == null || !VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        if (!dirtyGhostFile) return;
        try {
            final CompoundTag root = new CompoundTag();
            root.putInt("format", GHOST_FORMAT);
            root.putString("world", loadedWorldId);
            final ListTag ships = new ListTag();
            long cellsWritten = 0;
            int written = 0;
            for (final Tracked tracked : TRACKED.values()) {
                if (!tracked.baked || tracked.publishedBake == null) continue;
                if (written >= MAX_PERSIST_SHIPS || cellsWritten + tracked.publishedBake.cellCount() > MAX_PERSIST_CELLS) {
                    Logger.warn("[Voxy] Sable LOD: ghost persist budget reached, the rest only lasts this session");
                    break;
                }
                final CompoundTag ship = new CompoundTag();
                ship.putUUID("id", tracked.id);
                final double[] pose = tracked.pose;
                ship.putDouble("x", pose[0]);
                ship.putDouble("y", pose[1]);
                ship.putDouble("z", pose[2]);
                ship.putDouble("qx", pose.length > 3 ? pose[3] : 0.0);
                ship.putDouble("qy", pose.length > 4 ? pose[4] : 0.0);
                ship.putDouble("qz", pose.length > 5 ? pose[5] : 0.0);
                ship.putDouble("qw", pose.length > 6 ? pose[6] : 1.0);
                final ListTag sections = new ListTag();
                for (final Map.Entry<Long, Long2LongOpenHashMap> entry : tracked.publishedBake.cellsBySection().entrySet()) {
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
                written++;
            }
            root.put("ships", ships);
            final Path file = ghostsFile(loadedWorldId);
            Files.createDirectories(file.getParent());
            final Path temporary = Files.createTempFile(file.getParent(), "ghosts-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(temporary)) {
                    NbtIo.writeCompressed(root, out);
                }
                try {
                    Files.move(temporary, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                dirtyGhostFile = false;
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (final Throwable t) {
            Logger.error("[Voxy] Sable LOD: failed to save ghosts", t);
        }
    }

    private static void restoreGhosts(final String worldId) {
        if (engine == null || worldId == null || !VoxyConfig.CONFIG.sableGhostPersist) {
            return;
        }
        final Path file = ghostsFile(worldId);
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
            final int maxBlockId = engine.getMapper().getBlockStateCount();
            long restoredCells = 0;
            for (int i = 0; i < Math.min(ships.size(), MAX_PERSIST_SHIPS) && restoredCells < MAX_PERSIST_CELLS; i++) {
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
                    final long[] ids = section.getLongArray("v");
                    if (indices.length == 0 || indices.length > 4096 || indices.length != ids.length) {
                        continue;
                    }
                    final Long2LongOpenHashMap cells = new Long2LongOpenHashMap(indices.length);
                    for (int k = 0; k < indices.length; k++) {
                        int blockId = Mapper.getBlockId(ids[k]);
                        if (indices[k] >= 0 && indices[k] < 4096 && blockId > 0 && blockId < maxBlockId) {
                            cells.put(indices[k], ids[k] & ~SableGhostRegistry.GHOST_VOXEL_BIT);
                        }
                    }
                    if (cells.isEmpty()) continue;
                    long key = section.getLong("k");
                    if (cellsBySection.containsKey(key)) continue;
                    if (count + cells.size() > MAX_PERSIST_CELLS - restoredCells) break;
                    cellsBySection.put(key, cells);
                    count += cells.size();
                }
                if (cellsBySection.isEmpty()) {
                    continue;
                }
                restoredCells += count;
                final SableGhostRegistry.ShipBake bake = new SableGhostRegistry.ShipBake(cellsBySection, count);
                SableGhostRegistry.of(engine).setShipBlocks(id, bake, pose, false);
                SableGhostRenderer.build(id, bake.cellsBySection(), engine.getMapper());
                final Tracked tracked = TRACKED.computeIfAbsent(id, Tracked::new);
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

    static void onLevelUnload() {
        SableGhostRenderer.clear();
        persistGhosts();
        SableServerRange.restore();
        clearTracking();
        engine = null;
        biomeId = -1;
        loadedWorldId = null;
        lastScanTick = -1_000_000L;
        lastPersistTick = -1_000_000L;
    }
}
