package me.cortex.voxy.common.config.compressors;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.ThreadLocalMemoryBuffer;
import me.cortex.voxy.common.world.SaveLoadSystem;
import net.jpountz.lz4.LZ4Factory;
import org.lwjgl.system.MemoryUtil;

public class LZ4Compressor implements StorageCompressor {
    private static final ThreadLocalMemoryBuffer SCRATCH = new ThreadLocalMemoryBuffer(SaveLoadSystem.BIGGEST_SERIALIZED_SECTION_SIZE + 1024);

    private final net.jpountz.lz4.LZ4Compressor compressor;
    private final net.jpountz.lz4.LZ4SafeDecompressor decompressor;
    public LZ4Compressor() {
        this.decompressor = LZ4Factory.nativeInstance().safeDecompressor();
        this.compressor = LZ4Factory.nativeInstance().fastCompressor();
    }

    @Override
    public MemoryBuffer compress(MemoryBuffer saveData) {
        var res = new MemoryBuffer(this.compressor.maxCompressedLength((int) saveData.size)+4);
        MemoryUtil.memPutInt(res.address, (int) saveData.size);
        int size = this.compressor.compress(saveData.asByteBuffer(), 0, (int) saveData.size, res.asByteBuffer(), 4, (int) res.size-4);
        return res.subSize(size+4);
    }

    @Override
    public MemoryBuffer decompress(MemoryBuffer saveData) {
        var res = SCRATCH.get().createUntrackedUnfreeableReference();
        if (saveData.size <= 4) throw new IllegalArgumentException("Truncated LZ4 section");
        int expected = MemoryUtil.memGetInt(saveData.address);
        if (expected <= 0 || expected > res.size) throw new IllegalArgumentException("Invalid LZ4 section size");
        int size = this.decompressor.decompress(saveData.asByteBuffer(), 4, Math.toIntExact(saveData.size - 4),
                res.asByteBuffer(), 0, expected);
        if (size != expected) throw new IllegalArgumentException("Unexpected LZ4 section size");
        return res.subSize(size);
    }

    @Override
    public void close() {
    }

    public static class Config extends CompressorConfig {

        @Override
        public StorageCompressor build(ConfigBuildCtx ctx) {
            return new LZ4Compressor();
        }

        public static String getConfigTypeName() {
            return "LZ4";
        }
    }
}
