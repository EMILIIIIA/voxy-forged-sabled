package me.cortex.voxy.common.world.service;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.BlockEntityLodOverrides;
import me.cortex.voxy.common.compat.LodBlockAppearance;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.voxelization.ILightingSupplier;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;

public class VoxelIngestService {
    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private final Service service;
    private record IngestSection(int cx, int cy, int cz, WorldEngine world, LevelChunkSection section, DataLayer blockLight, DataLayer skyLight, Int2ObjectMap<LodBlockAppearance> appearanceOverrides,
                                 CompletableFuture<Void> completion, boolean preserveAppearance) {
        IngestSection(int cx, int cy, int cz, WorldEngine world, LevelChunkSection section, DataLayer blockLight,
                      DataLayer skyLight, Int2ObjectMap<LodBlockAppearance> appearanceOverrides) {
            this(cx, cy, cz, world, section, blockLight, skyLight, appearanceOverrides, null, false);
        }
    }
    private final ConcurrentLinkedDeque<IngestSection> ingestQueue = new ConcurrentLinkedDeque<>();

    public VoxelIngestService(ServiceManager pool) {
        this.service = pool.createServiceNoCleanup(()->this::processJob, 5000, "Ingest service");
    }

    private void processJob() {
        var task = this.ingestQueue.pop();
        try {
            processSection(task);
            if (task.completion != null) task.completion.complete(null);
        } catch (RuntimeException | Error failure) {
            if (task.completion != null) task.completion.completeExceptionally(failure);
            throw failure;
        }
    }

    private static void processSection(IngestSection task) {
        task.world.markActive();

        var section = task.section;
        var vs = SECTION_CACHE.get().setPosition(task.cx, task.cy, task.cz);

        if (section.hasOnlyAir() && task.blockLight==null && task.skyLight==null) {//If the chunk section has lighting data, propagate it
            vs.zero();
            //Sable sub-level ghosts own their cells: even a fully air terrain section must keep them.
            SableGhostRegistry.insertTerrain(task.world, vs, false);
        } else {
            VoxelizedSection csec = WorldConversionFactory.convert(
                    SECTION_CACHE.get(),
                    task.world.getMapper(),
                    section.getStates(),
                    section.getBiomes(),
                    getLightingSupplier(task),
                    task.appearanceOverrides()
            );
            //Re-apply any Sable sub-level structure baked into this section, remembering the terrain underneath it
            SableGhostRegistry.insertTerrain(task.world, csec, true, task.preserveAppearance);
        }
    }

    @NotNull
    private static ILightingSupplier getLightingSupplier(IngestSection task) {
        ILightingSupplier supplier = (x,y,z) -> (byte) 0;
        var sla = task.skyLight;
        var bla = task.blockLight;
        boolean sl = sla != null && !sla.isEmpty();
        boolean bl = bla != null && !bla.isEmpty();
        if (sl || bl) {
            if (sl && bl) {
                supplier = (x,y,z)-> {
                    int block = Math.min(15,bla.get(x, y, z));
                    int sky = Math.min(15,sla.get(x, y, z));
                    return (byte) (sky|(block<<4));
                };
            } else if (bl) {
                supplier = (x,y,z)-> {
                    int block = Math.min(15,bla.get(x, y, z));
                    int sky = 0;
                    return (byte) (sky|(block<<4));
                };
            } else {
                supplier = (x,y,z)-> {
                    int block = 0;
                    int sky = Math.min(15,sla.get(x, y, z));
                    return (byte) (sky|(block<<4));
                };
            }
        }
        return supplier;
    }

    private static boolean shouldIngestSection(LevelChunkSection section, int cx, int cy, int cz) {
        return true;
    }

