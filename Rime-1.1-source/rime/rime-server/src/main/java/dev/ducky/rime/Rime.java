package dev.ducky.rime;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * M2: dynamic regions, lock-step ticks.
 *
 * The world is cut into sections of 2^SECTION_SHIFT chunks per side. Every phase (entities, block entities)
 * collects the sections that hold work and joins sections closer than MERGE_RADIUS into one region.
 * Two different regions are therefore separated by at least MERGE_RADIUS empty sections, which is the
 * buffer that keeps them from touching each other within one tick.
 *
 * Regions are rebuilt every phase while all region threads are idle. Merging, splitting and handing an
 * entity from one region to the next therefore need no locks: they are just the next rebuild.
 * Players, and anything a region thread cannot do safely (far teleports, dimension changes), run on the
 * main thread after the parallel part.
 */
public final class Rime {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");

    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("rime.enabled"));
    /** Region threads. Default: cores - 2, between 2 and 12. */
    public static volatile int THREADS = Integer.getInteger("rime.threads", Math.max(2, Math.min(12, Runtime.getRuntime().availableProcessors() - 2)));
    /** Section size is 2^shift chunks per side. 3 = 8x8 chunks = 128 blocks. */
    public static volatile int SECTION_SHIFT = Integer.getInteger("rime.sectionShift", 3);
    /** Sections within this distance are merged. 1 = regions are at least one empty section apart. */
    public static volatile int MERGE_RADIUS = Math.max(1, Integer.getInteger("rime.mergeRadius", 1));
    /** A phase runs in parallel only if this much work lies outside the largest region. */
    public static volatile int MIN_PARALLEL = Integer.getInteger("rime.minParallel", 32);
    /** Log statistics every this many ticks. 0 = never. */
    public static volatile int STATS_INTERVAL = Integer.getInteger("rime.statsInterval", 6000);

    /**
     * One lock for everything that is not region-owned: plugin events, entity add/remove, navigation updates.
     * A single lock cannot be taken in the wrong order, so it cannot deadlock against itself.
     */
    public static final RimeLock GLOBAL = new RimeLock();

    /**
     * The world lock. Region threads hold it shared while they tick and give it up between work items
     * when someone is waiting. Holding it exclusively means every region thread is paused at such a point:
     * the holder may touch the whole world ("sync-only" plugins, writes outside the own region).
     */
    public static final ReentrantReadWriteLock WORLD = new ReentrantReadWriteLock();
    /** True while region threads are ticking. */
    public static volatile boolean parallelActive;
    /** Parked region threads that hold GLOBAL / the exclusive world lock while waiting for the main thread. */
    static final AtomicInteger INHERIT_GLOBAL = new AtomicInteger(), INHERIT_EXCLUSIVE = new AtomicInteger();
    private static volatile Thread servingThread;
    /** Plugin whose handler is running: per region thread, plus one slot for the main thread. */
    private static final ThreadLocal<PluginStack> PLUGIN = ThreadLocal.withInitial(PluginStack::new);

    private static final class PluginStack {
        Object[] plugins = new Object[16];
        int depth;
    }
    /** "plugin/kind" -> count of detected cross-region accesses. */
    public static final Map<String, AtomicLong> VIOLATIONS = new ConcurrentHashMap<>();
    public static final AtomicLong EXCLUSIVE_SECTIONS = new AtomicLong();

    // ---- split mode: one overloaded region ticked by several threads (M6 part 2)
    public static volatile boolean SPLIT = !"false".equalsIgnoreCase(System.getProperty("rime.split"));
    /** A region needs this many entities before split mode is considered. */
    public static volatile int SPLIT_MIN = Integer.getInteger("rime.splitMinEntities", 1000);
    /** Split mode starts when a world's entity tick took more than this share of the 50 ms tick. */
    public static volatile int SPLIT_BUDGET = Integer.getInteger("rime.splitBudgetPercent", 60);
    /** Entity types ticked in parallel. Everything else in a split region runs afterwards on one thread. */
    public static volatile java.util.Set<net.minecraft.world.entity.EntityType<?>> SPLIT_TYPES = java.util.Set.of(
        net.minecraft.world.entity.EntityTypes.CHICKEN, net.minecraft.world.entity.EntityTypes.COW, net.minecraft.world.entity.EntityTypes.PIG,
        net.minecraft.world.entity.EntityTypes.SHEEP, net.minecraft.world.entity.EntityTypes.MOOSHROOM, net.minecraft.world.entity.EntityTypes.RABBIT);
    /** How long split mode stays on once triggered, in ticks. Afterwards one serial tick measures again. */
    private static final int SPLIT_HOLD_TICKS = 200;
    public static final AtomicLong SPLIT_PHASES = new AtomicLong(), SPLIT_ENTITIES = new AtomicLong(), SPLIT_LANES = new AtomicLong(), SPLIT_ESCALATIONS = new AtomicLong();
    /** Per world: last entity phase in ns, tick until which split mode stays on. Main thread only. */
    private static final java.util.IdentityHashMap<Level, long[]> PHASE_STATE = new java.util.IdentityHashMap<>();
    /** Game event listeners are created lazily per chunk section and are not thread-safe. Split lanes post under this lock. */
    public static final RimeLock GAME_EVENTS = new RimeLock();
    /** Times a region thread had to wait for the global lock, and for how long. */
    public static final AtomicLong LOCK_WAITS = new AtomicLong(), LOCK_WAIT_NANOS = new AtomicLong();
    /** "world/phase" -> regions of the last tick. */
    public static final Map<String, List<dev.ducky.rime.api.RegionInfo>> LAST_REGIONS = new ConcurrentHashMap<>();

    private static RegionTickThread[] workers;
    private static final ConcurrentLinkedQueue<BlockableEventLoop<?>> BLOCKED = new ConcurrentLinkedQueue<>();
    /** Work a region thread must not do itself. Run by the main thread after the parallel part. */
    private static final ConcurrentLinkedQueue<Runnable> DEFERRED = new ConcurrentLinkedQueue<>();

    // statistics (read by the companion plugin later)
    public static final AtomicLong PARALLEL_PHASES = new AtomicLong();
    public static final AtomicLong SERIAL_PHASES = new AtomicLong();
    public static final AtomicLong PARALLEL_NANOS = new AtomicLong();
    public static final AtomicLong REGIONS_TOTAL = new AtomicLong();
    public static final AtomicLong WORK_PARALLEL = new AtomicLong();
    public static final AtomicLong WORK_LARGEST = new AtomicLong();
    public static final AtomicLong WORK_MAIN = new AtomicLong();
    public static final AtomicLong WORKER_BLOCKS = new AtomicLong();
    public static final AtomicLong DEFERRED_TASKS = new AtomicLong();
    public static volatile int lastRegions;
    private static long phases;

    static {
        RimeConfig.reload(); // config/rime.yml overrides the JVM properties above
    }

    private Rime() {}

    static boolean isMainServing() {
        return servingThread == Thread.currentThread();
    }

    public static boolean onRegionThread() {
        return Thread.currentThread() instanceof RegionTickThread;
    }

    private static void ensureWorkers() {
        final int have = workers == null ? 0 : workers.length;
        final int want = THREADS;
        if (have >= want) return;
        final RegionTickThread[] grown = new RegionTickThread[want];
        for (int i = 0; i < want; i++) {
            if (i < have) grown[i] = workers[i]; else (grown[i] = new RegionTickThread(i)).start();
        }
        workers = grown;
        LOGGER.info("Rime enabled: {} region threads, sections of {} chunks, merge radius {}", want, 1 << SECTION_SHIFT, MERGE_RADIUS);
    }

    public static long sectionKey(final int chunkX, final int chunkZ) {
        return ((long) (chunkX >> SECTION_SHIFT) << 32) | ((chunkZ >> SECTION_SHIFT) & 0xFFFFFFFFL);
    }

    /** True if the calling thread may write at this chunk: any non-region thread, or the region that owns it. */
    public static boolean owns(final Level level, final int chunkX, final int chunkZ) {
        if (!(Thread.currentThread() instanceof RegionTickThread thread)) return true;
        return thread.level == level && thread.sections != null && thread.sections.contains(sectionKey(chunkX, chunkZ));
    }

    /** Runs the task now, or after the parallel part if called from a region thread. */
    public static void defer(final Runnable task) {
        if (onRegionThread()) {
            DEFERRED_TASKS.incrementAndGet();
            DEFERRED.add(task);
        } else {
            task.run();
        }
    }

    /** Teleports that leave the region (or move a player) are handed to the main thread. */
    public static boolean deferTeleport(final Entity entity, final TeleportTransition transition) {
        if (!onRegionThread() || WORLD.isWriteLockedByCurrentThread()) return false;
        if (!(entity instanceof ServerPlayer) && transition.newLevel() == entity.level()
            && owns(entity.level(), ((int) Math.floor(transition.position().x)) >> 4, ((int) Math.floor(transition.position().z)) >> 4)) {
            return false;
        }
        DEFERRED_TASKS.incrementAndGet();
        DEFERRED.add(() -> {
            if (!entity.isRemoved()) entity.teleport(transition);
        });
        return true;
    }

    // ---------------------------------------------------------------- partitioning

    /** Groups the sections into regions. Returns section -> region index; regions[0] holds the count. */
    private static Long2IntOpenHashMap partition(final LongOpenHashSet sections, final int[] count) {
        final Long2IntOpenHashMap region = new Long2IntOpenHashMap(sections.size());
        region.defaultReturnValue(-1);
        final long[] stack = new long[sections.size()];
        int regions = 0;
        for (final long start : sections) {
            if (region.get(start) != -1) continue;
            final int id = regions++;
            int top = 0;
            stack[top++] = start;
            region.put(start, id);
            while (top > 0) { // flood fill over neighbouring sections
                final long key = stack[--top];
                final int sx = (int) (key >> 32), sz = (int) key;
                for (int dx = -MERGE_RADIUS; dx <= MERGE_RADIUS; dx++) {
                    for (int dz = -MERGE_RADIUS; dz <= MERGE_RADIUS; dz++) {
                        final long next = ((long) (sx + dx) << 32) | ((sz + dz) & 0xFFFFFFFFL);
                        if (sections.contains(next) && region.get(next) == -1) {
                            region.put(next, id);
                            stack[top++] = next;
                        }
                    }
                }
            }
        }
        count[0] = regions;
        return region;
    }

    static final class Region<T> {
        List<T> work = new ArrayList<>();
        LongOpenHashSet sections = new LongOpenHashSet();
        long nanos;
        boolean split;
        private LongOpenHashSet reach;

        LongOpenHashSet cachedReach() {
            if (this.reach == null) this.reach = this.reach();
            return this.reach;
        }

        /** Own sections plus the ring of MERGE_RADIUS around them. */
        LongOpenHashSet reach() {
            final LongOpenHashSet reach = new LongOpenHashSet(this.sections.size() * 4);
            for (final long key : this.sections) {
                final int sx = (int) (key >> 32), sz = (int) key;
                for (int dx = -MERGE_RADIUS; dx <= MERGE_RADIUS; dx++) {
                    for (int dz = -MERGE_RADIUS; dz <= MERGE_RADIUS; dz++) {
                        reach.add(((long) (sx + dx) << 32) | ((sz + dz) & 0xFFFFFFFFL));
                    }
                }
            }
            return reach;
        }
    }

    /** Builds regions from work items. Returns null if the phase is not worth running in parallel. */
    private static <T> List<Region<T>> buildRegions(final List<T> items, final long[] keys) {
        return buildRegions(items, keys, false);
    }

    /** keepAll: return the regions even if there is only one or the work is too small to parallelize. */
    static <T> List<Region<T>> buildRegions(final List<T> items, final long[] keys, final boolean keepAll) {
        final LongOpenHashSet sections = new LongOpenHashSet();
        for (int i = 0, len = items.size(); i < len; i++) sections.add(keys[i]);
        final int[] count = new int[1];
        final Long2IntOpenHashMap regionOf = partition(sections, count);
        lastRegions = count[0];
        if (count[0] < 2 && !keepAll) return null;
        final List<Region<T>> regions = new ArrayList<>(count[0]);
        for (int i = 0; i < count[0]; i++) regions.add(new Region<>());
        for (int i = 0, len = items.size(); i < len; i++) {
            final Region<T> region = regions.get(regionOf.get(keys[i]));
            region.work.add(items.get(i));
            region.sections.add(keys[i]);
        }
        regions.sort((a, b) -> b.work.size() - a.work.size()); // largest first
        if (!keepAll && items.size() - regions.get(0).work.size() < MIN_PARALLEL) return null;
        return regions;
    }

    // ---------------------------------------------------------------- execution

    /** Ticks all regions on the region threads. The main thread waits and serves blocked workers. */
    static <T> void runRegions(final Level level, final String phase, final List<Region<T>> regions, final Consumer<T> body) {
        ensureWorkers();
        final long start = System.nanoTime();
        final int threads = Math.min(THREADS, regions.size());
        final AtomicInteger next = new AtomicInteger();
        final AtomicInteger remaining = new AtomicInteger(threads);
        final Throwable[] error = new Throwable[1];
        parallelActive = true;
        servingThread = Thread.currentThread();
        for (int i = 0; i < threads; i++) {
            final RegionTickThread worker = workers[i];
            worker.submit(() -> {
                WORLD.readLock().lock();
                try {
                    for (int index; (index = next.getAndIncrement()) < regions.size(); ) {
                        final Region<T> region = regions.get(index);
                        worker.level = level;
                        worker.sections = region.sections;
                        worker.reach = region.cachedReach();
                        worker.splitLane = region.split;
                        final List<T> work = region.work;
                        final long regionStart = System.nanoTime();
                        for (int item = 0, len = work.size(); item < len; item++) {
                            final T entry = work.get(item);
                            worker.current = entry;
                            body.accept(entry);
                            // safepoint: the world is consistent between two work items
                            if (worker.escalated) {
                                worker.escalated = false;
                                exitExclusive();
                            }
                            if (WORLD.hasQueuedThreads()) {
                                WORLD.readLock().unlock();
                                WORLD.readLock().lock();
                            }
                        }
                        region.nanos = System.nanoTime() - regionStart;
                    }
                } catch (final Throwable t) {
                    error[0] = t;
                } finally {
                    worker.level = null;
                    worker.sections = null;
                    worker.reach = null;
                    worker.splitLane = false;
                    worker.current = null;
                    while (WORLD.isWriteLockedByCurrentThread()) WORLD.writeLock().unlock();
                    while (WORLD.getReadHoldCount() > 0) WORLD.readLock().unlock();
                    worker.escalated = false;
                    remaining.decrementAndGet();
                }
            });
        }
        long nextDump = RimeConfig.watchdogSeconds > 0 ? start + RimeConfig.watchdogSeconds * 1_000_000_000L : Long.MAX_VALUE;
        while (remaining.get() > 0) {
            // A worker waiting for a main-thread task (e.g. a synchronous chunk load) is served here.
            boolean ran = false;
            for (final BlockableEventLoop<?> loop : BLOCKED) {
                ran |= loop.rimePollTask();
            }
            if (!ran) LockSupport.parkNanos(20_000L);
            if (System.nanoTime() > nextDump) {
                nextDump = System.nanoTime() + RimeConfig.watchdogSeconds * 1_000_000_000L;
                dumpThreads((System.nanoTime() - start) / 1_000_000_000L);
            }
        }
        servingThread = null;
        parallelActive = false;
        final boolean helper = phase.charAt(0) == '~'; // M7 phases keep their own counters
        if (!helper) {
        PARALLEL_PHASES.incrementAndGet();
        PARALLEL_NANOS.addAndGet(System.nanoTime() - start);
        REGIONS_TOTAL.addAndGet(regions.size());
        WORK_LARGEST.addAndGet(regions.get(0).work.size());
        final String world = io.papermc.paper.util.MCUtil.getLevelName(level);
        final List<dev.ducky.rime.api.RegionInfo> infos = new ArrayList<>(regions.size());
        final int shift = SECTION_SHIFT + 4;
        for (final Region<T> region : regions) {
            long sumX = 0, sumZ = 0;
            for (final long key : region.sections) {
                sumX += (int) (key >> 32);
                sumZ += (int) key;
            }
            final int count = region.sections.size();
            infos.add(new dev.ducky.rime.api.RegionInfo(world, phase, count, region.work.size(), region.nanos,
                (int) (((sumX << shift) + ((long) count << (shift - 1))) / count), (int) (((sumZ << shift) + ((long) count << (shift - 1))) / count)));
        }
        if (!phase.endsWith("-split")) LAST_REGIONS.put(world + "/" + phase, infos);
        }
        if (error[0] != null) {
            throw new RuntimeException("Rime region thread failed", error[0]);
        }
        // sync phase: everything the regions handed over
        for (Runnable task; (task = DEFERRED.poll()) != null; ) {
            try {
                task.run();
            } catch (final Throwable t) {
                LOGGER.error("Deferred region task failed", t);
            }
        }
        if (!helper && STATS_INTERVAL > 0 && ++phases % (2L * STATS_INTERVAL) == 0) LOGGER.info(stats());
    }

    /** Watchdog: the parallel part of a tick is taking too long. */
    static void dumpThreads(final long seconds) {
        final StringBuilder out = new StringBuilder("Region threads have been running for " + seconds + "s. GLOBAL lock owner: ");
        final Thread owner = GLOBAL.owner();
        out.append(owner == null ? "none" : owner.getName()).append(", world lock: ")
            .append(WORLD.isWriteLocked() ? "exclusive" : WORLD.getReadLockCount() + " shared").append('\n');
        if (workers == null) return;
        for (final RegionTickThread worker : workers) {
            final StackTraceElement[] stack = worker.getStackTrace();
            if (stack.length == 0 || worker.sections == null) continue;
            out.append(worker.getName()).append(" [").append(worker.getState()).append("]\n");
            for (final StackTraceElement element : stack) out.append("    at ").append(element).append('\n');
        }
        LOGGER.error(out.toString());
    }

    // ---------------------------------------------------------------- locks and plugins

    /** Pauses all other region threads. Returns false if nothing was locked (already exclusive, or inherited). */
    public static boolean enterExclusive() {
        if (WORLD.isWriteLockedByCurrentThread()) {
            WORLD.writeLock().lock();
            return true;
        }
        EXCLUSIVE_SECTIONS.incrementAndGet();
        if (Thread.currentThread() instanceof RegionTickThread thread && thread.sections != null) {
            WORLD.readLock().unlock();
            WORLD.writeLock().lock();
            return true;
        }
        final long start = System.nanoTime();
        long nextDump = start + 10_000_000_000L;
        for (;;) { // main thread: a parked region thread may hold the world for us
            try {
                if (WORLD.writeLock().tryLock(100, java.util.concurrent.TimeUnit.MICROSECONDS)) return true;
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            if (isMainServing() && INHERIT_EXCLUSIVE.get() > 0) return false;
            if (System.nanoTime() > nextDump) {
                nextDump = System.nanoTime() + 10_000_000_000L;
                dumpThreads((System.nanoTime() - start) / 1_000_000_000L);
            }
        }
    }

    public static void exitExclusive() {
        if (WORLD.getWriteHoldCount() == 1 && Thread.currentThread() instanceof RegionTickThread thread && thread.sections != null) {
            WORLD.readLock().lock(); // downgrade
        }
        WORLD.writeLock().unlock();
    }

    public static Object currentPlugin() {
        final PluginStack stack = PLUGIN.get();
        return stack.depth == 0 ? null : stack.plugins[stack.depth - 1];
    }

    /**
     * Called around every synchronous listener call. Returns a token for exitPlugin:
     * -1 = nothing to undo, otherwise bit 0 = GLOBAL locked, bit 1 = exclusive entered.
     */
    public static int enterPlugin(final org.bukkit.plugin.Plugin plugin) {
        if (!parallelActive) return -1; // only the main thread is running
        final PluginStack stack = PLUGIN.get();
        if (stack.depth == stack.plugins.length) stack.plugins = java.util.Arrays.copyOf(stack.plugins, stack.depth * 2);
        stack.plugins[stack.depth++] = plugin;
        switch (RimeConfig.mode(plugin.getName())) {
            case RimeConfig.NATIVE:
                if (inSplitLane()) { // "thread-safe" plugins still assume one thread per area
                    GLOBAL.lock();
                    return 1;
                }
                return 0;
            case RimeConfig.SYNC_ONLY:
                return enterExclusive() ? 2 : 0;
            default:
                GLOBAL.lock();
                return 1;
        }
    }

    public static void exitPlugin(final int token) {
        if (token == -1) return;
        if ((token & 1) != 0) GLOBAL.unlock();
        if ((token & 2) != 0) exitExclusive();
        final PluginStack stack = PLUGIN.get();
        stack.plugins[--stack.depth] = null;
    }

    private static void violation(final String kind, final Level level, final int chunkX, final int chunkZ) {
        final Object plugin = currentPlugin();
        final String name = plugin instanceof org.bukkit.plugin.Plugin p ? p.getName() : "server";
        final AtomicLong count = VIOLATIONS.computeIfAbsent(name + "/" + kind, key -> new AtomicLong());
        if (count.incrementAndGet() == 1) { // full report once per plugin and kind
            LOGGER.warn("Cross-region {} by {} at chunk {},{} from {} (reported once; totals are in the statistics line)",
                kind, name, chunkX, chunkZ, Thread.currentThread().getName(), new Throwable("Rime violation trace"));
        }
    }

    /**
     * Called before a block write or entity spawn. A region thread writing outside its reach first pauses
     * all other regions; the pause lasts until its current work item ends.
     */
    public static void ensureWritable(final Level level, final int chunkX, final int chunkZ) {
        if (!(Thread.currentThread() instanceof RegionTickThread thread) || thread.sections == null) return;
        if (thread.level == level && thread.reach.contains(sectionKey(chunkX, chunkZ))) return;
        if (WORLD.isWriteLockedByCurrentThread()) return;
        violation("write", level, chunkX, chunkZ);
        enterExclusive();
        thread.escalated = true;
    }

    public static boolean inSplitLane() {
        return Thread.currentThread() instanceof RegionTickThread thread && thread.splitLane && thread.sections != null;
    }

    /**
     * In a split lane: pause the other lanes of the region until the current entity's tick ends, so the caller may
     * change shared state. Returns true if the caller is in a split lane (and now exclusive), false otherwise.
     */
    public static boolean splitExclusive() {
        if (!(Thread.currentThread() instanceof RegionTickThread thread) || !thread.splitLane || thread.sections == null) return false;
        if (!WORLD.isWriteLockedByCurrentThread()) {
            SPLIT_ESCALATIONS.incrementAndGet();
            enterExclusive();
            thread.escalated = true;
        }
        return true;
    }

    /** On a region thread: pause all others until the current work item ends (for world-wide switches like tree capturing). */
    public static void pauseOthers() {
        if (!(Thread.currentThread() instanceof RegionTickThread thread) || thread.sections == null || WORLD.isWriteLockedByCurrentThread()) return;
        enterExclusive();
        thread.escalated = true;
    }

    /** splitExclusive, unless the entity is the one this lane is ticking (changing yourself is safe). */
    public static void splitExclusiveFor(final Object entity) {
        if (Thread.currentThread() instanceof RegionTickThread thread && thread.splitLane && thread.current != entity) splitExclusive();
    }

    /** Before a block write: split lanes always pause the others, other region threads only when leaving their region. */
    public static void ensureBlockWritable(final Level level, final int chunkX, final int chunkZ) {
        if (splitExclusive()) return;
        ensureWritable(level, chunkX, chunkZ);
    }

    /** Called when a plugin reads a block through the Bukkit API. */
    public static void checkRead(final Level level, final int chunkX, final int chunkZ) {
        if (!RimeConfig.warnForeignReads) return;
        if (!(Thread.currentThread() instanceof RegionTickThread thread) || thread.sections == null) return;
        if (thread.level == level && thread.reach.contains(sectionKey(chunkX, chunkZ))) return;
        if (WORLD.isWriteLockedByCurrentThread()) return;
        violation("read", level, chunkX, chunkZ);
    }

    /** Called by managedBlock on a region thread: wait while the main thread runs the loop's tasks. */
    public static void awaitOnMain(final BlockableEventLoop<?> loop, final BooleanSupplier condition) {
        WORKER_BLOCKS.incrementAndGet();
        final boolean region = Thread.currentThread() instanceof RegionTickThread thread && thread.sections != null;
        final boolean exclusive = WORLD.isWriteLockedByCurrentThread();
        final boolean global = GLOBAL.isHeldByCurrentThread();
        // While parked, this thread's locks count as the main thread's, or the task it waits for could never run.
        if (exclusive) INHERIT_EXCLUSIVE.incrementAndGet();
        if (global) INHERIT_GLOBAL.incrementAndGet();
        if (region && !exclusive) WORLD.readLock().unlock();
        BLOCKED.add(loop);
        try {
            while (!condition.getAsBoolean()) {
                LockSupport.parkNanos(20_000L);
            }
        } finally {
            BLOCKED.remove(loop);
            if (region && !exclusive) WORLD.readLock().lock();
            if (global) INHERIT_GLOBAL.decrementAndGet();
            if (exclusive) INHERIT_EXCLUSIVE.decrementAndGet();
        }
    }

    public static void tickEntities(final List<Entity> entities, final Consumer<Entity> ticker) {
        final Consumer<Entity> tick = !RimeHotspots.on ? ticker : entity -> {
            final Level world = entity.level();
            final int chunkX = entity.getBlockX() >> 4, chunkZ = entity.getBlockZ() >> 4;
            final long time = System.nanoTime();
            ticker.accept(entity);
            RimeHotspots.add(world, chunkX, chunkZ, RimeHotspots.ENTITY, time);
        };
        final Level level = entities.isEmpty() ? null : entities.get(0).level();
        final long[] state = level == null ? null : PHASE_STATE.computeIfAbsent(level, key -> new long[2]);
        final int now = net.minecraft.server.MinecraftServer.getServer().getTickCount();
        final boolean split = SPLIT && state != null && entities.size() >= SPLIT_MIN
            && (now < state[1] || state[0] >= SPLIT_BUDGET * 500_000L); // percent of 50 ms
        final long start = System.nanoTime();
        try {
            if (split) {
                if (now >= state[1]) state[1] = now + SPLIT_HOLD_TICKS;
                tickEntitiesSplit(level, entities, tick);
            } else {
                tickEntitiesRegions(entities, tick);
            }
        } finally {
            if (state != null) state[0] = System.nanoTime() - start;
        }
    }

    private static boolean splitEligible(final Entity entity, final java.util.Set<net.minecraft.world.entity.EntityType<?>> types) {
        return entity instanceof net.minecraft.world.entity.Mob && types.contains(entity.getType())
            && !entity.isPassenger() && !entity.isVehicle() && !entity.isRemoved();
    }

    /**
     * Split mode: regions with many entities tick their eligible mobs in parallel slices first ("lanes"). Afterwards
     * everything else runs as usual: other regions in parallel, the rest of the split region on one thread.
     */
    private static void tickEntitiesSplit(final Level level, final List<Entity> entities, final Consumer<Entity> tick) {
        final List<Entity> regional = new ArrayList<>(entities.size()), main = new ArrayList<>();
        for (final Entity entity : entities) {
            (entity instanceof ServerPlayer ? main : regional).add(entity);
        }
        final long[] keys = new long[regional.size()];
        for (int i = 0; i < keys.length; i++) {
            final Entity entity = regional.get(i);
            keys[i] = sectionKey(entity.getBlockX() >> 4, entity.getBlockZ() >> 4);
        }
        final List<Region<Entity>> regions = regional.isEmpty() ? new ArrayList<>() : buildRegions(regional, keys, true);
        final java.util.Set<net.minecraft.world.entity.EntityType<?>> types = SPLIT_TYPES;
        final List<Region<Entity>> lanes = new ArrayList<>();
        for (final Region<Entity> region : regions) {
            if (region.work.size() < SPLIT_MIN) continue;
            final List<Entity> eligible = new ArrayList<>(region.work.size()), rest = new ArrayList<>();
            for (final Entity entity : region.work) (splitEligible(entity, types) ? eligible : rest).add(entity);
            if (eligible.size() < SPLIT_MIN / 2) continue;
            final int count = Math.max(2, Math.min(THREADS * 4, eligible.size() / 256));
            final LongOpenHashSet reach = region.cachedReach();
            final List<Region<Entity>> made = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final Region<Entity> lane = new Region<>();
                lane.work = new ArrayList<>(eligible.size() / count + 1);
                lane.sections = region.sections;
                lane.reach = reach;
                lane.split = true;
                made.add(lane);
            }
            // round robin: expensive mobs (in love, pathing) tend to sit next to each other in the list
            for (int i = 0, len = eligible.size(); i < len; i++) made.get(i % count).work.add(eligible.get(i));
            lanes.addAll(made);
            region.work = rest;
            SPLIT_ENTITIES.addAndGet(eligible.size());
        }
        if (!lanes.isEmpty()) {
            SPLIT_PHASES.incrementAndGet();
            SPLIT_LANES.addAndGet(lanes.size());
            runRegions(level, "entities-split", lanes, tick);
        }
        regions.removeIf(region -> region.work.isEmpty());
        regions.sort((a, b) -> b.work.size() - a.work.size());
        int remaining = 0;
        for (final Region<Entity> region : regions) remaining += region.work.size();
        if (regions.size() >= 2 && remaining - regions.get(0).work.size() >= MIN_PARALLEL) {
            runRegions(level, "entities", regions, tick);
            WORK_PARALLEL.addAndGet(remaining);
        } else {
            SERIAL_PHASES.incrementAndGet();
            for (final Region<Entity> region : regions) region.work.forEach(tick);
        }
        main.forEach(tick);
        WORK_MAIN.addAndGet(main.size());
    }

    private static void tickEntitiesRegions(final List<Entity> entities, final Consumer<Entity> tick) {
        final List<Entity> regional = new ArrayList<>(entities.size()), main = new ArrayList<>();
        for (final Entity entity : entities) {
            (entity instanceof ServerPlayer ? main : regional).add(entity);
        }
        final long[] keys = new long[regional.size()];
        for (int i = 0; i < keys.length; i++) {
            final Entity entity = regional.get(i);
            keys[i] = sectionKey(entity.getBlockX() >> 4, entity.getBlockZ() >> 4);
        }
        final List<Region<Entity>> regions = regional.isEmpty() ? null : buildRegions(regional, keys);
        if (regions == null) {
            SERIAL_PHASES.incrementAndGet();
            if (!entities.isEmpty()) LAST_REGIONS.remove(io.papermc.paper.util.MCUtil.getLevelName(entities.get(0).level()) + "/entities");
            entities.forEach(tick);
            return;
        }
        runRegions(regional.get(0).level(), "entities", regions, tick);
        main.forEach(tick);
        WORK_PARALLEL.addAndGet(regional.size());
        WORK_MAIN.addAndGet(main.size());
    }

    /** Returns false if the caller should tick serially itself. */
    public static boolean tickBlockEntities(final Level level, final List<TickingBlockEntity> tickers, final ReferenceOpenHashSet<TickingBlockEntity> toRemove) {
        if (!ENABLED || onRegionThread()) return false;
        final List<TickingBlockEntity> regional = new ArrayList<>(tickers.size()), main = new ArrayList<>();
        for (int i = 0, len = tickers.size(); i < len; i++) {
            final TickingBlockEntity ticker = tickers.get(i);
            (ticker.getPos() == null ? main : regional).add(ticker);
        }
        final long[] keys = new long[regional.size()];
        for (int i = 0; i < keys.length; i++) {
            final BlockPos pos = regional.get(i).getPos();
            keys[i] = sectionKey(pos.getX() >> 4, pos.getZ() >> 4);
        }
        final List<Region<TickingBlockEntity>> regions = regional.isEmpty() ? null : buildRegions(regional, keys);
        if (regions == null) {
            SERIAL_PHASES.incrementAndGet();
            LAST_REGIONS.remove(io.papermc.paper.util.MCUtil.getLevelName(level) + "/block-entities");
            return false;
        }
        final ConcurrentLinkedQueue<TickingBlockEntity> removed = new ConcurrentLinkedQueue<>();
        runRegions(level, "block-entities", regions, ticker -> tickBlockEntity(level, ticker, removed));
        for (final TickingBlockEntity ticker : main) tickBlockEntity(level, ticker, removed);
        toRemove.addAll(removed);
        WORK_PARALLEL.addAndGet(regional.size());
        WORK_MAIN.addAndGet(main.size());
        return true;
    }

    private static void tickBlockEntity(final Level level, final TickingBlockEntity ticker, final ConcurrentLinkedQueue<TickingBlockEntity> removed) {
        if (ticker.isRemoved()) {
            removed.add(ticker);
        } else if (level.shouldTickBlocksAt(ticker.getPos())) {
            tickOne(level, ticker);
        }
    }

    public static void tickOne(final Level level, final TickingBlockEntity ticker) {
        final BlockPos pos = ticker.getPos();
        if (RimeThrottle.any && RimeThrottle.skipHopper(level, pos)) return;
        final long time = RimeHotspots.on ? System.nanoTime() : 0L;
        ticker.tick();
        if (time != 0L) RimeHotspots.add(level, pos.getX() >> 4, pos.getZ() >> 4, RimeHotspots.BLOCK_ENTITY, time);
    }

    /** Neighbor updates keep a stack, so every region thread needs its own updater. */
    public static CollectingNeighborUpdater neighborUpdater(final Level level, final CollectingNeighborUpdater main) {
        if (Thread.currentThread() instanceof RegionTickThread thread) {
            Object updater = thread.local.get(main);
            if (updater == null) {
                thread.local.put(main, updater = new CollectingNeighborUpdater(level, level.rimeMaxChainedNeighborUpdates));
            }
            return (CollectingNeighborUpdater) updater;
        }
        return main;
    }

    /** Entity regions of the last tick, all worlds. A world ticked on the main thread counts as one. */
    public static int regionsNow() {
        int regions = 0;
        for (final Map.Entry<String, List<dev.ducky.rime.api.RegionInfo>> entry : LAST_REGIONS.entrySet()) {
            if (entry.getKey().endsWith("/entities")) regions += entry.getValue().size();
        }
        return Math.max(1, regions);
    }

    public static String stats() {
        final long parallel = PARALLEL_PHASES.get();
        final long div = Math.max(1, parallel);
        return "regions now=" + regionsNow() + ", phases parallel/serial=" + parallel + "/" + SERIAL_PHASES.get()
            + ", avg regions=" + String.format("%.1f", REGIONS_TOTAL.get() / (double) div)
            + ", avg parallel phase=" + PARALLEL_NANOS.get() / div / 1000 + "us"
            + ", work regions/largest region/main=" + WORK_PARALLEL.get() + "/" + WORK_LARGEST.get() + "/" + WORK_MAIN.get()
            + ", worker blocks=" + WORKER_BLOCKS.get() + ", deferred=" + DEFERRED_TASKS.get()
            + ", exclusive sections=" + EXCLUSIVE_SECTIONS.get()
            + ", split phases/entities/pauses=" + SPLIT_PHASES.get() + "/" + SPLIT_ENTITIES.get() + "/" + SPLIT_ESCALATIONS.get()
            + ", violations=" + VIOLATIONS;
    }
}
