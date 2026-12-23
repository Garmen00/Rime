package dev.ducky.rime;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chooses the mode of plugins the admin has not set one for: a look into the jar at startup, then what happens at runtime.
 * It only ever moves a plugin to a safer mode. Results are kept until the plugin's version changes.
 */
public final class RimePlugins {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");
    private static final File FILE = new File("config", "rime-auto-modes.yml");
    private static final int ERRORS = 5, WRITES_PER_MINUTE = 50;
    public static volatile boolean AUTO = true, NATIVE = false;

    private record Choice(int mode, String reason, String version) {}
    private static final Map<String, Choice> CHOICES = new ConcurrentHashMap<>();
    /** Errors per plugin that only happened on region threads so far. */
    private static final Map<String, AtomicInteger> FAILED = new ConcurrentHashMap<>();
    private static final Set<String> ALSO_ON_MAIN = ConcurrentHashMap.newKeySet();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> WRITES = new java.util.HashMap<>();
    private record Found(String plugin, int mode, String reason, String version) {}
    private static final ConcurrentLinkedQueue<Found> FOUND = new ConcurrentLinkedQueue<>();
    private static boolean started;

    private RimePlugins() {}

    /** The automatic mode, or -1. */
    static int mode(final String plugin) {
        if (!AUTO) return -1;
        final Choice choice = CHOICES.get(plugin);
        return choice == null ? -1 : choice.mode;
    }

    static String reason(final String plugin) {
        if (RimeConfig.modes().containsKey(plugin)) return "set by you";
        final Choice choice = AUTO ? CHOICES.get(plugin) : null;
        return choice == null ? "default" : "automatic: " + choice.reason;
    }

    /** Main thread, once per tick. */
    static void tick() {
        if (!AUTO) return;
        if (!started) {
            started = true;
            start();
        }
        boolean changed = false;
        for (Found found; (found = FOUND.poll()) != null;) changed |= choose(found);
        if (MinecraftServer.currentTick % 1200 == 0) changed |= writes();
        if (changed) save();
    }

    private static boolean choose(final Found found) {
        if (RimeConfig.modes().containsKey(found.plugin) || RimeConfig.mode(found.plugin) == found.mode) return false;
        CHOICES.put(found.plugin, new Choice(found.mode, found.reason, found.version));
        LOGGER.info("{} now runs {}: {}", found.plugin, RimeConfig.modeName(found.mode), found.reason);
        return true;
    }

    // ---------------------------------------------------------------- startup

    private static void start() {
        final YamlConfiguration yaml = FILE.exists() ? YamlConfiguration.loadConfiguration(FILE) : new YamlConfiguration();
        final List<Plugin> scan = new ArrayList<>();
        for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            final String key = plugin.getName().replace('.', '_'), version = plugin.getPluginMeta().getVersion();
            if (yaml.contains(key) && version.equals(yaml.getString(key + ".version"))) {
                try {
                    CHOICES.put(plugin.getName(), new Choice(RimeConfig.parseStrict(yaml.getString(key + ".mode")), yaml.getString(key + ".reason", "earlier result"), version));
                    continue;
                } catch (final IllegalArgumentException ignored) {
                }
            }
            scan.add(plugin);
        }
        final Thread thread = new Thread(() -> scan.forEach(RimePlugins::scan), "Rime Plugin Scan");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private static void scan(final Plugin plugin) {
        try {
            final File file = new File(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            boolean sections = false, folia = false;
            try (JarFile jar = new JarFile(file)) {
                for (final var entries = jar.entries(); entries.hasMoreElements() && !sections;) {
                    final JarEntry entry = entries.nextElement();
                    if (entry.getName().equals("plugin.yml") || entry.getName().equals("paper-plugin.yml")) {
                        try (InputStream in = jar.getInputStream(entry)) {
                            folia |= new String(in.readAllBytes(), StandardCharsets.UTF_8).matches("(?s).*(^|\\n)folia-supported:\\s*['\"]?true.*");
                        }
                    }
                    if (!entry.getName().endsWith(".class") || entry.getSize() > 4_000_000L) continue;
                    try (InputStream in = jar.getInputStream(entry)) {
                        final String code = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1); // class names are plain text in there
                        sections = code.contains("net/minecraft/world/level/chunk/LevelChunkSection") || code.contains("net/minecraft/world/level/chunk/PalettedContainer");
                    }
                }
            }
            final String version = plugin.getPluginMeta().getVersion();
            if (sections) FOUND.add(new Found(plugin.getName(), RimeConfig.SYNC_ONLY, "changes chunk data directly, past Rime's checks", version));
            else if (folia && NATIVE) FOUND.add(new Found(plugin.getName(), RimeConfig.NATIVE, "its author marks it as made for region threads", version));
        } catch (final Throwable t) {
            LOGGER.debug("Could not look into {}", plugin.getName(), t);
        }
    }

