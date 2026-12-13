package me.cortex.voxy.common.compat.sable;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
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
import java.util.function.BooleanSupplier;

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
 *   <li><b>Co-existence:</b> {@link #insertTerrain} is called for every terrain section Voxy ingests.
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
        return sectionPositions(engine).hasNearby(cameraX, cameraZ, radiusChunks);
    }

    // Snapshot coordinates, never mutable voxel maps. Projecting them must not
    // hold the registry lock while an unload writer is publishing a ship.
    public static final class SectionPositions {
        private static final SectionPositions EMPTY = new SectionPositions(new int[0]);
        private final int[] xyz;

        private SectionPositions(int[] xyz) { this.xyz = xyz; }
        public int size() { return xyz.length / 3; }
        public int x(int i) { return xyz[3 * i]; }
        public int y(int i) { return xyz[3 * i + 1]; }
        public int z(int i) { return xyz[3 * i + 2]; }

        public boolean hasNearby(double cameraX, double cameraZ, int radius) {
            int cx = (int) Math.floor(cameraX) >> 4;
            int cz = (int) Math.floor(cameraZ) >> 4;
            for (int i = 0; i < size(); ++i) {
                if (Math.abs(x(i) - cx) <= radius && Math.abs(z(i) - cz) <= radius) return true;
            }
            return false;
        }
    }

    public static SectionPositions sectionPositions(WorldEngine engine) {
        var registry = REGISTRIES.get(engine);
        if (registry == null || !registry.hasGhosts) return SectionPositions.EMPTY;
        synchronized (registry.lock) {
            if (registry.positions == null) {
                int[] xyz = new int[registry.sections.size() * 3];
                int next = 0;
                for (GhostSection section : registry.sections.values()) {
                    xyz[next++] = section.sx;
                    xyz[next++] = section.sy;
                    xyz[next++] = section.sz;
                }
                registry.positions = new SectionPositions(xyz);
            }
            return registry.positions;
        }
    }

    private static final Map<WorldEngine, SableGhostRegistry> REGISTRIES = new ConcurrentHashMap<>();
    private static final Object[] UPDATE_LOCKS = new Object[256];

    static {
        java.util.Arrays.setAll(UPDATE_LOCKS, index -> new Object());
    }

    private static Object updateLock(WorldEngine engine, int x, int y, int z) {
        long key = key(x >> 1, y >> 1, z >> 1);
        return UPDATE_LOCKS[(Long.hashCode(key * 0x9e3779b97f4a7c15L) ^ System.identityHashCode(engine)) & 255];
    }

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
    private SectionPositions positions; // guarded by lock, invalidated only when keys change

    private SableGhostRegistry(final WorldEngine engine) {
        this.engine = engine;
    }

    /** @return the registry for {@code engine}, creating it on first use. */
    public static SableGhostRegistry of(final WorldEngine engine) {
        return REGISTRIES.computeIfAbsent(engine, SableGhostRegistry::new);
    }

    /** Serializes terrain publication against ghost writes touching the same base world section. */
    public static void insertTerrain(WorldEngine engine, VoxelizedSection section, boolean hasTerrainData) {
        insertTerrain(engine, section, hasTerrainData, false);
    }

    public static void insertTerrain(WorldEngine engine, VoxelizedSection section, boolean hasTerrainData,
                                     boolean preserveAppearance) {
        if (hasTerrainData && !preserveAppearance) WorldConversionFactory.mipSection(section, engine.getMapper());
        synchronized (updateLock(engine, section.x, section.y, section.z)) {
            if (hasTerrainData && preserveAppearance) {
                preserveMatchingMaterials(engine, section);
                WorldConversionFactory.mipSection(section, engine.getMapper());
            }
            SableGhostRegistry registry = REGISTRIES.get(engine);
            if (registry != null && registry.hasGhosts && registry.merge(section)) {
                WorldConversionFactory.mipSection(section, engine.getMapper());
            }
            WorldUpdater.insertUpdate(engine, section);
        }
    }

    // Called only for legacy raw ingests without block entities. A full chunk is always authoritative.
    private static void preserveMatchingMaterials(WorldEngine engine, VoxelizedSection section) {
        var previous = readLevel0(engine, section.x, section.y, section.z, true);
        if (previous == null) return;
        Mapper mapper = engine.getMapper();
        for (int i = 0; i < LEVEL0_VOLUME; i++) {
            long old = previous[i], incoming = section.section[i];
            if ((old & GHOST_VOXEL_BIT) != 0 || Mapper.isAir(old) || Mapper.isAir(incoming)) continue;
            int id = Mapper.getBlockId(incoming);
            int oldId = Mapper.getBlockId(old);
            if (id == oldId || mapper.getAppearance(id) != null) continue;
            var painted = mapper.getAppearance(oldId);
            if (painted != null && painted.shape() == mapper.getBlockStateFromBlockId(id)) {
                section.section[i] = Mapper.withBlockBiome(incoming, oldId, Mapper.getBiomeId(incoming));
            }
        }
    }

    /** Restore terrain before dropping the registry, including during an in-game toggle. */
    public static void detach(WorldEngine engine) {
        detach(engine, true);
    }

    public static void detach(WorldEngine engine, boolean refreshRenderer) {
        var registry = REGISTRIES.get(engine);
        if (registry == null) return;
        try {
            if (engine.isLive()) registry.clear(refreshRenderer);
        } finally {
            REGISTRIES.remove(engine, registry);
        }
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

    private boolean merge(final VoxelizedSection section) {
        final GhostSection ghost;
        synchronized (this.lock) {
            ghost = this.sections.get(key(section.x, section.y, section.z));
        }
        if (ghost == null) return false;
        synchronized (ghost) {
            // This terrain snapshot supersedes every old baseline in this sector, even if
            // a ghost was just removed from the union and has not finished its cleanup write.
            ghost.baseline.clear();
            if (ghost.ghost.isEmpty()) return false;
            final long[] data = section.section;
            for (final Long2LongMap.Entry entry : ghost.ghost.long2LongEntrySet()) {
                final int idx = (int) entry.getLongKey();
                if (Mapper.isAir(data[idx])) {
                    ghost.baseline.put(idx, data[idx]);
                    data[idx] = entry.getLongValue() | GHOST_VOXEL_BIT;
                }
            }
            section.lvl0NonAirCount = countNonAir(data);
            return true;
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
     * @param bake          cells per section
     * @param lastPose      pose used for this bake, only stored for diagnostics
     * @param stillPresent  {@code true} while Sable still tracks the structure. When {@code false}
     *                      the cells are kept (that is the whole point) but marked stale.
     */
    public void setShipBlocks(final UUID id, final ShipBake bake, final double[] lastPose, final boolean stillPresent) {
        try (var batch = new RefreshBatch(engine)) {
            setShipBlocks(id, bake, lastPose, stillPresent, batch);
        }
    }

    public void setShipBlocks(UUID id, ShipBake bake, double[] lastPose, boolean stillPresent, RefreshBatch batch) {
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
                    this.positions = null;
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
        this.rebuild(touched, batch);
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
        try (var batch = new RefreshBatch(engine)) {
            dropShip(id, batch);
        }
    }

    public void dropShip(UUID id, RefreshBatch batch) {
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
        this.rebuild(touched, batch);
    }

    /** Forgets every structure and restores the terrain underneath. */
    public void clear() {
        clear(true);
    }

    private void clear(boolean refreshRenderer) {
        final List<Long> touched = new ArrayList<>();
        synchronized (this.lock) {
            for (final GhostSection ghost : this.sections.values()) {
                ghost.parts.clear();
                ghost.rebuildUnion();
                touched.add(key(ghost.sx, ghost.sy, ghost.sz));
            }
            this.ships.clear();
        }
        // A real level unload still has to restore and save the terrain. The outgoing
        // renderer does not need remeshes. In-game disable/clear must still publish.
        try (var batch = new RefreshBatch(engine, refreshRenderer)) {
            this.rebuild(touched, batch);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Section rebuild (write ghost cells into the world, restoring the baseline where they went away)
    // ---------------------------------------------------------------------------------------------

    // Called by the serial unload writer. Keep only keys, never pin an entire ship's
    // worth of WorldSections. A quick return invalidates the write before notification.
    public void writeUnloaded(UUID id, ShipBake bake, double[] pose, BooleanSupplier cancelled, RefreshBatch batch) {
        boolean writing = bake != null && !cancelled.getAsBoolean();
        try {
            if (writing) setShipBlocks(id, bake, pose, false, batch);
            if (!writing || cancelled.getAsBoolean()) {
                dropShip(id, batch);
                writing = false;
            }
        } catch (RuntimeException | Error failure) {
            // The writer publishes the combined batch only after all rollbacks.
            if (writing) {
                try {
                    dropShip(id, batch);
                } catch (RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /** One publication per changed world section. Confined to the calling thread. */
    public static final class RefreshBatch implements AutoCloseable {
        // Low byte: block flags. Next byte: neighbor mask. Third byte: net child mask delta.
        private static final int CHILD_DELTA = 0xff << 16;
        private final WorldEngine engine;
        private final Long2IntOpenHashMap changes;
        private boolean partialPublication;

        public RefreshBatch(WorldEngine engine) {
            this(engine, true);
        }

        private RefreshBatch(WorldEngine engine, boolean refreshRenderer) {
            this.engine = engine;
            this.changes = refreshRenderer ? new Long2IntOpenHashMap() : null;
        }

        private void insert(VoxelizedSection source) {
            WorldUpdater.insertUpdate(engine, source, (section, flags, neighbors) -> {
                // WorldUpdater still marks the data dirty for saving on level exit.
                if (changes == null) return;
                int bits = changes.get(section.key) | (flags & WorldEngine.UPDATE_TYPE_BLOCK_BIT) | (neighbors << 8);
                if ((flags & WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT) != 0) {
                    // Each propagation toggles exactly one child bit (all eight at L0).
                    // Removing and replacing that child within this batch cancels out.
                    int level = section.lvl;
                    int delta = level == 0 ? 255 : 1 << WorldSection.getChildIndex(
                            source.x >> level, source.y >> level, source.z >> level);
                    // Once callbacks have started, rollback must re-notify any
                    // partially published change instead of cancelling it out.
                    if (partialPublication) bits |= delta << 16;
                    else bits ^= delta << 16;
                }
                changes.put(section.key, bits);
            });
        }

        @Override public void close() {
            flush();
        }

        public void flush() {
            if (changes == null || changes.isEmpty()) return;
            // Visit descendants before ancestors. An empty branch is removed recursively
            // by its parent, so never enqueue a second child event for that branch.
            // Keep block/neighbor invalidations and always notify an empty root.
            long[] keys = changes.keySet().toLongArray();
            java.util.Arrays.sort(keys); // WorldEngine stores the level in the high nibble
            partialPublication = true;
            for (long key : keys) {
                int bits = changes.get(key);
                if (bits == 0) continue;
                int flags = bits & 255;
                if ((bits & CHILD_DELTA) != 0) flags |= WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT;
                var section = engine.acquire(key);
                try {
                    if ((flags & WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT) != 0
                            && section.lvl < WorldEngine.MAX_LOD_LAYER && section.getNonEmptyChildren() == 0) {
                        long parent = WorldEngine.getWorldSectionId(section.lvl + 1,
                                section.x >> 1, section.y >> 1, section.z >> 1);
                        int childBit = 1 << WorldSection.getChildIndex(section.x, section.y, section.z);
                        if ((changes.get(parent) & (childBit << 16)) != 0) {
                            flags &= ~WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT;
                        }
                    }
                    // A topology-only change still has to invalidate the geometry cache.
                    engine.markDirty(section, flags | WorldEngine.UPDATE_TYPE_DONT_SAVE, (bits >>> 8) & 255);
                } finally {
                    section.release();
                }
            }
            changes.clear();
            partialPublication = false;
        }
    }

    private void rebuild(final List<Long> sectionKeys, RefreshBatch batch) {
        if (sectionKeys.isEmpty()) {
            return;
        }
        RuntimeException failure = null;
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
                        this.positions = null;
                        continue;
                    }
                    wanted = new Long2LongOpenHashMap(ghost.ghost);
                }
            }
            try {
                synchronized (updateLock(this.engine, ghost.sx, ghost.sy, ghost.sz)) {
                    this.writeSection(ghost, wanted, batch);
                }
            } catch (RuntimeException e) {
                // Keep restoring the remaining sections, even on a partial I/O failure.
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
                continue;
            }
            synchronized (this.lock) {
                synchronized (ghost) {
                    if (ghost.ghost.isEmpty() && ghost.baseline.isEmpty()) {
                        this.sections.remove(sectionKey);
                        this.positions = null;
                    }
                }
            }
        }
        synchronized (this.lock) {
            this.hasGhosts = !this.sections.isEmpty();
        }
        if (failure != null) throw failure;
    }

    private void writeSection(final GhostSection ghost, final Long2LongOpenHashMap wanted, RefreshBatch batch) {
        final long[] level0 = readLevel0(this.engine, ghost.sx, ghost.sy, ghost.sz, false);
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
            long underlying = knownBaseline.getOrDefault(idx, level0[idx]);
            if ((underlying & GHOST_VOXEL_BIT) != 0) {
                // This can be an old cached ghost read before a new terrain snapshot arrives.
                underlying = Mapper.airWithLight(Mapper.getLightId(underlying));
            }
            if (!Mapper.isAir(underlying)) continue;
            additions.put(idx, underlying);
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
                ghost.baseline.put(entry.getLongKey(), entry.getLongValue());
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
        batch.insert(section);
    }

    // Called only while opening a world, before any live snapshots have been published.
    public static boolean removeCachedGhosts(WorldEngine engine, long sectionKey, RefreshBatch batch) {
        int x = unkeyX(sectionKey), y = unkeyY(sectionKey), z = unkeyZ(sectionKey);
        synchronized (updateLock(engine, x, y, z)) {
            long[] data = readLevel0(engine, x, y, z, true);
            if (data == null) return false;
            boolean changed = false;
            for (int i = 0; i < data.length; i++) {
                if ((data[i] & GHOST_VOXEL_BIT) == 0) continue;
                data[i] = Mapper.airWithLight(Mapper.getLightId(data[i]));
                changed = true;
            }
            if (changed) {
                var section = VoxelizedSection.createEmpty().setPosition(x, y, z);
                System.arraycopy(data, 0, section.section, 0, LEVEL0_VOLUME);
                section.lvl0NonAirCount = countNonAir(data);
                WorldConversionFactory.mipSection(section, engine.getMapper());
                batch.insert(section);
            }
            return changed;
        }
    }

    private static long[] readLevel0(WorldEngine engine, int sx, int sy, int sz, boolean existingOnly) {
        final WorldSection worldSection = existingOnly
                ? engine.acquireIfExists(0, sx >> 1, sy >> 1, sz >> 1)
                : engine.acquire(0, sx >> 1, sy >> 1, sz >> 1);
        if (worldSection == null) return null;
        try {
            final long[] out = new long[LEVEL0_VOLUME];
            // The update lock covers all eight sub-sections of this acquired world section.
            final long[] full = worldSection._unsafeGetRawDataArray();
            final int ox = (sx & 1) * 16;
            final int oy = (sy & 1) * 16;
            final int oz = (sz & 1) * 16;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    System.arraycopy(full, WorldSection.getIndex(ox, oy + y, oz + z),
                            out, (y << 8) | (z << 4), 16);
                }
            }
            return out;
        } finally {
            worldSection.release();
        }
    }

    public int sectionCount() {
        synchronized (this.lock) {
            return this.sections.size();
        }
    }

    public List<String> describe() {
        synchronized (this.lock) {
            return List.of("Published snapshots: " + this.ships.size() + ", LOD sections: " + this.sections.size());
        }
    }


    public static int[] decodeSectionKey(final long key) {
        return new int[]{unkeyX(key), unkeyY(key), unkeyZ(key)};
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
        final Map<UUID, Long2LongOpenHashMap> parts = new java.util.TreeMap<>();
        final Long2LongOpenHashMap ghost = new Long2LongOpenHashMap();
        final Long2LongOpenHashMap baseline = new Long2LongOpenHashMap();

        GhostSection(final int sx, final int sy, final int sz) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
        }

        synchronized void rebuildUnion() {
            this.ghost.clear();
            for (final Long2LongOpenHashMap part : this.parts.values()) {
                this.ghost.putAll(part);
            }
        }
    }
}
