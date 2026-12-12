package me.cortex.voxy.client.compat.sable;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One world, one active file write and at most one pending replacement. */
final class SableSnapshotWriter {
    record Ship(UUID id, UUID attachmentParent, double[] pose, long[] publishedChunks,
                SableGhostRegistry.ShipBake publishedBake) {}

    private final Path file;
    private final String worldId;
    private final Mapper mapper;
    private List<Ship> pending;
    private Thread worker;
    private boolean failed;

    SableSnapshotWriter(Path file, String worldId, Mapper mapper) {
        this.file = file;
        this.worldId = worldId;
        this.mapper = mapper;
    }

    synchronized void submit(List<Ship> snapshot) {
        if (worker == null) {
            worker = Thread.ofPlatform().daemon().name("Voxy Sable snapshot writer").start(this::drain);
        }
        // Every request describes the entire file. Only the most recent queued one is needed.
        pending = snapshot;
    }

    synchronized boolean needsRetry() {
        return worker == null && failed;
    }

    synchronized String status() {
        if (worker != null) return "saving";
        return failed ? "failed, retry pending" : "saved";
    }

    synchronized void awaitIdle() {
        boolean interrupted = false;
        while (worker != null) {
            try {
                wait();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void drain() {
        try {
            writePending();
        } finally {
            // Even a secondary exception while reporting a failure must not strand a closing world.
            synchronized (this) {
                if (worker == Thread.currentThread()) {
                    pending = null;
                    failed = true;
                    worker = null;
                    notifyAll();
                }
            }
        }
    }

    private void writePending() {
        boolean lastFailed = false;
        while (true) {
            final List<Ship> snapshot;
            synchronized (this) {
                snapshot = pending;
                if (snapshot == null) {
                    failed = lastFailed;
                    worker = null;
                    notifyAll();
                    return;
                }
                pending = null;
            }
            // Never hold the queue monitor during palette encoding, compression or file access.
            try {
                write(snapshot);
                lastFailed = false;
            } catch (Exception | LinkageError failure) {
                lastFailed = true;
                Logger.error("[Voxy] Sable LOD: failed to save snapshot " + file, failure);
            }
        }
    }

    private void write(List<Ship> snapshot) throws IOException {
        final CompoundTag root = new CompoundTag();
        root.putInt("format", SableBaker.GHOST_FORMAT);
        root.putString("world", worldId);
        final ListTag ships = new ListTag();
        final var palette = new SableGhostStore.Palette(mapper);
        for (final Ship tracked : snapshot) {
            final CompoundTag ship = new CompoundTag();
            ship.putUUID("id", tracked.id);
            if (tracked.publishedChunks != null) ship.putLongArray("plotChunks", tracked.publishedChunks);
            if (tracked.attachmentParent != null) ship.putUUID("attachmentParent", tracked.attachmentParent);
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
                final int[] slots = new int[cells.size()];
                int i = 0;
                for (final it.unimi.dsi.fastutil.longs.Long2LongMap.Entry cell : cells.long2LongEntrySet()) {
                    indices[i] = (int) cell.getLongKey();
                    slots[i] = palette.slot(Mapper.getBlockId(cell.getLongValue()));
                    i++;
                }
                final CompoundTag section = new CompoundTag();
                section.putLong("k", entry.getKey());
                section.putIntArray("i", indices);
                section.putIntArray("v", slots);
                sections.add(section);
            }
            ship.put("sections", sections);
            ships.add(ship);
        }
        root.put("ships", ships);
        root.put("palette", palette.entries);
        Files.createDirectories(file.getParent());
        final Path temporary = Files.createTempFile(file.getParent(), "ghosts-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(temporary)) {
                NbtIo.writeCompressed(root, out);
            }
            SableGhostStore.replace(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
