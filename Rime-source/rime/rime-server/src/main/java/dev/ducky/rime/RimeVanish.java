package dev.ducky.rime;

import java.io.File;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Built-in vanish. A vanished player
 *  - is not sent to other clients (entity, tab list, server list count, join/quit/death messages);
 *  - is left out of the Bukkit player and entity lookups;
 *  - causes no Bukkit events, so plugins neither see nor log what the player does;
 *  - is not targeted by mobs, does not affect spawning, sleeping or collisions.
 * Plugins that read the network channel or server internals directly are out of reach.
 */
public final class RimeVanish {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");
    private static final File FILE = new File("config", "rime-vanished.txt");
    private static final Set<UUID> VANISHED = ConcurrentHashMap.newKeySet();
    /** Fast check for every hook: false while nobody is vanished. */
    public static volatile boolean any;

    private static final String[] ACCESSORS = {"getPlayer", "getEntity", "getWhoClicked", "getDamager", "getTarget", "getAttacker", "getKiller"};
    private static final Map<Class<?>, MethodHandle[]> EVENT_ACCESSORS = new ConcurrentHashMap<>();

    static {
        try {
            if (FILE.exists()) {
                for (final String line : Files.readAllLines(FILE.toPath())) {
                    if (!line.isBlank()) VANISHED.add(UUID.fromString(line.trim()));
                }
            }
        } catch (final Throwable t) {
            LOGGER.warn("Could not read {}", FILE, t);
        }
        any = !VANISHED.isEmpty();
    }

    private RimeVanish() {}

    private static void save() {
        try {
            FILE.getParentFile().mkdirs();
            final List<String> lines = new ArrayList<>();
            for (final UUID id : VANISHED) lines.add(id.toString());
            Files.write(FILE.toPath(), lines);
        } catch (final Throwable t) {
            LOGGER.warn("Could not save {}", FILE, t);
        }
    }

    public static boolean is(final UUID id) {
        return any && VANISHED.contains(id);
    }

    public static boolean is(final net.minecraft.world.entity.Entity entity) {
        return any && entity instanceof ServerPlayer && VANISHED.contains(entity.getUUID());
    }

    public static boolean is(final Object bukkitEntity) {
        return any && bukkitEntity instanceof org.bukkit.entity.Player player && VANISHED.contains(player.getUniqueId());
    }

    /** Copy of the collection without vanished players. Only call when {@link #any} is true. */
    public static <T> List<T> filter(final Collection<T> entities) {
        final List<T> out = new ArrayList<>(entities.size());
        for (final T entity : entities) {
            if (entity instanceof net.minecraft.world.entity.Entity nms ? !is(nms) : !is((Object) entity)) out.add(entity);
        }
        return out;
    }

    /** Selector results for a command source: players do not find vanished players other than themselves. */
    public static <T extends net.minecraft.world.entity.Entity> List<T> filterFor(final net.minecraft.commands.CommandSourceStack source, final List<T> found) {
        if (!any || !(source.getEntity() instanceof ServerPlayer viewer)) return found; // console and command blocks see everyone
        final List<T> out = new ArrayList<>(found.size());
        for (final T entity : found) {
            if (entity == viewer || !is(entity)) out.add(entity);
        }
        return out;
    }

    private static MethodHandle[] accessors(final Class<?> type) {
        final List<MethodHandle> handles = new ArrayList<>();
        for (final String name : ACCESSORS) {
            try {
                final Method method = type.getMethod(name);
                if (!Modifier.isPublic(method.getModifiers()) || method.getReturnType().isPrimitive()) continue;
                method.setAccessible(true);
                handles.add(MethodHandles.lookup().unreflect(method));
            } catch (final Throwable ignored) {
                // the event has no such accessor
            }
        }
        return handles.toArray(new MethodHandle[0]);
    }

    /** True if the event involves a vanished player and must not reach plugins. Clears broadcast messages. */
    public static boolean hides(final Event event) {
        for (final MethodHandle handle : EVENT_ACCESSORS.computeIfAbsent(event.getClass(), RimeVanish::accessors)) {
            final Object subject;
            try {
                subject = handle.invoke(event);
            } catch (final Throwable t) {
                continue;
            }
            if (!is(subject)) continue;
            // the server broadcasts these messages itself after the event
            if (event instanceof org.bukkit.event.player.PlayerJoinEvent join) join.joinMessage(null);
            else if (event instanceof org.bukkit.event.player.PlayerQuitEvent quit) quit.quitMessage(null);
            else if (event instanceof org.bukkit.event.entity.PlayerDeathEvent death) death.deathMessage(null);
            else if (event instanceof org.bukkit.event.player.PlayerAdvancementDoneEvent done) done.message(null);
            return true;
        }
        return false;
    }

