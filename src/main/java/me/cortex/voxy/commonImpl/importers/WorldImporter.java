package me.cortex.voxy.commonImpl.importers;

import com.mojang.serialization.Codec;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainer.Strategy;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;

public class WorldImporter implements IDataImporter {
    private final WorldEngine world;
    private final PalettedContainerRO<Holder<Biome>> defaultBiomeProvider;
    private final Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec;
    private final Codec<PalettedContainer<BlockState>> blockStateCodec;
    private final AtomicInteger submitted = new AtomicInteger();
    private final AtomicInteger finished = new AtomicInteger();
    private final AtomicInteger imported = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private final ConcurrentLinkedDeque<Runnable> jobQueue = new ConcurrentLinkedDeque<>();
    private final Service service;
    private volatile boolean isRunning;
    private volatile int remainingRegions;
    private volatile Thread worker;
    private IUpdateCallback updateCallback;
    private Source source = () -> {};

    @FunctionalInterface
    private interface Source {
        void read() throws IOException;
    }

    public WorldImporter(WorldEngine engine, Level level, ServiceManager sm, BooleanSupplier runChecker) {
        this(engine, level.registryAccess().registryOrThrow(Registries.BIOME), sm, runChecker);
    }

    WorldImporter(WorldEngine engine, net.minecraft.core.Registry<Biome> biomes, ServiceManager sm, BooleanSupplier runChecker) {
        this.world = engine;
        var plains = biomes.getHolderOrThrow(Biomes.PLAINS);
        this.defaultBiomeProvider = new PalettedContainer<>(biomes.asHolderIdMap(), plains, Strategy.SECTION_BIOMES);
        this.biomeCodec = PalettedContainer.codecRO(biomes.asHolderIdMap(), biomes.holderByNameCodec(), Strategy.SECTION_BIOMES, plains);
        this.blockStateCodec = PalettedContainer.codecRW(Block.BLOCK_STATE_REGISTRY, BlockState.CODEC,
                Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());
        this.service = sm.createService(() -> new Pair<>(
                () -> this.jobQueue.remove().run(), () -> {}), 3, "World importer", runChecker);
    }

