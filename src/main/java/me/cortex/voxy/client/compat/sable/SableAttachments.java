package me.cortex.voxy.client.compat.sable;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.BlockEntityLodOverrides;
import me.cortex.voxy.common.compat.LodBlockAppearance;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import me.cortex.voxy.common.compat.sable.SableGhostRegistry;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4x3d;
import org.joml.Vector3d;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

final class SableAttachments {
    private static final String PROPELLER_ENTITY = "dev.eriksonn.aeronautics.content.blocks.propeller.bearing.contraption.PropellerBearingContraptionEntity";
    private static final String ROOT = "com.simibubi.create.content.contraptions.";
    private static final AtomicBoolean LOGGED_FAILURE = new AtomicBoolean();

    record Cell(BlockPos pos, int id) {}

    private record CreateApi(Class<? extends Entity> entityType, Method running, Field controller, Method rotationAxis,
                             Method contraption, Method renderTransform, Method blocks, Method blockEntity,
                             Method clientContraption, Field disassembled) {
        private static CreateApi find() {
            try {
                if (!net.neoforged.fml.ModList.get().isLoaded("create")) return null;
                var bearing = Class.forName(ROOT + "bearing.MechanicalBearingBlockEntity");
                var entity = Class.forName(ROOT + "AbstractContraptionEntity");
                var contraption = Class.forName(ROOT + "Contraption");
                var controlled = Class.forName(ROOT + "ControlledContraptionEntity");
                Field controller = controlled.getDeclaredField("controllerPos");
                controller.setAccessible(true);
                return new CreateApi(entity.asSubclass(Entity.class), bearing.getMethod("isRunning"), controller,
                        controlled.getMethod("getRotationAxis"),
                        entity.getMethod("getContraption"), entity.getMethod("applyLocalTransforms", PoseStack.class, float.class),
                        contraption.getMethod("getBlocks"), contraption.getMethod("getBlockEntityClientSide", BlockPos.class),
                        contraption.getMethod("getOrCreateClientContraptionLazy"), contraption.getField("disassembled"));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                report(e);
                return null;
            }
        }
    }

    private static final class Create {
        static final CreateApi API = CreateApi.find();
    }

    private SableAttachments() {}

    static boolean isPropeller(Entity entity) {
        for (Class<?> type = entity.getClass(); type != null; type = type.getSuperclass()) {
            if (PROPELLER_ENTITY.equals(type.getName())) return true;
        }
        return false;
    }

    static Direction.Axis propellerAxis(Entity entity) {
        var api = Create.API;
        if (api == null || !api.rotationAxis().getDeclaringClass().isInstance(entity)) return null;
        try {
            return (Direction.Axis) api.rotationAxis().invoke(entity);
        } catch (ReflectiveOperationException | RuntimeException e) {
            report(e);
            return null;
        }
    }

    static UUID oldRotorId(UUID owner, BlockPos pos) {
        return UUID.nameUUIDFromBytes(("voxy:rotor:" + owner + ":" + pos.asLong()).getBytes(StandardCharsets.UTF_8));
    }

    static Class<? extends Entity> entityType() {
        return Create.API == null ? null : Create.API.entityType();
    }

    static BlockPos controller(Entity entity) {
        var api = Create.API;
        if (api == null || !api.controller().getDeclaringClass().isInstance(entity)) return null;
        try {
            return (BlockPos) api.controller().get(entity);
        } catch (ReflectiveOperationException | RuntimeException e) {
            report(e);
            return null;
        }
    }

    static ClientSubLevel owner(Entity entity, BlockPos controller) {
        if (controller != null && Sable.HELPER.getContaining(entity.level(), controller) instanceof ClientSubLevel parent) {
            return parent;
        }
        var containingParent = Sable.HELPER.getContainingClient(entity);
        if (containingParent != null) return containingParent;
        return Sable.HELPER.getTrackingOrVehicleSubLevel(entity) instanceof ClientSubLevel parent ? parent : null;
    }

    static boolean isDisassembled(Entity entity) {
        var api = Create.API;
        if (api == null) return false;
        try {
            Object contraption = api.contraption().invoke(entity);
            return contraption != null && api.disassembled().getBoolean(contraption);
        } catch (ReflectiveOperationException | RuntimeException e) {
            report(e);
            return false;
        }
    }

