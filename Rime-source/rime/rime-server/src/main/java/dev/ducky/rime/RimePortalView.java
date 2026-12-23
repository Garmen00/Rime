package dev.ducky.rime;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LightBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;

/**
 * See-through nether portals without a client mod: every player gets fake blocks behind the portal, copied from the
 * other side, but only inside the cone he sees through the opening, and the other sky behind them. The world itself is
 * never changed. The blocks are worked out on separate threads that only read; the main thread sends them.
 */
public final class RimePortalView {
    public static volatile boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("rime.portalView"));
    public static volatile boolean LIGHT = true, DETAILED = false;
    public static volatile int DEPTH = 32, RANGE = 24;
    private static final int DETAILED_DEPTH = 96, BEDROCK_DEPTH = 20, REFRESH = 20;
    private static final double MIN_DISTANCE = 0.55;
    public static final AtomicLong BLOCKS = new AtomicLong(), NANOS = new AtomicLong(), UPDATES = new AtomicLong(), WORK = new AtomicLong(), JOBS = new AtomicLong();
    public static volatile int viewers;

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(2, task -> {
        final Thread thread = new Thread(task, "Rime Portal View");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });

    private RimePortalView() {}

    /** How deep the view goes at most. */
    public static int depth() {
        return DETAILED ? Math.max(DEPTH, DETAILED_DEPTH) : DEPTH;
    }

    /** The client covers everything in its own dimension's fog (Nether: all red at 96 blocks), so stop where two thirds are left. */
    private static int fogged(final ServerLevel level, final double distance) {
        final var attributes = level.environmentAttributes();
        final double start = attributes.getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.FOG_START_DISTANCE);
        final double end = attributes.getDimensionValue(net.minecraft.world.attribute.EnvironmentAttributes.FOG_END_DISTANCE);
        return Math.max(8, (int) Math.min(depth(), start + (end - start) * 0.35 - distance));
    }

    /** Chunks to keep loaded around the exit. */
    static int chunkRadius() {
        return Math.min(9, (depth() >> 4) + 2);
    }

    /** For tests: how deep the picture this player has goes, 0 = none. */
    public static int shownDepth(final ServerPlayer player) {
        return player.rimeView == null || !player.rimeView.open ? 0 : player.rimeView.depth;
    }

    /** A portal and its exit. Local coordinates: u along the portal, v up, d away from the viewer (1 = first block behind). */
    static final class Frame {
        final ServerLevel level, target;
        final BlockPos min, exitMin;
        final Direction.Axis axis;
        final int width, height, exitWidth;
        final boolean rotated;

        Frame(final ServerLevel level, final ServerLevel target, final BlockUtil.FoundRectangle portal, final Direction.Axis axis,
              final BlockUtil.FoundRectangle exit, final Direction.Axis exitAxis) {
            this.level = level;
            this.target = target;
            this.min = portal.minCorner.immutable();
            this.axis = axis;
            this.width = portal.axis1Size;
            this.height = portal.axis2Size;
            this.exitMin = exit.minCorner.immutable();
            this.exitWidth = exit.axis1Size;
            this.rotated = axis != exitAxis;
        }

        void source(final BlockPos.MutableBlockPos out, final int side, final int d, final int u, final int v) {
            if (this.axis == Direction.Axis.X) out.set(this.min.getX() + u, this.min.getY() + v, this.min.getZ() + side * d);
            else out.set(this.min.getX() + side * d, this.min.getY() + v, this.min.getZ() + u);
        }

        /** The matching block on the other side; turned like vanilla turns the player (90 degrees clockwise if the axes differ). */
        void exit(final BlockPos.MutableBlockPos out, final int side, final int d, final int u, final int v) {
            final int along = u + Math.floorDiv(this.exitWidth - this.width, 2);
            final int dx = this.axis == Direction.Axis.X ? along : side * d;
            final int dz = this.axis == Direction.Axis.X ? side * d : along;
            if (!this.rotated) out.set(this.exitMin.getX() + dx, this.exitMin.getY() + v, this.exitMin.getZ() + dz);
            else if (this.axis == Direction.Axis.X) out.set(this.exitMin.getX() - dz, this.exitMin.getY() + v, this.exitMin.getZ() + dx);
            else out.set(this.exitMin.getX() + this.exitWidth - 1 - dz, this.exitMin.getY() + v, this.exitMin.getZ() + dx);
        }

        boolean valid() {
            return this.level.getBlockState(this.min).is(Blocks.NETHER_PORTAL)
                && this.target.getChunkSource().getChunkNow(this.exitMin.getX() >> 4, this.exitMin.getZ() >> 4) != null
                && this.target.getBlockState(this.exitMin).is(Blocks.NETHER_PORTAL);
        }
    }

    static Frame frame(final ServerLevel level, final ServerLevel target, final BlockUtil.FoundRectangle portal, final Direction.Axis axis, final BlockPos exit) {
        final BlockState state = target.getBlockState(exit);
        if (!state.is(Blocks.NETHER_PORTAL)) return null;
        final Direction.Axis exitAxis = state.getValue(BlockStateProperties.HORIZONTAL_AXIS);
        final BlockUtil.FoundRectangle area = BlockUtil.getLargestRectangleAround(exit, exitAxis, 21, Direction.Axis.Y, 21, pos -> target.getBlockState(pos) == state);
        return new Frame(level, target, portal, axis, area, exitAxis);
    }

    /** What one player is shown. Main thread only, except that a running job reads sent; it is not written while one runs. */
    public static final class View {
        Frame frame;
        Long2ObjectOpenHashMap<BlockState> sent = new Long2ObjectOpenHashMap<>();
        final LongArrayList overwritten = new LongArrayList(); // the client got the real block here
        final List<Long> resent = new ArrayList<>(); // or the whole chunk
        Job job;
        boolean dirty = true;
        Vec3 eye; // of the last job
        int started;
        RimePortalSky sky;
        boolean bedrock; // no panels there: the picture ends with a wall of blocks
        // the cone of the picture the player has
        boolean open;
        int side, depth;
        double eu, ev, en;
    }

    // ---------------------------------------------------------------- per tick

    /** Start of a tick: collect what is finished, start new work. */
    static void tick(final MinecraftServer server) {
        final long start = System.nanoTime();
        int count = 0;
        final List<Change> changed = CHANGED.isEmpty() ? List.of() : due();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            final View view = player.rimeView;
            if (view == null) continue;
            count++;
            for (final Change change : changed) {
                if (view.frame.level == change.level) view.overwritten.add(change.pos);
            }
            collect(player, view);
            update(player, view);
        }
        viewers = count;
        if (count == 0) CHANGED.clear();
        else {
            NANOS.addAndGet(System.nanoTime() - start);
            UPDATES.incrementAndGet();
        }
    }

    /** End of a tick: most work started at its beginning is done by now. */
    public static void finish(final MinecraftServer server) {
        if (Rime.ENABLED) {
            RimeHotspots.end();
            RimeThrottle.tick();
        }
        if (viewers == 0) return;
        final long start = System.nanoTime();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.rimeView != null) collect(player, player.rimeView);
        }
        NANOS.addAndGet(System.nanoTime() - start);
    }

    /** Sets the portal a player looks through; null = none. */
    static void look(final ServerPlayer player, final Frame frame) {
        View view = player.rimeView;
        if (view != null && view.frame != frame) {
            if (frame != null && view.frame.level == frame.level && view.frame.min.equals(frame.min) && view.frame.axis == frame.axis) {
                view.frame = frame; // the same portal after a change: keep what was sent
                view.job = null;
                view.sent = new Long2ObjectOpenHashMap<>(view.sent);
                view.dirty = true;
                return;
            }
            restore(player, view);
            view = player.rimeView = null;
        }
        if (frame != null && view == null) {
            view = new View();
            view.frame = frame;
            view.bedrock = RimeBedrock.is(player);
            player.rimeView = view;
        }
    }

    /** Shows the real blocks again. */
    private static void restore(final ServerPlayer player, final View view) {
        view.open = false;
        view.job = null;
        view.eye = null;
        final boolean here = player.level() == view.frame.level && !player.hasDisconnected();
        if (view.sky != null) {
            if (here) view.sky.remove(player);
            view.sky = null;
        }
        if (here && !view.sent.isEmpty()) {
            final Map<Long, Short2ObjectMap<BlockState>> sections = new HashMap<>();
            final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (final long key : view.sent.keySet()) real(view.frame, sections, pos, key);
            send(player, sections, view.sent.size());
        }
        view.sent = new Long2ObjectOpenHashMap<>(); // an old job may still read the previous one
        view.overwritten.clear();
        view.resent.clear();
    }

    private static void update(final ServerPlayer player, final View view) {
        final Frame frame = view.frame;
        if (!ENABLED || player.level() != frame.level || !frame.valid()) {
            restore(player, view);
            player.rimeView = null;
            return;
        }
        final Vec3 eye = player.getEyePosition();
        final boolean xAxis = frame.axis == Direction.Axis.X;
        final double normal = (xAxis ? eye.z - frame.min.getZ() : eye.x - frame.min.getX()) - 0.5;
        final double en = Math.abs(normal);
        if (en < MIN_DISTANCE) { // standing in the portal plane
            if (view.open || view.job != null || !view.sent.isEmpty()) restore(player, view);
            return;
        }
        final int side = normal < 0.0 ? 1 : -1;
        final double eu = xAxis ? eye.x - frame.min.getX() : eye.z - frame.min.getZ(), ev = eye.y - frame.min.getY();
        if (view.open && view.side == side) {
            if (view.sky == null) view.sky = new RimePortalSky(frame);
            if (!view.bedrock) view.sky.update(player, side, view.depth, eu, ev, en);
        }
        if (view.job != null) return;
        if (!view.overwritten.isEmpty()) {
            for (int i = 0; i < view.overwritten.size(); i++) if (view.sent.remove(view.overwritten.getLong(i)) != null) view.dirty = true;
            view.overwritten.clear();
        }
        if (!view.resent.isEmpty()) {
            if (view.sent.keySet().removeIf(key -> view.resent.contains(net.minecraft.world.level.ChunkPos.pack(BlockPos.getX(key) >> 4, BlockPos.getZ(key) >> 4)))) view.dirty = true;
            view.resent.clear();
        }
        final int now = MinecraftServer.currentTick;
        if (view.bedrock && now - view.started < 4) return; // every block is a packet of its own there
        if (!view.dirty && now - view.started < REFRESH && view.eye != null && view.eye.distanceToSqr(eye) < 0.0025) return;
        view.dirty = false;
        view.eye = eye;
        view.started = now;
        view.job = new Job(frame, view.sent, side, eu, ev, en, view.bedrock);
        WORKERS.execute(view.job);
    }

    private static void collect(final ServerPlayer player, final View view) {
        final Job job = view.job;
        if (job == null || !job.done) return;
        view.job = null;
        if (job.failed || job.frame != view.frame || player.level() != view.frame.level) {
            view.dirty = true;
            return;
        }
        view.side = job.side;
        view.depth = job.depth;
        view.eu = job.eu;
        view.ev = job.ev;
        view.en = job.en;
        view.open = true;
        final Map<Long, Short2ObjectMap<BlockState>> sections = new HashMap<>();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < job.gone.size(); i++) {
            final long key = job.gone.getLong(i);
            real(view.frame, sections, pos, key);
            view.sent.remove(key);
        }
        // nearest first; what does not fit follows with the next picture
        final int count = Math.min(job.states.size(), view.bedrock ? 1536 : DETAILED ? 16384 : 6144);
        if (count < job.states.size()) view.dirty = true;
        for (int i = 0; i < count; i++) {
            final long key = job.keys.getLong(i);
            put(sections, key, job.states.get(i));
            view.sent.put(key, job.states.get(i));
        }
        send(player, sections, job.gone.size() + count);
    }

    private static void real(final Frame frame, final Map<Long, Short2ObjectMap<BlockState>> sections, final BlockPos.MutableBlockPos pos, final long key) {
        pos.set(key);
        final LevelChunk chunk = frame.level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk != null) put(sections, key, chunk.getBlockState(pos));
    }

    private static void send(final ServerPlayer player, final Map<Long, Short2ObjectMap<BlockState>> sections, final int count) {
        for (final Map.Entry<Long, Short2ObjectMap<BlockState>> entry : sections.entrySet()) {
            player.connection.send(new ClientboundSectionBlocksUpdatePacket(SectionPos.of(entry.getKey()), entry.getValue()));
        }
        BLOCKS.addAndGet(count);
    }

    // ---------------------------------------------------------------- the picture

    /** The loaded chunks of an area, collected on the main thread; blocks are then read without locks, like for chunk packets. */
    private static final class Area {
        final int minX, minZ, sizeX, minSection;
        final LevelChunk[] chunks;

        Area(final ServerLevel level, final int x0, final int z0, final int x1, final int z1) {
            this.minX = Math.min(x0, x1) >> 4;
            this.minZ = Math.min(z0, z1) >> 4;
            this.sizeX = (Math.max(x0, x1) >> 4) - this.minX + 1;
            this.minSection = level.getMinSectionY();
            this.chunks = new LevelChunk[this.sizeX * ((Math.max(z0, z1) >> 4) - this.minZ + 1)];
            for (int i = 0; i < this.chunks.length; i++) this.chunks[i] = level.getChunkSource().getChunkNow(this.minX + i % this.sizeX, this.minZ + i / this.sizeX);
        }

        /** Null if not loaded; air above and below the world. */
        BlockState get(final BlockPos pos) {
            final int x = (pos.getX() >> 4) - this.minX, z = (pos.getZ() >> 4) - this.minZ, i = z * this.sizeX + x;
            if (x < 0 || x >= this.sizeX || i < 0 || i >= this.chunks.length || this.chunks[i] == null) return null;
            final LevelChunkSection[] sections = this.chunks[i].getSections();
            final int s = (pos.getY() >> 4) - this.minSection;
            if (s < 0 || s >= sections.length || sections[s].hasOnlyAir()) return AIR;
            return sections[s].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        }
    }

    private static final class Job implements Runnable {
        final Frame frame;
        final Long2ObjectOpenHashMap<BlockState> sent;
        final int side, depth;
        final double eu, ev, en;
        final Area source, target;
        final boolean light = LIGHT;
        final BlockState end; // Bedrock: what closes the view
        // result
        final LongArrayList keys = new LongArrayList(), gone = new LongArrayList();
        final ArrayList<BlockState> states = new ArrayList<>();
        boolean failed;
        volatile boolean done;

        Job(final Frame frame, final Long2ObjectOpenHashMap<BlockState> sent, final int side, final double eu, final double ev, final double en, final boolean bedrock) {
            this.frame = frame;
            this.end = !bedrock ? null : (frame.target.dimension() == Level.NETHER ? Blocks.NETHER_BRICKS : frame.target.isBrightOutside()
                ? Blocks.CONCRETE.pick(net.minecraft.world.item.DyeColor.LIGHT_BLUE) : Blocks.CONCRETE.pick(net.minecraft.world.item.DyeColor.BLACK)).defaultBlockState();
            this.sent = sent;
            this.side = side;
            this.eu = eu;
            this.ev = ev;
            this.en = en;
            // very close or at a sharp angle the cone gets huge: end it earlier, the sky moves with it
            final Range us = new Range(eu, frame.width, en), vs = new Range(ev, frame.height, en);
            final int max = bedrock ? Math.min(BEDROCK_DEPTH, fogged(frame.level, en)) : fogged(frame.level, en), reach = chunkRadius() * 16 - 8;
            final int bottom = Math.min(frame.level.getMinY(), frame.target.getMinY()) - frame.min.getY() - 64, top = 384 + 64;
            long budget = DETAILED ? 900_000L : 150_000L;
            int d = 0, minU = 0, maxU = frame.width;
            while (d < max) {
                us.at(d + 1);
                vs.at(d + 1);
                budget -= (long) (us.max - us.min + 1) * Math.max(0, Math.min(top, vs.max) - Math.max(bottom, vs.min) + 1);
                if (d >= 4 && (budget < 0L || us.min < -reach || us.max > reach)) break;
                d++;
                minU = Math.min(minU, us.min);
                maxU = Math.max(maxU, us.max);
            }
            this.depth = d;
            final BlockPos.MutableBlockPos a = new BlockPos.MutableBlockPos(), b = new BlockPos.MutableBlockPos();
            frame.source(a, side, 0, minU, 0);
            frame.source(b, side, d, maxU, 0);
            this.source = new Area(frame.level, a.getX(), a.getZ(), b.getX(), b.getZ());
            frame.exit(a, side, 0, minU, 0);
            frame.exit(b, side, d, maxU, 0);
            this.target = new Area(frame.target, a.getX(), a.getZ(), b.getX(), b.getZ());
        }

        @Override
        public void run() {
            final long start = System.nanoTime();
            try {
                this.compute();
            } catch (final Throwable t) { // a section changed while it was read; the next picture is right again
                this.failed = true;
            }
            WORK.addAndGet(System.nanoTime() - start);
            JOBS.incrementAndGet();
            this.done = true;
        }

        private void want(final LongOpenHashSet wanted, final long key, final BlockState state) {
            wanted.add(key);
            if (this.sent.get(key) != state) {
                this.keys.add(key);
                this.states.add(state);
            }
        }

        private void compute() {
            final Frame frame = this.frame;
            final LongOpenHashSet wanted = new LongOpenHashSet(Math.max(1024, this.sent.size()));
            final BlockPos.MutableBlockPos here = new BlockPos.MutableBlockPos(), there = new BlockPos.MutableBlockPos();
            for (int u = 0; u < frame.width; u++) {
                for (int v = 0; v < frame.height; v++) {
                    frame.source(here, this.side, 0, u, v);
                    this.want(wanted, here.asLong(), AIR);
                }
            }
            final boolean nether = frame.target.dimension() == Level.NETHER;
            final int minY = frame.level.getMinY() - frame.min.getY(), maxY = frame.level.getMaxY() - frame.min.getY();
            final Range us = new Range(this.eu, frame.width, this.en), vs = new Range(this.ev, frame.height, this.en);
            // per layer: cells that can be seen and looked through. A line of sight only ever moves away from the eye.
            boolean[] before = null, clear;
            int bu = 0, bv = 0, bw = 0, bh = 0;
            for (int d = 1; d <= this.depth; d++) {
                us.at(d);
                vs.at(d);
                final int u0 = us.min, v0 = Math.max(vs.min, minY), w = us.max - u0 + 1, h = Math.min(vs.max, maxY) - v0 + 1;
                if (w <= 0 || h <= 0) break;
                clear = new boolean[w * h];
                final double flat = this.en + d - 0.5;
                final int cu = Math.max(u0, Math.min(u0 + w - 1, (int) Math.floor(this.eu))), cv = Math.max(v0, Math.min(v0 + h - 1, (int) Math.floor(this.ev)));
                for (int i = 0; i < w; i++) { // from the eye outwards
                    final int u = order(cu, u0, w, i), su = u + 0.5 > this.eu ? -1 : 1;
                    final boolean innerU = us.inner(u), outerU = us.outer(u), steepU = Math.abs(u + 0.5 - this.eu) + 0.5 > flat;
                    for (int j = 0; j < h; j++) {
                        final int v = order(cv, v0, h, j);
                        final boolean innerV = vs.inner(v);
                        // seen through the opening, or completely hidden behind the frame (so moving a little shows no gap)
                        if (!(innerU && innerV) && !(innerU && vs.outer(v)) && !(outerU && innerV)) continue;
                        if (before != null) {
                            final int sv = v + 0.5 > this.ev ? -1 : 1;
                            boolean seen = at(before, bu, bv, bw, bh, u, v);
                            if (!steepU && Math.abs(v + 0.5 - this.ev) + 0.5 <= flat) {
                                seen = seen || at(before, bu, bv, bw, bh, u + su, v) || at(before, bu, bv, bw, bh, u, v + sv) || at(before, bu, bv, bw, bh, u + su, v + sv);
                            } else {
                                seen = seen || at(clear, u0, v0, w, h, u + su, v) || at(clear, u0, v0, w, h, u, v + sv)
                                    || at(before, bu, bv, bw, bh, u + su, v) || at(before, bu, bv, bw, bh, u, v + sv);
                            }
                            if (!seen) continue;
                        }
                        frame.exit(there, this.side, d, u, v);
                        BlockState state = this.target.get(there);
                        if (this.end != null && d == this.depth && (state == null || !state.isSolidRender())) state = this.end;
                        if (state == null) continue;
                        if (!state.isSolidRender()) clear[(u - u0) * h + v - v0] = true;
                        frame.source(here, this.side, d, u, v);
                        final BlockState real = this.source.get(here);
                        if (real == null) continue;
                        if (state.isAir()) state = this.light ? this.light(there, here, nether, d) : AIR;
                        else if (frame.rotated) state = state.rotate(Rotation.COUNTERCLOCKWISE_90);
                        if (state != real && !(state == AIR && real.isAir())) this.want(wanted, here.asLong(), state);
                    }
                }
                before = clear;
                bu = u0;
                bv = v0;
                bw = w;
                bh = h;
            }
            for (final long key : this.sent.keySet()) if (!wanted.contains(key)) this.gone.add(key);
        }

        /** center, then outwards on both sides */
        private static int order(final int center, final int from, final int count, final int i) {
            final int up = from + count - 1 - center;
            return i <= up ? center + i : center - (i - up);
        }

        private static boolean at(final boolean[] cells, final int u0, final int v0, final int w, final int h, final int u, final int v) {
            return u >= u0 && u < u0 + w && v >= v0 && v < v0 + h && cells[(u - u0) * h + v - v0];
        }

        /** Invisible light sources on a coarse grid where the other side is brighter than it would be here. */
        private BlockState light(final BlockPos there, final BlockPos here, final boolean nether, final int d) {
            final int grid = d <= 24 ? 5 : 8;
            if (Math.floorMod(there.getX(), grid) != 0 || Math.floorMod(there.getY(), grid) != 0 || Math.floorMod(there.getZ(), grid) != 0) return AIR;
            final int level = Math.max(nether ? 7 : 0, Math.min(15, this.frame.target.getMaxLocalRawBrightness(there)));
            return level < 4 || this.frame.level.getMaxLocalRawBrightness(here) >= level ? AIR : Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, level);
        }
    }

    /** Which blocks along one axis are covered by the opening (inner) or by opening plus frame (outer), seen from the eye. */
    private static final class Range {
        private final double eye, size, plane;
        private double innerLo, innerHi, outerLo, outerHi;
        int min, max;

        Range(final double eye, final int size, final double distance) {
            this.eye = eye;
            this.size = size;
            this.plane = distance + 0.5; // far face of the frame
        }

        void at(final int d) {
            final double near = (this.plane + d - 1) / this.plane, far = (this.plane + d) / this.plane;
            this.innerLo = this.eye + Math.min(-this.eye * near, -this.eye * far);
            this.innerHi = this.eye + Math.max((this.size - this.eye) * near, (this.size - this.eye) * far);
            this.outerLo = this.eye + Math.max((-1 - this.eye) * near, (-1 - this.eye) * far);
            this.outerHi = this.eye + Math.min((this.size + 1 - this.eye) * near, (this.size + 1 - this.eye) * far);
            this.min = (int) Math.floor(Math.min(this.innerLo, this.outerLo));
            this.max = (int) Math.ceil(Math.max(this.innerHi, this.outerHi)) - 1;
        }

        boolean inner(final int cell) {
            return cell < this.innerHi && cell + 1 > this.innerLo;
        }

        boolean outer(final int cell) {
            return cell >= this.outerLo && cell + 1 <= this.outerHi;
        }
    }

    private static void put(final Map<Long, Short2ObjectMap<BlockState>> sections, final long key, final BlockState state) {
        final int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
        sections.computeIfAbsent(SectionPos.asLong(x >> 4, y >> 4, z >> 4), k -> new Short2ObjectOpenHashMap<>())
            .put((short) ((x & 15) << 8 | (z & 15) << 4 | y & 15), state);
    }

    // ---------------------------------------------------------------- hooks

    private record Change(Level level, long pos, int tick) {}
    private static final ConcurrentLinkedQueue<Change> CHANGED = new ConcurrentLinkedQueue<>();

    /** A real block changed: the client gets the real state soon, so the fake one has to be sent again after that. */
    public static void blockChanged(final Level level, final BlockPos pos) {
        if (viewers != 0) CHANGED.add(new Change(level, pos.asLong(), MinecraftServer.currentTick));
    }

    private static List<Change> due() {
        final List<Change> out = new ArrayList<>();
        final int now = MinecraftServer.currentTick;
        for (Change change; (change = CHANGED.peek()) != null && now - change.tick >= 2;) out.add(CHANGED.poll());
        return out;
    }

    /** The client got the whole chunk again. */
    public static void chunkSent(final ServerPlayer player, final int chunkX, final int chunkZ) {
        final View view = player == null ? null : player.rimeView;
        if (view != null) view.resent.add(net.minecraft.world.level.ChunkPos.pack(chunkX, chunkZ));
    }

    /** True if the player clicked a block that is not really there. */
    public static boolean fake(final ServerPlayer player, final BlockPos pos) {
        final View view = player.rimeView;
        if (view == null || view.frame.level != player.level()) return false;
        final BlockState state = view.sent.get(pos.asLong());
        if (state == null) return false;
        player.connection.send(new ClientboundBlockUpdatePacket(pos.immutable(), state));
        return true;
    }

    /** True if the entity stands where the player sees the other side. Called from tracking threads, read-only. */
    public static boolean hides(final ServerPlayer player, final Entity entity) {
        final View view = player.rimeView;
        if (view == null || !view.open || entity.level() != view.frame.level) return false;
        final Frame frame = view.frame;
        final Entity root = entity.getRootVehicle();
        if (root == player.getRootVehicle()) return false;
        final boolean xAxis = frame.axis == Direction.Axis.X;
        final double depth = view.side * ((xAxis ? root.getZ() - frame.min.getZ() : root.getX() - frame.min.getX()) - 0.5);
        if (depth < 0.5 || depth > view.depth + 0.5) return false;
        final double scale = (view.en + 0.5) / (view.en + depth);
        final double u = view.eu + ((xAxis ? root.getX() - frame.min.getX() : root.getZ() - frame.min.getZ()) - view.eu) * scale;
        final double v = view.ev + (root.getY() + root.getBbHeight() * 0.5 - frame.min.getY() - view.ev) * scale;
        return u > 0.0 && u < frame.width && v > 0.0 && v < frame.height;
    }
}
