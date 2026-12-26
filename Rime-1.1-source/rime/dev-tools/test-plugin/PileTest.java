package pt;

import java.util.Random;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

public final class PileTest extends JavaPlugin {
    static final EntityType[] MIX = {EntityType.COW, EntityType.ZOMBIE, EntityType.CHICKEN, EntityType.VILLAGER};

    int penX0, penZ0, penSize;
    void stats(World w, String label) {
        int living = 0, outside = 0; double sx = 0, sz = 0, sxx = 0, szz = 0, minX = 1e9, maxX = -1e9, minZ = 1e9, maxZ = -1e9, maxY = -1e9;
        for (Entity e : w.getEntities()) if (e instanceof LivingEntity) {
            living++;
            double x = e.getLocation().getX(), z = e.getLocation().getZ(), y = e.getLocation().getY();
            sx += x; sz += z; sxx += x * x; szz += z * z; minX = Math.min(minX, x); maxX = Math.max(maxX, x); minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z); maxY = Math.max(maxY, y);
            if (x < penX0 + 1 || x > penX0 + penSize - 1 || z < penZ0 + 1 || z > penZ0 + penSize - 1) outside++;
        }
        double n = Math.max(1, living);
        getLogger().info(String.format("PILE %s tick=%d living=%d outside=%d sdX=%.2f sdZ=%.2f x=[%.1f..%.1f] z=[%.1f..%.1f] maxY=%.1f", label, Bukkit.getCurrentTick(), living, outside,
            Math.sqrt(Math.max(0, sxx / n - (sx / n) * (sx / n))), Math.sqrt(Math.max(0, szz / n - (sz / n) * (sz / n))), minX, maxX, minZ, maxZ, maxY));
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        World w = Bukkit.getWorlds().get(0);
        if (command.getName().equals("pilechurn")) { // unload and reload one random pen chunk every 2s, so entity storage is rebuilt while mobs move in
            final Random r = new Random(7);
            new BukkitRunnable() { int n; @Override public void run() {
                final int cx = (penX0 >> 4) + r.nextInt(penSize >> 4), cz = (penZ0 >> 4) + r.nextInt(penSize >> 4);
                w.getChunkAt(cx, cz).removePluginChunkTicket(PileTest.this);
                Bukkit.getScheduler().runTaskLater(PileTest.this, () -> w.getChunkAt(cx, cz).addPluginChunkTicket(PileTest.this), 200);
                if (++n % 100 == 0) getLogger().info("CHURN " + n + " loaded=" + w.getLoadedChunks().length + " entities=" + w.getEntityCount());
            } }.runTaskTimer(this, 40, 20);
            return true;
        }
        if (command.getName().equals("pilecount")) { stats(w, "count"); return true; }
        if (command.getName().equals("pileeggs")) { // eggs dropped into the vine pen at a steady rate, like laying
            final int perTick = Integer.parseInt(args[0]);
            final Random r = new Random(7);
            new BukkitRunnable() {
                @Override public void run() {
                    for (int i = 0; i < perTick; i++) w.dropItem(new Location(w, 1.2 + r.nextDouble() * 3.6, 201.2, 2993.2 + r.nextDouble() * 3.6), new org.bukkit.inventory.ItemStack(Material.EGG));
                }
            }.runTaskTimer(this, 1L, 1L);
            return true;
        }
        if (command.getName().equals("pileeggtime")) { // make every chicken lay within the next n ticks
            int n = Integer.parseInt(args[0]); Random r = new Random(5); int done = 0;
            for (Entity e : w.getEntities()) if (e instanceof org.bukkit.entity.Chicken c) { c.setEggLayTime(1 + r.nextInt(n)); done++; }
            getLogger().info("PILE egg time set on " + done);
            return true;
        }
        if (command.getName().equals("pilelove")) { // put n adult chickens in love
            int n = Integer.parseInt(args[0]), done = 0;
            for (Entity e : w.getEntities()) if (e instanceof org.bukkit.entity.Chicken c && c.isAdult() && done < n) { c.setLoveModeTicks(600); done++; }
            getLogger().info("PILE love set on " + done);
            return true;
        }
        if (command.getName().equals("pilebabies")) {
            int babies = 0, adults = 0, inLove = 0, sheep = 0;
            for (Entity e : w.getEntities()) {
                if (e instanceof org.bukkit.entity.Chicken c) { if (c.isAdult()) adults++; else babies++; if (c.isLoveMode()) inLove++; }
                if (e instanceof org.bukkit.entity.Sheep) sheep++;
            }
            int grass = 0, dirt = 0, other = 0;
            for (int x = 32; x < 48; x++) for (int z = 2992; z < 3008; z++) {
                Material m = w.getBlockAt(x, 200, z).getType();
                if (m == Material.GRASS_BLOCK) grass++; else if (m == Material.DIRT) dirt++; else other++;
            }
            getLogger().info("PILE babies tick=" + Bukkit.getCurrentTick() + " adults=" + adults + " babies=" + babies + " inLove=" + inLove + " sheep=" + sheep
                + " grass=" + grass + " dirt=" + dirt + " otherFloor=" + other);
            return true;
        }
        if (command.getName().equals("pilesheep")) { // 16x16 grass pen next to the vine pen, n sheep
            int n = Integer.parseInt(args[0]);
            for (int x = 31; x <= 48; x++) for (int z = 2991; z <= 3008; z++) {
                boolean wall = x == 31 || z == 2991 || x == 48 || z == 2008 + 1000;
                wall = x == 31 || z == 2991 || x == 48 || z == 3008;
                w.getBlockAt(x, 200, z).setType(wall ? Material.STONE : Material.GRASS_BLOCK, false);
                for (int y = 201; y <= 203; y++) w.getBlockAt(x, y, z).setType(wall ? Material.GLASS : Material.AIR, false);
                w.getBlockAt(x, 204, z).setType(Material.GLASS, false);
            }
            Random r = new Random(3);
            for (int i = 0; i < n; i++) w.spawnEntity(new Location(w, 32.2 + r.nextDouble() * 15.6, 201, 2992.2 + r.nextDouble() * 15.6), EntityType.SHEEP);
            getLogger().info("PILE sheep spawned " + n);
            return true;
        }
        if (command.getName().equals("pileitems")) {
            int items = 0; long eggs = 0;
            for (Entity e : w.getEntities()) if (e instanceof org.bukkit.entity.Item it) { items++; eggs += it.getItemStack().getAmount(); }
            getLogger().info("PILE items tick=" + Bukkit.getCurrentTick() + " itemEntities=" + items + " eggs=" + eggs);
            return true;
        }
        if (command.getName().equals("pilecountold")) {
            int living = 0; double sx = 0, sz = 0, sxx = 0, szz = 0; java.util.Map<EntityType, Integer> types = new java.util.TreeMap<>();
            for (Entity e : w.getEntities()) if (e instanceof LivingEntity) {
                living++; types.merge(e.getType(), 1, Integer::sum);
                double x = e.getLocation().getX(), z = e.getLocation().getZ(); sx += x; sz += z; sxx += x * x; szz += z * z;
            }
            double n = Math.max(1, living);
            getLogger().info(String.format("PILE tick=%d living=%d types=%s meanX=%.2f meanZ=%.2f sdX=%.2f sdZ=%.2f", Bukkit.getCurrentTick(), living, types,
                sx / n, sz / n, Math.sqrt(Math.max(0, sxx / n - (sx / n) * (sx / n))), Math.sqrt(Math.max(0, szz / n - (sz / n) * (sz / n)))));
            return true;
        }
        // pile <count> <chunksPerSide> [type] [seed]
        final int count = Integer.parseInt(args[0]), side = Integer.parseInt(args[1]);
        final EntityType only = args.length > 2 && !args[2].equals("mix") ? EntityType.valueOf(args[2].toUpperCase()) : null;
        final Random random = new Random(args.length > 3 ? Long.parseLong(args[3]) : 42);
        final boolean point = args.length > 4 && args[4].equals("point");
        final int x0 = -16 * (side / 2), z0 = 2992 - 16 * (side / 2), size = 16 * side;
        penX0 = x0; penZ0 = z0; penSize = size;
        for (int cx = (x0 >> 4) - 1; cx <= ((x0 + size) >> 4) + 1; cx++) for (int cz = (z0 >> 4) - 1; cz <= ((z0 + size) >> 4) + 1; cz++) w.getChunkAt(cx, cz).addPluginChunkTicket(this);
        for (int x = x0; x < x0 + size; x++) for (int z = z0; z < z0 + size; z++) {
            boolean wall = x == x0 || z == z0 || x == x0 + size - 1 || z == z0 + size - 1;
            w.getBlockAt(x, 200, z).setType(Material.STONE, false);
            for (int y = 201; y <= 204; y++) w.getBlockAt(x, y, z).setType(wall ? Material.GLASS : Material.AIR, false);
            w.getBlockAt(x, 205, z).setType(Material.GLASS, false); // roof: no daylight burning
        }
        final boolean vines = args.length > 4 && args[4].equals("vine");
        if (vines) { // 4x4 pen, one block tall, every block filled with vines, like a cramming-proof farm
            for (int x = x0; x <= x0 + 5; x++) for (int z = z0; z <= z0 + 5; z++) {
                boolean wall = x == x0 || z == z0 || x == x0 + 5 || z == z0 + 5;
                w.getBlockAt(x, 202, z).setType(Material.GLASS, false);
                if (wall) { w.getBlockAt(x, 201, z).setType(Material.GLASS, false); continue; }
                org.bukkit.block.data.MultipleFacing vine = (org.bukkit.block.data.MultipleFacing) Material.VINE.createBlockData();
                vine.setFace(org.bukkit.block.BlockFace.UP, true);
                if (x == x0 + 1) vine.setFace(org.bukkit.block.BlockFace.WEST, true);
                if (x == x0 + 4) vine.setFace(org.bukkit.block.BlockFace.EAST, true);
                if (z == z0 + 1) vine.setFace(org.bukkit.block.BlockFace.NORTH, true);
                if (z == z0 + 4) vine.setFace(org.bukkit.block.BlockFace.SOUTH, true);
                w.getBlockAt(x, 201, z).setBlockData(vine, false);
            }
        }
        new BukkitRunnable() {
            int spawned;
            @Override public void run() {
                for (int i = 0; i < 2000 && spawned < count; i++, spawned++) {
                    Location loc = vines ? new Location(w, x0 + 1.2 + random.nextDouble() * 3.6, 201, z0 + 1.2 + random.nextDouble() * 3.6)
                        : point ? new Location(w, x0 + 8.5, 201, z0 + 8.5)
                        : new Location(w, x0 + 1.5 + random.nextDouble() * (size - 3), 201, z0 + 1.5 + random.nextDouble() * (size - 3));
                    w.spawnEntity(loc, only != null ? only : MIX[spawned % MIX.length]);
                }
                if (spawned >= count) {
                    getLogger().info("PILE spawned " + spawned); cancel();
                    for (int t : new int[] {20, 100, 300, 600, 1200}) Bukkit.getScheduler().runTaskLater(PileTest.this, () -> stats(w, "t+" + t), t);
                }
            }
        }.runTaskTimer(this, 1L, 1L);
        return true;
    }
}
