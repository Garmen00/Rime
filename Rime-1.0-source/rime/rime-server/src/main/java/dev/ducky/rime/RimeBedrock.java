package dev.ducky.rime;

import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Finds out who plays on Bedrock Edition through Geyser. Uses its public API by name, so Geyser is not needed to build or run. */
public final class RimeBedrock {
    private static final Logger LOGGER = LoggerFactory.getLogger("Rime");
    private static final String[][] APIS = {
        {"Geyser-Spigot", "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"},
        {"floodgate", "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer"},
    };
    private static boolean warned;

    private RimeBedrock() {}

    /** Main thread. */
    public static boolean is(final ServerPlayer player) {
        if (player.rimeBedrock == null) player.rimeBedrock = detect(player);
        return player.rimeBedrock;
    }

    private static boolean detect(final ServerPlayer player) {
        final UUID uuid = player.getUUID();
        if (uuid.getMostSignificantBits() == 0L) return true; // Floodgate's ids
        final String brand = player.connection == null ? null : player.connection.clientBrand;
        if (brand != null && brand.toLowerCase(java.util.Locale.ROOT).contains("geyser")) return true;
        for (final String[] api : APIS) {
            final Plugin plugin = Bukkit.getPluginManager().getPlugin(api[0]);
            if (plugin == null || !plugin.isEnabled()) continue;
            try {
                final Class<?> type = Class.forName(api[1], true, plugin.getClass().getClassLoader());
                final Object instance = type.getMethod(api[2]).invoke(null);
                final Method check = type.getMethod(api[3], UUID.class);
                if (instance != null && Boolean.TRUE.equals(check.invoke(instance, uuid))) return true;
            } catch (final ReflectiveOperationException | LinkageError ex) {
                if (!warned) LOGGER.warn("Could not ask {} for Bedrock players", api[0], ex);
                warned = true;
            }
        }
        return false;
    }
}
