package dev.ducky.rime;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** config/rime.yml: per-plugin modes and detector settings. */
public final class RimeConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");
    public static final int NATIVE = 0, LOCKED = 1, SYNC_ONLY = 2;
    public static final File FILE = new File("config", "rime.yml");

    private static volatile int defaultMode = LOCKED;
    private static final Map<String, Integer> MODES = new ConcurrentHashMap<>();
    public static volatile boolean warnForeignReads = false;
    public static volatile int watchdogSeconds = 10;

    private RimeConfig() {}

    public static String modeName(final int mode) {
        return mode == NATIVE ? "native" : mode == SYNC_ONLY ? "sync-only" : "locked";
    }

    private static int parse(final String value, final int fallback) {
        if (value == null) return fallback;
        switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "native": return NATIVE;
            case "locked": return LOCKED;
            case "sync-only": case "sync_only": case "synconly": return SYNC_ONLY;
            default:
                LOGGER.warn("Unknown mode '{}' in {}, using {}", value, FILE, modeName(fallback));
                return fallback;
        }
    }

    static int parseStrict(final String value) {
        final int mode = parse(value, -1);
        if (mode == -1) throw new IllegalArgumentException("Mode must be native, locked or sync-only");
        return mode;
    }

    private static int range(final String key, final String value, final int min, final int max) {
        final int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (final NumberFormatException ex) {
            throw new IllegalArgumentException(key + " must be a number");
        }
        if (parsed < min || parsed > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        return parsed;
    }

    private static int number(final String key, final String value, final int min, final int max) {
        final int number;
        try {
            number = Integer.parseInt(value);
        } catch (final NumberFormatException ex) {
            throw new IllegalArgumentException(key + " must be a number");
        }
        if (number < min || number > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        return number;
    }

    private static boolean bool(final String key, final String value) {
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new IllegalArgumentException(key + " must be true or false");
        return Boolean.parseBoolean(value);
    }

    /** Applies one setting in memory. Only called while no region is ticking. */
    private static void apply(final String key, final String value) {
        switch (key) {
            case "threads": Rime.THREADS = range(key, value, 1, 64); break;
            case "section-shift": Rime.SECTION_SHIFT = range(key, value, 1, 6); break;
            case "merge-radius": Rime.MERGE_RADIUS = range(key, value, 1, 4); break;
            case "min-parallel": Rime.MIN_PARALLEL = range(key, value, 0, 1_000_000); break;
            case "stats-interval": Rime.STATS_INTERVAL = range(key, value, 0, 10_000_000); break;
            case "watchdog-seconds": watchdogSeconds = range(key, value, 0, 3600); break;
            case "dense-grid-threshold": RimeGrid.THRESHOLD = range(key, value, 0, 1_000_000); break;
            case "split-mode":
                if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new IllegalArgumentException(key + " must be true or false");
                Rime.SPLIT = Boolean.parseBoolean(value);
                break;
            case "parallel-spawning": RimeTicks.SPAWNING = bool(key, value); break;
            case "parallel-tracking": RimeTicks.TRACKING = bool(key, value); break;
            case "parallel-chunk-ticks": RimeTicks.CHUNKS = bool(key, value); break;
            case "portal-view": RimePortalView.ENABLED = bool(key, value); break;
            case "portal-view-light": RimePortalView.LIGHT = bool(key, value); break;
            case "portal-view-depth": RimePortalView.DEPTH = number(key, value, 4, 128); break;
            case "portal-view-detailed": RimePortalView.DETAILED = bool(key, value); break;
            case "portal-view-range": RimePortalView.RANGE = number(key, value, 4, 48); break;
            case "instant-portals": RimePortals.INSTANT = bool(key, value); break;
            case "auto-mode": RimePlugins.AUTO = bool(key, value); break;
            case "auto-native": RimePlugins.NATIVE = bool(key, value); break;
            case "hotspots": RimeHotspots.ENABLED = bool(key, value); break;
            case "throttle-farms": RimeThrottle.ENABLED = bool(key, value); break;
            case "throttle-start-mspt": RimeThrottle.START_MSPT = number(key, value, 5, 1000); break;
            case "throttle-max": {
                final int max = number(key, value, 2, 16);
                if (Integer.bitCount(max) != 1) throw new IllegalArgumentException(key + " must be 2, 4, 8 or 16");
                RimeThrottle.MAX = max;
                break;
            }
            case "split-min-entities": Rime.SPLIT_MIN = range(key, value, 100, 10_000_000); break;
            case "split-budget-percent": Rime.SPLIT_BUDGET = range(key, value, 0, 1000); break;
            case "split-types": {
                final java.util.Set<net.minecraft.world.entity.EntityType<?>> types = new java.util.HashSet<>();
                for (final String name : value.split(",")) {
                    if (name.isBlank()) continue;
                    final net.minecraft.world.entity.EntityType<?> type = java.util.Optional.ofNullable(net.minecraft.resources.Identifier.tryParse(name.trim().toLowerCase(java.util.Locale.ROOT)))
                        .flatMap(net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE::getOptional)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown entity type '" + name.trim() + "'"));
                    if (!net.minecraft.world.entity.Mob.class.isAssignableFrom(type.getBaseClass())) throw new IllegalArgumentException(name.trim() + " is not a mob");
                    types.add(type);
                }
                Rime.SPLIT_TYPES = java.util.Set.copyOf(types);
                break;
            }
            case "dense-grid-cell": {
                final int cell = range(key, value, 1, 4);
                if (cell == 3) throw new IllegalArgumentException(key + " must be 1, 2 or 4");
                RimeGrid.CELL = cell;
                break;
            }
            case "default-mode": defaultMode = parseStrict(value); break;
            case "warn-foreign-reads":
                if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new IllegalArgumentException(key + " must be true or false");
                warnForeignReads = Boolean.parseBoolean(value);
                break;
            default: throw new IllegalArgumentException("Unknown setting '" + key + "'");
        }
    }

    public static Map<String, String> settings() {
        final Map<String, String> out = new java.util.LinkedHashMap<>();
        out.put("threads", String.valueOf(Rime.THREADS));
        out.put("section-shift", String.valueOf(Rime.SECTION_SHIFT));
        out.put("merge-radius", String.valueOf(Rime.MERGE_RADIUS));
        out.put("min-parallel", String.valueOf(Rime.MIN_PARALLEL));
        out.put("stats-interval", String.valueOf(Rime.STATS_INTERVAL));
        out.put("default-mode", modeName(defaultMode));
        out.put("warn-foreign-reads", String.valueOf(warnForeignReads));
        out.put("watchdog-seconds", String.valueOf(watchdogSeconds));
        out.put("dense-grid-threshold", String.valueOf(RimeGrid.THRESHOLD));
        out.put("dense-grid-cell", String.valueOf(RimeGrid.CELL));
        out.put("split-mode", String.valueOf(Rime.SPLIT));
        out.put("split-min-entities", String.valueOf(Rime.SPLIT_MIN));
        out.put("split-budget-percent", String.valueOf(Rime.SPLIT_BUDGET));
        final java.util.List<String> types = new java.util.ArrayList<>();
        for (final net.minecraft.world.entity.EntityType<?> type : Rime.SPLIT_TYPES) types.add(net.minecraft.world.entity.EntityType.getKey(type).getPath());
        java.util.Collections.sort(types);
        out.put("split-types", String.join(",", types));
        out.put("parallel-spawning", String.valueOf(RimeTicks.SPAWNING));
        out.put("parallel-tracking", String.valueOf(RimeTicks.TRACKING));
        out.put("parallel-chunk-ticks", String.valueOf(RimeTicks.CHUNKS));
        out.put("instant-portals", String.valueOf(RimePortals.INSTANT));
        out.put("portal-view", String.valueOf(RimePortalView.ENABLED));
        out.put("portal-view-light", String.valueOf(RimePortalView.LIGHT));
        out.put("portal-view-depth", String.valueOf(RimePortalView.DEPTH));
        out.put("portal-view-detailed", String.valueOf(RimePortalView.DETAILED));
        out.put("portal-view-range", String.valueOf(RimePortalView.RANGE));
        out.put("auto-mode", String.valueOf(RimePlugins.AUTO));
        out.put("auto-native", String.valueOf(RimePlugins.NATIVE));
        out.put("hotspots", String.valueOf(RimeHotspots.ENABLED));
        out.put("throttle-farms", String.valueOf(RimeThrottle.ENABLED));
        out.put("throttle-start-mspt", String.valueOf(RimeThrottle.START_MSPT));
        out.put("throttle-max", String.valueOf(RimeThrottle.MAX));
        return out;
    }

    /** Changes one setting and saves it. */
    public static synchronized void set(final String key, final String value) {
        apply(key, value);
        final YamlConfiguration yaml = YamlConfiguration.loadConfiguration(FILE);
        final String now = settings().get(key);
        if (key.equals("default-mode") || key.equals("split-types")) yaml.set(key, now);
        else if (now.equals("true") || now.equals("false")) yaml.set(key, Boolean.parseBoolean(now));
        else yaml.set(key, Integer.parseInt(now));
        try {
            yaml.save(FILE);
        } catch (final Exception ex) {
            LOGGER.warn("Could not save {}", FILE, ex);
        }
    }

    public static int mode(final String plugin) {
        final Integer mode = MODES.get(plugin);
        if (mode != null) return mode;
        final int auto = RimePlugins.mode(plugin);
        return auto == -1 ? defaultMode : auto;
    }

    /** Changes a plugin's mode at runtime and saves it. */
    public static synchronized void setMode(final String plugin, final int mode) {
        MODES.put(plugin, mode);
        RimePlugins.forget(plugin);
        final YamlConfiguration yaml = YamlConfiguration.loadConfiguration(FILE);
        yaml.set("plugins." + plugin.replace('.', '_'), modeName(mode));
        try {
            yaml.save(FILE);
        } catch (final Exception ex) {
            LOGGER.warn("Could not save {}", FILE, ex);
        }
    }

    public static synchronized void reload() {
        try {
            if (!FILE.exists()) {
                FILE.getParentFile().mkdirs();
                java.nio.file.Files.writeString(FILE.toPath(), String.join("\n",
                    "# Rime: how plugin event handlers run while regions tick in parallel.",
                    "#   native    - no lock. Only for plugins that are thread-safe themselves.",
                    "#   locked    - one plugin handler at a time (other regions keep ticking). Safe default.",
                    "#   sync-only - all regions pause while the handler runs. For plugins that touch the whole world.",
                    "default-mode: locked",
                    "plugins: {}",
                    "#  ExamplePlugin: sync-only",
                    "",
                    "# Log when a plugin reads a block outside the region it is running in.",
                    "warn-foreign-reads: false",
                    "# Dump all region threads when the parallel part of a tick takes longer than this. 0 = off.",
                    "watchdog-seconds: 10",
                    "",
                    "# Optional. Without these, the JVM properties or built-in defaults apply.",
                    "#threads: 12          # region threads",
                    "#section-shift: 3     # section size, 2^n chunks per side",
                    "#merge-radius: 1      # sections this close are joined into one region",
                    "#min-parallel: 32     # work needed outside the largest region to tick in parallel",
                    "#stats-interval: 6000 # ticks between statistics lines, 0 = off",
                    "#dense-grid-threshold: 500 # entities in one 16x16x16 section before the fine grid is used, 0 = off",
                    "#dense-grid-cell: 1   # grid cell size in blocks: 1, 2 or 4",
                    "#split-mode: true            # tick the mobs of one overloaded region on several threads",
                    "#split-min-entities: 1000    # entities a region needs before split mode is considered",
                    "#split-budget-percent: 60    # start when the entity tick of a world took more than this share of 50 ms",
                    "#split-types: chicken,cow,mooshroom,pig,rabbit,sheep # mob types ticked in parallel",
                    "#parallel-spawning: true     # search for mob spawn spots on the region threads",
                    "#parallel-tracking: true     # send mob updates to players from the region threads",
                    "#parallel-chunk-ticks: true  # crops, grass, ice and snow per region",
                    "#instant-portals: true       # no nether portal delay, other side preloaded",
                    "#portal-view: true           # see the other side through nether portals (fake blocks per player)",
                    "#portal-view-light: true     # light it with invisible light blocks",
                    "#portal-view-depth: 32       # how many blocks deep, 4-128",
                    "#portal-view-detailed: false # extra detail: at least 96 blocks deep, more upload and client work",
                    "#portal-view-range: 24       # from how far away, 4-48",
                    "#auto-mode: true            # move plugins without a mode above to a safer one when they need it",
                    "#auto-native: false         # run plugins marked 'folia-supported' without a lock",
                    "#hotspots: true             # measure which chunks and plugins cost time (/rime hotspots)",
                    "#throttle-farms: true       # slow down the most expensive chunks while the server is overloaded",
                    "#throttle-start-mspt: 45    # overloaded = an average tick takes this many ms",
                    "#throttle-max: 8            # slowest a chunk may get: 2, 4, 8 or 16 = every nth tick",
                    ""));
            }
            final YamlConfiguration yaml = YamlConfiguration.loadConfiguration(FILE);
            defaultMode = parse(yaml.getString("default-mode"), LOCKED);
            MODES.clear();
            final ConfigurationSection plugins = yaml.getConfigurationSection("plugins");
            if (plugins != null) {
                for (final String key : plugins.getKeys(false)) {
                    MODES.put(key, parse(plugins.getString(key), defaultMode));
                }
            }
            warnForeignReads = yaml.getBoolean("warn-foreign-reads", false);
            watchdogSeconds = yaml.getInt("watchdog-seconds", 10);
            for (final String key : new String[] {"threads", "section-shift", "merge-radius", "min-parallel", "stats-interval", "dense-grid-threshold", "dense-grid-cell",
                "split-mode", "split-min-entities", "split-budget-percent", "split-types",
                "parallel-spawning", "parallel-tracking", "parallel-chunk-ticks", "instant-portals",
                "portal-view", "portal-view-light", "portal-view-depth", "portal-view-detailed", "portal-view-range",
                "auto-mode", "auto-native", "hotspots", "throttle-farms", "throttle-start-mspt", "throttle-max"}) {
                if (!yaml.contains(key)) continue;
                try {
                    apply(key, String.valueOf(yaml.get(key)));
                } catch (final IllegalArgumentException ex) {
                    LOGGER.warn("{}: {}", FILE, ex.getMessage());
                }
            }
        } catch (final Throwable t) {
            LOGGER.warn("Could not load {}, using defaults", FILE, t);
        }
    }

    public static Map<String, Integer> modes() {
        return java.util.Collections.unmodifiableMap(MODES);
    }
}
