package me.cortex.voxy.client.compat.sable;

import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import net.minecraft.core.BlockPos;
import org.joml.Vector3dc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Assigns each transformed source block to at most one nearby world cell. */
final class SableVoxelizer {
    // A short chain can make room for an unmatched block without rearranging a whole structure.
    // Search by chain length, not by distance from the original collision. Each cell
    // still moves at most one grid step per axis from its own nearest position.
    private static final int MAX_SEARCH = 8192;
    private static final double GRID_EPSILON = 1e-7;

    private final Map<BlockPos, Sample> occupied = new HashMap<>();
    private final ArrayList<Sample> conflicts = new ArrayList<>();
    private final ArrayList<Sample> search = new ArrayList<>();
    private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

    private static final class Sample {
        final double x, y, z;
        final int blockId;
        final BlockPos nearest;
        BlockPos assigned;
        Sample predecessor;
        int searchId;

        Sample(Vector3dc center, int blockId) {
            this.x = center.x();
            this.y = center.y();
            this.z = center.z();
            this.blockId = blockId;
            this.nearest = BlockPos.containing(this.x + GRID_EPSILON, this.y + GRID_EPSILON, this.z + GRID_EPSILON);
        }

        double distanceSquared(int x, int y, int z) {
            double dx = x + 0.5 - this.x;
            double dy = y + 0.5 - this.y;
            double dz = z + 0.5 - this.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    void add(Vector3dc center, int blockId) {
        if (!center.isFinite()) return;
        var sample = new Sample(center, blockId);
        var other = this.occupied.putIfAbsent(sample.nearest, sample);
        if (other == null) {
            sample.assigned = sample.nearest;
            return;
        }

        // Reserve the cell for the source closest to it before trying alternative positions.
        var pos = sample.nearest;
        if (sample.distanceSquared(pos.getX(), pos.getY(), pos.getZ())
                < other.distanceSquared(pos.getX(), pos.getY(), pos.getZ())) {
            this.occupied.put(pos, sample);
            sample.assigned = pos;
            other.assigned = null;
            this.conflicts.add(other);
        } else {
            this.conflicts.add(sample);
        }
    }

    SableGhostRegistry.ShipBake build(int biome) {
        for (int i = 0; i < this.conflicts.size(); i++) {
            if (!this.resolve(this.conflicts.get(i), i + 1)) {
                // An invalid/degenerate transform must not replace a complete cached bake.
                me.cortex.voxy.common.Logger.warn("[Voxy] Sable: no complete voxel assignment, discarding capture");
                return new SableGhostRegistry.ShipBake(Map.of(), 0);
            }
        }

        var builder = new SableGhostRegistry.ShipBakeBuilder();
        for (var entry : this.occupied.entrySet()) {
            var pos = entry.getKey();
            builder.add(pos.getX(), pos.getY(), pos.getZ(), entry.getValue().blockId, biome);
        }
        return builder.build();
    }

    private boolean resolve(Sample root, int searchId) {
        this.search.clear();
        root.searchId = searchId;
        root.predecessor = null;
        this.search.add(root);

        for (int i = 0; i < this.search.size(); i++) {
            var sample = this.search.get(i);
            var nearest = sample.nearest;
            double bestDistance = Double.POSITIVE_INFINITY;
            BlockPos free = null;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int x = nearest.getX() + dx;
                        int y = nearest.getY() + dy;
                        int z = nearest.getZ() + dz;
                        var occupiedBy = this.occupied.get(this.probe.set(x, y, z));
                        if (occupiedBy == null) {
                            double distance = sample.distanceSquared(x, y, z);
                            if (distance < bestDistance) {
                                bestDistance = distance;
                                free = this.probe.immutable();
                            }
                        } else if (occupiedBy.searchId != searchId && this.search.size() < MAX_SEARCH) {
                            occupiedBy.searchId = searchId;
                            occupiedBy.predecessor = sample;
                            this.search.add(occupiedBy);
                        }
                    }
                }
            }
            if (free != null) {
                // Shift assignments back along the chain, ending at the unassigned source.
                for (var next = sample; next != null; next = next.predecessor) {
                    var previous = next.assigned;
                    this.occupied.put(free, next);
                    next.assigned = free;
                    free = previous;
                }
                return true;
            }
        }
        return false;
    }
}
