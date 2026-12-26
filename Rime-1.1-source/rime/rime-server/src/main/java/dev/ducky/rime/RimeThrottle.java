package dev.ducky.rime;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Slows down the most expensive chunks while the server cannot keep its tick rate. Mobs and lying items there get a full
 * tick only every 2nd, 4th or 8th time (otherwise the same light tick as mobs far from players), hoppers pause in between.
 * Nothing is removed. Redstone is left alone, contraptions depend on its timing.
 */
public final class RimeThrottle {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");
    public static volatile boolean ENABLED = true;
    public static volatile int START_MSPT = 45, MAX = 8;
    private static final int CHECK = 40, RELEASE = 200;

    /** True while any chunk is slowed down. */
    public static volatile boolean any;
    private static volatile IdentityHashMap<Level, Long2IntOpenHashMap> factors = new IdentityHashMap<>(); // replaced, never changed
    private static int lastChange;

    private RimeThrottle() {}

    static int factor(final Level level, final long chunk) {
        final Long2IntOpenHashMap chunks = factors.get(level);
        return chunks == null ? 1 : Math.max(1, chunks.get(chunk));
    }

    static int count() {
        int count = 0;
        for (final Long2IntOpenHashMap chunks : factors.values()) count += chunks.size();
        return count;
    }

    /** True if the entity gets only a light tick this time. */
    public static boolean skip(final Entity entity) {
        if (!(entity instanceof Mob) && !(entity instanceof ItemEntity)) return false;
        final int factor = factor(entity.level(), ChunkPos.pack(entity.getBlockX() >> 4, entity.getBlockZ() >> 4));
        if (factor == 1 || (MinecraftServer.currentTick + entity.getId() & factor - 1) == 0) return false;
        // whatever is falling, fighting, ridden, led or a boss runs normally
        if (!entity.onGround() || entity.isPassenger() || entity.isVehicle()) return false;
        if (entity instanceof Mob mob) {
            if (mob.hurtTime > 0 || mob.isDeadOrDying() || mob.isLeashed() || mob.getTarget() instanceof Player) return false;
            return !(mob instanceof net.minecraft.world.entity.boss.wither.WitherBoss) && !(mob instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon);
        }
        return true;
    }

    /** True if the block entity is a hopper that pauses this tick. */
    public static boolean skipHopper(final Level level, final BlockPos pos) {
        final int factor = factor(level, ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
        return factor != 1 && (MinecraftServer.currentTick & factor - 1) != 0 && level.getBlockState(pos).is(Blocks.HOPPER);
    }

    /** End of a tick, main thread. */
    static void tick() {
        final int now = MinecraftServer.currentTick;
        if (!ENABLED || !RimeHotspots.ENABLED) {
            if (any) publish(new IdentityHashMap<>());
            return;
        }
        if (now % CHECK != 0 || now < 600 || RimeHotspots.averagedTicks() < 60) return;
        final double average = RimeHotspots.averageTick();
        if (average >= START_MSPT) tighten(average, now);
        else if (any && now - lastChange >= RELEASE) release(average, now);
    }

    private static void tighten(final double average, final int now) {
        Level level = null;
        long chunk = 0L;
        double most = Math.max(2.0, average * 0.1) * 1_000_000.0; // smaller ones are not the reason
        for (final var world : RimeHotspots.CHUNKS.entrySet()) {
            for (final var entry : world.getValue().long2ObjectEntrySet()) {
                final double cost = entry.getValue()[RimeHotspots.ENTITY] + entry.getValue()[RimeHotspots.BLOCK_ENTITY];
                if (cost > most && factor(world.getKey(), entry.getLongKey()) < MAX) {
                    most = cost;
                    level = world.getKey();
                    chunk = entry.getLongKey();
                }
            }
        }
        if (level != null) set(level, chunk, factor(level, chunk) * 2, average, now);
    }

    /** Speeds up one chunk again if the tick will most likely stay short enough. */
    private static void release(final double average, final int now) {
        Level level = null;
        long chunk = 0L;
        double least = Double.MAX_VALUE;
        for (final var world : factors.entrySet()) {
            for (final var entry : world.getValue().long2IntEntrySet()) {
                final var measured = RimeHotspots.CHUNKS.get(world.getKey());
                final double[] cost = measured == null ? null : measured.get(entry.getLongKey());
                final double millis = cost == null ? 0.0 : (cost[RimeHotspots.ENTITY] + cost[RimeHotspots.BLOCK_ENTITY]) / 1_000_000.0;
                if (millis < least) {
                    least = millis;
                    level = world.getKey();
                    chunk = entry.getLongKey();
                }
            }
        }
        // half the slowdown costs at most twice the time
        if (level != null && average + least < START_MSPT * 0.85) set(level, chunk, factor(level, chunk) / 2, average, now);
    }

    private static void set(final Level level, final long chunk, final int factor, final double average, final int now) {
        final IdentityHashMap<Level, Long2IntOpenHashMap> next = new IdentityHashMap<>();
        for (final Map.Entry<Level, Long2IntOpenHashMap> entry : factors.entrySet()) next.put(entry.getKey(), new Long2IntOpenHashMap(entry.getValue()));
        final Long2IntOpenHashMap chunks = next.computeIfAbsent(level, key -> new Long2IntOpenHashMap());
        if (factor <= 1) chunks.remove(chunk);
        else chunks.put(chunk, factor);
        if (chunks.isEmpty()) next.remove(level);
        final int before = factor(level, chunk);
        publish(next);
        lastChange = now;
        RimeHotspots.restartAverage();
        final int x = (ChunkPos.getX(chunk) << 4) + 8, z = (ChunkPos.getZ(chunk) << 4) + 8;
        final String text = factor <= 1
            ? String.format(java.util.Locale.ROOT, "%s around x=%d z=%d runs at full speed again (%.1f ms per tick)", level.getWorld().getName(), x, z, average)
            : String.format(java.util.Locale.ROOT, "%s around x=%d z=%d %s 1/%d speed (%.1f ms per tick)", level.getWorld().getName(), x, z, factor > before ? "slowed down to" : "back up to", factor, average);
        LOGGER.info(text);
        for (final org.bukkit.entity.Player player : org.bukkit.Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("rime.admin")) player.sendMessage(net.kyori.adventure.text.Component.text("[Rime] " + text, net.kyori.adventure.text.format.NamedTextColor.GRAY));
        }
    }

    private static void publish(final IdentityHashMap<Level, Long2IntOpenHashMap> next) {
        factors = next;
        any = !next.isEmpty();
    }
}
