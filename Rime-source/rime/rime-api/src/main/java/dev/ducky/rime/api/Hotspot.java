package dev.ducky.rime.api;

/**
 * One chunk and the thread time it costs, averaged over the last seconds.
 *
 * @param world world name
 * @param x block X of the most common mob, or of the chunk's centre
 * @param y block Y of the same
 * @param z block Z of the same
 * @param entities nanoseconds per tick for entities
 * @param blockEntities nanoseconds per tick for hoppers, furnaces and other block entities
 * @param redstone nanoseconds per tick for redstone, pistons, fluids and other scheduled block ticks
 * @param chunk nanoseconds per tick for crops, grass, ice and other random ticks
 * @param contents what is most common there, e.g. "412 chicken, 96 hopper"
 * @param throttle 1 = not slowed down, 4 = mobs and hoppers run every 4th tick
 */
public record Hotspot(String world, int x, int y, int z, long entities, long blockEntities, long redstone, long chunk, String contents, int throttle) {
    public long total() {
        return this.entities + this.blockEntities + this.redstone + this.chunk;
    }
}
