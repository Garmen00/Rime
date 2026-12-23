package dev.ducky.rime;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerEntity;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.RandomSupport;

/** M7: spawn search, entity tracking and chunk ticks on the region threads. */
public final class RimeTicks {
    public static volatile boolean SPAWNING = !"false".equalsIgnoreCase(System.getProperty("rime.parallelSpawning"));
    public static volatile boolean TRACKING = !"false".equalsIgnoreCase(System.getProperty("rime.parallelTracking"));
    public static volatile boolean CHUNKS = !"false".equalsIgnoreCase(System.getProperty("rime.parallelChunkTicks"));
    private static final int SPAWN_BATCH = 16, SPAWN_MIN = 64, TRACK_BATCH = 128, TRACK_MIN = 256;

    public static final AtomicLong SPAWN_SEARCHES = new AtomicLong(), SPAWN_HITS = new AtomicLong();
    public static final AtomicLong TRACKED = new AtomicLong(), TRACKED_MAIN = new AtomicLong();
    public static final AtomicLong CHUNKS_TICKED = new AtomicLong();
    /** Tests only: always parallel, even where one thread is faster. */
    private static final boolean FORCE = Boolean.getBoolean("rime.forceParallel");

    /** One phase. Per world it measures both ways every PROBE_INTERVAL ticks and uses the faster one in between. */
    public static final class Phase {
        private static final int PROBE_INTERVAL = 200, PROBES = 3;

        private static final class State {
            double serial = -1.0, parallel = -1.0;
            int tick;
        }

        public final AtomicLong nanos = new AtomicLong(), ticks = new AtomicLong(), parallelTicks = new AtomicLong();
        private final IdentityHashMap<ServerLevel, State> states = new IdentityHashMap<>(); // main thread only
        private boolean ran;

        boolean wantsParallel(final ServerLevel level) {
            if (FORCE) return true;
            final State state = this.states.computeIfAbsent(level, key -> new State());
            final int step = state.tick++ % PROBE_INTERVAL;
            if (step < PROBES) return false;
            if (step < 2 * PROBES) return true;
            return state.parallel >= 0.0 && state.parallel < state.serial * 0.95;
        }

        /** Called when the phase is over, serial or not. */
        public void done(final ServerLevel level, final long start) {
            final long time = System.nanoTime() - start;
            this.nanos.addAndGet(time);
            this.ticks.incrementAndGet();
            if (this.ran) this.parallelTicks.incrementAndGet();
            final State state = this.states.get(level);
            if (state != null) {
                if (this.ran) state.parallel = state.parallel < 0.0 ? time : state.parallel * 0.7 + time * 0.3;
                else state.serial = state.serial < 0.0 ? time : state.serial * 0.7 + time * 0.3;
            }
            this.ran = false;
        }
    }

    public static final Phase SPAWN = new Phase(), TRACK = new Phase(), CHUNK = new Phase();

    private RimeTicks() {}

    /** Runs body(start) for 0, batch, 2*batch, ... on the region threads. The body must not write to the world. */
    private static void batches(final ServerLevel level, final String phase, final int size, final int batch, final IntConsumer body) {
        final List<Rime.Region<Integer>> lanes = new ArrayList<>(size / batch + 1);
        for (int start = 0; start < size; start += batch) {
            final Rime.Region<Integer> lane = new Rime.Region<>();
            lane.work.add(start);
            lanes.add(lane);
        }
        Rime.runRegions(level, phase, lanes, body::accept);
    }

    // ---------------------------------------------------------------- spawning

    /**
     * Dry-runs every spawn attempt of this tick with its own seed. Returns the seeds of the attempts that have to be
     * replayed on the main thread (index: chunk * categories + category), 0 for those that would spawn nothing.
     */
    public static long[] searchSpawns(final ServerLevel level, final List<LevelChunk> chunks, final List<MobCategory> categories, final NaturalSpawner.SpawnState state) {
        if (!Rime.ENABLED || !SPAWNING || categories.isEmpty() || chunks.size() < SPAWN_MIN) return null;
        // a plugin that wants to see every attempt leaves nothing to skip
        if (!FORCE && com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent.getHandlerList().getRegisteredListeners().length != 0) return null;
        if (!SPAWN.wantsParallel(level)) return null;
        SPAWN.ran = true;
        final int count = categories.size(), size = chunks.size();
        final long[] seeds = new long[size * count];
        final long base = level.getRandom().nextLong();
        batches(level, "~spawn", size, SPAWN_BATCH, start -> {
            final RegionTickThread thread = (RegionTickThread) Thread.currentThread();
            int searched = 0, hits = 0;
            try {
                for (int i = start, end = Math.min(size, start + SPAWN_BATCH); i < end; i++) {
                    final LevelChunk chunk = chunks.get(i);
                    if (!level.getWorldBorder().isWithinBounds(chunk.getPos())) continue;
                    for (int c = 0; c < count; c++) {
                        if (NaturalSpawner.rimeMaxSpawns(level, chunk, state, categories.get(c)) <= 0) continue;
                        final int index = i * count + c;
                        long seed = RandomSupport.mixStafford13(base + index);
                        if (seed == 0L) seed = 1L;
                        thread.replay = RimeRandom.seeded(seed);
                        searched++;
                        if (NaturalSpawner.rimeWouldSpawn(categories.get(c), level, chunk)) {
                            seeds[index] = seed;
                            hits++;
                        }
                    }
                }
            } finally {
                thread.replay = null;
            }
            SPAWN_SEARCHES.addAndGet(searched);
            SPAWN_HITS.addAndGet(hits);
        });
        return seeds;
    }

