package dev.iridis.shaderpack.runtime;

import dev.iridis.shaderpack.pack.ShaderProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;

/**
 * Thread-safe context tracking the Iris/OptiFine {@code block.properties} {@code mc_Entity} ID
 * and block emission value during Minecraft 26.4's multi-threaded chunk section meshing.
 *
 * <p>Values are packed into the unused 8-byte padding tail ({@code packedData2.z / .w}) of each
 * 32-byte quad record in MC 26.4's {@code TerrainVertexBuffer} with zero extra GPU memory.
 */
public final class BlockIdContext {
    private static final int[] EMPTY_ENTRY = new int[] { 0, 0 };

    private static volatile ShaderProperties activeProperties;
    private static final ConcurrentHashMap<BlockState, int[]> STATE_CACHE = new ConcurrentHashMap<>();

    // Per-worker-thread current quad tag: [mcEntityId, emissionAndFlags]
    private static final ThreadLocal<int[]> CURRENT = ThreadLocal.withInitial(() -> new int[] { 0, 0 });

    private BlockIdContext() {}

    public static void setActiveProperties(ShaderProperties properties) {
        activeProperties = properties;
        STATE_CACHE.clear();
    }

    public static void pushBlockState(BlockState state) {
        int[] cur = CURRENT.get();
        if (state == null || activeProperties == null) {
            cur[0] = 0;
            cur[1] = 0;
            return;
        }
        int[] resolved = STATE_CACHE.computeIfAbsent(state, BlockIdContext::resolveState);
        cur[0] = resolved[0];
        cur[1] = resolved[1];
    }

    public static void pushFluidState(FluidState fluidState) {
        if (fluidState == null || fluidState.isEmpty()) {
            clear();
            return;
        }
        pushBlockState(fluidState.createLegacyBlock());
    }

    public static void clear() {
        int[] cur = CURRENT.get();
        cur[0] = 0;
        cur[1] = 0;
    }

    public static int currentBlockId() {
        return CURRENT.get()[0];
    }

    public static int currentBlockEmission() {
        return CURRENT.get()[1];
    }

    private static int[] resolveState(BlockState state) {
        ShaderProperties props = activeProperties;
        if (props == null) return EMPTY_ENTRY;

        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String fqName = key != null ? key.toString() : "minecraft:air";
        Map<String, String> stateProps = Map.of();
        if (!state.getProperties().isEmpty()) {
            Map<String, String> m = new LinkedHashMap<>();
            for (Property<?> p : state.getProperties()) {
                m.put(p.getName(), valueName(p, state));
            }
            stateProps = m;
        }
        int id = props.resolveBlockId(fqName, stateProps, 0);
        int emission = state.getLightEmission() & 0xF;
        int isFullBlock = state.isSolidRender() ? 1 : 0;
        return new int[] { id, emission | (isFullBlock << 4) };
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> String valueName(Property<T> prop, BlockState state) {
        return prop.getName(state.getValue(prop));
    }
}
