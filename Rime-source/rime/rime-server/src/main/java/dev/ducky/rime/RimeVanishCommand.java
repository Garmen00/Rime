package dev.ducky.rime;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.entity.CraftPlayer;

public final class RimeVanishCommand extends Command {

    public RimeVanishCommand() {
        super("vanish");
        this.setDescription("Hide from players and plugins");
        this.setUsage("/vanish [player|list]");
        this.setPermission("rime.vanish");
    }

    /** A vanished player can always see and run /vanish to come back, whatever a plugin did to their permissions. */
    @Override
    public boolean testPermissionSilent(final CommandSender target) {
        return (target instanceof CraftPlayer player && RimeVanish.is(player.getUniqueId())) || super.testPermissionSilent(target);
    }

    @Override
    public boolean execute(final CommandSender sender, final String label, final String[] args) {
        // A vanished player may always come back, whatever happened to their permissions meanwhile.
        final boolean selfReturn = args.length == 0 && sender instanceof CraftPlayer vanished && RimeVanish.is(vanished.getUniqueId());
        if (!selfReturn && !super.testPermissionSilent(sender)) {
            sender.sendMessage("You do not have permission to vanish other players.");
            return true;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
            final List<String> names = RimeVanish.online(server);
            sender.sendMessage(names.isEmpty() ? "Nobody online is vanished." : "Vanished: " + String.join(", ", names));
            return true;
        }
        final ServerPlayer target;
        if (args.length == 0) {
            if (!(sender instanceof CraftPlayer self)) {
                sender.sendMessage("Usage: /vanish <player>");
                return true;
            }
            target = self.getHandle();
        } else {
            target = server.getPlayerList().getPlayerByName(args[0]); // internal lookup: finds vanished players too
            if (target == null) {
                sender.sendMessage("No player named " + args[0] + " is online.");
                return true;
            }
        }
        final String name = target.getScoreboardName();
        if (RimeVanish.is(target.getUUID())) {
            RimeVanish.unvanish(target);
            sender.sendMessage(name + " is visible again. Plugins saw a join; rejoin if a plugin's permissions or data look wrong.");
        } else {
            RimeVanish.vanish(target);
            sender.sendMessage(name + " is vanished: hidden from players and plugins. Chat and plugin commands are off; vanilla commands such as /tp and /gamemode work.");
        }
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String alias, final String[] args) {
        final List<String> out = new ArrayList<>();
        if (args.length == 1 && sender.hasPermission("rime.vanish")) {
            out.add("list");
            for (final ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) out.add(player.getScoreboardName());
            out.removeIf(option -> !option.toLowerCase(java.util.Locale.ROOT).startsWith(args[0].toLowerCase(java.util.Locale.ROOT)));
        }
        return out;
    }
}
