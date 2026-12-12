package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry.ShipBake;
import me.cortex.voxy.common.world.WorldEngine;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One ordered writer per active world. No client or live plot access on the worker. */
final class SableUnloadWriter implements AutoCloseable {
    // Ownership transfers to the worker on submission. Only primitive cells and a copied
    // pose survive the removal callback, never the chunk, block entity or sub-level.
    static final class Snapshot implements Supplier<ShipBake> {
        private final IntArrayList cells = new IntArrayList();
        private final Pose3d pose;
        private final double offsetX, offsetZ;
        private final int biome;

        Snapshot(Pose3dc pose, double offsetX, double offsetZ, int biome) {
            this.pose = new Pose3d(pose);
            this.offsetX = offsetX;
            this.offsetZ = offsetZ;
            this.biome = biome;
        }

        void add(int x, int y, int z, int blockId) {
            cells.add(x);
            cells.add(y);
            cells.add(z);
            cells.add(blockId);
        }

        @Override public ShipBake get() {
            var voxels = new SableVoxelizer();
            var center = new Vector3d();
            for (int i = 0; i < cells.size(); i += 4) {
                center.set(cells.getInt(i) + offsetX + 0.5, cells.getInt(i + 1) + 0.5, cells.getInt(i + 2) + offsetZ + 0.5);
                pose.transformPosition(center, center);
                voxels.add(center, cells.getInt(i + 3));
            }
            return voxels.build(biome);
        }
    }

    private static final class Request {
        final UUID id;
        final double[] pose;
        volatile Supplier<ShipBake> source;
        volatile boolean cancelled;

        Request(UUID id, double[] pose, Supplier<ShipBake> source) {
            this.id = id;
            this.pose = pose == null ? null : pose.clone();
            this.source = source;
        }
    }

    private record Result(Request request, ShipBake bake, boolean failed) {}
    record Published(UUID id, double[] pose, ShipBake bake) {}

    private final WorldEngine engine;
    private final SableGhostStore store;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Voxy Sable unload writer").factory());
    private final ConcurrentLinkedQueue<Result> completed = new ConcurrentLinkedQueue<>();
    // Only the client thread touches this map or consumes results.
    private final Map<UUID, Request> latest = new HashMap<>();
    private long writes, failures;
    // Only group requests already waiting for the same worker. Never wait for a
    // timer or hold the queue lock during voxelization, storage or publication.
    private static final int MAX_GROUP = 16;
    private final Object queueLock = new Object();
    private ArrayList<Request> tail;

    SableUnloadWriter(WorldEngine engine, SableGhostStore store) {
        this.engine = engine;
        this.store = store;
    }

    void submit(UUID id, double[] pose, Supplier<ShipBake> source) {
        var request = new Request(id, pose, source);
        var previous = latest.put(id, request);
        if (previous != null && previous.pose != null) {
            previous.cancelled = true;
            previous.source = null; // free superseded snapshots even during a large backlog
        }
        engine.acquireRef();
        try {
            synchronized (queueLock) {
                if (tail == null || tail.size() == MAX_GROUP) {
                    var group = new ArrayList<Request>(MAX_GROUP);
                    worker.execute(() -> writeGroup(group));
                    tail = group;
                }
                tail.add(request);
            }
        } catch (RuntimeException failure) {
            engine.releaseRef();
            latest.remove(id, request);
            throw failure;
        }
    }

    void remove(UUID id) {
        // A removal is a barrier: the next capture must not inherit the old footprint.
        submit(id, null, null);
    }

    private void writeGroup(ArrayList<Request> group) {
        synchronized (queueLock) {
            if (tail == group) tail = null;
        }
        var registry = SableGhostRegistry.of(engine);
        var results = new ArrayList<Result>(group.size());
        var batch = new SableGhostRegistry.RefreshBatch(engine);
        boolean published = false;
        try {
            for (var request : group) results.add(write(request, registry, batch));
            batch.flush();
            published = true;
        } catch (Exception | LinkageError failure) {
            // A failed callback cannot leave an unpublished ship in the terrain.
            for (var result : results) {
                if (result.failed || result.bake == null) continue;
                try {
                    registry.dropShip(result.request.id, batch);
                } catch (Exception | LinkageError cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            try {
                batch.flush();
            } catch (Exception | LinkageError cleanup) {
                failure.addSuppressed(cleanup);
            }
            Logger.error("[Voxy] Sable unload refresh failed", failure);
        } finally {
            for (int i = 0; i < group.size(); i++) {
                var request = group.get(i);
                engine.releaseRef();
                completed.add(published ? results.get(i) : new Result(request, null, !request.cancelled));
            }
        }
    }

    private Result write(Request request, SableGhostRegistry registry, SableGhostRegistry.RefreshBatch batch) {
        ShipBake bake = null;
        try {
            var source = request.source;
            request.source = null;
            if (request.cancelled) return new Result(request, null, false);
            if (source != null) {
                bake = source.get();
                if (request.cancelled) return new Result(request, null, false);
                if (bake.cellCount() == 0) throw new IllegalStateException("Empty Sable snapshot");
                store.record(bake);
                if (request.cancelled) return new Result(request, null, false);
            }
            registry.writeUnloaded(request.id, bake, request.pose, () -> request.cancelled, batch);
            return new Result(request, bake, false);
        } catch (Exception | LinkageError failure) {
            Logger.error("[Voxy] Sable unload write failed for " + request.id, failure);
            return new Result(request, null, !request.cancelled);
        }
    }

    void drain(Consumer<Published> publish) {
        Result result;
        while ((result = completed.poll()) != null) {
            var request = result.request;
            if (result.failed) failures++;
            if (!latest.remove(request.id, request) || request.cancelled || result.failed || result.bake == null) continue;
            writes++;
            publish.accept(new Published(request.id, request.pose, result.bake));
        }
    }

    boolean pending(UUID id) { return latest.containsKey(id); }
    String status() { return "Async LOD: pending " + latest.size() + ", written " + writes + ", failed " + failures; }

    @Override public void close() {
        // No worker ever waits for a client task. Drain before persistence and registry detach.
        worker.close();
    }
}
