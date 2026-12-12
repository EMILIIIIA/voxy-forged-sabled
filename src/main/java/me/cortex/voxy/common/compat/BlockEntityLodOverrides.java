package me.cortex.voxy.common.compat;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import me.cortex.voxy.common.Logger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Snapshots the representative appearance of blocks whose material is stored in a block entity.
 * Copycats retain their original shape and a material for each configured part.
 */
public final class BlockEntityLodOverrides {
    private static final String CREATE_COPYCAT = "com.simibubi.create.content.decoration.copycat.CopycatBlockEntity";
    private static final String COPYCATS_ENTITY = "com.copycatsplus.copycats.foundation.copycat.ICopycatBlockEntity";
    private static final String MULTI_COPYCAT = "com.copycatsplus.copycats.foundation.copycat.multistate.IMultiStateCopycatBlockEntity";
    private static final AtomicBoolean LOGGED_FAILURE = new AtomicBoolean();

    private record CopycatAccess(Method material, Method storage, Method materialMap) {
        private static final CopycatAccess UNSUPPORTED = new CopycatAccess(null, null, null);
    }

    private static final ClassValue<CopycatAccess> COPYCAT_ACCESS = new ClassValue<>() {
        @Override
        protected CopycatAccess computeValue(Class<?> type) {
            Class<?> api = findType(type, COPYCATS_ENTITY);
            if (api == null) api = findType(type, CREATE_COPYCAT);
            if (api == null) return CopycatAccess.UNSUPPORTED;
            try {
                Class<?> multi = findType(type, MULTI_COPYCAT);
                Method material = api.getMethod("getMaterial");
                if (multi != null) {
                    Method storage = multi.getMethod("getMaterialItemStorage");
                    return new CopycatAccess(material, storage, storage.getReturnType().getMethod("getMaterialMap"));
                }
                return new CopycatAccess(material, null, null);
            } catch (ReflectiveOperationException | LinkageError e) {
                logFailure(type, e);
                return CopycatAccess.UNSUPPORTED;
            }
        }
    };

    private BlockEntityLodOverrides() {}

    public static boolean isCopycat(BlockEntity entity) {
        return entity != null && COPYCAT_ACCESS.get(entity.getClass()) != CopycatAccess.UNSUPPORTED;
    }

    public static Int2ObjectMap<Int2ObjectMap<LodBlockAppearance>> collect(LevelChunk chunk) {
        return collect(chunk, Integer.MIN_VALUE);
    }

    public static Int2ObjectMap<LodBlockAppearance> collectSection(LevelChunk chunk, int sectionY) {
        return collect(chunk, sectionY).get(sectionY);
    }

    private static Int2ObjectMap<Int2ObjectMap<LodBlockAppearance>> collect(LevelChunk chunk, int sectionY) {
        Int2ObjectMap<Int2ObjectMap<LodBlockAppearance>> bySection = null;
        for (var entry : chunk.getBlockEntities().entrySet()) {
            BlockEntity entity = entry.getValue();
            if (entity.isRemoved()) continue;
            if (sectionY != Integer.MIN_VALUE && SectionPos.blockToSectionCoord(entry.getKey().getY()) != sectionY) continue;
            boolean copycat = isCopycat(entity);
            if (!copycat && !LittleTilesLodCompat.isTileEntity(entity)) continue;

            BlockPos pos = entry.getKey();
            if (SectionPos.blockToSectionCoord(pos.getX()) != chunk.getPos().x
                    || SectionPos.blockToSectionCoord(pos.getZ()) != chunk.getPos().z
                    || !chunk.getBlockState(pos).is(entity.getBlockState().getBlock())) continue;

            LodBlockAppearance appearance = snapshot(entity);
            if (appearance == null) continue;

            if (bySection == null) bySection = new Int2ObjectOpenHashMap<>();
            int index = (pos.getY() & 15) << 8 | (pos.getZ() & 15) << 4 | (pos.getX() & 15);
            bySection.computeIfAbsent(SectionPos.blockToSectionCoord(pos.getY()),
                    key -> new Int2ObjectOpenHashMap<>()).put(index, appearance);
        }
        return bySection == null ? Int2ObjectMaps.emptyMap() : bySection;
    }

    public static LodBlockAppearance snapshot(BlockEntity entity) {
        if (entity.isRemoved()) return null;
        if (isCopycat(entity)) return copycatAppearance(entity);
        BlockState representative = LittleTilesLodCompat.representativeState(entity);
        return representative == null ? null : LodBlockAppearance.ordinary(representative);
    }

    private static LodBlockAppearance copycatAppearance(BlockEntity entity) {
        CopycatAccess access = COPYCAT_ACCESS.get(entity.getClass());
        try {
            if (access.storage() == null) {
                BlockState material = usableMaterial(access.material().invoke(entity));
                return material == null ? null
                        : new LodBlockAppearance(entity.getBlockState(), material, Map.of());
            }

            // Multi-state copycats can return the unpainted default part from getMaterial()
            // even when another part is painted. Copycats+ and Aeronautics share this API.
            Object storage = access.storage().invoke(entity);
            if (storage == null || !(access.materialMap().invoke(storage) instanceof Map<?, ?> parts)) {
                return null;
            }
            var materials = new TreeMap<String, BlockState>();
            for (var part : parts.entrySet()) {
                if (part.getKey() instanceof String key && part.getValue() instanceof BlockState state && !state.isAir()) {
                    materials.put(key, state);
                }
            }
            BlockState representative = materials.values().stream()
                    .map(BlockEntityLodOverrides::usableMaterial).filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
            return representative == null ? null
                    : new LodBlockAppearance(entity.getBlockState(), representative, materials);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logFailure(entity.getClass(), e);
            return null;
        }
    }

    private static BlockState usableMaterial(Object value) {
        if (!(value instanceof BlockState state) || state.isAir()) return null;
        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if ("copycat_base".equals(id.getPath())) return null;
        return state;
    }

    private static Class<?> findType(Class<?> type, String name) {
        if (type == null || type == Object.class) return null;
        if (type.getName().equals(name)) return type;
        for (Class<?> direct : type.getInterfaces()) {
            Class<?> found = findType(direct, name);
            if (found != null) return found;
        }
        return findType(type.getSuperclass(), name);
    }

    private static void logFailure(Class<?> type, Throwable error) {
        if (LOGGED_FAILURE.compareAndSet(false, true)) {
            Logger.warn("Could not read Copycat LOD material from " + type.getName(), error);
        }
    }
}
