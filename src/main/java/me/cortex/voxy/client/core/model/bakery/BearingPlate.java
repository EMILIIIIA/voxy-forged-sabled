package me.cortex.voxy.client.core.model.bakery;

import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.joml.Matrix4f;

/** Bake the stationary pose of the separate Flywheel plate, without depending on the live renderer. */
final class BearingPlate {
    private BearingPlate() {}

    static ResourceLocation model(ResourceLocation block) {
        String path = switch (block.getNamespace()) {
            case "create" -> block.getPath().equals("mechanical_bearing") ? "block/bearing/top" : null;
            case "aeronautics" -> switch (block.getPath()) {
                case "propeller_bearing" -> "block/propeller_bearing/bearing_plate";
                case "gyroscopic_propeller_bearing" -> "block/gyroscopic_propeller_bearing/metal_bearing_plate";
                default -> null;
            };
            default -> null;
        };
        return path == null ? null : ResourceLocation.fromNamespaceAndPath(block.getNamespace(), path);
    }

    static Matrix4f transform(Direction facing) {
        // The partial occupies y=12..16 in the upward block model. Match the blockstate X/Y rotations.
        Direction right = switch (facing) {
            case EAST -> Direction.SOUTH;
            case WEST -> Direction.NORTH;
            case SOUTH -> Direction.WEST;
            default -> Direction.EAST;
        };
        // Signed permutations keep the outer plane exactly on the capture boundary.
        var x = right.step();
        var y = facing.step();
        var z = x.cross(y, new org.joml.Vector3f());
        return new Matrix4f(x.x, x.y, x.z, 0, y.x, y.y, y.z, 0, z.x, z.y, z.z, 0,
                0.5f, 0.5f, 0.5f, 1).translate(-0.5f, -0.5f, -0.5f);
    }

    static void append(BlockState state, ReuseVertexConsumer target, int meta) {
        if (!state.hasProperty(BlockStateProperties.FACING)) return;
        var key = model(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        if (key == null) return;
        var manager = Minecraft.getInstance().getModelManager();
        var plate = manager.getModel(ModelResourceLocation.standalone(key));
        if (plate == manager.getMissingModel()) {
            Logger.warn("[Voxy] Missing bearing plate model " + key);
            return;
        }
        var view = transform(state.getValue(BlockStateProperties.FACING));
        var random = new SingleThreadedRandomSource(42L);
        // Aeronautics files include cullface buckets; Create's top uses the unculled bucket.
        for (int i = 0; i <= 6; i++) {
            Direction side = i == 6 ? null : Direction.from3DDataValue(i);
            for (var quad : plate.getQuads(null, side, random)) {
                target.quad(quad, meta | (quad.isTinted() ? 4 : 0), view);
            }
        }
    }
}