    public boolean enqueueIngest(WorldEngine engine, LevelChunk chunk) {
        if (!this.service.isLive()) {
            return false;
        }
        if (!engine.isLive()) {
            throw new IllegalStateException("Tried inserting chunk into WorldEngine that was not alive");
        }

        engine.markActive();

        var lightingProvider = chunk.getLevel().getLightEngine();
        boolean gotLighting = false;

        // MC 1.21.1: LevelChunk.getMinSectionY() → chunk.getLevel().getMinSection()
        int i = chunk.getLevel().getMinSection() - 1;
        boolean allEmpty = true;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            allEmpty&=section.hasOnlyAir();
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);
            if (lightingProvider.getDebugSectionType(LightLayer.SKY, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA && lightingProvider.getDebugSectionType(LightLayer.BLOCK, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA)
                continue;
            gotLighting = true;
        }

        if (allEmpty&&!gotLighting) {
            boolean queued = false;
            //Special case all empty chunk columns, we need to clear it out
            // MC 1.21.1: LevelChunk.getMinSectionY() → chunk.getLevel().getMinSection()
            i = chunk.getLevel().getMinSection() - 1;
            for (var section : chunk.getSections()) {
                i++;
                if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
                engine.markActive();
                this.ingestQueue.add(new IngestSection(chunk.getPos().x, i, chunk.getPos().z, engine, section, null, null, null));
                try {
                    this.service.execute();
                    queued = true;
                } catch (Exception e) {
                    Logger.error("Executing had an error: assume shutting down, aborting",e);
                    break;
                }
            }
            return queued;
        }

        if (!gotLighting) {
            return false;
        }

        var blp = lightingProvider.getLayerListener(LightLayer.BLOCK);
        var slp = lightingProvider.getLayerListener(LightLayer.SKY);

        // Snapshot dynamic materials before handing the chunk sections to the ingest workers.
        final Int2ObjectMap<Int2ObjectMap<LodBlockAppearance>> appearanceOverrides = BlockEntityLodOverrides.collect(chunk);

        // MC 1.21.1: LevelChunk.getMinSectionY() → chunk.getLevel().getMinSection()
        i = chunk.getLevel().getMinSection() - 1;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);

            var bl = blp.getDataLayerData(pos);
            if (bl != null) {
                bl = bl.copy();
            }

            var sl = slp.getDataLayerData(pos);
            if (sl != null) {
                sl = sl.copy();
            }

