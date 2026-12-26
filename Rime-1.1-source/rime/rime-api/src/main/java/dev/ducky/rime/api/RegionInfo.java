package dev.ducky.rime.api;

/**
 * One region as it was ticked in the last tick.
 *
 * @param world world name
 * @param phase "entities" or "block-entities"
 * @param sections number of sections (8x8 chunks by default) the region covers
 * @param work entities or block entities ticked
 * @param nanos time the region took
 * @param centerBlockX block X of the region's centre
 * @param centerBlockZ block Z of the region's centre
 */
public record RegionInfo(String world, String phase, int sections, int work, long nanos, int centerBlockX, int centerBlockZ) {
}
