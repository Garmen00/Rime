package dev.ducky.rime;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

/**
 * Fine grid over one dense chunk section (16x16x16 blocks). Entities are bucketed by the cell of their
 * position; a box query visits only the cells an intersecting entity's position can lie in.
 * The final test is the same bounding-box test Paper's list scan uses, so the result set is identical.
 * Owned by the region that owns the chunk, like the lists it mirrors.
 */
public final class RimeGrid {
    /** Sections with more entities than this get a grid. 0 = never. */
    public static volatile int THRESHOLD = Integer.getInteger("rime.denseGridThreshold", 500);
    /** Cell size in blocks: 1, 2 or 4. */
    public static volatile int CELL = Integer.getInteger("rime.denseGridCell", 1);
    /** A collection with fewer entities than this in the section scans its own list instead of the grid. */
    public static final int MIN_LIST = 64;
    public static final AtomicLong GRIDS_BUILT = new AtomicLong(), QUERIES = new AtomicLong(), FALLBACKS = new AtomicLong();

    public static final int FALLBACK = -1, DONE = 0, LIMIT = 1;

    private final int shift, perAxis, mask;
    private final Entity[][] cells;
    private final int[] counts;
    private final int baseX, baseY, baseZ;
    private int size;
    // How far a bounding box reaches from its entity's position, over all entities seen. Only grows.
    private double reachXZ = 0.5, reachUp = 2.0, reachDown = 0.0;

    public RimeGrid(final int chunkX, final int sectionY, final int chunkZ) {
        final int cell = CELL;
        this.shift = cell >= 4 ? 2 : cell >= 2 ? 1 : 0;
        this.perAxis = 16 >> this.shift;
        this.mask = this.perAxis - 1;
        this.cells = new Entity[this.perAxis * this.perAxis * this.perAxis][];
        this.counts = new int[this.cells.length];
        this.baseX = chunkX << 4;
        this.baseY = sectionY << 4;
        this.baseZ = chunkZ << 4;
        GRIDS_BUILT.incrementAndGet();
    }

    public int size() {
        return this.size;
    }

    private int index(final int cx, final int cy, final int cz) {
        return (cy * this.perAxis + cz) * this.perAxis + cx;
    }

    private int cellOf(final Entity entity) {
        return this.index((Mth.floor(entity.getX()) >> this.shift) & this.mask, (Mth.floor(entity.getY()) >> this.shift) & this.mask,
            (Mth.floor(entity.getZ()) >> this.shift) & this.mask);
    }

    /** Records how far this entity's box reaches from its position. */
    public void note(final Entity entity) {
        final AABB box = entity.getBoundingBox();
        final double x = entity.getX(), y = entity.getY(), z = entity.getZ();
        final double xz = Math.max(Math.max(x - box.minX, box.maxX - x), Math.max(z - box.minZ, box.maxZ - z));
        if (xz <= this.reachXZ && box.maxY - y <= this.reachUp && y - box.minY <= this.reachDown) return; // common case, no lock
        synchronized (this) {
            if (xz > this.reachXZ) this.reachXZ = xz;
            if (box.maxY - y > this.reachUp) this.reachUp = box.maxY - y;
            if (y - box.minY > this.reachDown) this.reachDown = y - box.minY;
        }
    }

    private void put(final Entity entity, final int cell) {
        Entity[] list = this.cells[cell];
        final int count = this.counts[cell];
        if (list == null) {
            this.cells[cell] = list = new Entity[4];
        } else if (count == list.length) {
            this.cells[cell] = list = java.util.Arrays.copyOf(list, count * 2);
        }
        list[count] = entity;
        this.counts[cell] = count + 1;
        entity.rimeCell = cell;
        entity.rimeIndex = count;
    }

    private void take(final Entity entity, final int cell) {
        final Entity[] list = this.cells[cell];
        final int count = this.counts[cell];
        int index = entity.rimeIndex;
        if (index < 0 || index >= count || list[index] != entity) { // should not happen; find it the slow way
            index = -1;
            for (int i = 0; i < count; i++) {
                if (list[i] == entity) {
                    index = i;
                    break;
                }
            }
            if (index < 0) return;
        }
        final Entity last = list[count - 1];
        list[index] = last;
        last.rimeIndex = index;
        list[count - 1] = null;
        this.counts[cell] = count - 1;
    }

    public synchronized void add(final Entity entity) {
        entity.rimeGrid = this;
        this.put(entity, this.cellOf(entity));
        this.note(entity);
        this.size++;
    }

    public synchronized void remove(final Entity entity) {
        this.take(entity, entity.rimeCell);
        entity.rimeGrid = null;
        this.size--;
    }

    /** The entity moved to another block inside the section. */
    public void update(final Entity entity) {
        final int cell = this.cellOf(entity);
        if (cell != entity.rimeCell) {
            synchronized (this) { // split lanes move entities of the same grid at the same time
                if (entity.rimeGrid != this) return;
                this.take(entity, entity.rimeCell);
                this.put(entity, cell);
            }
        }
    }

    /**
     * Same contract as the list scan it replaces. member is null for "all entities", otherwise the test of the
     * collection being queried (hard-colliding, a class, a type).
     * Returns FALLBACK if the box covers so many cells that scanning the list is cheaper.
     */
    public int query(final Entity except, final AABB box, final List<Entity> into, final Predicate<? super Entity> predicate,
                     final Predicate<Entity> member, final int maxCount) {
        final int x0 = Math.max(0, (Mth.floor(box.minX - this.reachXZ) - this.baseX) >> this.shift);
        final int x1 = Math.min(this.mask, (Mth.floor(box.maxX + this.reachXZ) - this.baseX) >> this.shift);
        final int z0 = Math.max(0, (Mth.floor(box.minZ - this.reachXZ) - this.baseZ) >> this.shift);
        final int z1 = Math.min(this.mask, (Mth.floor(box.maxZ + this.reachXZ) - this.baseZ) >> this.shift);
        final int y0 = Math.max(0, (Mth.floor(box.minY - this.reachUp) - this.baseY) >> this.shift);
        final int y1 = Math.min(this.mask, (Mth.floor(box.maxY + this.reachDown) - this.baseY) >> this.shift);
        if (x0 > x1 || y0 > y1 || z0 > z1) return DONE;
        if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) * 2 > this.cells.length) {
            FALLBACKS.incrementAndGet();
            return FALLBACK;
        }
        QUERIES.incrementAndGet();
        for (int cy = y0; cy <= y1; cy++) {
            for (int cz = z0; cz <= z1; cz++) {
                for (int cx = x0; cx <= x1; cx++) {
                    final int cell = this.index(cx, cy, cz);
                    final Entity[] list = this.cells[cell]; // read without a lock: a concurrent move may swap the array
                    if (list == null) continue;
                    final int count = Math.min(this.counts[cell], list.length);
                    if (count == 0) continue;
                    for (int i = 0; i < count; i++) {
                        final Entity entity = list[i];
                        if (entity == null || entity == except || !entity.getBoundingBox().intersects(box)) continue;
                        if (member != null && !member.test(entity)) continue;
                        if (predicate != null && !predicate.test(entity)) continue;
                        into.add(entity);
                        if (into.size() >= maxCount) return LIMIT;
                    }
                }
            }
        }
        return DONE;
    }
}
