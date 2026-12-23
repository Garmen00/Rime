package vt;

import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class VanishTest extends JavaPlugin implements Listener {
    final AtomicInteger joins = new AtomicInteger(), quits = new AtomicInteger(), moves = new AtomicInteger(), damages = new AtomicInteger(),
        targets = new AtomicInteger(), echoes = new AtomicInteger();
    ServerPlayer a, b;

    @Override public void onEnable() { getServer().getPluginManager().registerEvents(this, this); }

    boolean isA(Object o) { return o instanceof Player p && p.getName().equals("VanishA"); }
    @EventHandler public void on(PlayerJoinEvent e) { if (isA(e.getPlayer())) joins.incrementAndGet(); }
    @EventHandler public void on(PlayerQuitEvent e) { if (isA(e.getPlayer())) { quits.incrementAndGet(); denyAll(e.getPlayer()); } }

    /** What a permission plugin does on quit: swap in a permissible that denies everything. */
    void denyAll(Player player) {
        try {
            java.lang.reflect.Field field = org.bukkit.craftbukkit.entity.CraftHumanEntity.class.getDeclaredField("perm");
            field.setAccessible(true);
            field.set(player, new org.bukkit.permissions.PermissibleBase(player) {
                @Override public boolean hasPermission(String name) { return false; }
                @Override public boolean hasPermission(org.bukkit.permissions.Permission perm) { return false; }
                @Override public boolean isOp() { return false; }
            });
        } catch (Throwable t) { getLogger().warning("denyAll failed: " + t); }
    }
    final AtomicInteger pluginTp = new AtomicInteger();
    @EventHandler public void on(PlayerMoveEvent e) { if (isA(e.getPlayer())) moves.incrementAndGet(); }
    @EventHandler public void on(EntityDamageEvent e) { if (isA(e.getEntity())) damages.incrementAndGet(); }
    @EventHandler public void on(EntityTargetEvent e) { if (isA(e.getTarget())) targets.incrementAndGet(); }

    ServerPlayer fake(String name, double x) {
        MinecraftServer server = MinecraftServer.getServer();
        ServerLevel level = server.overworld();
        GameProfile profile = new GameProfile(UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes()), name);
        ServerPlayer player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        connection.channel = new EmbeddedChannel();
        connection.address = new InetSocketAddress("127.0.0.1", 0);
        server.getPlayerList().placeNewPlayer(connection, player, CommonListenerCookie.createInitial(profile, false));
        player.teleportTo(level, x, 201, 3000, java.util.Set.of(), 0, 0, true);
        return player;
    }

    void check(String name, boolean ok) { getLogger().info("VTEST " + (ok ? "PASS " : "FAIL ") + name); }

    void lists(String phase, boolean visible) {
        Player pa = a.getBukkitEntity(), pb = b.getBukkitEntity();
        World w = pb.getWorld();
        UUID id = a.getUUID();
        int expected = visible ? 2 : 1;
        check(phase + " getOnlinePlayers", Bukkit.getOnlinePlayers().size() == expected);
        check(phase + " getPlayer(uuid)", (Bukkit.getPlayer(id) != null) == visible);
        check(phase + " getPlayerExact", (Bukkit.getPlayerExact("VanishA") != null) == visible);
        check(phase + " getPlayer(prefix)", (Bukkit.getPlayer("Vanish") != null) == visible);
        check(phase + " getEntity(uuid)", (Bukkit.getEntity(id) != null) == visible && (w.getEntity(id) != null) == visible);
        check(phase + " World.getPlayers", w.getPlayers().contains(pa) == visible && w.getPlayerCount() == expected);
        check(phase + " World.getEntities", w.getEntities().contains(pa) == visible && w.getEntitiesByClass(Player.class).contains(pa) == visible);
        check(phase + " getNearbyEntities", w.getNearbyEntities(pa.getLocation(), 5, 5, 5).contains(pa) == visible);
        check(phase + " other player canSee", pb.canSee(pa) == visible);
        check(phase + " sees self", pa.canSee(pa));
        check(phase + " isOnline(offline player)", Bukkit.getOfflinePlayer(id).isOnline() == visible);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equals("vtestecho")) { echoes.incrementAndGet(); return true; }
        if (command.getName().equals("tp")) { pluginTp.incrementAndGet(); return true; }
        World w = Bukkit.getWorlds().get(0);
        w.getChunkAt(0, 187).addPluginChunkTicket(this);
        for (int x = -6; x <= 6; x++) for (int z = 2994; z <= 3006; z++) w.getBlockAt(x, 200, z).setType(org.bukkit.Material.STONE);
        a = fake("VanishA", 0.5);
        b = fake("WatchB", 4.5);
        a.getBukkitEntity().setOp(true);
        b.getBukkitEntity().setOp(true);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            check("join event seen for normal login", joins.get() == 1);
            lists("visible", true);
            Bukkit.dispatchCommand(a.getBukkitEntity(), "vtestecho");
            check("plugin command works when visible", echoes.get() == 1);
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "vanish VanishA");
            check("plugins got a quit event on vanish", quits.get() == 1);
            lists("vanished", false);
            getLogger().info("VTEST STATE vanished");
            Zombie z = (Zombie) w.spawnEntity(new Location(w, 2.5, 201, 3000.5), EntityType.ZOMBIE);
            b.getBukkitEntity().teleport(new Location(w, 300, 201, 3000));
            int movesBefore = moves.get(), damagesBefore = damages.get();
            Bukkit.getPluginManager().callEvent(new PlayerMoveEvent(a.getBukkitEntity(), a.getBukkitEntity().getLocation(), a.getBukkitEntity().getLocation()));
            Bukkit.dispatchCommand(a.getBukkitEntity(), "vtestecho");
            check("plugin command blocked while vanished", echoes.get() == 1);
            Player pa = a.getBukkitEntity(), pb = b.getBukkitEntity();
            check("permissions back after the plugin stripped them", pa.hasPermission("minecraft.command.gamemode") && pa.isOp());
            Bukkit.dispatchCommand(pa, "gamemode creative");
            check("vanished player can change gamemode", pa.getGameMode() == org.bukkit.GameMode.CREATIVE);
            Bukkit.dispatchCommand(pb, "tp VanishA");
            check("plugin-owned /tp reaches the plugin for a visible player", pluginTp.get() == 1);
            Bukkit.dispatchCommand(pa, "tp WatchB");
            check("vanished player's /tp runs the vanilla command, not the plugin's", pluginTp.get() == 1 && pa.getLocation().distance(pb.getLocation()) < 0.5);
            Location before = pb.getLocation();
            Bukkit.dispatchCommand(pb, "minecraft:tp VanishA");
            check("another player cannot /tp to the vanished player", pb.getLocation().distance(before) < 0.01);
            Bukkit.dispatchCommand(pb, "minecraft:tp @a[name=VanishA] 0 250 3000");
            check("another player's selector does not move the vanished player", pa.getLocation().getY() < 240);
            check("vanished name not suggested to another player", !b.createCommandSourceStack().getOnlinePlayerNames().contains("VanishA")
                && a.createCommandSourceStack().getOnlinePlayerNames().contains("VanishA"));
            Bukkit.dispatchCommand(pa, "gamemode survival");
            a.teleportTo(a.level(), 0.5, 201, 3000, java.util.Set.of(), 0, 0, true);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                a.hurtServer(a.level(), a.damageSources().magic(), 1.0f);
                check("no damage event for vanished player", damages.get() == damagesBefore);
                check("no move event for vanished player", moves.get() == movesBefore);
                check("zombie 2 blocks away does not target vanished player", z.getTarget() == null && targets.get() == 0);
                check("vanished player took the damage", a.getHealth() < a.getMaxHealth());
                z.remove();
                b.getBukkitEntity().teleport(new Location(w, 4.5, 201, 3000));
                denyAll(a.getBukkitEntity());
                Bukkit.dispatchCommand(a.getBukkitEntity(), "vanish");
                check("vanished player can unvanish with /vanish, even with all permissions stripped", Bukkit.getPlayer(a.getUUID()) != null);
                check("plugins got a join event on unvanish", joins.get() == 2);
                lists("visible again", true);
                getLogger().info("VTEST STATE visible");
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "vanish VanishA");
                    getLogger().info("VTEST STATE vanished-for-restart");
                }, 200L);
            }, 300L);
        }, 40L);
        return true;
    }
}
