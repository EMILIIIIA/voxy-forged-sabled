package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.ByteBufferBackedInputStream;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.commons.io.IOUtils;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.zstd.Zstd;
import org.tukaani.xz.BasicArrayCache;
import org.tukaani.xz.ResettableArrayCache;
import org.tukaani.xz.XZInputStream;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class DHImporter implements IDataImporter {
    private final Connection db;
    private final WorldEngine engine;
    private final Service service;
    private final int bottomOfWorld;
    private final int worldHeightSections;
    // MC 1.21.1: Registry → HolderLookup.RegistryLookup, Holder.Reference → Holder
    private final Holder<Biome> defaultBiome;
    private final HolderLookup.RegistryLookup<Biome> biomeRegistry;
    private final HolderLookup.RegistryLookup<Block> blockRegistry;
    private volatile Thread runner;
    private volatile boolean isRunning = false;
    private final AtomicInteger processedChunks = new AtomicInteger();
    private int totalChunks;
    private IUpdateCallback updateCallback;

    private record Task(int x, int z, int fmt, int compression) {
        public long distanceFromZero() {
            return ((long)this.x)*this.x+((long)this.z)*this.z;
        }
    }
    private final ConcurrentLinkedDeque<Task> tasks = new ConcurrentLinkedDeque<>();
    private static final class WorkCTX {
        private PreparedStatement stmt;
        private final ResettableArrayCache cache;
        private final long[] storageCache;
        private final byte[] colScratch;
        private final VoxelizedSection section;

        private ByteBuffer zstdScratch;
        private ByteBuffer zstdScratch2;
        private long zstdDCtx;

        public WorkCTX(int worldHeight) {
            this.cache = new ResettableArrayCache(new BasicArrayCache());
            this.storageCache = new long[64*16*worldHeight];
            this.colScratch = new byte[1<<16];
            this.section = VoxelizedSection.createEmpty();
        }

        public void free() {
            if (this.zstdScratch != null) MemoryUtil.memFree(this.zstdScratch);
            if (this.zstdScratch2 != null) MemoryUtil.memFree(this.zstdScratch2);
            if (this.zstdDCtx != 0) Zstd.ZSTD_freeDCtx(this.zstdDCtx);
            try {
                if (this.stmt != null) this.stmt.close();
            } catch (SQLException e) {
                Logger.error("Closing DH statement", e);
            }
        }
    }

    public DHImporter(File file, WorldEngine worldEngine, Level mcWorld, ServiceManager servicePool, BooleanSupplier rateLimiter) {
        this(file, worldEngine, mcWorld.registryAccess(), mcWorld.getMinBuildHeight(), mcWorld.getHeight(), servicePool, rateLimiter);
    }

    DHImporter(File file, WorldEngine worldEngine, RegistryAccess access, int bottom, int worldHeight,
               ServiceManager servicePool, BooleanSupplier rateLimiter) {
        this.engine = worldEngine;
        this.biomeRegistry = access.lookupOrThrow(Registries.BIOME);
        this.defaultBiome = this.biomeRegistry.getOrThrow(Biomes.PLAINS);
        this.blockRegistry = access.lookupOrThrow(Registries.BLOCK);
        this.bottomOfWorld = bottom;
        this.worldHeightSections = (worldHeight+15)/16;

        String con = "jdbc:sqlite:" + file.toURI().toASCIIString() + "?mode=ro";
        try {
            this.db = DriverManager.getConnection(con);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        this.service = servicePool.createService(() -> {
            var ctx = new WorkCTX(this.worldHeightSections * 16);
            return new Pair<>(() -> this.importSection(ctx, this.tasks.remove()), ctx::free);
        }, 10, "DH Importer", rateLimiter);
    }

    @Override
    public synchronized void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback) {
        if (runner != null || !service.isLive()) throw new IllegalStateException();
        this.engine.acquireRef();
        this.updateCallback = updateCallback;
        this.isRunning = true;
        this.runner = new Thread(() -> {
            try {
                enqueueSections();
                while (isRunning && !tasks.isEmpty()) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
                }
            } catch (Exception e) {
                Logger.error("Failed to read DH import source", e);
            } finally {
                // A worker may still be decoding the last row after the queue becomes empty.
                try {
                    closeResources();
                } finally {
                    engine.releaseRef();
                    isRunning = false;
                    completionCallback.onCompletion(processedChunks.get());
                }
            }
        }, "DH importer");
        this.runner.setDaemon(true);
        this.runner.start();
    }

    private void enqueueSections() throws SQLException {
        var pending = new PriorityQueue<Task>(Comparator.comparingLong(Task::distanceFromZero));
        try (var stmt = this.db.createStatement();
             var rows = stmt.executeQuery("SELECT PosX,PosZ,CompressionMode,DataFormatVersion FROM FullData WHERE DetailLevel = 0")) {
            while (isRunning && rows.next()) {
                int compression = rows.getInt(3), format = rows.getInt(4);
                if (format != 1 || (compression != 3 && compression != 4)) {
                    Logger.warn("Unsupported DH format/compression " + format + "/" + compression);
                    continue;
                }
                pending.add(new Task(rows.getInt(1), rows.getInt(2), format, compression));
            }
        }
        this.totalChunks = pending.size() * 16;
        while (isRunning && !pending.isEmpty()) {
            this.tasks.add(pending.remove());
            this.service.execute();
            while (this.tasks.size() > 100 && this.isRunning) {
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
            }
        }
    }

    private static String getSerialBlockState(BlockState state) {
        var props = new ArrayList<>(state.getProperties());
        props.sort((a, b) -> a.getName().compareTo(b.getName()));
        StringBuilder b = new StringBuilder();
        for (var prop : props) {
            String val = "NULL";
            if (state.hasProperty(prop)) {
                val = state.getValue(prop).toString();
            }
            b.append("{").append(prop.getName()).append(":").append(val).append("}");
        }
        return b.toString();
    }

    //TODO: add global mapping cache (with thread local secondary cache)
    private long[] readMappings(InputStream in, WorkCTX ctx) throws IOException {
        final String BLOCK_STATE_SEPARATOR_STRING = "_DH-BSW_";
        final String STATE_STRING_SEPARATOR = "_STATE_";
        var stream = new DataInputStream(in);
        int entries = stream.readInt();
        if (entries < 0 || entries > (1 << 20))
            throw new IllegalStateException();
        long[] out = new long[entries];
        for (int i = 0; i < entries; i++) {
            int biomeId;
            int blockId;
            String encEntry = stream.readUTF();
            int idx = encEntry.indexOf(BLOCK_STATE_SEPARATOR_STRING);
            if (idx == -1)
                throw new IllegalStateException();
            {
                var biomeRes = ResourceLocation.parse(encEntry.substring(0, idx));
                // MC 1.21.1: RegistryLookup.get() requires ResourceKey, returns Optional<Holder.Reference<T>>
                // Explicit type needed because orElse() with Holder<Biome> default causes type mismatch
                var biomeKey = ResourceKey.create(Registries.BIOME, biomeRes);
                Holder<Biome> biome = this.biomeRegistry.get(biomeKey).map(h -> (Holder<Biome>)h).orElse(this.defaultBiome);
                biomeId = this.engine.getMapper().getIdForBiome(biome);
            }
            {
                int b = idx + BLOCK_STATE_SEPARATOR_STRING.length();
                if (encEntry.substring(b).equals("AIR")) {
                    blockId = 0;
                } else {
                    var sIdx = encEntry.indexOf(STATE_STRING_SEPARATOR, b);
                    String bStateStr = null;
                    if (sIdx != -1) {
                        bStateStr = encEntry.substring(sIdx + STATE_STRING_SEPARATOR.length());
                    }
                    var bId = ResourceLocation.parse(encEntry.substring(b, sIdx != -1 ? sIdx : encEntry.length()));
                    // MC 1.21.1: RegistryLookup.get() requires ResourceKey, returns Optional<Holder<T>>
                    var blockKey = ResourceKey.create(Registries.BLOCK, bId);
                    var maybeBlock = this.blockRegistry.get(blockKey);
                    Block block = Blocks.AIR;
                    if (maybeBlock.isPresent()) {
                        block = maybeBlock.get().value();
                    }
                    var state = block.defaultBlockState();
                    if (bStateStr != null && block != Blocks.AIR) {
                        boolean found = false;
                        for (BlockState bState : block.getStateDefinition().getPossibleStates()) {
                            if (getSerialBlockState(bState).equals(bStateStr)) {
                                state = bState;
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            Logger.warn("Could not find block state with data", encEntry.substring(b));
                        }
                    }
                    if (block  == Blocks.AIR) {
                        Logger.warn("Could not find block entry with id:", bId);
                    }
                    blockId = this.engine.getMapper().getIdForBlockState(state);
                }
            }
            out[i] = Mapper.composeMappingId((byte) 0, blockId, biomeId);
        }
        return out;
    }

    private static int getId(long dp) {
        return (int)(dp&Integer.MAX_VALUE);
    }

    private static int getHeight(long dp) {
        return (int)((dp>>>32)&((1<<12)-1));
    }

    private static int getMinHeight(long dp) {
        return (int)((dp>>>(32+12))&((1<<12)-1));
    }

    private static int getSkyLight(long dp) {
        return (int)((dp>>>(32+12+12))&0xF);
    }

    private static int getBlockLight(long dp) {
        return (int)((dp>>>(32+12+12+4))&0xF);
    }

    private static InputStream createDecompressedStream(int decompressor, InputStream in, WorkCTX ctx) throws IOException {
        if (decompressor == 3) {
            ctx.cache.reset();
            return new XZInputStream(IOUtils.toBufferedInputStream(in), -1, false, ctx.cache);
        } else if (decompressor == 4) {
            final int limit = 64 * 1024 * 1024;
            byte[] compressed = in.readNBytes(limit + 1);
            if (compressed.length == 0 || compressed.length > limit) throw new IOException("Invalid DH Zstd input length");
            if (ctx.zstdDCtx == 0) ctx.zstdDCtx = Zstd.ZSTD_createDCtx();
            if (ctx.zstdDCtx == 0) throw new IOException("No Zstd context");
            if (ctx.zstdScratch == null || ctx.zstdScratch.capacity() < compressed.length) {
                var replacement = MemoryUtil.memAlloc(compressed.length);
                if (ctx.zstdScratch != null) MemoryUtil.memFree(ctx.zstdScratch);
                ctx.zstdScratch = replacement;
            }
            ctx.zstdScratch.clear().put(compressed).flip();
            long expected = Zstd.ZSTD_getFrameContentSize(ctx.zstdScratch);
            boolean unknown = expected == Zstd.ZSTD_CONTENTSIZE_UNKNOWN;
            if (!unknown && (expected <= 0 || expected > limit)) throw new IOException("Invalid DH Zstd frame length");
            int capacity = unknown ? 65536 : (int) expected;
            while (true) {
                if (ctx.zstdScratch2 == null || ctx.zstdScratch2.capacity() < capacity) {
                    var replacement = MemoryUtil.memAlloc(capacity);
                    if (ctx.zstdScratch2 != null) MemoryUtil.memFree(ctx.zstdScratch2);
                    ctx.zstdScratch2 = replacement;
                }
                long size = Zstd.ZSTD_decompressDCtx(ctx.zstdDCtx, ctx.zstdScratch2.clear(), ctx.zstdScratch);
                if (!Zstd.ZSTD_isError(size)) {
                    if (!unknown && size != expected) throw new IOException("DH Zstd size mismatch");
                    return new ByteBufferBackedInputStream(ctx.zstdScratch2.limit((int) size));
                }
                if (!unknown || ctx.zstdScratch2.capacity() >= limit
                        || !Zstd.ZSTD_getErrorName(size).contains("Destination buffer is too small")) {
                    throw new IOException(Zstd.ZSTD_getErrorName(size));
                }
                capacity = Math.min(limit, ctx.zstdScratch2.capacity() * 2);
            }
        } else {
            throw new IllegalArgumentException("Unknown compressor " + decompressor);
        }
    }

    //TODO: create VoxelizedSection of 32*32*32
    private void readColumnData(int X, int Z, InputStream in, WorkCTX ctx, long[] mapping) throws IOException {
        //TODO: add datacache betweein XZ input stream
        var stream = new DataInputStream(in);
        long[] storage = ctx.storageCache;
        VoxelizedSection section = ctx.section;
        byte[] col = ctx.colScratch;
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                int bPos = Integer.expand(x&0xF, 0b00_00_0000_0000_1111) |
                           Integer.expand(z, 0b00_11_0000_1111_0000);
                short cl = stream.readShort();
                if (cl < 0) {
                    throw new IllegalStateException();
                }
                if (cl > col.length / 8) throw new IOException("Invalid DH column length");
                stream.readFully(col, 0, cl * 8);
                for (int j = 0; j < cl; j++) {
                    long entry = (long) LONG.get(col, j*8);
                    long mEntry = Mapper.withLight(mapping[getId(entry)], (getBlockLight(entry) << 4) | getSkyLight(entry));
                    int startY = getMinHeight(entry);
                    if (startY >= this.worldHeightSections * 16) continue;
                    int tall = getHeight(entry);
                    int endY = Math.min(startY+tall, this.worldHeightSections*16);
                    //Insert all entries into data cache
                    startY = Integer.expand(startY, 0b11111111_00_1111_0000_0000);
                    endY = Integer.expand(endY, 0b11111111_00_1111_0000_0000);
                    final int Msk = 0b11111111_00_1111_0000_0000;
                    final int iMsk1 = (~Msk)+1;
                    for (int y = startY; y != endY; y = (y+iMsk1)&Msk) {
                        storage[y+bPos] = mEntry;
                        //touched[(idx >>> 12)>>6] |= 1L<<(idx&0x3f);
                    }
                }
            }

            if ((x+1)%16==0) {
                for (int sz = 0; sz < 4; sz++) {
                    for (int sy = 0; sy < this.worldHeightSections; sy++) {
                        {
                            int base = (sz|(sy<<2))<<12;
                            int nonAirCount = 0;
                            final var dat = section.section;
                            for (int i = 0; i < 4096; i++) {
                                nonAirCount += Mapper.isAir(dat[i] = storage[i+base])?0:1;
                            }
                            section.lvl0NonAirCount = nonAirCount;
                        }



                        section.setPosition(X*4+(x>>4), sy+(this.bottomOfWorld>>4), (Z*4)+sz);
                        SableGhostRegistry.insertTerrain(this.engine, section, true);
                    }

                    int count = this.processedChunks.incrementAndGet();
                    this.updateCallback.onUpdate(count, this.totalChunks);
                }
                Arrays.fill(storage, 0);
                //Process batch
            }
        }
    }
    private void importSection(WorkCTX ctx, Task task) {
        if (!isRunning) return;
        try {
            if (ctx.stmt == null) {
                ctx.stmt = db.prepareStatement("SELECT Data, Mapping FROM FullData WHERE DetailLevel = 0 AND PosX = ? AND PosZ = ?");
            }
            ctx.stmt.setInt(1, task.x);
            ctx.stmt.setInt(2, task.z);
            try (var rs = ctx.stmt.executeQuery()) {
                if (!rs.next()) throw new IOException("Missing DH section");
                long[] mapping;
                try (var raw = rs.getBinaryStream(2); var decoded = createDecompressedStream(task.compression, raw, ctx)) {
                    mapping = readMappings(decoded, ctx);
                }
                try (var raw = rs.getBinaryStream(1); var decoded = createDecompressedStream(task.compression, raw, ctx)) {
                    readColumnData(task.x, task.z, decoded, ctx, mapping);
                }
            }
        } catch (SQLException | IOException | RuntimeException e) {
            Logger.error("Skipping DH section " + task.x + "," + task.z, e);
        } finally {
            Arrays.fill(ctx.storageCache, 0);
        }
    }

    private void closeResources() {
        try {
            service.shutdown();
        } finally {
            tasks.clear();
            try {
                db.close();
            } catch (SQLException e) {
                Logger.error("Closing DH database", e);
            }
        }
    }

    @Override public void shutdown() {
        Thread thread;
        synchronized (this) {
            isRunning = false;
            thread = runner;
            if (thread == null && service.isLive()) closeResources();
        }
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return this.isRunning;
    }

    @Override
    public WorldEngine getEngine() {
        return this.engine;
    }

    private static VarHandle create(Class<?> viewArrayClass) {
        return MethodHandles.byteArrayViewVarHandle(viewArrayClass, ByteOrder.BIG_ENDIAN);
    }

    public static final boolean HasRequiredLibraries;

    private static final VarHandle LONG = create(long[].class);
    static {
        boolean hasJDBC = false;
        try {
            Class.forName("org.sqlite.JDBC");
            Class.forName("org.tukaani.xz.XZInputStream");
            hasJDBC = true;
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            //throw new RuntimeException(e);
            Logger.warn("Unable to load sqlite JDBC or lzma decompressor, DHImporting wont be available", e);
        }
        HasRequiredLibraries = hasJDBC;
    }

}