    // ---------------------------------------------------------------- tracking

    /** Returns false if the caller should track serially itself. */
    public static boolean track(final ServerLevel level, final Entity[] entities, final int size) {
        if (!Rime.ENABLED || !TRACKING || size < TRACK_MIN || level.players().isEmpty() || !TRACK.wantsParallel(level)) return false;
        TRACK.ran = true;
        final boolean[] onMain = new boolean[size];
        batches(level, "~track", size, TRACK_BATCH, start -> {
            final RegionTickThread thread = (RegionTickThread) Thread.currentThread();
            final Map<ServerPlayerConnection, List<Packet<?>>> packets = thread.packets = new IdentityHashMap<>();
            try {
                for (int i = start, end = Math.min(size, start + TRACK_BATCH); i < end; i++) {
                    if (!trackUnchanged(entities[i])) onMain[i] = true;
                }
            } finally {
                thread.packets = null;
            }
            for (final Map.Entry<ServerPlayerConnection, List<Packet<?>>> entry : packets.entrySet()) {
                synchronized (entry.getKey()) {
                    for (final Packet<?> packet : entry.getValue()) entry.getKey().send(packet);
                }
            }
        });
        int main = 0;
        for (int i = 0; i < size; i++) {
            if (!onMain[i]) continue;
            main++;
            trackSerial(entities[i]);
        }
        TRACKED.addAndGet(size - main);
        TRACKED_MAIN.addAndGet(main);
        return true;
    }

    /** Sends an entity's changes if the set of players seeing it stays the same. False: the main thread must do it. */
    private static boolean trackUnchanged(final Entity entity) {
        final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
        if (tracker == null) return true;
        if (entity instanceof ServerPlayer || entity instanceof ItemFrame) return false; // events, map data
        final NearbyPlayers.TrackedChunk nearby = ((ChunkSystemEntity) entity).moonrise$getChunkData().nearbyPlayers;
        if (!tracker.rimeUnchanged(nearby)) return false;
        send(entity, tracker);
        return true;
    }

    private static void trackSerial(final Entity entity) {
        final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
        if (tracker == null) return;
        tracker.moonrise$tick(((ChunkSystemEntity) entity).moonrise$getChunkData().nearbyPlayers);
        send(entity, tracker);
    }

    private static void send(final Entity entity, final ChunkMap.TrackedEntity tracker) {
        if (tracker.moonrise$hasPlayers() || ((ChunkSystemEntity) entity).moonrise$getChunkStatus().isOrAfter(FullChunkStatus.ENTITY_TICKING)) {
            tracker.serverEntity.sendChanges();
        }
    }

    /** Tracking threads collect packets per player and send them in one go. Returns false: send it yourself. */
    public static boolean buffer(final ServerPlayerConnection connection, final Packet<?> packet) {
        if (!(Thread.currentThread() instanceof RegionTickThread thread) || thread.packets == null) return false;
        thread.packets.computeIfAbsent(connection, key -> new ArrayList<>()).add(packet);
        return true;
    }

    // ---------------------------------------------------------------- chunk ticks

    public static void tickChunk(final ServerLevel level, final LevelChunk chunk, final int speed) {
        final long time = RimeHotspots.on ? System.nanoTime() : 0L;
        level.tickChunk(chunk, speed);
        if (time != 0L) RimeHotspots.add(level, chunk.getPos().x(), chunk.getPos().z(), RimeHotspots.CHUNK, time);
    }

    /** Returns false if the caller should tick serially itself. */
    public static boolean tickChunks(final ServerLevel level, final LevelChunk[] raw, final int size, final int speed) {
        if (!Rime.ENABLED || !CHUNKS || size == 0) return false;
        final List<LevelChunk> chunks = Arrays.asList(Arrays.copyOf(raw, size));
        final long[] keys = new long[size];
        for (int i = 0; i < size; i++) keys[i] = Rime.sectionKey(raw[i].getPos().x(), raw[i].getPos().z());
        final List<Rime.Region<LevelChunk>> regions = Rime.buildRegions(chunks, keys, false);
        if (regions == null || !CHUNK.wantsParallel(level)) return false;
        CHUNK.ran = true;
        Rime.runRegions(level, "~chunks", regions, chunk -> tickChunk(level, chunk, speed));
        CHUNKS_TICKED.addAndGet(size);
        return true;
    }
}