    static boolean isStopped(BlockEntity bearing) {
        var api = Create.API;
        if (bearing == null || bearing.isRemoved() || api == null
                || !api.running().getDeclaringClass().isInstance(bearing)) return false;
        try {
            return Boolean.FALSE.equals(api.running().invoke(bearing));
        } catch (ReflectiveOperationException | RuntimeException e) {
            report(e);
            return false;
        }
    }

    static List<Cell> snapshot(Entity entity, Mapper mapper, int maxBlocks) {
        var api = Create.API;
        if (api == null) return List.of();
        try {
            Object contraption = api.contraption().invoke(entity);
            if (contraption == null || !(api.blocks().invoke(contraption) instanceof Map<?, ?> blocks)
                    || blocks.size() > maxBlocks) return List.of();
            var result = new ArrayList<Cell>(blocks.size());
            boolean initializedClientData = false;
            for (var entry : blocks.entrySet()) {
                if (!(entry.getKey() instanceof BlockPos pos)
                        || !(entry.getValue() instanceof StructureBlockInfo info) || info.state().isAir()) continue;
                int id = mapper.getIdForBlockState(info.state());
                if (info.nbt() != null && info.state().hasBlockEntity()
                        && net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(info.state().getBlock()).getPath().contains("copycat")) {
                    try {
                        if (!initializedClientData) {
                            initializedClientData = true;
                            api.clientContraption().invoke(contraption);
                        }
                        if (api.blockEntity().invoke(contraption, pos) instanceof BlockEntity be) {
                            var appearance = BlockEntityLodOverrides.snapshot(be);
                            if (appearance != null) id = mapper.getIdForAppearance(appearance);
                        }
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                        report(e);
                    }
                }
                result.add(new Cell(pos.immutable(), id));
            }
            return result;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(e);
            return List.of();
        }
    }

    static Matrix4x3d renderTransform(ClientSubLevel parent, Entity entity, double plotOffsetX, double plotOffsetZ, float partialTick) {
        var api = Create.API;
        if (api == null) return null;
        try {
            var stack = new PoseStack();
            api.renderTransform().invoke(entity, stack, partialTick);
            var local = new org.joml.Matrix4d(stack.last().pose());
            Vec3 anchor = entity.getPosition(partialTick);
            var transform = new Matrix4x3d().translation(anchor.x, anchor.y, anchor.z).mul(new Matrix4x3d().set(local));
            var origin = transformed(transform, 0, 0, 0);
            var x = transformed(transform, 1, 0, 0);
            var y = transformed(transform, 0, 1, 0);
            var z = transformed(transform, 0, 0, 1);
            Pose3dc pose = parent.renderPose();
            var min = parent.getPlot().getChunkMin();
            var max = parent.getPlot().getChunkMax();
            boolean plotSpace = min != null && max != null
                    && origin.x >= min.getMinBlockX() - 16 && origin.x <= max.getMaxBlockX() + 16
                    && origin.z >= min.getMinBlockZ() - 16 && origin.z <= max.getMaxBlockZ() + 16;
            var o = point(origin, plotSpace, pose, plotOffsetX, plotOffsetZ);
            var box = parent.boundingBox();
            if (!o.isFinite() || box == null || o.distance(box.center(new Vector3d())) >
                    Math.max(512, Math.max(box.width(), box.height()) * 2.0 + 32)) return null;
            return affine(o, point(x, plotSpace, pose, plotOffsetX, plotOffsetZ),
                    point(y, plotSpace, pose, plotOffsetX, plotOffsetZ), point(z, plotSpace, pose, plotOffsetX, plotOffsetZ));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(e);
            return null;
        }
    }

    private static Vec3 transformed(Matrix4x3d transform, int x, int y, int z) {
        var point = transform.transformPosition(new Vector3d(x, y, z));
        return new Vec3(point.x, point.y, point.z);
    }

    private static Vector3d point(Vec3 point, boolean plot, Pose3dc pose, double ox, double oz) {
        var result = new Vector3d(point.x, point.y, point.z);
        return plot ? pose.transformPosition(result.add(ox, 0, oz), result) : result;
    }

    static Matrix4x3d plotTransform(Pose3dc pose, double ox, double oz) {
        Vector3d o = pose.transformPosition(new Vector3d(ox, 0, oz), new Vector3d());
        return affine(o, pose.transformPosition(new Vector3d(ox + 1, 0, oz), new Vector3d()),
                pose.transformPosition(new Vector3d(ox, 1, oz), new Vector3d()),
                pose.transformPosition(new Vector3d(ox, 0, oz + 1), new Vector3d()));
    }

