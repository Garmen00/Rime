package dev.ducky.rime;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The global lock for everything that is not region-owned (plugin calls in "locked" mode, entity add/remove,
 * navigation updates). Rules that keep it deadlock-free together with the world lock:
 *  - a thread that holds the world exclusively never takes it (everyone else is paused anyway);
 *  - a region thread that has to wait for it gives up its shared world lock while waiting;
 *  - the main thread, while serving a parked region thread, inherits that thread's locks.
 */
public final class RimeLock {
    private final OwnedLock lock = new OwnedLock();
    /** Per thread: one bit per nested lock() call, set if that call really locked. */
    private final ThreadLocal<long[]> taken = ThreadLocal.withInitial(() -> new long[1]);

    public void lock() {
        final long[] bits = this.taken.get();
        bits[0] = (bits[0] << 1) | (this.acquire() ? 1L : 0L);
    }

    public void unlock() {
        final long[] bits = this.taken.get();
        final boolean locked = (bits[0] & 1L) != 0;
        bits[0] >>>= 1;
        if (locked) this.lock.unlock();
    }

    public boolean isHeldByCurrentThread() {
        return this.lock.isHeldByCurrentThread();
    }

    public Thread owner() {
        return this.lock.owner();
    }

    private boolean acquire() {
        if (this.lock.isHeldByCurrentThread()) {
            this.lock.lock();
            return true;
        }
        if (Rime.WORLD.isWriteLockedByCurrentThread()) return false;
        if (this.lock.tryLock()) return true;
        if (Thread.currentThread() instanceof RegionTickThread thread && thread.sections != null) {
            final long start = System.nanoTime();
            Rime.WORLD.readLock().unlock(); // let an exclusive section proceed while we wait
            this.lock.lock();
            Rime.WORLD.readLock().lock();
            Rime.LOCK_WAITS.incrementAndGet();
            Rime.LOCK_WAIT_NANOS.addAndGet(System.nanoTime() - start);
            return true;
        }
        if (!Rime.parallelActive) {
            this.lock.lock();
            return true;
        }
        final long start = System.nanoTime();
        long nextDump = start + 10_000_000_000L;
        for (;;) { // main thread (or a helper) during the parallel part
            try {
                if (this.lock.tryLock(100, TimeUnit.MICROSECONDS)) return true;
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            // A parked region thread waits for us and holds the lock itself, or holds the world exclusively.
            // In the second case every other holder of this lock is blocked before its critical section.
            if (Rime.isMainServing() && (Rime.INHERIT_GLOBAL.get() > 0 || Rime.INHERIT_EXCLUSIVE.get() > 0)) return false;
            if (System.nanoTime() > nextDump) {
                nextDump = System.nanoTime() + 10_000_000_000L;
                Rime.dumpThreads((System.nanoTime() - start) / 1_000_000_000L);
            }
        }
    }

    /** ReentrantLock.getOwner is protected. */
    private static final class OwnedLock extends ReentrantLock {
        Thread owner() {
            return this.getOwner();
        }
    }
}