            //If its null for either, assume failure to obtain lighting and ignore section
            //if (blNone && slNone) {
            //    continue;
            //}
            engine.markActive();
            this.ingestQueue.add(new IngestSection(chunk.getPos().x, i, chunk.getPos().z, engine, section, bl, sl, appearanceOverrides.get(i)));//TODO: fixme, this is technically not safe todo on the chunk load ingest, we need to copy the section data so it cant be modified while being read
            try {
                this.service.execute();
            } catch (Exception e) {
                Logger.error("Executing had an error: assume shutting down, aborting",e);
                break;
            }
        }
        return true;
    }

    public int getTaskCount() {
        return this.service.numJobs();
    }

    public void shutdown() {
        this.service.shutdown();
        IngestSection task;
        while ((task = this.ingestQueue.poll()) != null) {
            if (task.completion != null) task.completion.cancel(false);
        }
    }

    //Utility method to ingest a chunk into the given WorldIdentifier or world
    public static boolean tryIngestChunk(WorldIdentifier worldId, LevelChunk chunk) {
        var engine = ingestEngine(worldId);
        if (engine == null || engine.instanceIn == null) return false;
        return engine.instanceIn.getIngestService().enqueueIngest(engine, chunk);
    }

    private static WorldEngine ingestEngine(WorldIdentifier worldId) {
        if (worldId == null) return null;
        var instance = VoxyCommon.getInstance();
        return instance != null && instance.isIngestEnabled(worldId) ? instance.getOrCreate(worldId) : null;
    }

    /** A copycat can change texture without changing the chunk palette or its light. */
    public static void refreshCopycatSection(LevelChunk chunk, int sectionY) {
        var level = chunk.getLevel();
        int index = sectionY - level.getMinSection();
        if (index < 0 || index >= chunk.getSections().length) return;
        LevelChunkSection section = chunk.getSections()[index];
        if (section == null || section.hasOnlyAir()) return;

        var pos = SectionPos.of(chunk.getPos(), sectionY);
        var lighting = level.getLightEngine();
        boolean hasLight = lighting.getDebugSectionType(LightLayer.SKY, pos) == LayerLightSectionStorage.SectionType.LIGHT_AND_DATA
                || lighting.getDebugSectionType(LightLayer.BLOCK, pos) == LayerLightSectionStorage.SectionType.LIGHT_AND_DATA;
        if (!hasLight) return;

        var engine = ingestEngine(WorldIdentifier.of(level));
        if (engine == null || engine.instanceIn == null) return;
        var service = engine.instanceIn.getIngestService();
        if (!service.service.isLive() || !engine.isLive()) return;
        var block = lighting.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos);
        var sky = lighting.getLayerListener(LightLayer.SKY).getDataLayerData(pos);
        engine.markActive();
        service.ingestQueue.add(new IngestSection(pos.x(), pos.y(), pos.z(), engine, section,
                block == null ? null : block.copy(), sky == null ? null : sky.copy(),
                BlockEntityLodOverrides.collect(chunk).get(sectionY)));
        try {
            service.service.execute();
        } catch (IllegalStateException e) {
            if (service.service.isLive()) throw e;
        }
    }

    //Try to automatically ingest the chunk into the correct world
    public static boolean tryAutoIngestChunk(LevelChunk chunk) {
        return tryIngestChunk(WorldIdentifier.of(chunk.getLevel()), chunk);
    }

    public static CompletableFuture<Void> ingestDistant(WorldEngine engine, LevelChunkSection section,
                                                        int x, int y, int z, DataLayer bl, DataLayer sl) {
        return ingestDistant(engine, section, x, y, z, bl, sl, null);
    }

    public static CompletableFuture<Void> ingestDistant(WorldEngine engine, LevelChunkSection section,
                                                        int x, int y, int z, DataLayer bl, DataLayer sl,
                                                        Int2ObjectMap<LodBlockAppearance> overrides) {
        if (engine == null || !engine.isLive() || engine.instanceIn == null
                || !engine.instanceIn.isIngestEnabled(null) || !shouldIngestSection(section, x, y, z)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Distant ingest unavailable"));
        }
        var ingest = engine.instanceIn.getIngestService();
        var completion = new CompletableFuture<Void>();
        var task = new IngestSection(x, y, z, engine, section, bl, sl, overrides, completion, false);
        ingest.ingestQueue.add(task);
        if (ingest.service.isLive()) ingest.service.execute();
        if (!ingest.service.isLive() && ingest.ingestQueue.remove(task)) completion.cancel(false);
        return completion;
    }

    public static boolean ingestClientSection(WorldEngine engine, LevelChunk chunk, int y, DataLayer bl, DataLayer sl) {
        if (engine == null || !engine.isLive() || engine.instanceIn == null || !engine.instanceIn.isIngestEnabled(null)) return false;
        int index = y - chunk.getLevel().getMinSection();
        if (index < 0 || index >= chunk.getSections().length) return false;
        var section = chunk.getSection(index);
        var pos = chunk.getPos();
        if (!shouldIngestSection(section, pos.x, y, pos.z)) return false;
        return engine.instanceIn.getIngestService().rawIngest0(engine, section, pos.x, y, pos.z, bl, sl,
                BlockEntityLodOverrides.collectSection(chunk, y), false);
    }

    private boolean rawIngest0(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl,
                               Int2ObjectMap<LodBlockAppearance> overrides, boolean preserveAppearance) {
        if (!this.service.isLive()) return false;
        this.ingestQueue.add(new IngestSection(x, y, z, engine, section, bl, sl, overrides, null, preserveAppearance));
        try {
            this.service.execute();
            return true;
        } catch (Exception e) {
            Logger.error("Executing had an error: assume shutting down, aborting",e);
            return false;
        }
    }

    public static boolean rawIngest(WorldIdentifier id, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if (id == null) return false;
        var engine = id.getOrCreateEngine();
        if (engine == null || engine.instanceIn == null) return false;
        return rawIngest(engine, section, x, y, z, bl, sl);
    }

    public static boolean rawIngest(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if (engine == null || !engine.isLive() || section == null || !shouldIngestSection(section, x, y, z)) return false;
        if (engine.instanceIn == null) return false;
        if (!engine.instanceIn.isIngestEnabled(null)) return false;//TODO: dont pass in null
        // The legacy section-only API cannot distinguish unpainted from unknown material.
        return engine.instanceIn.getIngestService().rawIngest0(engine, section, x, y, z, bl, sl, null, true);
    }
}