    @Override
    public synchronized void runImport(IUpdateCallback update, ICompletionCallback completion) {
        if (worker != null || !service.isLive()) throw new IllegalStateException();
        world.acquireRef();
        updateCallback = update;
        isRunning = true;
        worker = new Thread(() -> {
            try {
                source.read();
            } catch (Exception e) {
                failed.incrementAndGet();
                Logger.error("Could not read import source", e);
            } finally {
                while (isRunning && finished.get() != submitted.get()) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
                }
                try {
                    service.shutdown();
                } finally {
                    jobQueue.clear();
                    world.releaseRef();
                    isRunning = false;
                    if (failed.get() != 0) Logger.warn("Import skipped " + failed.get() + " invalid chunks or regions");
                    completion.onCompletion(imported.get());
                }
            }
        }, "World importer");
        worker.start();
    }

    @Override public WorldEngine getEngine() { return world; }

    @Override public void shutdown() {
        Thread thread;
        synchronized (this) {
            isRunning = false;
            thread = worker;
            if (thread == null && service.isLive()) service.shutdown();
        }
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isBusy() { return isRunning(); }
    @Override public boolean isRunning() { return isRunning || (worker != null && worker.isAlive()); }

    private static boolean isRegion(String name) {
        return name.matches("r\\.-?\\d+\\.-?\\d+\\.mca");
    }

    public void importRegionDirectoryAsync(File directory) {
        source = () -> {
            var files = directory.listFiles(f -> f.isFile() && isRegion(f.getName()));
            if (files == null) throw new IOException("Cannot list " + directory);
            Arrays.sort(files);
            remainingRegions = files.length;
            for (var f : files) {
                if (!isRunning) break;
                try {
                    readRegion(f.getName(), f.length(), Files.newInputStream(f.toPath()));
                } catch (Exception e) {
                    failed.incrementAndGet();
                    Logger.error("Skipping region " + f, e);
                }
                remainingRegions--;
            }
        };
    }

    public void importZippedRegionDirectoryAsync(File zip, String innerDirectory) {
        String folder = innerDirectory.replace('\\', '/').replaceAll("^/+|/+$", "");
        String prefix = folder.isEmpty() ? "" : folder + "/";
        source = () -> {
            try (var file = new ZipFile(zip)) {
                var regions = file.stream().filter(e -> !e.isDirectory() && e.getName().startsWith(prefix)
                        && isRegion(e.getName().substring(prefix.length()))).toList();
                remainingRegions = regions.size();
                for (var entry : regions) {
                    if (!isRunning) break;
                    try {
                        readRegion(entry.getName().substring(prefix.length()), entry.getSize(), file.getInputStream(entry));
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        Logger.error("Skipping region " + entry.getName(), e);
                    }
                    remainingRegions--;
                }
            }
        };
    }

    // Process sectors in physical order so ZIP entries and ordinary files can be streamed alike.
    private void readRegion(String name, long size, InputStream input) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(input))) {
            var parts = name.split("\\.");
            int rx = Integer.parseInt(parts[1]), rz = Integer.parseInt(parts[2]);
            if (size < 8192) throw new IOException("Truncated region header");
            var sectors = new ArrayList<Integer>();
            for (int i = 0; i < 1024; i++) {
                int meta = in.readInt();
                if (meta != 0) sectors.add(meta);
            }
            sectors.sort(Integer::compareUnsigned);
            long position = 4096;
            for (int meta : sectors) {
                while (isRunning && submitted.get() - finished.get() >= 1024) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
                }
                if (!isRunning) break;
                long start = (meta >>> 8) * 4096L;
                int bytes = (meta & 255) * 4096;
                if (start < 8192 || start < position || bytes == 0 || start + 5 > size) {
                    failed.incrementAndGet();
                    continue;
                }
                in.skipNBytes(start - position);
                int length = in.readInt();
                int flags = in.readUnsignedByte();
                position = start + 5;
                if (length <= 1 || length > bytes - 4 || start + 4 + length > size || (flags & 128) != 0) {
                    failed.incrementAndGet();
                    continue;
                }
                var payload = new byte[length - 1];
                in.readFully(payload);
                position += payload.length;
                submitted.incrementAndGet();
                jobQueue.add(() -> processChunk(payload, flags, rx, rz));
                service.execute();
            }
        }
    }

    private void processChunk(byte[] payload, int flags, int rx, int rz) {
        try {
            if (!isRunning) return;
            var version = RegionFileVersion.fromId(flags);
            if (version == null) throw new IOException("Unknown region compression " + flags);
            try (var in = new DataInputStream(version.wrap(new ByteArrayInputStream(payload)))) {
                if (importChunkNBT(NbtIo.read(in), rx, rz)) imported.incrementAndGet();
            }
        } catch (Exception e) {
            if (failed.incrementAndGet() <= 5) Logger.error("Skipping malformed chunk in region " + rx + "," + rz, e);
        } finally {
            int done = finished.incrementAndGet();
            updateCallback.onUpdate(done, (int) Math.min(Integer.MAX_VALUE, submitted.get() + 1024L * remainingRegions));
        }
    }

    private boolean importChunkNBT(CompoundTag chunk, int regionX, int regionZ) {
        if (!chunk.contains("Status") || !chunk.contains("xPos", 3) || !chunk.contains("zPos", 3)) return false;
        var status = ChunkStatus.byName(chunk.getString("Status"));
        if (status != ChunkStatus.FULL && status != ChunkStatus.EMPTY) return false;
        int x = chunk.getInt("xPos"), z = chunk.getInt("zPos");
        if (x >> 5 != regionX || z >> 5 != regionZ) return false;
        boolean any = false;
        for (var tag : chunk.getList("sections", 10)) {
            var section = (CompoundTag) tag;
            if (!section.contains("Y", 99) || section.getCompound("block_states").isEmpty()) continue;
            importSectionNBT(x, section.getInt("Y"), z, section);
            any = true;
        }
        return any;
    }

    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private void importSectionNBT(int x, int y, int z, CompoundTag section) {
        // MC 1.21.1: CompoundTag.getByteArray() returns empty byte[] if key not found (not Optional)
        byte[] blockLightData = section.getByteArray("BlockLight");
        byte[] skyLightData = section.getByteArray("SkyLight");

        DataLayer blockLight;
        if (blockLightData.length != 0) {
            blockLight = new DataLayer(blockLightData);
        } else {
            blockLight = null;
        }

        DataLayer skyLight;
        if (skyLightData.length != 0) {
            skyLight = new DataLayer(skyLightData);
        } else {
            skyLight = null;
        }

        // MC 1.21.1: getCompound() returns CompoundTag directly, not Optional
        var blockStates = blockStateCodec.parse(NbtOps.INSTANCE, section.getCompound("block_states")).getPartialOrThrow();
        var biomes = this.defaultBiomeProvider;
        // MC 1.21.1: getCompound() returns CompoundTag directly, check if tag exists
        if (section.contains("biomes")) {
            var biomesTag = section.getCompound("biomes");
            biomes = this.biomeCodec.parse(NbtOps.INSTANCE, biomesTag).result().orElse(this.defaultBiomeProvider);
        }
        VoxelizedSection csec = WorldConversionFactory.convert(
                SECTION_CACHE.get().setPosition(x, y, z),
                this.world.getMapper(),
                blockStates,
                biomes,
                (bx, by, bz) -> {
                    int block = 0;
                    int sky = 0;
                    if (blockLight != null) {
                        block = blockLight.get(bx, by, bz);
                    }
                    if (skyLight != null) {
                        sky = skyLight.get(bx, by, bz);
                    }
                    return (byte) (sky|(block<<4));
                }
        );

        SableGhostRegistry.insertTerrain(this.world, csec, true);
    }
}
