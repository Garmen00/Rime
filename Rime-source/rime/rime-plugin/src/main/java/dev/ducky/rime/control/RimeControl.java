package dev.ducky.rime.control;

import dev.ducky.rime.api.Hotspot;
import dev.ducky.rime.api.RegionInfo;
import dev.ducky.rime.api.RimeApi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

public final class RimeControl extends JavaPlugin {
    private static final List<String> SUBCOMMANDS = Arrays.asList("status", "hotspots", "regions", "plugins", "mode", "settings", "set", "reload", "autotune");
    private static final List<String> MODES = Arrays.asList("native", "locked", "sync-only");

    private RimeApi api;
    /** Cross-region writes per plugin at the last auto-tune check. */
    private final Map<String, Long> lastWrites = new HashMap<>();

    @Override
    public void onEnable() {
        this.api = RimeApi.get();
        if (this.api == null) {
            this.getLogger().severe("This server is not Rime. Disabling.");
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.saveDefaultConfig();
        // Scheduler tasks run on the main thread between ticks, where settings may change.
        this.getServer().getScheduler().runTaskTimer(this, this::autotune, 1200L, 1200L);
    }

    private void autotune() {
        if (Boolean.parseBoolean(this.api.settings().get("auto-mode"))) return; // the server does it itself
        final boolean enabled = this.getConfig().getBoolean("autotune.enabled", false);
        final long threshold = this.getConfig().getLong("autotune.writes-per-minute", 50);
        for (final Map.Entry<String, Long> entry : this.api.violations().entrySet()) {
            if (!entry.getKey().endsWith("/write")) continue;
            final String plugin = entry.getKey().substring(0, entry.getKey().length() - "/write".length());
            final long delta = entry.getValue() - this.lastWrites.getOrDefault(plugin, 0L);
            this.lastWrites.put(plugin, entry.getValue());
            if (delta < threshold || plugin.equals("server") || !this.api.mode(plugin).equals("locked")) continue;
            if (enabled) {
                this.api.setMode(plugin, "sync-only");
                this.getLogger().warning(plugin + " made " + delta + " cross-region writes in a minute. Moved it to sync-only.");
            } else {
                this.getLogger().warning(plugin + " made " + delta + " cross-region writes in a minute. Consider /rime mode " + plugin + " sync-only");
            }
        }
    }

    private static String ms(final long nanos) {
        return String.format(Locale.ROOT, "%.2f ms", nanos / 1_000_000.0);
    }

    @Override
    public boolean onCommand(final CommandSender sender, final Command command, final String label, final String[] args) {
        final String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "status": this.status(sender); break;
                case "hotspots": this.hotspots(sender); break;
                case "regions": this.regions(sender); break;
                case "plugins": this.plugins(sender); break;
                case "settings":
                    this.api.settings().forEach((key, value) -> sender.sendMessage(key + ": " + value));
                    break;
                case "mode":
                    if (args.length != 3) return this.usage(sender, "/rime mode <plugin> <native|locked|sync-only>");
                    final Plugin target = this.getServer().getPluginManager().getPlugin(args[1]);
                    if (target == null) return this.usage(sender, "No plugin named " + args[1]);
                    this.api.setMode(target.getName(), args[2]);
                    sender.sendMessage(target.getName() + " is now " + this.api.mode(target.getName()));
                    break;
                case "set":
                    if (args.length != 3) return this.usage(sender, "/rime set <setting> <value>");
                    this.api.set(args[1].toLowerCase(Locale.ROOT), args[2]);
                    sender.sendMessage(args[1] + " is now " + this.api.settings().get(args[1].toLowerCase(Locale.ROOT)));
                    break;
                case "reload":
                    this.api.reload();
                    this.reloadConfig();
                    sender.sendMessage("Reloaded config/rime.yml and RimeControl's config.");
                    break;
                case "autotune":
                    if (args.length != 2 || !(args[1].equals("on") || args[1].equals("off"))) return this.usage(sender, "/rime autotune <on|off>");
                    this.getConfig().set("autotune.enabled", args[1].equals("on"));
                    this.saveConfig();
                    sender.sendMessage("Auto-tuning is " + args[1]);
                    break;
                default:
                    return this.usage(sender, "/rime [" + String.join("|", SUBCOMMANDS) + "]");
            }
        } catch (final IllegalArgumentException | IllegalStateException ex) {
            sender.sendMessage("Rime: " + ex.getMessage());
        }
        return true;
    }

    private boolean usage(final CommandSender sender, final String text) {
        sender.sendMessage(text);
        return true;
    }

    private void status(final CommandSender sender) {
        if (!this.api.enabled()) {
            sender.sendMessage("Rime is disabled (-Drime.enabled=false).");
            return;
        }
        final Map<String, Long> c = this.api.counters();
        final long parallel = c.get("parallel-phases"), serial = c.get("serial-phases");
        final long total = Math.max(1, parallel + serial), div = Math.max(1, parallel);
        final long work = Math.max(1, c.get("work-regions"));
        sender.sendMessage("Rime: " + this.api.settings().get("threads") + " region threads, regions now: " + c.get("regions-now"));
        sender.sendMessage("Phases in parallel: " + (100 * parallel / total) + "% (" + parallel + " of " + total + "), average "
            + String.format(Locale.ROOT, "%.1f", c.get("regions-total") / (double) div) + " regions, " + ms(c.get("parallel-nanos") / div) + " each");
        sender.sendMessage("Work in the largest region: " + (100 * c.get("work-largest-region") / work) + "% (lower is better)");
        sender.sendMessage("Plugin lock: " + c.get("lock-waits") + " waits, " + ms(c.get("lock-wait-nanos")) + " in total");
        sender.sendMessage("World pauses: " + c.get("exclusive-sections") + ", deferred teleports: " + c.get("deferred")
            + ", chunk waits: " + c.get("worker-blocks"));
        if (c.containsKey("dense-grids-built")) {
            sender.sendMessage("Dense grid: " + c.get("dense-grids-built") + " grids built, " + c.get("dense-grid-queries") + " lookups, "
                + c.get("dense-grid-fallbacks") + " too wide for the grid");
        }
        if (c.containsKey("split-phases")) {
            final long phases = c.get("split-phases");
            sender.sendMessage("Split mode: " + phases + " ticks, " + (phases == 0 ? 0 : c.get("split-entities") / phases) + " mobs per tick in "
                + (phases == 0 ? 0 : c.get("split-lanes") / phases) + " slices, " + c.get("split-pauses") + " pauses for shared changes");
        }
        if (c.containsKey("spawn-searches")) {
            sender.sendMessage("Mob spawning: " + phase(c, "spawn") + ", " + c.get("spawn-searches") + " spots searched, " + c.get("spawn-hits") + " usable");
            final long all = Math.max(1, c.get("tracked-parallel") + c.get("tracked-main"));
            sender.sendMessage("Entity updates: " + phase(c, "track") + ", then " + (100 * c.get("tracked-parallel") / all) + "% of the mobs");
            sender.sendMessage("Chunk ticks: " + phase(c, "chunk"));
            sender.sendMessage("Portals: other side prepared " + c.get("portal-preloads") + " times");
            if (c.containsKey("portal-viewers")) sender.sendMessage("Portal view: " + c.get("portal-viewers") + " players looking, "
                + ms(c.get("portal-view-nanos") / Math.max(1, c.get("portal-view-ticks"))) + " per tick, " + ms(c.getOrDefault("portal-view-work-nanos", 0L) / Math.max(1, c.getOrDefault("portal-view-jobs", 1L))) + " per picture in the background, " + c.get("portal-view-blocks") + " fake blocks sent");
        }
        final Map<String, Long> violations = this.api.violations();
        sender.sendMessage("Cross-region accesses: " + (violations.isEmpty() ? "none" : violations.toString()));
    }

    private static String phase(final Map<String, Long> c, final String name) {
        return ms(c.get(name + "-phase-nanos") / Math.max(1, c.get(name + "-phase-ticks"))) + " per tick and world, parallel " + (100 * c.get(name + "-phase-parallel") / Math.max(1, c.get(name + "-phase-ticks"))) + "% of the time";
    }

    private void regions(final CommandSender sender) {
        final List<RegionInfo> regions = new ArrayList<>(this.api.regions());
        if (regions.isEmpty()) {
            sender.sendMessage("The last tick ran on the main thread (one region, or too little work).");
            return;
        }
        regions.sort((a, b) -> Long.compare(b.nanos(), a.nanos()));
        sender.sendMessage("Regions of the last tick, slowest first:");
        for (int i = 0; i < Math.min(10, regions.size()); i++) {
            final RegionInfo r = regions.get(i);
            sender.sendMessage(r.world() + " " + r.phase() + " around x=" + r.centerBlockX() + " z=" + r.centerBlockZ() + ": "
                + r.work() + " ticked, " + r.sections() + " sections, " + ms(r.nanos()));
        }
        if (regions.size() > 10) sender.sendMessage("... and " + (regions.size() - 10) + " more");
    }

    private void hotspots(final CommandSender sender) {
        final List<Hotspot> spots = this.api.hotspots(8);
        final Map<String, Long> times = this.api.pluginTimes();
        if (spots.isEmpty()) {
            sender.sendMessage("Nothing measured yet. Try again in a few seconds (needs /rime set hotspots true).");
            return;
        }
        sender.sendMessage("Average tick: " + ms(this.api.counters().get("average-tick-nanos")) + ". Most expensive chunks (thread time per tick, click to go there):");
        int rank = 0;
        for (final Hotspot spot : spots) {
            if (spot.total() < 10_000L && rank > 0) break;
            final StringBuilder parts = new StringBuilder();
            part(parts, "mobs", spot.entities());
            part(parts, "block entities", spot.blockEntities());
            part(parts, "redstone and fluids", spot.redstone());
            part(parts, "random ticks", spot.chunk());
            final String where = spot.x() + " " + spot.y() + " " + spot.z();
            final org.bukkit.World world = this.getServer().getWorld(spot.world());
            Component line = Component.text(++rank + ". " + ms(spot.total()) + " ", spot.total() > 5_000_000L ? NamedTextColor.RED : spot.total() > 1_000_000L ? NamedTextColor.YELLOW : NamedTextColor.GREEN)
                .append(Component.text(spot.world() + " " + where, NamedTextColor.AQUA));
            if (world != null) line = line.clickEvent(ClickEvent.runCommand("/minecraft:execute in " + world.getKey() + " run tp @s " + where));
            line = line.append(Component.text(" " + parts + (spot.contents().isEmpty() ? "" : " | " + spot.contents()), NamedTextColor.GRAY));
            if (spot.throttle() > 1) line = line.append(Component.text(" | slowed to 1/" + spot.throttle(), NamedTextColor.GOLD));
            sender.sendMessage(line);
        }
        final StringBuilder text = new StringBuilder();
        times.entrySet().stream().limit(5).forEach(entry -> text.append(text.isEmpty() ? "" : ", ").append(entry.getKey()).append(' ').append(ms(entry.getValue())));
        sender.sendMessage("Plugins: " + (text.isEmpty() ? "nothing worth mentioning" : text));
    }

    private static void part(final StringBuilder out, final String name, final long nanos) {
        if (nanos >= 10_000L) out.append(out.isEmpty() ? "" : ", ").append(name).append(' ').append(ms(nanos));
    }

    private void plugins(final CommandSender sender) {
        final Map<String, Long> violations = this.api.violations();
        for (final Plugin plugin : this.getServer().getPluginManager().getPlugins()) {
            final String name = plugin.getName();
            final long writes = violations.getOrDefault(name + "/write", 0L), reads = violations.getOrDefault(name + "/read", 0L);
            sender.sendMessage(name + ": " + this.api.mode(name) + " (" + this.api.modeReason(name) + ")"
                + (writes + reads == 0 ? "" : " (cross-region writes: " + writes + ", reads: " + reads + ")"));
        }
    }

    @Override
    public List<String> onTabComplete(final CommandSender sender, final Command command, final String alias, final String[] args) {
        final List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(SUBCOMMANDS);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("mode")) {
            for (final Plugin plugin : this.getServer().getPluginManager().getPlugins()) options.add(plugin.getName());
        } else if (args.length == 3 && args[0].equalsIgnoreCase("mode")) {
            options.addAll(MODES);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("set") && this.api != null) {
            options.addAll(this.api.settings().keySet());
        } else if (args.length == 2 && args[0].equalsIgnoreCase("autotune")) {
            options.addAll(Arrays.asList("on", "off"));
        }
        final String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(prefix));
        return options;
    }
}
