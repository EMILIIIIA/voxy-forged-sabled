package me.cortex.voxy.common.compat.sable;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps "ghost" voxels in Voxy's LOD store for Sable physics sub-levels (airships/contraptions).
 *
 * <p>Voxy has no notion of moving structures: its storage is terrain-shaped, one 16&sup3; section at a
 * time, and anything ingested into a section is expected to stay there. Sable structures move, and
 * Sable stops rendering/tracking them past its own sub-level render/tracking distance, so they
 * disappear from the LOD horizon. This registry bridges the two:</p>
 *
 * <ul>
 *   <li><b>Bake:</b> a sub-level's blocks are written into the sections it currently occupies
 *       ({@link #setShipBlocks}). Because they live in Voxy's own storage, they are rendered by the
 *       normal LOD pipeline and survive Sable unloading the structure.</li>
 *   <li><b>Co-existence:</b> {@link #mergeIncoming} is called for every terrain section Voxy ingests.
 *       Ghost cells are merged into the incoming data and the terrain value underneath them is
 *       remembered ({@code baseline}), so terrain keeps streaming in and the structure does not get
 *       erased when the player walks up to it.</li>
 *   <li><b>Move/remove:</b> {@link #setShipBlocks} diffs the new cell set against the old one and
 *       rebuilds only the sections that changed, restoring the remembered baseline for cells the
 *       structure no longer covers.</li>
 * </ul>
 *
 * <p>Everything here is plain Voxy data - no Sable types - so the class loads and is inert whether
 * or not Sable is installed. The Sable-facing half lives in
 * {@code me.cortex.voxy.client.compat.sable}.</p>
 */
public final class SableGhostRegistry {
    // Mapper leaves the low 27 bits free, and mipping preserves the selected voxel.
    public static final long GHOST_VOXEL_BIT = 1L;

    public static boolean hasGhostsNear(WorldEngine engine, double cameraX, double cameraZ, int radiusChunks) {
        var registry = REGISTRIES.get(engine);
        if (registry == null || !registry.hasGhosts) return false;
        int cx = (int) Math.floor(cameraX) >> 4;
        int cz = (int) Math.floor(cameraZ) >> 4;
        synchronized (registry.lock) {
            for (long key : registry.sections.keySet()) {
                if (Math.abs(unkeyX(key) - cx) <= radiusChunks && Math.abs(unkeyZ(key) - cz) <= radiusChunks) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final Map<WorldEngine, SableGhostRegistry> REGISTRIES = new ConcurrentHashMap<>();

    /**
     * Packed light byte for ghost voxels: sky light 15, block light 0.
     *
     * <p>The nibbles are low = sky, high = block (see {@code VoxelIngestService.getLightingSupplier}
     * and {@code Mipper}), and the LOD shader samples the lightmap as {@code (block, sky)}. Writing
     * 0xF0 by mistake means "block light 15, sky light 0", which samples the lightmap at full block
     * light and zero sky light - that is why the baked ships looked dark in daylight.</p>
     */
    public static final byte GHOST_LIGHT = 0x0F;

    /** Level-0 section volume, see {@link VoxelizedSection}. */
    private static final int LEVEL0_VOLUME = 16 * 16 * 16;
    /** Size of a full {@link VoxelizedSection} (level 0 + its four mip levels). */
    private static final int SECTION_ARRAY_SIZE = LEVEL0_VOLUME + 8 * 8 * 8 + 4 * 4 * 4 + 2 * 2 * 2 + 1;

    private final WorldEngine engine;
    private final Map<Long, GhostSection> sections = new HashMap<>();
    private final Map<UUID, GhostShip> ships = new HashMap<>();
    private final Object lock = new Object();
    private volatile boolean hasGhosts;
    private long rebuilds;
    private long mergedSections;
    private long mergeNanos;
    private long writeNanos;
    private long maxWriteNanos;
    private long writeCount;

    private SableGhostRegistry(final WorldEngine engine) {
        this.engine = engine;
    }

    /** @return the registry for {@code engine}, creating it on first use. */
    public static SableGhostRegistry of(final WorldEngine engine) {
        return REGISTRIES.computeIfAbsent(engine, SableGhostRegistry::new);
    }

    /** Hot path: called from the ingest worker for every section, must be cheap when unused. */
    public static void mergeIncoming(final WorldEngine engine, final VoxelizedSection section) {
        final SableGhostRegistry registry = REGISTRIES.get(engine);
        if (registry == null || !registry.hasGhosts) {
            return;
        }
        registry.merge(section);
    }

    /** Drops all ghost state for a world (level unload / engine shutdown). */
    public static void discard(final WorldEngine engine) {
        REGISTRIES.remove(engine);
    }

    public static void discardAll() {
        REGISTRIES.clear();
    }

    // ---------------------------------------------------------------------------------------------
    // Ingest merge
    // ---------------------------------------------------------------------------------------------

    private void merge(final VoxelizedSection section) {
        final long t0 = System.nanoTime();
        final GhostSection ghost;
        synchronized (this.lock) {
            ghost = this.sections.get(key(section.x, section.y, section.z));
        }
        if (ghost == null) {
            return;
        }
        synchronized (ghost) {
            if (ghost.ghost.isEmpty()) {
                return;
            }
            final long[] data = section.section;
            for (final Long2LongMap.Entry entry : ghost.ghost.long2LongEntrySet()) {
                final int idx = (int) entry.getLongKey();
                ghost.baseline.put(idx, data[idx]);
                data[idx] = entry.getLongValue() | GHOST_VOXEL_BIT;
            }
            section.lvl0NonAirCount = countNonAir(data);
            this.mergedSections++;
            this.mergeNanos += System.nanoTime() - t0;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Ship (structure) bookkeeping
    // ---------------------------------------------------------------------------------------------

    /** A single structure's baked voxels, grouped by section key. */
    public record ShipBake(Map<Long, Long2LongOpenHashMap> cellsBySection, long cellCount) {}

    /**
     * Publishes the freshly baked cells of one structure.
     *
     * @param id            stable structure id (Sable sub-level UUID)
     * @param bake          cells per section, see {@link #bakeCells}
     * @param lastPose      pose used for this bake, only stored for diagnostics
     * @param stillPresent  {@code true} while Sable still tracks the structure. When {@code false}
     *                      the cells are kept (that is the whole point) but marked stale.
     */
    public void setShipBlocks(final UUID id, final ShipBake bake, final double[] lastPose, final boolean stillPresent) {
        final List<Long> touched = new ArrayList<>();
        synchronized (this.lock) {
            GhostShip ship = this.ships.get(id);
            if (ship == null) {
                ship = new GhostShip(id);
                this.ships.put(id, ship);
            }
            final Set<Long> keys = new HashSet<>(ship.cellsBySection.keySet());
            keys.addAll(bake.cellsBySection().keySet());

            for (final Long sectionKey : keys) {
                final Long2LongOpenHashMap oldCells = ship.cellsBySection.get(sectionKey);
                final Long2LongOpenHashMap newCells = bake.cellsBySection().get(sectionKey);
                if (sameCells(oldCells, newCells)) {
                    continue;
                }
                touched.add(sectionKey);
                if (newCells == null) {
                    ship.cellsBySection.remove(sectionKey);
                } else {
                    ship.cellsBySection.put(sectionKey, newCells);
                }
                GhostSection ghost = this.sections.get(sectionKey);
                if (ghost == null) {
                    ghost = new GhostSection(unkeyX(sectionKey), unkeyY(sectionKey), unkeyZ(sectionKey));
                    this.sections.put(sectionKey, ghost);
                }
                if (newCells == null) {
                    ghost.parts.remove(id);
                } else {
                    ghost.parts.put(id, newCells);
                }
                ghost.rebuildUnion();
            }
            ship.lastPose = lastPose;
            ship.present = stillPresent;
            ship.cellCount = bake.cellCount();
            ship.bakes++;
            this.hasGhosts = !this.sections.isEmpty();
        }
        this.rebuild(touched);
    }

    /** Marks a structure as no longer known to Sable, keeping its ghost cells. */
    public void markRemoved(final UUID id) {
        synchronized (this.lock) {
            final GhostShip ship = this.ships.get(id);
            if (ship != null) {
                ship.present = false;
            }
        }
    }

    /** Forgets a structure and restores the terrain underneath its cells. */
    public void dropShip(final UUID id) {
        final List<Long> touched = new ArrayList<>();
        synchronized (this.lock) {
            final GhostShip ship = this.ships.remove(id);
            if (ship == null) {
                return;
            }
            for (final Map.Entry<Long, Long2LongOpenHashMap> entry : ship.cellsBySection.entrySet()) {
                final GhostSection ghost = this.sections.get(entry.getKey());
                if (ghost == null) {
                    continue;
                }
                ghost.parts.remove(id);
                ghost.rebuildUnion();
                touched.add(entry.getKey());
            }
            this.hasGhosts = !this.sections.isEmpty();
        }
        this.rebuild(touched);
    }

    /** Forgets every structure and restores the terrain underneath. */
    public void clear() {
        final List<Long> touched = new ArrayList<>();
        synchronized (this.lock) {
            for (final GhostSection ghost : this.sections.values()) {
                ghost.parts.clear();
                ghost.rebuildUnion();
                touched.add(key(ghost.sx, ghost.sy, ghost.sz));
            }
            this.ships.clear();
            this.hasGhosts = false;
        }
        this.rebuild(touched);
    }

    // ---------------------------------------------------------------------------------------------
    // Section rebuild (write ghost cells into the world, restoring the baseline where they went away)
    // ---------------------------------------------------------------------------------------------

    private void rebuild(final List<Long> sectionKeys) {
        if (sectionKeys.isEmpty()) {
            return;
        }
        for (final Long sectionKey : sectionKeys) {
            final GhostSection ghost;
            Long2LongOpenHashMap wanted;
            synchronized (this.lock) {
                ghost = this.sections.get(sectionKey);
                if (ghost == null) {
                    continue;
                }
                synchronized (ghost) {
                    if (ghost.ghost.isEmpty() && ghost.baseline.isEmpty()) {
                        this.sections.remove(sectionKey);
                        continue;
                    }
                    wanted = new Long2LongOpenHashMap(ghost.ghost);
                }
            }
            this.writeSection(ghost, wanted);
            synchronized (this.lock) {
                synchronized (ghost) {
                    if (ghost.ghost.isEmpty() && ghost.baseline.isEmpty()) {
                        this.sections.remove(sectionKey);
                    }
                }
            }
        }
        synchronized (this.lock) {
            this.hasGhosts = !this.sections.isEmpty();
        }
    }

    private void writeSection(final GhostSection ghost, final Long2LongOpenHashMap wanted) {
        final long t0 = System.nanoTime();
        try {
            final long[] level0 = this.readLevel0(ghost);
            final Long2LongOpenHashMap knownBaseline;
            synchronized (ghost) {
                knownBaseline = new Long2LongOpenHashMap(ghost.baseline);
            }
            // Cells this structure no longer covers: put the remembered terrain value back.
            for (final Long2LongMap.Entry entry : knownBaseline.long2LongEntrySet()) {
                final int idx = (int) entry.getLongKey();
                if (!wanted.containsKey(idx)) {
                    level0[idx] = entry.getLongValue();
                }
            }
            // Apply the current cells. Cells we have no baseline for get the value that was in the
            // world underneath them right now.
            final Long2LongOpenHashMap additions = new Long2LongOpenHashMap();
            for (final Long2LongMap.Entry entry : wanted.long2LongEntrySet()) {
                final int idx = (int) entry.getLongKey();
                if (!knownBaseline.containsKey(idx)) {
                    additions.put(idx, level0[idx]);
                }
                level0[idx] = entry.getLongValue() | GHOST_VOXEL_BIT;
            }
            // Only touch the baseline cells that actually changed, so a terrain ingest that ran
            // concurrently keeps the fresh values it recorded.
            synchronized (ghost) {
                for (final Long2LongMap.Entry entry : knownBaseline.long2LongEntrySet()) {
                    final int idx = (int) entry.getLongKey();
                    if (!wanted.containsKey(idx)) {
                        ghost.baseline.remove(idx);
                    }
                }
                for (final Long2LongMap.Entry entry : additions.long2LongEntrySet()) {
                    ghost.baseline.putIfAbsent(entry.getLongKey(), entry.getLongValue());
                }
            }

            final VoxelizedSection section = new VoxelizedSection(new long[SECTION_ARRAY_SIZE]);
            System.arraycopy(level0, 0, section.section, 0, LEVEL0_VOLUME);
            section.lvl0NonAirCount = countNonAir(section.section);
            section.setPosition(ghost.sx, ghost.sy, ghost.sz);
            WorldConversionFactory.mipSection(section, this.engine.getMapper());
            // Mirror terrain ingest: a section the engine has never seen has to be marked active, or
            // the renderer may not consider it part of the world it draws.
            this.engine.markActive();
            WorldUpdater.insertUpdate(this.engine, section);
            final long elapsed = System.nanoTime() - t0;
            this.writeNanos += elapsed;
            if (elapsed > this.maxWriteNanos) this.maxWriteNanos = elapsed;
            this.writeCount++;
            this.rebuilds++;
            // Nudge the renderer: a section written into a top-level node that was built before it
            // existed is not picked up until the node re-reads its children. Emitting a
            // child-existence change for every ancestor makes NodeManager add the new child (and
            // request its geometry) immediately, instead of waiting for the node to be rebuilt by
            // player movement.
            for (int lvl = 1; lvl <= WorldEngine.MAX_LOD_LAYER; lvl++) {
                final WorldSection parent = this.engine.acquire(lvl, ghost.sx >> (lvl + 1),
                        ghost.sy >> (lvl + 1), ghost.sz >> (lvl + 1));
                try {
                    this.engine.markDirty(parent, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT, 0);
                } catch (final IllegalStateException ignored) {
                    // world went away mid-write
                } finally {
                    parent.release();
                }
            }
            // Read the section back: if another structure (or a concurrent terrain ingest) clobbered
            // these cells, the ghost is in the store but not on screen - exactly the symptom to catch.
            final long present = this.countCellsInSection(ghost, wanted);
            if (present != wanted.size()) {
                Logger.warn("[Voxy] Sable LOD: section " + ghost.sx + "," + ghost.sy + "," + ghost.sz
                        + " holds " + present + "/" + wanted.size() + " ghost cells right after writing");
            }
        } catch (final IllegalStateException e) {
            // World went away mid-frame (level change) - the registry is discarded with the engine.
            Logger.warn("[Voxy] Sable LOD: dropping ghost write, world is no longer live");
        } catch (final Throwable t) {
            Logger.error("[Voxy] Sable LOD: failed to write ghost section", t);
        }
    }

    /** How many of the given cells are in this section right now (write verification). */
    private long countCellsInSection(final GhostSection ghost, final Long2LongOpenHashMap cells) {
        final long[] level0 = this.readLevel0(ghost);
        long present = 0;
        for (final Long2LongMap.Entry entry : cells.long2LongEntrySet()) {
            if ((level0[(int) entry.getLongKey()] & ~GHOST_VOXEL_BIT) == entry.getLongValue()) {
                present++;
            }
        }
        return present;
    }

    /** Copies the 16&sup3; level-0 slice of the 32&sup3; world section that owns this chunk section. */
    private long[] readLevel0(final GhostSection ghost) {
        final long[] out = new long[LEVEL0_VOLUME];
        final WorldSection worldSection = this.engine.acquire(0, ghost.sx >> 1, ghost.sy >> 1, ghost.sz >> 1);
        try {
            final long[] full = worldSection.copyData();
            final int ox = (ghost.sx & 1) * 16;
            final int oy = (ghost.sy & 1) * 16;
            final int oz = (ghost.sz & 1) * 16;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        out[(y << 8) | (z << 4) | x] = full[WorldSection.getIndex(ox + x, oy + y, oz + z)];
                    }
                }
            }
        } finally {
            worldSection.release();
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------------------------------------

    private long liveCells() {
        long cells = 0;
        synchronized (this.lock) {
            for (final GhostSection section : this.sections.values()) {
                cells += section.ghost.size();
            }
        }
        return cells;
    }

    public boolean hasGhosts() {
        return this.hasGhosts;
    }

    public int shipCount() {
        synchronized (this.lock) {
            return this.ships.size();
        }
    }

    public int sectionCount() {
        synchronized (this.lock) {
            return this.sections.size();
        }
    }

    public long rebuildCount() {
        return this.rebuilds;
    }

    public long mergedSectionCount() {
        return this.mergedSections;
    }

    /** Human readable dump for {@code /voxy sable status}. */
    public List<String> describe() {
        final List<String> out = new ArrayList<>();
        out.add("perf: ghost writes=" + this.writeCount
                + " avg=" + String.format(java.util.Locale.ROOT, "%.2f", this.writeCount == 0 ? 0.0 : this.writeNanos / 1.0e6 / this.writeCount) + " ms"
                + " max=" + String.format(java.util.Locale.ROOT, "%.2f", this.maxWriteNanos / 1.0e6) + " ms"
                + ", terrain merges=" + this.mergedSections
                + " avg=" + String.format(java.util.Locale.ROOT, "%.1f", this.mergedSections == 0 ? 0.0 : this.mergeNanos / 1.0e3 / this.mergedSections) + " us"
                + ", ghost cells live=" + this.liveCells());
        synchronized (this.lock) {
            out.add("structures: " + this.ships.size() + ", ghost sections: " + this.sections.size()
                    + ", writes: " + this.rebuilds + ", terrain merges: " + this.mergedSections);
            for (final GhostShip ship : this.ships.values()) {
                out.add("  " + ship.id + (ship.present ? " [tracked]" : " [ghost]")
                        + " cells=" + ship.cellCount + " sections=" + ship.cellsBySection.size()
                        + " bakes=" + ship.bakes + " pose=" + formatPose(ship.lastPose));
            }
        }
        return out;
    }

    private static String formatPose(final double[] pose) {
        if (pose == null || pose.length < 3) {
            return "?";
        }
        return String.format(java.util.Locale.ROOT, "%.1f/%.1f/%.1f", pose[0], pose[1], pose[2]);
    }

    /** Decodes a packed section key back into {@code {x, y, z}} (16&sup3; section coordinates). */
    public static int[] decodeSectionKey(final long key) {
        return new int[]{unkeyX(key), unkeyY(key), unkeyZ(key)};
    }

    /**
     * How many of the given cells are actually present in the world right now. This is a write-path
     * probe: it reads the engine back without involving the renderer, so "ghost written but not drawn"
     * can be told apart from "ghost never written".
     */
    public long countCellsPresent(final Map<Long, Long2LongOpenHashMap> cellsBySection) {
        long present = 0;
        int examined = 0;
        for (final Map.Entry<Long, Long2LongOpenHashMap> entry : cellsBySection.entrySet()) {
            if (examined++ >= 512) {
                break;
            }
            final long key = entry.getKey();
            final int sx = unkeyX(key);
            final int sy = unkeyY(key);
            final int sz = unkeyZ(key);
            final WorldSection worldSection;
            try {
                worldSection = this.engine.acquireIfExists(0, sx >> 1, sy >> 1, sz >> 1);
            } catch (final IllegalStateException e) {
                return present;
            }
            if (worldSection == null) {
                continue;
            }
            try {
                final long[] full = worldSection.copyData();
                final int ox = (sx & 1) * 16;
                final int oy = (sy & 1) * 16;
                final int oz = (sz & 1) * 16;
                for (final Long2LongMap.Entry cell : entry.getValue().long2LongEntrySet()) {
                    final int idx = (int) cell.getLongKey();
                    final int lx = idx & 15;
                    final int lz = (idx >> 4) & 15;
                    final int ly = (idx >> 8) & 15;
                    if (full[WorldSection.getIndex(ox + lx, oy + ly, oz + lz)] == (cell.getLongValue() | GHOST_VOXEL_BIT)) {
                        present++;
                    }
                }
            } finally {
                worldSection.release();
            }
        }
        return present;
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Builds a {@link ShipBake} from absolute world-space block positions, packing them into the
     * 16&sup3; sections Voxy stores. One instance per structure bake; not thread safe.
     */
    public static final class ShipBakeBuilder {
        private final Map<Long, Long2LongOpenHashMap> bySection = new HashMap<>();
        private long count;

        public void add(final int x, final int y, final int z, final int blockId, final int biomeId) {
            final long sectionKey = key(x >> 4, y >> 4, z >> 4);
            final Long2LongOpenHashMap cells = this.bySection.computeIfAbsent(sectionKey, k -> new Long2LongOpenHashMap());
            final int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            cells.put(idx, Mapper.composeMappingId((byte) GHOST_LIGHT, blockId, biomeId));
            this.count++;
        }

        public long cellCount() {
            return this.count;
        }

        public ShipBake build() {
            return new ShipBake(this.bySection, this.count);
        }
    }

    /** Level-0 voxel id for a block: full sky light, no block light. */
    public static long voxelId(final Mapper mapper, final int blockId, final int biomeId) {
        return Mapper.composeMappingId((byte) GHOST_LIGHT, blockId, biomeId);
    }

    private static boolean sameCells(final Long2LongOpenHashMap a, final Long2LongOpenHashMap b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.equals(b);
    }

    private static int countNonAir(final long[] data) {
        int nonAir = 0;
        for (int i = 0; i < LEVEL0_VOLUME; i++) {
            if (!Mapper.isAir(data[i])) {
                nonAir++;
            }
        }
        return nonAir;
    }

    private static long key(final int sx, final int sy, final int sz) {
        return ((long) (sy & 0x1FFFFF) << 42) | ((long) (sz & 0x1FFFFF) << 21) | (sx & 0x1FFFFF);
    }

    private static int unkeyX(final long key) {
        return sign21((int) (key & 0x1FFFFF));
    }

    private static int unkeyY(final long key) {
        return sign21((int) ((key >> 42) & 0x1FFFFF));
    }

    private static int unkeyZ(final long key) {
        return sign21((int) ((key >> 21) & 0x1FFFFF));
    }

    private static int sign21(final int value) {
        return (value & 0x100000) != 0 ? value - 0x200000 : value;
    }

    private static final class GhostShip {
        final UUID id;
        final Map<Long, Long2LongOpenHashMap> cellsBySection = new HashMap<>();
        double[] lastPose;
        boolean present = true;
        long cellCount;
        int bakes;

        GhostShip(final UUID id) {
            this.id = id;
        }
    }

    private static final class GhostSection {
        final int sx;
        final int sy;
        final int sz;
        final Map<UUID, Long2LongOpenHashMap> parts = new HashMap<>();
        final Long2LongOpenHashMap ghost = new Long2LongOpenHashMap();
        final Long2LongOpenHashMap baseline = new Long2LongOpenHashMap();

        GhostSection(final int sx, final int sy, final int sz) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
        }

        void rebuildUnion() {
            this.ghost.clear();
            for (final Long2LongOpenHashMap part : this.parts.values()) {
                this.ghost.putAll(part);
            }
        }
    }
}