    // ---------------------------------------------------------------- runtime

    /** An event handler threw. */
    public static void failed(final Plugin plugin, final Event event, final Throwable thrown) {
        if (!AUTO || !Rime.ENABLED) return;
        Throwable cause = thrown;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        final String name = plugin.getName(), error = name + "/" + event.getEventName() + "/" + cause.getClass().getName();
        if (!Rime.onRegionThread()) { // happens without threads too: a normal bug
            ALSO_ON_MAIN.add(error);
            return;
        }
        final boolean threading = threading(cause);
        if (!threading && ALSO_ON_MAIN.contains(error)) return;
        final int count = FAILED.computeIfAbsent(name, key -> new AtomicInteger()).incrementAndGet();
        if (!threading && count < ERRORS) return;
        FAILED.remove(name);
        final int mode = RimeConfig.mode(name);
        final String what = cause.getClass().getSimpleName() + " in " + event.getEventName();
        if (RimeConfig.modes().containsKey(name) || mode == RimeConfig.SYNC_ONLY) {
            if (WARNED.add(name)) {
                LOGGER.warn(mode == RimeConfig.SYNC_ONLY ? "{} still fails on region threads although it runs alone ({}). It is probably not made for this server version."
                    : "{} fails on region threads ({}). You set its mode yourself, so it stays; /rime mode {} sync-only is safer.", name, what, name);
            }
            return;
        }
        FOUND.add(new Found(name, mode == RimeConfig.NATIVE ? RimeConfig.LOCKED : RimeConfig.SYNC_ONLY, what + " on a region thread", plugin.getPluginMeta().getVersion()));
    }

    /** Errors that point to threads by themselves. */
    private static boolean threading(final Throwable cause) {
        if (cause instanceof java.util.ConcurrentModificationException) return true;
        final String text = cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(java.util.Locale.ROOT);
        return cause instanceof IllegalStateException && (text.contains("async") || text.contains("main thread") || text.contains("off-main") || text.contains("synchronously"));
    }

    /** Plugins that keep writing far outside their region pause everybody each time anyway. */
    private static boolean writes() {
        boolean changed = false;
        for (final var entry : Rime.VIOLATIONS.entrySet()) {
            if (!entry.getKey().endsWith("/write")) continue;
            final String name = entry.getKey().substring(0, entry.getKey().length() - "/write".length());
            final long total = entry.getValue().get(), made = total - WRITES.getOrDefault(name, 0L);
            WRITES.put(name, total);
            final Plugin plugin = Bukkit.getPluginManager().getPlugin(name);
            if (made >= WRITES_PER_MINUTE && plugin != null && RimeConfig.mode(name) != RimeConfig.SYNC_ONLY) {
                changed |= choose(new Found(name, RimeConfig.SYNC_ONLY, made + " changes outside its region in a minute", plugin.getPluginMeta().getVersion()));
            }
        }
        return changed;
    }

    /** The admin chose a mode: forget the automatic one. */
    static void forget(final String plugin) {
        FAILED.remove(plugin);
        WARNED.remove(plugin);
        if (CHOICES.remove(plugin) != null) save();
    }

    private static void save() {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("Modes Rime chose by itself. Delete an entry to have it checked again; to decide yourself, use /rime mode."));
        for (final Map.Entry<String, Choice> entry : CHOICES.entrySet()) {
            final String key = entry.getKey().replace('.', '_');
            yaml.set(key + ".mode", RimeConfig.modeName(entry.getValue().mode));
            yaml.set(key + ".reason", entry.getValue().reason);
            yaml.set(key + ".version", entry.getValue().version);
        }
        try {
            yaml.save(FILE);
        } catch (final Exception ex) {
            LOGGER.warn("Could not save {}", FILE, ex);
        }
    }
}
