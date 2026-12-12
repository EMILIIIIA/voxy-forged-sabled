package me.cortex.voxy.common;

import me.cortex.voxy.common.config.Serialization;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.section.SectionStorageConfig;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class StorageConfigUtil {

    public static <T> T getCreateStorageConfig(Class<T> clz, Predicate<T> verifier, Supplier<T> defaultConfig, Path path) {
        try {
            Files.createDirectories(path);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        var json = path.resolve("config.json");
        if (Files.exists(json)) {
            try {
                T existing = Serialization.GSON.fromJson(Files.readString(json), clz);
                if (existing != null && verifier.test(existing)) return existing;
                Logger.error("Invalid Voxy storage config, leaving it untouched: " + json);
            } catch (Exception e) {
                Logger.error("Cannot read Voxy storage config, leaving it untouched: " + json, e);
            }
            return defaultConfig.get();
        }

        T config = java.util.Objects.requireNonNull(defaultConfig.get());
        try {
            Files.writeString(json, Serialization.GSON.toJson(config), java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (Exception e) {
            throw new RuntimeException("Failed to create storage config " + json, e);
        }
        return config;
    }

    public static SectionSerializationStorage.Config createDefaultSerializer() {
        //Create the default config
        var baseDB = new RocksDBStorageBackend.Config();

        var compressor = new ZSTDCompressor.Config();
        compressor.compressionLevel = 1;

        var compression = new CompressionStorageAdaptor.Config();
        compression.delegate = baseDB;
        compression.compressor = compressor;

        var serializer = new SectionSerializationStorage.Config();
        serializer.storage = compression;

        return serializer;
    }
}
