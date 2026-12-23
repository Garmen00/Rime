package dev.ducky.rime;

import dev.ducky.rime.api.RegionInfo;
import dev.ducky.rime.api.RimeApi;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

public final class RimeApiImpl implements RimeApi {

    private static void mainOnly() {
        if (Rime.parallelActive || Rime.onRegionThread()) {
            throw new IllegalStateException("Rime settings can only change on the main thread between ticks");
        }
    }

    @Override public boolean enabled() {
        return Rime.ENABLED;
    }

    @Override public Map<String, Long> counters() {
        final Map<String, Long> out = new LinkedHashMap<>();
        out.put("regions-now", (long) Rime.regionsNow());
        out.put("parallel-phases", Rime.PARALLEL_PHASES.get());
        out.put("serial-phases", Rime.SERIAL_PHASES.get());
        out.put("parallel-nanos", Rime.PARALLEL_NANOS.get());
        out.put("regions-total", Rime.REGIONS_TOTAL.get());
        out.put("work-regions", Rime.WORK_PARALLEL.get());
        out.put("work-largest-region", Rime.WORK_LARGEST.get());
        out.put("work-main", Rime.WORK_MAIN.get());
        out.put("worker-blocks", Rime.WORKER_BLOCKS.get());
        out.put("deferred", Rime.DEFERRED_TASKS.get());
        out.put("exclusive-sections", Rime.EXCLUSIVE_SECTIONS.get());
        out.put("lock-waits", Rime.LOCK_WAITS.get());
        out.put("lock-wait-nanos", Rime.LOCK_WAIT_NANOS.get());
        out.put("dense-grids-built", RimeGrid.GRIDS_BUILT.get());
        out.put("dense-grid-queries", RimeGrid.QUERIES.get());
        out.put("dense-grid-fallbacks", RimeGrid.FALLBACKS.get());
        out.put("split-phases", Rime.SPLIT_PHASES.get());
        out.put("split-entities", Rime.SPLIT_ENTITIES.get());
        out.put("split-lanes", Rime.SPLIT_LANES.get());
        out.put("split-pauses", Rime.SPLIT_ESCALATIONS.get());
        out.put("spawn-searches", RimeTicks.SPAWN_SEARCHES.get());
        out.put("spawn-hits", RimeTicks.SPAWN_HITS.get());
        out.put("tracked-parallel", RimeTicks.TRACKED.get());
        out.put("tracked-main", RimeTicks.TRACKED_MAIN.get());
        out.put("chunks-ticked", RimeTicks.CHUNKS_TICKED.get());
        out.put("portal-preloads", RimePortals.PRELOADS.get());
        out.put("portal-viewers", (long) RimePortalView.viewers);
        out.put("portal-view-blocks", RimePortalView.BLOCKS.get());
        out.put("portal-view-nanos", RimePortalView.NANOS.get());
        out.put("portal-view-ticks", RimePortalView.UPDATES.get());
        out.put("portal-view-work-nanos", RimePortalView.WORK.get());
        out.put("portal-view-jobs", RimePortalView.JOBS.get());
        out.put("throttled-chunks", (long) RimeThrottle.count());
        out.put("average-tick-nanos", (long) (RimeHotspots.averageTick() * 1_000_000.0));
        phase(out, "spawn", RimeTicks.SPAWN);
        phase(out, "track", RimeTicks.TRACK);
        phase(out, "chunk", RimeTicks.CHUNK);
        return out;
    }

    private static void phase(final Map<String, Long> out, final String name, final RimeTicks.Phase phase) {
        out.put(name + "-phase-nanos", phase.nanos.get());
        out.put(name + "-phase-ticks", phase.ticks.get());
        out.put(name + "-phase-parallel", phase.parallelTicks.get());
    }

    @Override public Map<String, Long> violations() {
        final Map<String, Long> out = new LinkedHashMap<>();
        for (final Map.Entry<String, AtomicLong> entry : Rime.VIOLATIONS.entrySet()) out.put(entry.getKey(), entry.getValue().get());
        return out;
    }

    @Override public List<RegionInfo> regions() {
        final List<RegionInfo> out = new ArrayList<>();
        for (final List<RegionInfo> list : Rime.LAST_REGIONS.values()) out.addAll(list);
        return out;
    }

    @Override public String mode(final String plugin) {
        return RimeConfig.modeName(RimeConfig.mode(plugin));
    }

    @Override public void setMode(final String plugin, final String mode) {
        mainOnly();
        RimeConfig.setMode(plugin, RimeConfig.parseStrict(mode));
    }

    @Override public String modeReason(final String plugin) {
        return RimePlugins.reason(plugin);
    }

    @Override public List<dev.ducky.rime.api.Hotspot> hotspots(final int count) {
        mainOnly();
        return RimeHotspots.top(count);
    }

    @Override public Map<String, Long> pluginTimes() {
        mainOnly();
        return RimeHotspots.plugins();
    }

    @Override public Map<String, String> settings() {
        return RimeConfig.settings();
    }

    @Override public void set(final String key, final String value) {
        mainOnly();
        RimeConfig.set(key, value);
    }

    @Override public void reload() {
        mainOnly();
        RimeConfig.reload();
    }
}
