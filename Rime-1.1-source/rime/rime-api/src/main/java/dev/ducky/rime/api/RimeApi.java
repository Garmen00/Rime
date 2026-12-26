package dev.ducky.rime.api;

import java.util.List;
import java.util.Map;

/** The only interface between plugins and the Rime threading core. */
public interface RimeApi {

    /** The API, or null when the server is not Rime. */
    static RimeApi get() {
        return Holder.INSTANCE;
    }

    /** False when started with -Drime.enabled=false. */
    boolean enabled();

    /** Named counters since server start, e.g. "parallel-phases", "lock-wait-nanos". */
    Map<String, Long> counters();

    /** Cross-region accesses per "plugin/kind", kind being "write" or "read". */
    Map<String, Long> violations();

    /** Regions of the last tick, all worlds and both phases. Empty for a phase that ran on the main thread. */
    List<RegionInfo> regions();

    /** "native", "locked" or "sync-only". */
    String mode(String plugin);

    /** Why the plugin runs in that mode: "set by you", "default" or "automatic: ...". */
    String modeReason(String plugin);

    /** The chunks that cost the most time, most expensive first. Main thread only. */
    List<Hotspot> hotspots(int count);

    /** Nanoseconds per tick each plugin spends in event handlers and main-thread tasks, most expensive first. Main thread only. */
    Map<String, Long> pluginTimes();

    /** Sets and saves a plugin's mode. Main thread only. */
    void setMode(String plugin, String mode);

    /** Current settings: threads, section-shift, merge-radius, min-parallel, stats-interval, default-mode, warn-foreign-reads, watchdog-seconds. */
    Map<String, String> settings();

    /** Changes and saves one setting. Main thread only. Throws IllegalArgumentException for a bad key or value. */
    void set(String key, String value);

    /** Reloads config/rime.yml. Main thread only. */
    void reload();

    /** Internal. */
    final class Holder {
        static final RimeApi INSTANCE = load();

        private Holder() {}

        private static RimeApi load() {
            try {
                return (RimeApi) Class.forName("dev.ducky.rime.RimeApiImpl").getDeclaredConstructor().newInstance();
            } catch (final Throwable t) {
                return null;
            }
        }
    }
}
