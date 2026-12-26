package dev.ducky.rime;

import dev.ducky.rime.api.Hotspot;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.plugin.Plugin;

/** Times every entity, block entity and block tick in one of SAMPLE ticks and adds it up per chunk and per plugin. */
public final class RimeHotspots {
    public static final int ENTITY = 0, BLOCK_ENTITY = 1, REDSTONE = 2, CHUNK = 3;
    private static final int SAMPLE = 11; // no common rhythm with redstone clocks, hoppers or the throttle
    private static final double WEIGHT = 0.25; // of the newest sample
    public static volatile boolean ENABLED = true;
    /** True while this tick is measured. */
    public static volatile boolean on;

    /** What one thread measured in this tick. */
    private static final class Local {
        final IdentityHashMap<Level, Long2ObjectOpenHashMap<long[]>> chunks = new IdentityHashMap<>();
        final IdentityHashMap<Plugin, long[]> plugins = new IdentityHashMap<>();
        long nested; // plugin time inside the running handler, so nothing counts twice
    }

    private static final List<Local> LOCALS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(() -> {
        final Local local = new Local();
        LOCALS.add(local);
        return local;
    });
    // main thread only
    static final IdentityHashMap<Level, Long2ObjectOpenHashMap<double[]>> CHUNKS = new IdentityHashMap<>();
    private static final Map<String, Double> PLUGINS = new HashMap<>();
    private static final long[] TICKS = new long[100];
    private static long tickStart;
    private static int tickIndex;

    private RimeHotspots() {}

    static void begin() {
        tickStart = System.nanoTime();
        on = ENABLED && MinecraftServer.currentTick % SAMPLE == 0;
    }

    /** End of a tick; the region threads are idle. */
    static void end() {
        TICKS[tickIndex++ % TICKS.length] = System.nanoTime() - tickStart;
        if (!on) return;
        on = false;
        for (final Long2ObjectOpenHashMap<double[]> chunks : CHUNKS.values()) {
            for (final var it = chunks.values().iterator(); it.hasNext();) {
                final double[] cost = it.next();
                double sum = 0.0;
                for (int i = 0; i < cost.length; i++) sum += cost[i] *= 1.0 - WEIGHT;
                if (sum < 500.0) it.remove();
            }
        }
        PLUGINS.replaceAll((name, cost) -> cost * (1.0 - WEIGHT));
        PLUGINS.values().removeIf(cost -> cost < 100.0);
        for (final Local local : LOCALS) {
            for (final Map.Entry<Level, Long2ObjectOpenHashMap<long[]>> world : local.chunks.entrySet()) {
                final Long2ObjectOpenHashMap<double[]> chunks = CHUNKS.computeIfAbsent(world.getKey(), key -> new Long2ObjectOpenHashMap<>());
                for (final Long2ObjectMap.Entry<long[]> entry : world.getValue().long2ObjectEntrySet()) {
                    final double[] cost = chunks.computeIfAbsent(entry.getLongKey(), key -> new double[4]);
                    for (int i = 0; i < cost.length; i++) cost[i] += entry.getValue()[i] * WEIGHT;
                }
            }
            local.chunks.clear();
            for (final Map.Entry<Plugin, long[]> entry : local.plugins.entrySet()) PLUGINS.merge(entry.getKey().getName(), entry.getValue()[0] * WEIGHT, Double::sum);
            local.plugins.clear();
        }
    }

    /** Forget the ticks before a change. */
    static void restartAverage() {
        java.util.Arrays.fill(TICKS, 0L);
        tickIndex = 0;
    }

    static int averagedTicks() {
        return Math.min(tickIndex, TICKS.length);
    }

    /** Average milliseconds per tick over the last 100 ticks. */
    static double averageTick() {
        long sum = 0L;
        for (final long tick : TICKS) sum += tick;
        return sum / 1_000_000.0 / Math.max(1, Math.min(tickIndex, TICKS.length));
    }

    /** Adds the time since start to the chunk. Only call while on. */
    public static void add(final Level level, final int chunkX, final int chunkZ, final int kind, final long start) {
        final long time = System.nanoTime() - start;
        LOCAL.get().chunks.computeIfAbsent(level, key -> new Long2ObjectOpenHashMap<>())
            .computeIfAbsent(ChunkPos.pack(chunkX, chunkZ), key -> new long[4])[kind] += time;
    }

