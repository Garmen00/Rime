package rt;

import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

public final class RimeTest extends JavaPlugin implements Listener {
    final AtomicInteger inside = new AtomicInteger(), concurrent = new AtomicInteger(), calls = new AtomicInteger(),
        regionCalls = new AtomicInteger(), exclusiveFail = new AtomicInteger(), writes = new AtomicInteger(), writeFail = new AtomicInteger();
    java.util.concurrent.locks.ReentrantReadWriteLock world;

    @Override public void onEnable() {
        try {
            world = (java.util.concurrent.locks.ReentrantReadWriteLock) Class.forName("dev.ducky.rime.Rime").getField("WORLD").get(null);
        } catch (Throwable t) { getLogger().warning("no Rime: " + t); }
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override public void onDisable() {
        getLogger().info("RESULT calls=" + calls + " regionCalls=" + regionCalls + " concurrent=" + concurrent
            + " exclusiveFail=" + exclusiveFail + " farWrites=" + writes + " farWriteFail=" + writeFail);
    }

    final java.util.concurrent.ConcurrentHashMap<Integer, AtomicInteger> pistons = new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicInteger chunkLoadEvents = new AtomicInteger(), regionChunkLoads = new AtomicInteger();

    @EventHandler public void onPiston(BlockPistonExtendEvent e) {
        pistons.computeIfAbsent(Math.floorDiv(e.getBlock().getX() + 250, 500), k -> new AtomicInteger()).incrementAndGet();
    }
    @EventHandler public void onChunk(ChunkLoadEvent e) { chunkLoadEvents.incrementAndGet(); }

    static long diamonds(ItemStack[] items) {
        long n = 0;
        for (ItemStack item : items) if (item != null && item.getType() == Material.DIAMOND) n += item.getAmount();
        return n;
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        long containers = 0, entities = 0;
        World w = Bukkit.getWorlds().get(0);
        for (Chunk c : w.getLoadedChunks()) {
            for (BlockState state : c.getTileEntities()) if (state instanceof Container container) containers += diamonds(container.getInventory().getContents());
        }
        for (Entity e : w.getEntities()) {
            if (e instanceof Item item) { if (item.getItemStack().getType() == Material.DIAMOND) entities += item.getItemStack().getAmount(); }
            else if (e instanceof InventoryHolder holder && !(e instanceof org.bukkit.entity.LivingEntity)) entities += diamonds(holder.getInventory().getContents());
        }
        getLogger().info("COUNT tick=" + Bukkit.getCurrentTick() + " diamonds=" + (containers + entities) + " (containers " + containers + ", entities " + entities
            + ") pistons=" + new java.util.TreeMap<>(pistons) + " chunkLoadEvents=" + chunkLoadEvents + " regionChunkLoads=" + regionChunkLoads);
        return true;
    }

    @EventHandler public void onMove(InventoryMoveItemEvent e) { hit(e.getSource().getLocation()); }
    @EventHandler public void onDeath(EntityDeathEvent e) { hit(e.getEntity().getLocation()); }
    @EventHandler public void onItem(ItemSpawnEvent e) { hit(e.getLocation()); }

    void hit(Location loc) {
        int n = calls.incrementAndGet();
        boolean region = Thread.currentThread().getName().startsWith("Rime Region");
        if (region) regionCalls.incrementAndGet();
        if (inside.incrementAndGet() > 1) concurrent.incrementAndGet();
        long end = System.nanoTime() + 20_000;
        while (System.nanoTime() < end) Thread.onSpinWait();
        if (region && world != null && getName().endsWith("Sync")) {
            if (!world.isWriteLockedByCurrentThread() || world.getReadLockCount() != 0) exclusiveFail.incrementAndGet();
        }
        if (region && loc != null && getName().endsWith("Locked") && n % 50 == 0) {
            World w = loc.getWorld();
            int fx = loc.getBlockX() > 0 ? -1000 : 1000;
            Block b = w.getBlockAt(fx, 280, 3);
            Material m = b.getType() == Material.STONE ? Material.GLASS : Material.STONE;
            b.setType(m);
            if (b.getType() != m) writeFail.incrementAndGet();
            Entity stand = w.spawnEntity(new Location(w, fx, 282, 3), EntityType.ARMOR_STAND);
            if (!stand.isValid()) writeFail.incrementAndGet();
            stand.remove();
            writes.incrementAndGet();
        }
        if (region && loc != null && !getName().endsWith("Native") && n % 400 == 0) {
            // synchronous chunk load from a region thread while holding the plugin lock (or the world)
            int k = regionChunkLoads.incrementAndGet();
            loc.getWorld().getChunkAt(200 + (k % 40), getName().endsWith("Sync") ? 205 : 200);
        }
        if (Boolean.getBoolean("rimetest.hang") && getName().endsWith("Locked") && region && n > 300 && hung.compareAndSet(0, 1)) {
            try { Thread.sleep(12_000); } catch (InterruptedException ignored) {}
        }
        inside.decrementAndGet();
    }
    final AtomicInteger hung = new AtomicInteger();
}