    private static Matrix4x3d affine(Vector3d o, Vector3d x, Vector3d y, Vector3d z) {
        x.sub(o); y.sub(o); z.sub(o);
        return new Matrix4x3d().set(x.x, x.y, x.z, y.x, y.y, y.z, z.x, z.y, z.z, o.x, o.y, o.z);
    }

    /** Find the nearest proper cube rotation, keeping the shaft on the nearest world axis. */
    static Matrix4x3d alignPropeller(Matrix4x3d world, Direction.Axis shaft) {
        if (!world.isFinite() || world.determinant() <= 1.0e-8) return world;
        var x = new Vector3d(world.m00(), world.m01(), world.m02()).normalize();
        var y = new Vector3d(world.m10(), world.m11(), world.m12()).normalize();
        var z = new Vector3d(world.m20(), world.m21(), world.m22()).normalize();
        Direction targetShaft = shaft == null ? null : switch (shaft) {
            case X -> Direction.getNearest(x.x, x.y, x.z);
            case Y -> Direction.getNearest(y.x, y.y, y.z);
            case Z -> Direction.getNearest(z.x, z.y, z.z);
        };
        double bestScore = Double.NEGATIVE_INFINITY;
        Matrix4x3d best = new Matrix4x3d();
        for (Direction dx : Direction.values()) {
            Vector3d cx = normal(dx);
            for (Direction dy : Direction.values()) {
                if (dx.getAxis() == dy.getAxis()) continue;
                Vector3d cy = normal(dy);
                Vector3d cz = new Vector3d(cx).cross(cy);
                if (shaft != null && switch (shaft) {
                    case X -> dx != targetShaft;
                    case Y -> dy != targetShaft;
                    case Z -> Direction.getNearest(cz.x, cz.y, cz.z) != targetShaft;
                }) continue;
                double score = x.dot(cx) + y.dot(cy) + z.dot(cz);
                if (score > bestScore) {
                    bestScore = score;
                    best.set(cx.x, cx.y, cx.z, cy.x, cy.y, cy.z, cz.x, cz.y, cz.z, 0, 0, 0);
                }
            }
        }
        // Create rotates bearings about the centre of the assembly origin block. Move that pivot
        // by at most half a block on each axis so all rotated block centres land on grid centres.
        var pivot = world.transformPosition(new Vector3d(0.5, 0.5, 0.5));
        var snappedPivot = best.transformPosition(new Vector3d(0.5, 0.5, 0.5));
        best.setTranslation(Math.rint(pivot.x - snappedPivot.x), Math.rint(pivot.y - snappedPivot.y),
                Math.rint(pivot.z - snappedPivot.z));
        return best;
    }

    private static Vector3d normal(Direction direction) {
        var v = direction.getNormal();
        return new Vector3d(v.getX(), v.getY(), v.getZ());
    }

    /** Rasterize rotated unit cubes by inverse sampling. The centre fallback preserves thin parts. */
    static SableGhostRegistry.ShipBake voxelize(List<Cell> cells, Matrix4x3d world, int biome) {
        return voxelize(cells, world, biome, null);
    }