    private static Component yellow(final String key, final ServerPlayer player) {
        return Component.translatable(key, player.getDisplayName()).withStyle(ChatFormatting.YELLOW);
    }

    /** Main thread only. Plugins get a normal quit, players see the normal leave message. */
    public static void vanish(final ServerPlayer player) {
        if (VANISHED.contains(player.getUUID())) return;
        final MinecraftServer server = player.level().getServer();
        final CraftPlayer bukkit = player.getBukkitEntity();
        final Component message = yellow("multiplayer.player.left", player);
        final org.bukkit.event.player.PlayerQuitEvent quit = new org.bukkit.event.player.PlayerQuitEvent(bukkit,
            io.papermc.paper.adventure.PaperAdventure.asAdventure(message), org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED);
        server.server.getPluginManager().callEvent(quit);
        VANISHED.add(player.getUUID());
        any = true;
        save();
        for (final ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other == player) continue;
            other.getBukkitEntity().rimeSetVisible(bukkit, false);
            if (quit.quitMessage() != null) other.sendSystemMessage(io.papermc.paper.adventure.PaperAdventure.asVanilla(quit.quitMessage()));
        }
        bukkit.setAffectsSpawning(false);
        bukkit.setSleepingIgnored(true);
        bukkit.setCollidable(false);
        ensurePermissions(player);
        LOGGER.info("{} vanished", player.getScoreboardName());
    }

    /** Main thread only. Plugins get a join event, players see the normal join message. */
    public static void unvanish(final ServerPlayer player) {
        if (!VANISHED.remove(player.getUUID())) return;
        any = !VANISHED.isEmpty();
        save();
        final MinecraftServer server = player.level().getServer();
        final CraftPlayer bukkit = player.getBukkitEntity();
        bukkit.setAffectsSpawning(true);
        bukkit.setSleepingIgnored(false);
        bukkit.setCollidable(true);
        final org.bukkit.event.player.PlayerJoinEvent join = new org.bukkit.event.player.PlayerJoinEvent(bukkit,
            io.papermc.paper.adventure.PaperAdventure.asAdventure(yellow("multiplayer.player.joined", player)));
        server.server.getPluginManager().callEvent(join);
        for (final ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other == player) continue;
            other.getBukkitEntity().rimeSetVisible(bukkit, true);
            if (join.joinMessage() != null) other.sendSystemMessage(io.papermc.paper.adventure.PaperAdventure.asVanilla(join.joinMessage()));
        }
        LOGGER.info("{} is visible again", player.getScoreboardName());
    }

    /**
     * Permission plugins react to the quit event by replacing the player's permissions with a set that denies
     * everything. A vanished player falls back to the server's own rules: ops may use op commands.
     */
    public static void ensurePermissions(final ServerPlayer player) {
        if (!VANISHED.contains(player.getUUID())) return;
        final CraftPlayer bukkit = player.getBukkitEntity();
        final boolean replaced = bukkit.rimeResetPermissions();
        if (replaced) player.level().getServer().getCommands().sendCommands(player); // the client's command list depends on permissions
    }

    /** Name suggestions for a command source: players are not offered vanished players other than themselves. */
    public static Collection<String> filterNames(final net.minecraft.world.entity.Entity source, final Collection<String> names) {
        if (!any || !(source instanceof ServerPlayer viewer)) return names;
        final List<String> hidden = online(viewer.level().getServer());
        hidden.remove(viewer.getScoreboardName());
        if (hidden.isEmpty()) return names;
        final List<String> out = new ArrayList<>(names);
        out.removeAll(hidden);
        return out;
    }

    /**
     * A vanished player typed a command that a plugin has taken over (/tp and /gamemode with EssentialsX).
     * Runs the vanilla command of the same name instead, if there is one.
     */
    public static boolean runVanilla(final net.minecraft.commands.CommandSourceStack source, final String label, final String[] args) {
        final String name = label.contains(":") ? label.substring(label.indexOf(':') + 1) : label;
        final net.minecraft.commands.Commands commands = source.getServer().getCommands();
        if (commands.getDispatcher().getRoot().getChild("minecraft:" + name) == null) return false;
        commands.performPrefixedCommand(source, "minecraft:" + name + (args.length == 0 ? "" : " " + String.join(" ", args)));
        return true;
    }

    /** Names of vanished players that are online. */
    public static List<String> online(final MinecraftServer server) {
        final List<String> names = new ArrayList<>();
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (VANISHED.contains(player.getUUID())) names.add(player.getScoreboardName());
        }
        return names;
    }
}
