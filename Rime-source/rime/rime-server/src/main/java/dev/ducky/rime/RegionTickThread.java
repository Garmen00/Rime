package dev.ducky.rime;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.IdentityHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/** Worker that ticks one region. Extends TickThread so Paper's main-thread checks pass. */
public final class RegionTickThread extends TickThread {
    public final int index;
    /** Per-thread, per-level state (random source, neighbor updater). Only touched by this thread. */
    public final IdentityHashMap<Object, Object> local = new IdentityHashMap<>();
    private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    /** The world and sections of the region being ticked right now; null outside a region task. */
    public Object level;
    public it.unimi.dsi.fastutil.longs.LongSet sections;
    /** Own sections plus the ring around them: where this thread may write without pausing the others. */
    public it.unimi.dsi.fastutil.longs.LongSet reach;
    /** True while this thread holds the world exclusively because it wrote outside its region. Ends with the work item. */
    public boolean escalated;
    /** True while this thread ticks one slice of a split region: other threads tick the same area at the same time. */
    public boolean splitLane;
    /** Seeded random for a spawn dry run; replaces the level random while set. */
    net.minecraft.util.RandomSource replay;
    /** Packets collected while tracking entities; null outside of that. */
    java.util.Map<net.minecraft.server.network.ServerPlayerConnection, java.util.List<net.minecraft.network.protocol.Packet<?>>> packets;
    /** The work item being ticked right now. */
    public Object current;

    RegionTickThread(final int index) {
        super("Rime Region Thread #" + index);
        this.index = index;
        this.setDaemon(true);
    }

    void submit(final Runnable task) {
        this.queue.add(task);
    }

    @Override
    public void run() {
        for (;;) {
            try {
                this.queue.take().run();
            } catch (final InterruptedException ex) {
                return;
            }
        }
    }
}
