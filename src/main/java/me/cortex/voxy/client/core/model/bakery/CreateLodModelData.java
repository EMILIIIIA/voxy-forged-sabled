package me.cortex.voxy.client.core.model.bakery;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.compat.LodBlockAppearance;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.data.ModelProperty;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

final class CreateLodModelData {
    private static final String CREATE_MODEL = "com.simibubi.create.content.decoration.copycat.CopycatModel";
    private static final String COPYCATS_MODEL = "com.copycatsplus.copycats.foundation.copycat.model.neoforge.CopycatModelNeoForge";
    private static final String PIPE_MODEL = "com.simibubi.create.content.fluids.PipeAttachmentModel";
    private static final AtomicBoolean LOGGED_BINDING_FAILURE = new AtomicBoolean();

    private record CopycatProperties(ModelProperty<BlockState> material, ModelProperty<Map<String, BlockState>> parts) {}

    private static final ClassValue<CopycatProperties> COPYCAT = new ClassValue<>() {
        @Override
        protected CopycatProperties computeValue(Class<?> type) {
            for (Class<?> model = type; model != null; model = model.getSuperclass()) {
                String name = model.getName();
                if (!CREATE_MODEL.equals(name) && !COPYCATS_MODEL.equals(name)) continue;
                try {
                    return new CopycatProperties(property(model, "MATERIAL_PROPERTY"),
                            COPYCATS_MODEL.equals(name) ? property(model, "MATERIALS_PROPERTY") : null);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                    reportFailure(exception);
                    return null;
                }
            }
            return null;
        }
    };

    private record PipeProperties(ModelProperty<Object> data, Method putAttachment, Object connection) {}

    private static final class PipeApi {
        private static final PipeProperties PROPERTIES = find();

        private static PipeProperties find() {
            try {
                var model = Class.forName(PIPE_MODEL);
                var dataType = Class.forName(PIPE_MODEL + "$PipeModelData");
                var attachments = Class.forName("com.simibubi.create.content.fluids.FluidTransportBehaviour$AttachmentTypes");
                var method = dataType.getMethod("putAttachment", Direction.class, attachments);
                method.setAccessible(true);
                return new PipeProperties(property(model, "PIPE_PROPERTY"), method, attachments.getField("CONNECTION").get(null));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                reportFailure(exception);
                return null;
            }
        }
    }

    private CreateLodModelData() {}

    static ModelData copycat(BakedModel model, LodBlockAppearance appearance) {
        CopycatProperties properties = COPYCAT.get(model.getClass());
        if (properties == null) return ModelData.EMPTY;
        var data = ModelData.builder().with(properties.material(), appearance.material());
        if (properties.parts() != null) {
            // Copycats+ routes even single-material models through this named entry.
            data.with(properties.parts(), appearance.parts().isEmpty()
                    ? Map.of("material", appearance.material()) : appearance.parts());
        }
        return data.build();
    }

    static void addPipeConnections(BlockState state, ModelData data) {
        PipeProperties properties = PipeApi.PROPERTIES;
        if (properties == null) return;
        Object pipe = data.get(properties.data());
        if (pipe == null) return;
        try {
            for (Direction direction : Direction.values()) {
                if (hasOutlet(state, direction)) {
                    properties.putAttachment().invoke(pipe, direction, properties.connection());
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            reportFailure(exception);
        }
    }

    private static boolean hasOutlet(BlockState state, Direction direction) {
        var property = state.getBlock().getStateDefinition().getProperty(direction.getSerializedName());
        if (property instanceof BooleanProperty outlet) return state.getValue(outlet);
        if (state.hasProperty(BlockStateProperties.AXIS)) {
            return state.getValue(BlockStateProperties.AXIS) == direction.getAxis();
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T> ModelProperty<T> property(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (ModelProperty<T>) field.get(null);
    }

    static void reportFailure(Throwable exception) {
        if (LOGGED_BINDING_FAILURE.compareAndSet(false, true)) {
            Logger.warn("Unable to bake a Create LOD model with its model data", exception);
        }
    }
}
