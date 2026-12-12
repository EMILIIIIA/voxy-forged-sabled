package me.cortex.voxy.client.compat.sable;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import me.cortex.voxy.common.compat.LodBlockAppearance;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.joml.Matrix4x3d;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Quantize only block states to one of the 24 cube rotations. Positions retain their full pose. */
final class SableBlockRotation {
    private final Mapper mapper;
    private final Int2IntOpenHashMap ids = new Int2IntOpenHashMap();
    private final Step[] steps;

    SableBlockRotation(Mapper mapper, Matrix4x3d world) {
        this.mapper = mapper;
        this.steps = mapper == null ? new Step[0] : decompose(SableAttachments.alignPropeller(world, null));
    }

    private record Step(Direction.Axis axis, Rotation rotation) {
        Direction apply(Direction direction) {
            for (int i = 0; i < rotation.ordinal(); i++) direction = direction.getClockWise(axis);
            return direction;
        }

        BlockState rotate(BlockState state) {
            if (axis == Direction.Axis.Y) return state.rotate(rotation);
            var result = state;
            for (var property : state.getProperties()) {
                if (property instanceof DirectionProperty facing) {
                    var next = apply(state.getValue(facing));
                    if (facing.getPossibleValues().contains(next)) result = result.setValue(facing, next);
                }
            }
            if (state.hasProperty(BlockStateProperties.AXIS)) {
                var dir = Direction.fromAxisAndDirection(state.getValue(BlockStateProperties.AXIS), Direction.AxisDirection.POSITIVE);
                result = result.setValue(BlockStateProperties.AXIS, apply(dir).getAxis());
            }
            if (apply(Direction.UP) == Direction.DOWN) {
                if (state.hasProperty(BlockStateProperties.HALF)) {
                    result = result.setValue(BlockStateProperties.HALF,
                            state.getValue(BlockStateProperties.HALF) == Half.TOP ? Half.BOTTOM : Half.TOP);
                }
                if (state.hasProperty(BlockStateProperties.SLAB_TYPE)) {
                    var slab = state.getValue(BlockStateProperties.SLAB_TYPE);
                    if (slab != SlabType.DOUBLE) result = result.setValue(BlockStateProperties.SLAB_TYPE,
                            slab == SlabType.TOP ? SlabType.BOTTOM : SlabType.TOP);
                }
            }
            return result;
        }
    }

    private static Step[] decompose(Matrix4x3d basis) {
        var up = Direction.getNearest(basis.m10(), basis.m11(), basis.m12());
        var north = Direction.getNearest(-basis.m20(), -basis.m21(), -basis.m22());
        if (up == Direction.UP && north == Direction.NORTH) return new Step[0];
        // Yaw first, then tilt. Both steps use Minecraft's clockwise convention.
        var axis = up.getAxis() == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        for (var tilt : Rotation.values()) {
            var second = new Step(axis, tilt);
            if (second.apply(Direction.UP) != up) continue;
            for (var yaw : Rotation.values()) {
                var first = new Step(Direction.Axis.Y, yaw);
                if (second.apply(first.apply(Direction.NORTH)) != north) continue;
                if (tilt == Rotation.NONE) return new Step[]{first};
                if (yaw == Rotation.NONE) return new Step[]{second};
                return new Step[]{first, second};
            }
        }
        return new Step[0];
    }

    int apply(int id) {
        if (steps.length == 0) return id;
        return ids.computeIfAbsent(id, this::rotate);
    }

    private int rotate(int id) {
        try {
            var original = mapper.snapshotAppearance(id);
            var value = original;
            for (var step : steps) {
                if (!value.parts().isEmpty() && Copycats.API != null && Copycats.API.block.isInstance(value.shape().getBlock())) {
                    value = Copycats.API.rotate(value, step);
                } else {
                    var shape = step.rotate(value.shape());
                    if (value.material() == null) value = LodBlockAppearance.ordinary(shape);
                    else value = new LodBlockAppearance(shape, step.rotate(value.material()), rotateParts(value.parts(), step));
                }
            }
            if (original.equals(value)) return id;
            return mapper.getIdForAppearance(value);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            SableAttachments.report(failure);
            return id;
        }
    }

    private static Map<String, BlockState> rotateParts(Map<String, BlockState> parts, Step step) {
        if (parts.isEmpty()) return parts;
        var out = new HashMap<String, BlockState>();
        for (var entry : parts.entrySet()) {
            var direction = Direction.byName(entry.getKey());
            var name = direction == null ? entry.getKey() : step.apply(direction).getName();
            if (out.put(name, step.rotate(entry.getValue())) != null) throw new IllegalArgumentException("Duplicate part " + name);
        }
        return out;
    }

    // Optional Copycats+ API. Transform a private storage copy, never a live block entity.
    private record Copycats(Class<?> block, Class<?> entity, Constructor<?> transform, Method apply,
                            Method create, Constructor<?> item, Method put, Method remap, Method materials) {
        static final Copycats API = find();

        static Copycats find() {
            try {
                String pkg = "com.copycatsplus.copycats.foundation.copycat.multistate.";
                var block = Class.forName(pkg + "IMultiStateCopycatBlock");
                var entity = Class.forName(pkg + "IMultiStateCopycatBlockEntity");
                var storage = Class.forName(pkg + "MaterialItemStorage");
                var item = Class.forName(pkg + "MaterialItemStorage$MaterialItem");
                var transform = Class.forName("com.simibubi.create.content.contraptions.StructureTransform");
                return new Copycats(block, entity,
                        transform.getConstructor(BlockPos.class, Direction.Axis.class, Rotation.class, Mirror.class),
                        transform.getMethod("apply", BlockState.class), storage.getMethod("create", Set.class),
                        item.getConstructor(BlockState.class, ItemStack.class), storage.getMethod("storeMaterialItem", String.class, item),
                        block.getMethod("transformStorage", BlockState.class, entity, transform), storage.getMethod("getMaterialMap"));
            } catch (ClassNotFoundException absent) {
                return null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                SableAttachments.report(failure);
                return null;
            }
        }

        LodBlockAppearance rotate(LodBlockAppearance look, Step step) throws ReflectiveOperationException {
            Object tx = transform.newInstance(BlockPos.ZERO, step.axis(), step.rotation(), Mirror.NONE);
            BlockState shape = (BlockState) apply.invoke(tx, look.shape());
            Object storage = create.invoke(null, look.parts().keySet());
            for (var entry : look.parts().entrySet()) {
                put.invoke(storage, entry.getKey(), item.newInstance(entry.getValue(), ItemStack.EMPTY));
            }
            Object view = Proxy.newProxyInstance(entity.getClassLoader(), new Class<?>[]{entity}, (proxy, method, args) ->
                    switch (method.getName()) {
                        case "getMaterialItemStorage" -> storage;
                        case "getBlockState" -> shape;
                        case "getBlock" -> shape.getBlock();
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            // Copycats receives the transformed shape and recovers its original axes internally.
            remap.invoke(shape.getBlock(), shape, view, tx);
            var parts = new HashMap<String, BlockState>();
            for (var entry : ((Map<?, ?>) materials.invoke(storage)).entrySet()) {
                parts.put((String) entry.getKey(), (BlockState) apply.invoke(tx, entry.getValue()));
            }
            if (parts.size() != look.parts().size()) throw new IllegalStateException("Incomplete Copycat rotation");
            return new LodBlockAppearance(shape, (BlockState) apply.invoke(tx, look.material()), parts);
        }
    }
}
