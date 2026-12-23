package dev.ducky.rime;

import ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.BitRandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomSupport;

/** Level random that gives every region thread its own generator. */
public final class RimeRandom implements BitRandomSource {
    private final ThreadUnsafeRandom main;

    public RimeRandom(final long seed) {
        this.main = new ThreadUnsafeRandom(seed);
    }

    /** Main thread: while set, the level random continues this seed (replay of a spawn dry run). */
    private ThreadUnsafeRandom replay;

    static ThreadUnsafeRandom seeded(final long seed) {
        return new ThreadUnsafeRandom(seed);
    }

    /** 0 ends the replay. */
    public void replay(final long seed) {
        this.replay = seed == 0L ? null : seeded(seed);
    }

    private ThreadUnsafeRandom current() {
        if (Thread.currentThread() instanceof RegionTickThread thread) {
            if (thread.replay != null) return (ThreadUnsafeRandom) thread.replay;
            Object random = thread.local.get(this);
            if (random == null) {
                thread.local.put(this, random = new ThreadUnsafeRandom(RandomSupport.generateUniqueSeed()));
            }
            return (ThreadUnsafeRandom) random;
        }
        final ThreadUnsafeRandom replay = this.replay;
        return replay != null && ca.spottedleaf.moonrise.common.util.TickThread.isTickThread() ? replay : this.main;
    }

    @Override public int next(final int bits) { return this.current().next(bits); }
    @Override public int nextInt() { return this.current().nextInt(); }
    @Override public int nextInt(final int bound) { return this.current().nextInt(bound); }
    @Override public double nextGaussian() { return this.current().nextGaussian(); }
    @Override public void setSeed(final long seed) { this.current().setSeed(seed); }
    @Override public RandomSource fork() { return this.current().fork(); }
    @Override public PositionalRandomFactory forkPositional() { return this.current().forkPositional(); }
}