    /** Before plugin code; 0 = not measuring. */
    public static long pluginStart() {
        if (!on) return 0L;
        final Local local = LOCAL.get();
        final long now = System.nanoTime();
        final long token = now - local.nested;
        return token == 0L ? 1L : token;
    }

    public static void pluginEnd(final Plugin plugin, final long token) {
        if (token == 0L || !on) return;
        final Local local = LOCAL.get();
        final long own = System.nanoTime() - local.nested - token; // without handlers of other plugins called in between
        local.nested += own;
        local.plugins.computeIfAbsent(plugin, key -> new long[1])[0] += own;
    }

    static Map<String, Long> plugins() {
        final Map<String, Long> out = new java.util.LinkedHashMap<>();
        PLUGINS.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).forEach(entry -> out.put(entry.getKey(), entry.getValue().longValue()));
        return out;
    }

    static double sum(final double[] cost) {
        return cost[0] + cost[1] + cost[2] + cost[3];
    }

    /** The most expensive chunks of all worlds. */
    static List<Hotspot> top(final int count) {
        record Found(Level level, long chunk, double[] cost) {}
        final List<Found> found = new ArrayList<>();
        CHUNKS.forEach((level, chunks) -> chunks.long2ObjectEntrySet().forEach(entry -> found.add(new Found(level, entry.getLongKey(), entry.getValue()))));
        found.sort((a, b) -> Double.compare(sum(b.cost), sum(a.cost)));
        final List<Hotspot> out = new ArrayList<>();
        for (final Found f : found.subList(0, Math.min(count, found.size()))) {
            final int chunkX = ChunkPos.getX(f.chunk), chunkZ = ChunkPos.getZ(f.chunk);
            final LevelChunk chunk = ((ServerLevel) f.level).getChunkSource().getChunkNow(chunkX, chunkZ);
            if (chunk == null) continue;
            BlockPos at = null;
            final Map<String, Integer> contents = new HashMap<>();
            final net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(chunkX << 4, f.level.getMinY(), chunkZ << 4, (chunkX << 4) + 16, f.level.getMaxY() + 1, (chunkZ << 4) + 16);
            String most = null;
            final Map<String, Entity> examples = new HashMap<>();
            for (final Entity entity : f.level.getEntities((Entity) null, box, entity -> entity.chunkPosition().x() == chunkX && entity.chunkPosition().z() == chunkZ)) {
                final String name = EntityType.getKey(entity.getType()).getPath();
                contents.merge(name, 1, Integer::sum);
                examples.putIfAbsent(name, entity);
            }
            for (final String name : contents.keySet()) if (most == null || contents.get(name) > contents.get(most)) most = name;
            if (most != null) at = examples.get(most).blockPosition();
            BlockPos block = null;
            for (final BlockEntity entity : chunk.getBlockEntities().values()) {
                contents.merge(net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).getPath(), 1, Integer::sum);
                if (block == null || entity instanceof net.minecraft.world.level.block.entity.HopperBlockEntity) block = entity.getBlockPos();
            }
            if (block != null && (at == null || f.cost[BLOCK_ENTITY] > f.cost[ENTITY])) at = block;
            if (at == null) at = new BlockPos((chunkX << 4) + 8, f.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, (chunkX << 4) + 8, (chunkZ << 4) + 8), (chunkZ << 4) + 8);
            final StringBuilder text = new StringBuilder();
            contents.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(3)
                .forEach(entry -> text.append(text.isEmpty() ? "" : ", ").append(entry.getValue()).append(' ').append(entry.getKey()));
            out.add(new Hotspot(f.level.getWorld().getName(), at.getX(), at.getY(), at.getZ(), (long) f.cost[ENTITY], (long) f.cost[BLOCK_ENTITY],
                (long) f.cost[REDSTONE], (long) f.cost[CHUNK], text.toString(), RimeThrottle.factor(f.level, f.chunk)));
        }
        return out;
    }
}