    static SableGhostRegistry.ShipBake voxelize(List<Cell> cells, Matrix4x3d world, int biome, Mapper mapper) {
        var builder = new SableGhostRegistry.ShipBakeBuilder();
        if (!world.isFinite() || Math.abs(world.determinant()) < 1.0e-8) return builder.build();
        var inverse = new Matrix4x3d(world).invert();
        var point = new Vector3d();
        var voxels = new Long2IntOpenHashMap();
        var scores = new Long2DoubleOpenHashMap();
        scores.defaultReturnValue(Double.POSITIVE_INFINITY);
        var rotatedIds = new Int2IntOpenHashMap();
        for (var cell : cells) {
            int blockId = mapper == null ? cell.id() : rotatedIds.computeIfAbsent(cell.id(), id -> safeRotatedBlockId(mapper, world, id));
            int px = cell.pos().getX(), py = cell.pos().getY(), pz = cell.pos().getZ();
            double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
            double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
            for (int i = 0; i < 8; i++) {
                world.transformPosition(point.set(px + (i & 1), py + ((i >> 1) & 1), pz + ((i >> 2) & 1)));
                minX = Math.min(minX, point.x); maxX = Math.max(maxX, point.x);
                minY = Math.min(minY, point.y); maxY = Math.max(maxY, point.y);
                minZ = Math.min(minZ, point.z); maxZ = Math.max(maxZ, point.z);
            }
            int x0 = Mth.floor(minX), y0 = Mth.floor(minY), z0 = Mth.floor(minZ);
            int x1 = Mth.floor(maxX - 1e-7), y1 = Mth.floor(maxY - 1e-7), z1 = Mth.floor(maxZ - 1e-7);
            boolean emitted = false;
            if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) <= 64) {
                for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) {
                    inverse.transformPosition(point.set(x + 0.5, y + 0.5, z + 0.5));
                    if (point.x >= px && point.x < px + 1 && point.y >= py && point.y < py + 1
                            && point.z >= pz && point.z < pz + 1) {
                        long key = BlockPos.asLong(x, y, z);
                        double score = point.distanceSquared(px + 0.5, py + 0.5, pz + 0.5);
                        if (score < scores.get(key) || (score == scores.get(key) && blockId < voxels.get(key))) {
                            scores.put(key, score);
                            voxels.put(key, blockId);
                        }
                        emitted = true;
                    }
                }
            }
            if (!emitted) {
                world.transformPosition(point.set(px + 0.5, py + 0.5, pz + 0.5));
                long key = BlockPos.asLong(Mth.floor(point.x), Mth.floor(point.y), Mth.floor(point.z));
                // A fallback for a thin rotated cell must not replace an adjacent sample.
                voxels.putIfAbsent(key, blockId);
            }
        }
        for (var voxel : voxels.long2IntEntrySet()) {
            long key = voxel.getLongKey();
            builder.add(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key), voxel.getIntValue(), biome);
        }
        return builder.build();
    }

    private static int safeRotatedBlockId(Mapper mapper, Matrix4x3d world, int id) {
        try {
            return rotatedBlockId(mapper, world, id);
        } catch (RuntimeException | LinkageError e) {
            report(e);
            return id;
        }
    }

    private static int rotatedBlockId(Mapper mapper, Matrix4x3d world, int id) {
        var appearance = mapper.getAppearance(id);
        // Part names on multi-material copycats are authored in the original block state.
        if (appearance != null && !appearance.parts().isEmpty()) return id;
        BlockState shape = mapper.getBlockStateFromBlockId(id);
        BlockState rotated = rotateState(shape, world);
        if (appearance == null) return rotated == shape ? id : mapper.getIdForBlockState(rotated);
        BlockState material = rotateState(appearance.material(), world);
        return rotated == shape && material == appearance.material() ? id
                : mapper.getIdForAppearance(new LodBlockAppearance(rotated, material, Map.of()));
    }

    private static BlockState rotateState(BlockState state, Matrix4x3d world) {
        Direction up = nearestDirection(world, Direction.UP);
        Direction north = nearestDirection(world, Direction.NORTH);
        if (up == Direction.UP && north.getAxis().isHorizontal()) {
            Rotation yaw = switch (north) {
                case EAST -> Rotation.CLOCKWISE_90;
                case SOUTH -> Rotation.CLOCKWISE_180;
                case WEST -> Rotation.COUNTERCLOCKWISE_90;
                default -> Rotation.NONE;
            };
            return yaw == Rotation.NONE ? state : state.rotate(yaw);
        }
        BlockState rotated = state;
        for (var property : state.getProperties()) {
            if (property instanceof DirectionProperty facing) {
                Direction next = nearestDirection(world, state.getValue(facing));
                if (facing.getPossibleValues().contains(next)) rotated = rotated.setValue(facing, next);
            }
        }
        if (state.hasProperty(BlockStateProperties.AXIS)) {
            Direction dir = Direction.fromAxisAndDirection(state.getValue(BlockStateProperties.AXIS), Direction.AxisDirection.POSITIVE);
            rotated = rotated.setValue(BlockStateProperties.AXIS, nearestDirection(world, dir).getAxis());
        }
        return rotated;
    }

    private static Direction nearestDirection(Matrix4x3d world, Direction input) {
        var normal = input.getNormal();
        var transformed = world.transformDirection(new Vector3d(normal.getX(), normal.getY(), normal.getZ()));
        return Direction.getNearest(transformed.x, transformed.y, transformed.z);
    }

    static boolean isBearing(BlockEntity entity, String simpleName) {
        for (Class<?> type = entity.getClass(); type != null; type = type.getSuperclass()) {
            if (simpleName.equals(type.getSimpleName())) return true;
        }
        return false;
    }

    static void report(Throwable error) {
        if (LOGGED_FAILURE.compareAndSet(false, true)) Logger.warn("Could not capture a Sable bearing attachment", error);
    }
}
