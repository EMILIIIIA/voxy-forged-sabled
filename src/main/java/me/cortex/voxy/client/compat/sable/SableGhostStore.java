package me.cortex.voxy.client.compat.sable;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.common.compat.LodBlockAppearance;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Snapshot paths and recovery journal scoped to the same save and dimension as the terrain database. */
final class SableGhostStore {
    final Path snapshot;
    private final Path journal;
    private final LongOpenHashSet recorded = new LongOpenHashSet();

    SableGhostStore(Path base, String worldId) {
        this(base, worldId, worldId);
    }

    private SableGhostStore(Path base, String worldId, String snapshotId) {
        Path dir = base.resolve("sable");
        snapshot = snapshotId == null ? null : dir.resolve(snapshotId + ".v2.nbt");
        journal = dir.resolve(worldId + ".sections");
    }

    static SableGhostStore open(WorldEngine engine, String worldId) throws IOException {
        try (var batch = new SableGhostRegistry.RefreshBatch(engine)) {
            return open(engine, worldId, batch);
        }
    }

    static SableGhostStore open(WorldEngine engine, String worldId, SableGhostRegistry.RefreshBatch batch) throws IOException {
        var client = (VoxyClientInstance) engine.instanceIn;
        // Realms and unidentified connections can share a Voxy directory. Keep the cleanup
        // journal with the database, but never share the snapshot between remote endpoints.
        Minecraft mc = Minecraft.getInstance();
        String snapshotId = worldId;
        if (mc.getSingleplayerServer() == null) {
            var server = mc.getCurrentServer();
            snapshotId = server == null || server.ip == null || server.ip.isBlank() ? null
                    : worldId + "-" + UUID.nameUUIDFromBytes(server.ip.getBytes(StandardCharsets.UTF_8));
        }
        var store = new SableGhostStore(client.getStorageBasePath(), worldId, snapshotId);
        store.recover(engine, batch);
        return store;
    }

    // A small write-ahead list, independent of snapshot limits, save interval and persistence setting.
    // Once recorded a section needs no more I/O while a ship moves within it.
    synchronized void record(SableGhostRegistry.ShipBake bake) throws IOException {
        var added = new LongOpenHashSet();
        for (long key : bake.cellsBySection().keySet()) {
            if (!recorded.contains(key)) added.add(key);
        }
        if (added.isEmpty()) return;
        Files.createDirectories(journal.getParent());
        try (var channel = FileChannel.open(journal, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            long end = channel.size() / Long.BYTES * Long.BYTES;
            channel.position(end);
            writeKeys(channel, added);
        }
        recorded.addAll(added);
    }

    private static void writeKeys(FileChannel channel, LongOpenHashSet keys) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(Math.multiplyExact(keys.size(), Long.BYTES));
        for (var iter = keys.iterator(); iter.hasNext();) data.putLong(iter.nextLong());
        data.flip();
        while (data.hasRemaining()) channel.write(data);
        channel.force(false);
    }

    // Reclaim only marked cells before restoring the snapshot. Keep changed keys until a later
    // reopen sees clean terrain: WorldUpdater can return before the database writer commits.
    void recover(WorldEngine engine, SableGhostRegistry.RefreshBatch batch) throws IOException {
        if (!Files.exists(journal)) return;
        var keys = ByteBuffer.wrap(Files.readAllBytes(journal));
        var seen = new LongOpenHashSet();
        while (keys.remaining() >= Long.BYTES) {
            long key = keys.getLong();
            if (seen.add(key) && SableGhostRegistry.removeCachedGhosts(engine, key, batch)) recorded.add(key);
        }
        if (recorded.isEmpty()) {
            Files.deleteIfExists(journal);
        } else if (recorded.size() != seen.size()) {
            Path temp = Files.createTempFile(journal.getParent(), "sections-", ".tmp");
            try {
                try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                    writeKeys(channel, recorded);
                }
                replace(temp, journal);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    static void replace(Path temporary, Path file) throws IOException {
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Store each distinct block state once. A palette slot is local to this snapshot. */
    static final class Palette {
        final ListTag entries = new ListTag();
        private final Map<Integer, Integer> slots = new HashMap<>();
        private final Mapper mapper;

        Palette(Mapper mapper) {
            this.mapper = mapper;
        }

        int slot(int blockId) {
            return slots.computeIfAbsent(blockId, id -> {
                var entry = new CompoundTag();
                var appearance = mapper.snapshotAppearance(id);
                entry.put("state", BlockState.CODEC.encodeStart(NbtOps.INSTANCE, appearance.shape()).getOrThrow());
                if (appearance.material() != null) {
                    entry.put("material", BlockState.CODEC.encodeStart(NbtOps.INSTANCE, appearance.material()).getOrThrow());
                    var parts = new CompoundTag();
                    appearance.parts().forEach((name, state) ->
                            parts.put(name, BlockState.CODEC.encodeStart(NbtOps.INSTANCE, state).getOrThrow()));
                    entry.put("parts", parts);
                }
                entries.add(entry);
                return entries.size() - 1;
            });
        }

        static int[] resolve(ListTag entries, Mapper mapper) {
            int[] ids = new int[entries.size()];
            for (int i = 0; i < ids.length; i++) {
                var entry = entries.getCompound(i);
                var state = decode(entry, "state");
                if (state == null) continue;
                if (!entry.contains("material")) {
                    ids[i] = mapper.getIdForBlockState(state);
                    continue;
                }
                var material = decode(entry, "material");
                if (material == null) continue;
                var parts = new HashMap<String, BlockState>();
                var stored = entry.getCompound("parts");
                for (String name : stored.getAllKeys()) {
                    var part = decode(stored, name);
                    if (part != null) parts.put(name, part);
                }
                if (parts.size() == stored.getAllKeys().size()) {
                    ids[i] = mapper.getIdForAppearance(new LodBlockAppearance(state, material, parts));
                }
            }
            return ids;
        }

        private static BlockState decode(CompoundTag entry, String name) {
            return BlockState.CODEC.parse(NbtOps.INSTANCE, entry.getCompound(name))
                    .result().filter(state -> !state.isAir()).orElse(null);
        }
    }
}
