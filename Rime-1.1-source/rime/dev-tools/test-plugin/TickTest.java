package tt;

import com.mojang.authlib.GameProfile;
import io.netty.bootstrap.*;
import io.netty.channel.*;
import io.netty.channel.local.*;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.*;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.phys.Vec3;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

/** M7 tests: simulated clients that decode their packets, spawn rates, block growth, portals. */
public final class TickTest extends JavaPlugin implements Listener {
    /** A blank text display drawn like the client does: x -0.05..0.075, y 0..0.25, one-sided towards +z. */
    static final class Panel {
        final Vec3 at; org.joml.Vector3fc move = new org.joml.Vector3f(), size = new org.joml.Vector3f(1); org.joml.Quaternionfc turn = new org.joml.Quaternionf(); int color;
        Panel(Vec3 at) { this.at = at; }
        void read(ClientboundSetEntityDataPacket p) {
            int first = -1; for (var v : p.packedItems()) if (v.value() instanceof org.joml.Vector3fc) first = first < 0 ? v.id() : Math.min(first, v.id());
            for (var v : p.packedItems()) {
                if (v.value() instanceof org.joml.Vector3fc f) { if (v.id() == MOVE) move = f; else size = f; }
                if (v.value() instanceof org.joml.Quaternionfc q && v.id() == MOVE + 2) turn = q;
                if (v.id() == net.minecraft.world.entity.Display.TextDisplay.DATA_BACKGROUND_COLOR_ID.id()) color = (Integer) v.value();
            }
        }
        static final int MOVE; static { try { var f = net.minecraft.world.entity.Display.class.getDeclaredField("DATA_TRANSLATION_ID"); f.setAccessible(true); MOVE = ((net.minecraft.network.syncher.EntityDataAccessor<?>) f.get(null)).id(); } catch (Exception e) { throw new RuntimeException(e); } }
        double hit(Vec3 o, Vec3 d) {
            var x = turn.transform(new org.joml.Vector3f(size.x() * 0.125F, 0, 0)); var y = turn.transform(new org.joml.Vector3f(0, size.y() * 0.25F, 0)); var n = turn.transform(new org.joml.Vector3f(0, 0, 1));
            var c = turn.transform(new org.joml.Vector3f(size.x() * -0.05F, 0, 0)).add(move.x(), move.y(), move.z());
            double dn = d.x * n.x + d.y * n.y + d.z * n.z; if (dn >= -1e-9) return 1e9;
            double px = at.x + c.x - o.x, py = at.y + c.y - o.y, pz = at.z + c.z - o.z, t = (px * n.x + py * n.y + pz * n.z) / dn; if (t < 0) return 1e9;
            double qx = d.x * t - px, qy = d.y * t - py, qz = d.z * t - pz, a = (qx * x.x + qy * x.y + qz * x.z) / x.lengthSquared(), b = (qx * y.x + qy * y.y + qz * y.z) / y.lengthSquared();
            return a >= 0 && a <= 1 && b >= 0 && b <= 1 ? t : 1e9;
        }
    }

    static final class Client {
        ServerPlayer player;
        double homeX, homeZ;
        final Map<Integer, VecDeltaCodec> known = new ConcurrentHashMap<>();
        final AtomicLong packets = new AtomicLong(), unknown = new AtomicLong(), doubles = new AtomicLong(), chunks = new AtomicLong();
        final AtomicLong lastRespawn = new AtomicLong(), firstChunkAfterRespawn = new AtomicLong();
        volatile String first = "";
        final Map<Integer, Panel> panels = new ConcurrentHashMap<>(); final AtomicLong panelUpdates = new AtomicLong();
        final Map<Long, net.minecraft.world.level.block.state.BlockState> blocks = new ConcurrentHashMap<>(); final AtomicLong updates = new AtomicLong();
        void read(Object o) {
            if (o instanceof ClientboundBundlePacket b) { for (Object p : b.subPackets()) read(p); return; }
            packets.incrementAndGet();
            if (o instanceof ClientboundAddEntityPacket p) {
                VecDeltaCodec c = new VecDeltaCodec(); c.setBase(new Vec3(p.getX(), p.getY(), p.getZ()));
                if (p.getType() == net.minecraft.world.entity.EntityTypes.TEXT_DISPLAY) { panels.put(p.getId(), new Panel(new Vec3(p.getX(), p.getY(), p.getZ()))); return; }
                if (known.put(p.getId(), c) != null) doubles.incrementAndGet();
            } else if (o instanceof ClientboundRemoveEntitiesPacket p) {
                for (int id : p.entityIds()) if (panels.remove(id) == null && known.remove(id) == null) miss("remove " + id);
            } else if (o instanceof ClientboundEntityPositionSyncPacket p) {
                VecDeltaCodec c = known.get(p.id()); if (c == null) miss("sync " + p.id()); else c.setBase(p.position().endPosition());
            } else if (o instanceof ClientboundMoveEntityPacket p) {
                int id = id(p); VecDeltaCodec c = known.get(id);
                if (c == null) miss("move " + id); else if (p.hasPosition()) { c.setBase(DECODE(c, p)); }
            } else if (o instanceof ClientboundSetEntityDataPacket p && panels.containsKey(p.id())) {
                panels.get(p.id()).read(p); panelUpdates.incrementAndGet();
            } else if (o instanceof ClientboundSetEntityDataPacket p) {
                if (p.id() != player.getId() && !known.containsKey(p.id())) miss("data " + p.id());
            } else if (o instanceof ClientboundRespawnPacket) {
                known.clear(); blocks.clear(); panels.clear(); lastRespawn.set(System.nanoTime()); firstChunkAfterRespawn.set(0);
            } else if (o instanceof ClientboundSectionBlocksUpdatePacket p) {
                p.runUpdates((pos, state) -> { blocks.put(pos.asLong(), state); updates.incrementAndGet(); });
            } else if (o instanceof ClientboundBlockUpdatePacket p) {
                blocks.put(p.getPos().asLong(), p.getBlockState());
            } else if (o instanceof ClientboundLevelChunkWithLightPacket p) {
                blocks.keySet().removeIf(k -> BlockPos.getX(k) >> 4 == p.x() && BlockPos.getZ(k) >> 4 == p.z());
                chunks.incrementAndGet(); firstChunkAfterRespawn.compareAndSet(0, System.nanoTime());
            }
        }
        void miss(String what) { if (unknown.getAndIncrement() == 0) first = what; }
    }
    static final java.lang.reflect.Field ID;
    static { try { ID = ClientboundMoveEntityPacket.class.getDeclaredField("entityId"); ID.setAccessible(true); } catch (Exception e) { throw new RuntimeException(e); } }
    static int id(Object p) { try { return ID.getInt(p); } catch (Exception e) { throw new RuntimeException(e); } }
    static Vec3 DECODE(VecDeltaCodec c, ClientboundMoveEntityPacket p) { return p.getPositionDelta().decode(c).endPosition(); }

    final List<Client> clients = new ArrayList<>();
    DefaultEventLoopGroup group;
    World w;
    int serial;

    @Override public void onEnable() { getServer().getPluginManager().registerEvents(this, this); w = Bukkit.getWorlds().get(0); }
    void log(String s) { getLogger().info("TT " + s); }

    Client join(String name, World world, double x, double y, double z) throws Exception {
        Client client = new Client();
        if (group == null) group = new DefaultEventLoopGroup(4);
        LocalAddress address = new LocalAddress("tt" + serial++);
        CompletableChannel accepted = new CompletableChannel();
        new ServerBootstrap().group(group).channel(LocalServerChannel.class).childHandler(new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel ch) { accepted.complete(ch); }
        }).bind(address).sync();
        new Bootstrap().group(group).channel(LocalChannel.class).handler(new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) { try { client.read(msg); } catch (Throwable t) { t.printStackTrace(); } }
        }).connect(address).sync();
        MinecraftServer server = MinecraftServer.getServer();
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
        GameProfile profile = new GameProfile(UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes()), name);
        ServerPlayer player = client.player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        connection.channel = accepted.get();
        connection.address = new InetSocketAddress("127.0.0.1", 0);
        server.getPlayerList().placeNewPlayer(connection, player, CommonListenerCookie.createInitial(profile, false));
        player.getBukkitEntity().setInvulnerable(true); player.setNoGravity(true);
        player.teleportTo(level, x, y, z, java.util.Set.of(), 0, 0, true);
        client.homeX = x; client.homeZ = z;
        clients.add(client);
        return client;
    }
    static final class CompletableChannel extends java.util.concurrent.CompletableFuture<Channel> {}

    // spawn statistics
    boolean counting, removing; final Map<EntityType, Integer> spawned = new TreeMap<>(); final AtomicLong pre = new AtomicLong();
    @EventHandler public void on(CreatureSpawnEvent e) {
        if (!counting || e.getSpawnReason() != CreatureSpawnEvent.SpawnReason.NATURAL) return;
        spawned.merge(e.getEntityType(), 1, Integer::sum);
        if (removing) e.setCancelled(true);
    }
    // growth statistics
    final AtomicLong grow = new AtomicLong(), spread = new AtomicLong(), form = new AtomicLong(), trees = new AtomicLong(), treeBlocks = new AtomicLong(), offThread = new AtomicLong(), badTree = new AtomicLong();
    final AtomicInteger inside = new AtomicInteger(), overlaps = new AtomicInteger();
    void enter() { if (inside.incrementAndGet() > 1) overlaps.incrementAndGet(); if (Thread.currentThread().getName().startsWith("Rime")) offThread.incrementAndGet(); inside.decrementAndGet(); }
    @EventHandler public void on(BlockGrowEvent e) { if (e instanceof BlockFormEvent) return; enter(); grow.incrementAndGet(); }
    @EventHandler public void on(BlockSpreadEvent e) { enter(); spread.incrementAndGet(); }
    @EventHandler public void on(BlockFormEvent e) { if (e instanceof BlockSpreadEvent) return; enter(); form.incrementAndGet(); }
    @EventHandler public void on(StructureGrowEvent e) {
        enter(); trees.incrementAndGet(); treeBlocks.addAndGet(e.getBlocks().size());
        for (org.bukkit.block.BlockState s : e.getBlocks()) if (s.getLocation().distance(e.getLocation()) > 40 || s.getType().name().contains("WHEAT")) { badTree.incrementAndGet(); break; }
    }

    static boolean bedrock; static final int LX = 0, LZ = 2992; final AtomicLong moves = new AtomicLong(); org.bukkit.scheduler.BukkitTask lagTask;
    @EventHandler public void on(org.bukkit.event.inventory.InventoryMoveItemEvent e) { moves.incrementAndGet(); }
    /** Three chunks next to each other: a hopper field, observer clocks, and a task that burns 2 ms per tick. */
    void lag() {
        for (int cx = -2; cx <= 6; cx++) for (int cz = -2; cz <= 2; cz++) w.getChunkAt((LX >> 4) + cx, (LZ >> 4) + cz).setForceLoaded(true);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) { // rings of hoppers feeding each other
            org.bukkit.block.data.type.Hopper h = (org.bukkit.block.data.type.Hopper) Material.HOPPER.createBlockData(); boolean even = x % 2 == 0;
            h.setFacing(even ? org.bukkit.block.BlockFace.EAST : org.bukkit.block.BlockFace.WEST);
            w.getBlockAt(LX + x, 221, LZ + z).setBlockData(h, false);
            ((org.bukkit.block.Container) w.getBlockAt(LX + x, 221, LZ + z).getState(false)).getInventory().addItem(new org.bukkit.inventory.ItemStack(Material.DIAMOND, 40));
        }
        for (int x = 0; x < 16; x += 2) for (int z = 0; z < 16; z++) for (int i = 0; i < 2; i++) { // two observers facing each other
            org.bukkit.block.data.type.Observer o = (org.bukkit.block.data.type.Observer) Material.OBSERVER.createBlockData(); o.setFacing(i == 0 ? org.bukkit.block.BlockFace.EAST : org.bukkit.block.BlockFace.WEST);
            w.getBlockAt(LX + 48 + x + i, 221, LZ + z).setBlockData(o, true);
        }
        lagTask = Bukkit.getScheduler().runTaskTimer(this, () -> { long end = System.nanoTime() + 2_000_000; while (System.nanoTime() < end) Thread.onSpinWait(); }, 1, 1);
        log("lag ready");
    }

    int[] fx(int i) { return new int[] {i * 512, 4000}; }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] a) {
        try {
            switch (a[0]) {
                case "join": { // join <n> <per cluster> <spacing> <y>
                    int n = Integer.parseInt(a[1]), per = Integer.parseInt(a[2]), sp = Integer.parseInt(a[3]);
                    for (int i = 0; i < n; i++) {
                        int cx = (i / per) * sp, x = cx + (i % per) * 12, z = 3000;
                        int y = a.length > 4 ? Integer.parseInt(a[4]) : 201;
                        join("TT" + clients.size(), w, x + 0.5, y, z + 0.5);
                    }
                    log("joined " + clients.size()); break;
                }
                case "roam": { // teleport one client around every few ticks for the given time
                    int ticks = Integer.parseInt(a[1]); Random r = new Random(5);
                    new BukkitRunnable() { int t; @Override public void run() {
                        if (++t > ticks / 5) { cancel(); for (Client c : clients) c.player.teleportTo(c.player.level(), c.homeX, 201, c.homeZ, java.util.Set.of(), 0, 0, true); log("roam done"); return; }
                        Client c = clients.get(r.nextInt(clients.size()));
                        c.player.teleportTo(c.player.level(), c.homeX + r.nextInt(300) - 150, 201, c.homeZ + r.nextInt(300) - 150, java.util.Set.of(), 0, 0, true);
                        List<org.bukkit.entity.Entity> all = w.getEntities();
                        for (int i = 0; i < 3; i++) { org.bukkit.entity.Entity e = all.get(r.nextInt(all.size())); if (!(e instanceof Player)) e.remove(); }
                        if (t % 3 == 0) w.spawnEntity(new Location(w, c.homeX + r.nextInt(20) - 10, 201, c.homeZ + r.nextInt(20) - 10), EntityType.COW);
                        Player p = clients.get(r.nextInt(clients.size())).player.getBukkitEntity(); org.bukkit.entity.Entity e = all.get(r.nextInt(all.size()));
                        if (e.isValid() && !(e instanceof Player)) { if (r.nextBoolean()) p.hideEntity(TickTest.this, e); else p.showEntity(TickTest.this, e); }
                    } }.runTaskTimer(this, 1, 5);
                    break;
                }
                case "check": { // freeze movement of the comparison: snapshot at the end of a tick, after packets drained
                    for (org.bukkit.entity.Entity e : w.getEntities()) if (e instanceof LivingEntity l && !(e instanceof Player)) l.setAI(false);
                    Bukkit.getScheduler().runTaskLater(this, this::compare, 130);
                    break;
                }
                case "spawn": { // spawn <remove true|false>
                    spawned.clear(); counting = true; removing = Boolean.parseBoolean(a[1]); log("spawn counting"); break;
                }
                case "pre": {
                    getServer().getPluginManager().registerEvent(com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent.class, this, EventPriority.NORMAL, (l, e) -> pre.incrementAndGet(), this);
                    log("pre listener on"); break;
                }
                case "spawnreport": {
                    counting = false; int total = spawned.values().stream().mapToInt(i -> i).sum();
                    log("spawned total=" + total + " pre=" + pre.get() + " tick=" + Bukkit.getCurrentTick() + " " + spawned); break;
                }
                case "farm": { // farm <plots>: wheat, saplings and dirt/grass, one plot per 512 blocks
                    int n = Integer.parseInt(a[1]);
                    for (int i = 0; i < n; i++) {
                        int x0 = fx(i)[0], z0 = fx(i)[1];
                        for (int cx = -3; cx <= 3; cx++) for (int cz = -3; cz <= 3; cz++) w.getChunkAt((x0 >> 4) + cx, (z0 >> 4) + cz).setForceLoaded(true);
                        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
                            boolean water = x % 9 == 4 && z % 9 == 4;
                            w.getBlockAt(x0 + x, 219, z0 + z).setType(Material.STONE, false);
                            if (z < 16) { org.bukkit.block.data.type.Farmland f = (org.bukkit.block.data.type.Farmland) Material.FARMLAND.createBlockData(); f.setMoisture(7);
                                if (water) w.getBlockAt(x0 + x, 220, z0 + z).setType(Material.WATER, false); else { w.getBlockAt(x0 + x, 220, z0 + z).setBlockData(f, false); w.getBlockAt(x0 + x, 221, z0 + z).setType(Material.WHEAT, false); } }
                            else if (z < 32) w.getBlockAt(x0 + x, 220, z0 + z).setType(x % 2 == 0 ? Material.GRASS_BLOCK : Material.DIRT, false);
                            else { w.getBlockAt(x0 + x, 220, z0 + z).setType(Material.DIRT, false); if (x % 8 == 4 && z % 8 == 4) w.getBlockAt(x0 + x, 221, z0 + z).setType(Material.OAK_SAPLING, false); }
                        }
                    }
                    grow.set(0); spread.set(0); form.set(0); trees.set(0); treeBlocks.set(0); offThread.set(0); overlaps.set(0);
                    log("farm ready"); break;
                }
                case "farmreport": {
                    int n = Integer.parseInt(a[1]); long ages = 0, wheat = 0, grass = 0, dirt = 0, saplings = 0, logs = 0, leaves = 0;
                    for (int i = 0; i < n; i++) { int x0 = fx(i)[0], z0 = fx(i)[1];
                        for (int x = -8; x < 56; x++) for (int z = -8; z < 56; z++) for (int y = 220; y < 240; y++) {
                            org.bukkit.block.Block b = w.getBlockAt(x0 + x, y, z0 + z);
                            switch (b.getType()) { case WHEAT -> { wheat++; ages += ((org.bukkit.block.data.Ageable) b.getBlockData()).getAge(); } case GRASS_BLOCK -> grass++; case DIRT -> dirt++;
                                case OAK_SAPLING -> saplings++; case OAK_LOG -> logs++; case OAK_LEAVES -> leaves++; default -> {} } } }
                    log("farm tick=" + Bukkit.getCurrentTick() + " wheat=" + wheat + " ages=" + ages + " grass=" + grass + " dirt=" + dirt + " saplings=" + saplings + " logs=" + logs + " leaves=" + leaves
                        + " | events grow=" + grow + " spread=" + spread + " form=" + form + " trees=" + trees + " treeBlocks=" + treeBlocks + " badTree=" + badTree + " onRegionThreads=" + offThread + " overlaps=" + overlaps);
                    break;
                }
                case "portal": portal(); break;
                case "bedrock": bedrock = true; break;
                case "realbuild": realBuild(Integer.parseInt(a[1]), Integer.parseInt(a[2])); break;
                case "rock": rock(); break;
                case "trip": trip(Integer.parseInt(a[1])); break;
                case "real": real(a[1].equals("nether"), Double.parseDouble(a[2])); break;
                case "lag": lag(); break;
                case "lagstop": lagTask.cancel(); for (org.bukkit.entity.Entity e : w.getEntities()) if (e instanceof LivingEntity && !(e instanceof Player)) e.remove(); log("mobs removed"); break;
                case "items": {
                    long items = 0; for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int y = 220; y < 223; y++)
                        if (w.getBlockAt(LX + x, y, LZ + z).getState(false) instanceof org.bukkit.block.Container c) for (var i : c.getInventory().getContents()) if (i != null) items += i.getAmount();
                    for (org.bukkit.entity.Entity e : w.getEntities()) if (e instanceof Item i && i.getItemStack().getType() == Material.DIAMOND) items += i.getItemStack().getAmount();
                    log("diamonds=" + items + " moves=" + moves.getAndSet(0) + " tick=" + Bukkit.getCurrentTick() + " mspt=" + String.format("%.1f", Bukkit.getAverageTickTime())); break;
                }
                case "view": view(a[1].equals("rotated"), Integer.parseInt(a[2])); break;
                default: return false;
            }
        } catch (Throwable t) { getLogger().log(java.util.logging.Level.SEVERE, "TT failed", t); }
        return true;
    }

    void compare() {
        long missing = 0, extra = 0, moved = 0, known = 0, packets = 0, unknown = 0, doubles = 0; double worst = 0; String first = ""; Map<String, Integer> bad = new TreeMap<>();
        for (Client c : clients) {
            Set<Integer> seen = new HashSet<>();
            for (ChunkMap.TrackedEntity t : c.player.level().getChunkSource().chunkMap.entityMap.values()) {
                if (!t.seenBy.contains(c.player.connection)) continue;
                net.minecraft.world.entity.Entity e; try { java.lang.reflect.Field f = ChunkMap.TrackedEntity.class.getDeclaredField("entity"); f.setAccessible(true); e = (net.minecraft.world.entity.Entity) f.get(t); } catch (Exception ex) { throw new RuntimeException(ex); }
                seen.add(e.getId());
                VecDeltaCodec codec = c.known.get(e.getId());
                if (codec == null) { missing++; continue; }
                double d = codec.getBase().distanceTo(e.trackingPosition()); if (d > worst) worst = d; if (d > 0.01) { moved++; bad.merge(e.getType().toShortString() + (e.getDeltaMovement().lengthSqr() > 1e-4 ? "/moving" : "/still") + (e.isPassenger() ? "/rider" : ""), 1, Integer::sum); }
            }
            for (Integer id : c.known.keySet()) if (!seen.contains(id)) extra++;
            known += c.known.size(); packets += c.packets.get(); unknown += c.unknown.get(); doubles += c.doubles.get(); if (!c.first.isEmpty()) first = c.first;
        }
        log("compare clients=" + clients.size() + " known=" + known + " missing=" + missing + " extra=" + extra + " wrongPosition=" + moved + " worst=" + String.format("%.4f", worst)
            + " packets=" + packets + " forUnknownEntity=" + unknown + (unknown > 0 ? "(" + first + ")" : "") + " addedTwice=" + doubles + " wrong=" + bad);
        for (org.bukkit.entity.Entity e : w.getEntities()) if (e instanceof LivingEntity l && !(e instanceof Player)) l.setAI(true);
    }

    void portal() throws Exception {
        int x = 6000, z = 6000;
        w.getChunkAt(x >> 4, z >> 4);
        for (int dx = -12; dx <= 12; dx++) for (int dz = -12; dz <= 12; dz++) w.getBlockAt(x + dx, 200, z + dz).setType(Material.STONE, false);
        for (int dx = 0; dx < 4; dx++) for (int dy = 0; dy < 5; dy++) w.getBlockAt(x + dx, 201 + dy, z).setType(Material.OBSIDIAN, false);
        org.bukkit.block.data.Orientable d = (org.bukkit.block.data.Orientable) Material.NETHER_PORTAL.createBlockData(); d.setAxis(Axis.X);
        for (int dx = 1; dx < 3; dx++) for (int dy = 1; dy < 4; dy++) w.getBlockAt(x + dx, 201 + dy, z).setBlockData(d, false);
        Client c = join("TTPortal", w, x + 2, 201, z + 9);
        new BukkitRunnable() { int t = -1, inside = -1, trip; long start; String from = ""; @Override public void run() {
            t++;
            ServerPlayer p = c.player;
            if (t < 100) return; // walking up to it
            if (inside < 0) {
                BlockPos portal = p.level().getPoiManager().findClosest(h -> h.is(net.minecraft.world.entity.ai.village.poi.PoiTypes.NETHER_PORTAL), p.blockPosition(), 16, net.minecraft.world.entity.ai.village.poi.PoiManager.Occupancy.ANY).orElse(null);
                if (portal == null) { log("portal: none near " + p.blockPosition() + " in " + p.level().dimension().identifier()); cancel(); return; }
                from = p.level().dimension().identifier().getPath();
                p.teleportTo(p.level(), portal.getX() + 0.5, portal.getY(), portal.getZ() + 0.5, java.util.Set.of(), 0, 0, true);
                p.setPortalCooldown(0); inside = 0; start = System.nanoTime();
            }
            if (!p.level().dimension().identifier().getPath().equals(from)) {
                final int ticks = inside; final long s = start; final String f = from; trip++;
                final long now = System.nanoTime();
                Bukkit.getScheduler().runTaskLater(TickTest.this, () -> log("portal trip from " + f + ": " + ticks + " ticks, world change after " + (now - s) / 1000000 + " ms, first chunk sent "
                    + (c.firstChunkAfterRespawn.get() == 0 ? "never" : (c.firstChunkAfterRespawn.get() - c.lastRespawn.get()) / 1000000 + " ms after the switch") + ", at " + c.player.blockPosition()), 60);
                if (trip == 4) { Bukkit.getScheduler().runTaskLater(TickTest.this, () -> log("portal done"), 80); cancel(); return; }
                inside = -1; t = 0; return;
            }
            inside++;
            BlockPos at = p.blockPosition();
            if (p.level().getBlockState(at).getBlock() instanceof net.minecraft.world.level.block.NetherPortalBlock b) p.setAsInsidePortal(b, at);
            p.doTick();
            if (inside > 300) { log("portal: stuck"); cancel(); }
        } }.runTaskTimer(this, 1, 1);
    }

    // ------------------------------------------------------------ see-through portals
    interface Blocks3 { net.minecraft.world.level.block.state.BlockState at(BlockPos p); }
    record Hit(net.minecraft.world.level.block.state.BlockState state, double t, int face, boolean through, BlockPos pos, int sky) {
        Hit(net.minecraft.world.level.block.state.BlockState state, double t, int face, boolean through, BlockPos pos) { this(state, t, face, through, pos, 0); } }
    static Hit client(Client c, Blocks3 g, Vec3 o, Vec3 d, double max) {
        Hit h = trace(g, o, d, max, null, 0); double best = h.pos == null ? 1e8 : h.t; int color = 0;
        for (Panel p : c.panels.values()) { double t = p.hit(o, d); if (t < best) { best = t; color = p.color; } }
        return color == 0 ? h : new Hit(null, best, 1, false, null, color);
    }
    static final int PX = 6000, PY = 200, PZ = 6000, NX = 750, NY = 100, NZ = 750;
    static boolean empty(net.minecraft.world.level.block.state.BlockState s) { return s.isAir() || s.is(net.minecraft.world.level.block.Blocks.LIGHT) || s.is(net.minecraft.world.level.block.Blocks.NETHER_PORTAL); }

    /** True portal: the ray continues on the other side when it crosses the middle of a portal block. */
    static final class Link { ServerLevel to; int[] min, exit; boolean alongX, rotated; int w, h; }

    static Hit trace(Blocks3 g, Vec3 o, Vec3 d, double max, Link link, double done) {
        int x = (int) Math.floor(o.x), y = (int) Math.floor(o.y), z = (int) Math.floor(o.z);
        int sx = d.x > 0 ? 1 : -1, sy = d.y > 0 ? 1 : -1, sz = d.z > 0 ? 1 : -1;
        double ix = 1 / Math.abs(d.x), iy = 1 / Math.abs(d.y), iz = 1 / Math.abs(d.z);
        double tx = (d.x > 0 ? x + 1 - o.x : o.x - x) * ix, ty = (d.y > 0 ? y + 1 - o.y : o.y - y) * iy, tz = (d.z > 0 ? z + 1 - o.z : o.z - z) * iz;
        double t = 0; int face = 1;
        while (t + done < max) {
            BlockPos p = new BlockPos(x, y, z);
            var s = g.at(p);
            if (!empty(s)) return new Hit(s, t + done, face, link == null && done > 0, p);
            if (link != null) {
                double n = link.alongX ? link.min[2] + 0.5 : link.min[0] + 0.5, tn = link.alongX ? (n - o.z) / d.z : (n - o.x) / d.x;
                int u = link.alongX ? x - link.min[0] : z - link.min[2], v = y - link.min[1], nn = link.alongX ? z - link.min[2] : x - link.min[0];
                if (nn == 0 && u >= 0 && u < link.w && v >= 0 && v < link.h && tn >= t && tn <= Math.min(tx, Math.min(ty, tz))) {
                    Vec3 q = o.add(d.scale(tn)); double dx = q.x - link.min[0], dz = q.z - link.min[2];
                    Vec3 q2 = !link.rotated ? new Vec3(link.exit[0] + dx, q.y - link.min[1] + link.exit[1], link.exit[2] + dz)
                        : new Vec3(link.exit[0] + (link.alongX ? 1 : link.w) - dz, q.y - link.min[1] + link.exit[1], link.exit[2] + dx);
                    Vec3 d2 = link.rotated ? new Vec3(-d.z, d.y, d.x) : d;
                    Hit h = trace(pos -> link.to.getBlockState(pos), q2, d2, max, null, done + tn);
                    return new Hit(h.state, h.t, h.face, true, h.pos);
                }
            }
            if (tx <= ty && tx <= tz) { t = tx; tx += ix; x += sx; face = 0; } else if (ty <= tz) { t = ty; ty += iy; y += sy; face = 1; } else { t = tz; tz += iz; z += sz; face = 2; }
        }
        return new Hit(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), max, 1, done > 0, null);
    }

    static void frame(World world, int x, int y, int z, boolean alongX) { // min = lower corner of the obsidian
        for (int u = 0; u < 4; u++) for (int v = 0; v < 5; v++) world.getBlockAt(alongX ? x + u : x, y + v, alongX ? z : z + u).setType(Material.OBSIDIAN, false);
        org.bukkit.block.data.Orientable d = (org.bukkit.block.data.Orientable) Material.NETHER_PORTAL.createBlockData(); d.setAxis(alongX ? Axis.X : Axis.Z);
        for (int u = 1; u < 3; u++) for (int v = 1; v < 4; v++) world.getBlockAt(alongX ? x + u : x, y + v, alongX ? z : z + u).setBlockData(d, false);
    }
    static void scene(World world, int cx, int y, int cz, Material floor, Material[] pillars, boolean roof) {
        for (int dx = -26; dx <= 26; dx++) for (int dz = -26; dz <= 26; dz++) {
            for (int dy = 0; dy <= 22; dy++) world.getBlockAt(cx + dx, y + dy, cz + dz).setType(Material.AIR, false);
            world.getBlockAt(cx + dx, y - 1, cz + dz).setType((dx + 100) / 3 % 2 == (dz + 100) / 3 % 2 ? floor : pillars[0], false);
            if (roof) world.getBlockAt(cx + dx, y + 23, cz + dz).setType(floor, false);
        }
        int i = 0;
        for (int[] o : new int[][] {{-6, 5}, {-2, 9}, {4, 6}, {7, 12}, {-7, -5}, {-3, -10}, {3, -7}, {8, -4}, {12, 3}, {-12, -2}})
            { Material m = pillars[++i % pillars.length]; for (int dy = 0; dy < 2 + i % 5; dy++) world.getBlockAt(cx + o[0], y + dy, cz + o[1]).setType(m, false); }
        org.bukkit.block.data.type.Stairs st = (org.bukkit.block.data.type.Stairs) Material.OAK_STAIRS.createBlockData(); st.setFacing(org.bukkit.block.BlockFace.EAST);
        for (int[] o : new int[][] {{1, 4}, {1, -4}, {4, 1}, {-4, 1}}) world.getBlockAt(cx + o[0], y, cz + o[1]).setBlockData(st, false);
    }

    void view(boolean rotated, int depth) throws Exception {
        World nether = Bukkit.getWorlds().get(1);
        for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) { w.getChunkAt((PX >> 4) + x, (PZ >> 4) + z).setForceLoaded(true); nether.getChunkAt((NX >> 4) + x, (NZ >> 4) + z).setForceLoaded(true); }
        scene(w, PX, PY + 1, PZ, Material.GRASS_BLOCK, new Material[] {Material.DIRT, Material.OAK_LOG, Material.OAK_LEAVES, Material.WHITE_WOOL}, false);
        scene(nether, NX, NY + 1, NZ, Material.NETHERRACK, new Material[] {Material.SOUL_SAND, Material.GLOWSTONE, Material.GOLD_BLOCK, Material.WARPED_PLANKS, Material.LAVA}, true);
        frame(w, PX, PY + 1, PZ, true); frame(nether, NX, NY + 1, NZ, !rotated);
        Link out = new Link(); out.to = ((org.bukkit.craftbukkit.CraftWorld) nether).getHandle(); out.min = new int[] {PX + 1, PY + 2, PZ}; out.alongX = true; out.rotated = rotated; out.w = 2; out.h = 3;
        out.exit = rotated ? new int[] {NX, NY + 2, NZ + 1} : new int[] {NX + 1, NY + 2, NZ};
        Link back = new Link(); back.to = ((org.bukkit.craftbukkit.CraftWorld) w).getHandle(); back.min = out.exit; back.exit = out.min; back.alongX = !rotated; back.rotated = rotated; back.w = 2; back.h = 3;
        Client c = clients.isEmpty() ? join("TTView", w, PX + 2, PY + 1, PZ + 7) : clients.get(0);
        // eye position relative to the middle of the portal: along, up (feet), away
        double[][] at = {{0, 0, 6}, {0, 0, 2.5}, {0, 0, 1}, {3, 0, 4}, {-4, 0, 1.5}, {0, 3, 5}, {0, 0, -6}, {2, 0, -3}, {5, 0, 15}, {0.3, 1, 0.85}};
        new BukkitRunnable() { int i = -1, wait = 40, bad, shown; boolean inNether; long before; @Override public void run() {
            if (--wait > 0) return;
            Link link = inNether ? back : out; World here = inNether ? nether : w;
            if (i >= 0 && i < at.length) {
                String r = shot(c, link, here, depth, "view-" + (rotated ? "r" : "s") + (inNether ? "n" : "o") + i + ".png", i < 3 || i == 3 || i == 5);
                log("view " + (rotated ? "rotated " : "straight ") + here.getName() + " eye=" + Arrays.toString(at[i]) + " " + r + " blocksSent=" + (c.updates.get() - before) + " panels=" + c.panels.size());
            }
            if (++i < at.length) {
                before = c.updates.get(); wait = 30;
                double cu = 1.0 + at[i][0], n = 0.5 + at[i][2];
                double x = link.min[0] + (link.alongX ? cu : n), z = link.min[2] + (link.alongX ? n : cu);
                ServerLevel lv = ((org.bukkit.craftbukkit.CraftWorld) here).getHandle();
                c.player.teleportTo(lv, x, link.min[1] - 1 + at[i][1] + 0.001, z, java.util.Set.of(), 0, 0, true); c.player.setPortalCooldown(100000);
                if (c.player.level() != lv) log("view: teleport failed");
                return;
            }
            if (!inNether) { cancel(); extras(c, link, here, () -> { }); final BukkitRunnable self = this; Bukkit.getScheduler().runTaskLater(TickTest.this, () -> second(c, back, nether, at, rotated, depth), 160); }
        } }.runTaskTimer(this, 1, 1);
    }

    void second(Client c, Link link, World here, double[][] at, boolean rotated, int depth) {
        new BukkitRunnable() { int i = -1, wait = 0; long before; @Override public void run() {
            if (--wait > 0) return;
            if (i >= 0 && i < at.length) log("view " + (rotated ? "rotated " : "straight ") + here.getName() + " eye=" + Arrays.toString(at[i]) + " " + shot(c, link, here, depth, "view-" + (rotated ? "r" : "s") + "n" + i + ".png", i < 4) + " blocksSent=" + (c.updates.get() - before) + " panels=" + c.panels.size());
            if (++i < at.length) {
                before = c.updates.get(); wait = i == 0 ? 60 : 30;
                double cu = 1.0 + at[i][0], n = 0.5 + at[i][2];
                c.player.teleportTo(((org.bukkit.craftbukkit.CraftWorld) here).getHandle(), link.min[0] + (link.alongX ? cu : n), link.min[1] - 1 + at[i][1] + 0.001, link.min[2] + (link.alongX ? n : cu), java.util.Set.of(), 0, 0, true); c.player.setPortalCooldown(100000);
                return;
            }
            cancel(); walk(c, link, here, depth);
        } }.runTaskTimer(this, 1, 1);
    }

    static Blocks3 seen(Client c, ServerLevel level) { return p -> { var s = c.blocks.get(p.asLong()); return s != null ? s : level.getBlockState(p); }; }

    String shot(Client c, Link link, World here, int depth, String file, boolean image) {
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) here).getHandle();
        Vec3 eye = c.player.getEyePosition(); redFog = here.getEnvironment() == World.Environment.NETHER;
        Vec3 look = new Vec3(link.min[0] + (link.alongX ? 1 : 0.5), link.min[1] + 1.5, link.min[2] + (link.alongX ? 0.5 : 1)).subtract(eye).normalize();
        Vec3 right = look.cross(new Vec3(0, 1, 0)).normalize(), up = right.cross(look);
        final double FAR = depth + 30; final int shown = dev.ducky.rime.RimePortalView.shownDepth(c.player);
        int W = 320, H = 240; int[] a = new int[W * H], b = new int[W * H];
        int inside = 0, wrongIn = 0, far = 0, wrongSky = 0, outside = 0, wrongOut = 0, lag = 0; String first = "";
        Blocks3 client = seen(c, level), real = p -> level.getBlockState(p);
        Vec3 moved = eye.add(right.scale(0.25)); // a quarter block sideways without a new picture: 1 tick of sprinting
        for (int py = 0; py < H; py++) for (int px = 0; px < W; px++) {
            Vec3 d = look.add(right.scale((px + 0.503 - W / 2.0) / W * 1.7)).add(up.scale((H / 2.0 - py - 0.497) / W * 1.7)).normalize().add(1e-7, 2e-7, 3e-7);
            Hit want = trace(real, eye, d, FAR, link, 0), got = client(c, client, eye, d, FAR);
            a[py * W + px] = color(got); b[py * W + px] = color(want);
            if (want.through) {
                double n = Math.abs(link.alongX ? eye.z - link.min[2] - 0.5 : eye.x - link.min[0] - 0.5), dn = Math.abs(link.alongX ? d.z : d.x);
                double deep = want.pos == null ? 1e9 : want.t * dn - n;
                if (deep > shown - (bedrock ? 1.6 : 0.6)) { far++; if (bedrock ? deep > shown + 0.6 && !(got.state.toString().contains("concrete") || got.state.toString().contains("nether_bricks")) : got.sky == 0 && (deep > shown + 0.6)) { wrongSky++; if (first.isEmpty()) first = " sky:" + got.state + "@" + got.t + " deep " + deep; } continue; }
                inside++;
                var expected = link.rotated ? want.state.rotate(net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90) : want.state;
                if (got.state != expected || Math.abs(got.t - want.t) > 1e-3) { wrongIn++; if (first.isEmpty()) first = " in:" + got.state + "@" + got.t + " want " + expected + "@" + want.t; }
            } else { outside++; if (got.state != want.state || Math.abs(got.t - want.t) > 1e-3) { wrongOut++; if (first.isEmpty()) first = " out:" + got.state + "@" + got.pos + " want " + want.state + "@" + want.pos; } }
            Hit w2 = trace(real, moved, d, FAR, link, 0), g2 = client(c, client, moved, d, FAR);
            if (!w2.through && (g2.state != w2.state || Math.abs(g2.t - w2.t) > 1e-3)) lag++;
        }
        if (image) try {
            var img = new java.awt.image.BufferedImage(W * 2 + 8, H, java.awt.image.BufferedImage.TYPE_INT_RGB);
            img.setRGB(0, 0, W, H, a, 0, W); img.setRGB(W + 8, 0, W, H, b, 0, W); javax.imageio.ImageIO.write(img, "png", new java.io.File(file));
        } catch (Exception e) { e.printStackTrace(); }
        return "through=" + inside + " wrong=" + wrongIn + " depth=" + shown + " beyondView=" + far + " wrong=" + wrongSky + " around=" + outside + " wrong=" + wrongOut + " leakWhenMoving=" + lag + first;
    }
    static boolean redFog; // draw the client's fog of the Nether
    static int fog(int rgb, double t) {
        if (!redFog) return rgb; double f = Math.max(0, Math.min(1, (t - 10) / 86));
        return (int) ((rgb >> 16 & 255) * (1 - f) + 0x33 * f) << 16 | (int) ((rgb >> 8 & 255) * (1 - f) + 8 * f) << 8 | (int) ((rgb & 255) * (1 - f) + 8 * f);
    }
    static int color(Hit h) {
        if (h.sky != 0) return fog(h.sky & 0xFFFFFF, h.t);
        if (h.pos == null) return 0x88AAFF;
        int col = h.state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col; double f = (h.face == 1 ? 1.0 : h.face == 0 ? 0.75 : 0.6) * Math.max(0.45, 1 - h.t / 90);
        return fog((int) ((col >> 16 & 255) * f) << 16 | (int) ((col >> 8 & 255) * f) << 8 | (int) ((col & 255) * f), h.through ? 0 : h.t);
    }

    /** Clicks on fake blocks, real changes under them, entities behind the portal, restoring. */
    void extras(Client c, Link link, World here, Runnable then) {
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) here).getHandle();
        c.player.teleportTo(level, link.min[0] + 1, link.min[1] - 1 + 0.001, link.min[2] + 2.5, java.util.Set.of(), 0, 0, true); c.player.setPortalCooldown(100000);
        c.player.getBukkitEntity().setGameMode(GameMode.CREATIVE); c.player.getBukkitEntity().getInventory().setItemInMainHand(new org.bukkit.inventory.ItemStack(Material.STONE));
        Cow cow = here.spawn(new Location(here, link.min[0] + 1, link.min[1] - 1, link.min[2] - 3), Cow.class); cow.setAI(false);
        BlockPos floor = new BlockPos(link.min[0], link.min[1], link.min[2] - 2), above = floor.above(); // a gold block on the other side, air here
        BlockPos gold = link.rotated ? new BlockPos(link.exit[0] + 2, link.exit[1], link.exit[2]) : new BlockPos(link.exit[0], link.exit[1], link.exit[2] - 2);
        link.to.setBlock(gold, net.minecraft.world.level.block.Blocks.GOLD_BLOCK.defaultBlockState(), 3);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            var fake = c.blocks.get(floor.asLong()); var realFloor = level.getBlockState(floor);
            c.player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            c.player.connection.handleUseItemOn(new ServerboundUseItemOnPacket(net.minecraft.world.InteractionHand.MAIN_HAND, new net.minecraft.world.phys.BlockHitResult(Vec3.atCenterOf(floor).add(0, 0.5, 0), net.minecraft.core.Direction.UP, floor, false), 1));
            c.player.connection.handlePlayerAction(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, floor, net.minecraft.core.Direction.UP, 2));
            log("clicks: fake=" + fake + " real=" + realFloor + " placed=" + !level.getBlockState(above).isAir() + " broken=" + (level.getBlockState(floor) != realFloor) + " | cow behind portal hidden=" + !c.known.containsKey(cow.getEntityId()));
            BlockPos ground = new BlockPos(link.min[0] + 1, link.min[1] - 2, link.min[2] + 2), top = ground.above(); // a real one in front must still work
            c.player.connection.handlePlayerAction(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, ground, net.minecraft.core.Direction.UP, 3));
            log("clicks: real block in front broken=" + level.getBlockState(ground).isAir()); level.setBlock(ground, net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState(), 3);
            here.getBlockAt(floor.getX(), floor.getY(), floor.getZ()).setType(Material.DIAMOND_BLOCK); here.getBlockAt(floor.getX(), floor.getY() + 2, floor.getZ() - 2).setType(Material.DIAMOND_BLOCK);
        }, 30);
        Bukkit.getScheduler().runTaskLater(this, () -> log("after real changes: " + shot(c, link, here, 16, "x", false)), 40);
        Bukkit.getScheduler().runTaskLater(this, () -> c.player.teleportTo(level, link.min[0] + 9, link.min[1] - 1, link.min[2] - 3, java.util.Set.of(), 0, 0, true), 45);
        Bukkit.getScheduler().runTaskLater(this, () -> { log("from the side: cow visible=" + c.known.containsKey(cow.getEntityId())); c.player.teleportTo(level, link.min[0] + 45, link.min[1] + 5, link.min[2] + 45, java.util.Set.of(), 0, 0, true); }, 60);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            int stale = 0; for (var e : c.blocks.entrySet()) if (level.getBlockState(BlockPos.of(e.getKey())) != e.getValue()) { if (stale++ < 8) log("stale " + BlockPos.of(e.getKey()) + " client " + e.getValue() + " real " + level.getBlockState(BlockPos.of(e.getKey()))); }
            log("walked away: fake blocks left=" + stale + " of " + c.blocks.size() + ", panels left=" + c.panels.size()); cow.remove();
        }, 100);
    }

    /** Sprinting around the portal, then walking straight at it. */
    void walk(Client c, Link link, World here, int depth) {
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) here).getHandle();
        new BukkitRunnable() { int t; long before = c.updates.get(), wrong, rays, leaks; int shots; @Override public void run() {
            double a = t * 0.28 / 5, along, away;
            if (t < 225) { along = 1 + 5 * Math.sin(a); away = 0.5 + 5 * Math.cos(a); } else { along = 1.2; away = 0.5 + Math.max(0.9, 15 - (t - 225) * 0.22); }
            if (t % 9 == 8 && Math.abs(c.player.getZ()) > 0) { // the picture of the last position, as the client has it
                String r = shot(c, link, here, depth, "x", false); shots++;
                for (String part : r.split(" ")) { if (part.startsWith("wrong=")) wrong += Long.parseLong(part.substring(6)); if (part.startsWith("leakWhenMoving=")) leaks += Long.parseLong(part.substring(15)); }
            }
            if (t == 225 || t == 300) { log("walk " + (t == 225 ? "around" : "towards") + ": wrong rays=" + wrong + " leaks=" + leaks + " of " + shots * 76800L + ", panel updates=" + c.panelUpdates.get() + ", fake blocks per second=" + (c.updates.get() - before) * 20 / (t == 225 ? 225 : 75)); before = c.updates.get(); wrong = leaks = shots = 0; }
            if (++t > 300) { cancel(); log("view finished"); return; }
            c.player.teleportTo(level, link.min[0] + (link.alongX ? along : away), link.min[1] - 0.999, link.min[2] + (link.alongX ? away : along), java.util.Set.of(), 0, 0, true); c.player.setPortalCooldown(100000);
        } }.runTaskTimer(this, 5, 1);
    }

    // ------------------------------------------------------------ portals like on a real server: natural terrain, not aligned, exit not loaded
    Link toNether, toOver;
    void realBuild(int offX, int offZ) {
        World nether = Bukkit.getWorlds().get(1); int x = 5000, z = 5000, y = w.getHighestBlockYAt(x, z) + 1, nx = 625 + offX, nz = 625 + offZ, ny = 70;
        for (int dx = -9; dx <= 9; dx++) for (int dz = -9; dz <= 9; dz++) for (int dy = 0; dy < 9; dy++) nether.getBlockAt(nx + dx, ny + dy, nz + dz).setType(Material.AIR, false);
        frame(w, x, y, z, true); frame(nether, nx, ny, nz, true);
        toNether = new Link(); toNether.to = ((org.bukkit.craftbukkit.CraftWorld) nether).getHandle(); toNether.min = new int[] {x + 1, y + 1, z}; toNether.exit = new int[] {nx + 1, ny + 1, nz}; toNether.alongX = true; toNether.w = 2; toNether.h = 3;
        toOver = new Link(); toOver.to = ((org.bukkit.craftbukkit.CraftWorld) w).getHandle(); toOver.min = toNether.exit; toOver.exit = toNether.min; toOver.alongX = true; toOver.w = 2; toOver.h = 3;
        log("real built, overworld y=" + y);
    }
    void real(boolean inNether, double away) throws Exception {
        World here = Bukkit.getWorlds().get(inNether ? 1 : 0); Link link = inNether ? toOver : toNether; double x = link.min[0] + 1, y = link.min[1], z = link.min[2] + 0.5 + away;
        log("exit chunk loaded before: " + Bukkit.getWorlds().get(inNether ? 0 : 1).isChunkLoaded(link.exit[0] >> 4, link.exit[2] >> 4));
        Client c = clients.isEmpty() ? join("TTView", here, x, y, z) : clients.get(0);
        ServerLevel lv = ((org.bukkit.craftbukkit.CraftWorld) here).getHandle(); c.player.teleportTo(lv, x, y, z, java.util.Set.of(), 0, 0, true); c.player.setPortalCooldown(100000);
        long[] last = {System.nanoTime(), 0};
        new BukkitRunnable() { int t; @Override public void run() {
            long now = System.nanoTime(); last[1] = Math.max(last[1], now - last[0]); last[0] = now;
            if (++t % 20 == 0) { log("real " + here.getName() + " t=" + t / 20 + "s depth=" + dev.ducky.rime.RimePortalView.shownDepth(c.player) + " blocks=" + c.updates.get() + " panels=" + c.panels.size() + " longestTick=" + last[1] / 1000000 + "ms pictures=" + dev.ducky.rime.RimePortalView.JOBS.get() + " failed=" + dev.ducky.rime.RimePortalView.FAILURES.get()
                + " loaded=" + Bukkit.getWorlds().get(0).getLoadedChunks().length + "/" + Bukkit.getWorlds().get(1).getLoadedChunks().length); last[1] = 0; }
            if (t == 240) { cancel(); if (dev.ducky.rime.RimePortalView.lastFailure != null) dev.ducky.rime.RimePortalView.lastFailure.printStackTrace(System.out);
                log("real picture " + shot(c, link, here, 32, "real-" + (inNether ? "n" : "o") + ".png", true)); log("real done " + here.getName()); }
        } }.runTaskTimer(this, 1, 1);
    }

    /** Walks through the overworld portal like a player, steps away on the other side and keeps looking. */
    void trip(int seconds) throws Exception {
        int[] m = toNether.min; Client c = clients.isEmpty() ? join("TTView", w, m[0] + 1, m[1], m[2] + 7.5) : clients.get(0);
        World nether = Bukkit.getWorlds().get(1);
        new BukkitRunnable() { int t, since = -1; long last = System.nanoTime(), max, nanos, jobs, blocks, ticks, work; @Override public void run() {
            long now = System.nanoTime(); max = Math.max(max, now - last); last = now; ServerPlayer p = c.player; t++;
            boolean over = p.level().dimension() == net.minecraft.world.level.Level.OVERWORLD;
            if (over && since < 0) {
                if (t == 100) { p.teleportTo(p.level(), m[0] + 1, m[1], m[2] + 0.5, java.util.Set.of(), 0, 0, true); p.setPortalCooldown(0); }
                if (t > 100) { BlockPos at = p.blockPosition(); if (p.level().getBlockState(at).getBlock() instanceof net.minecraft.world.level.block.NetherPortalBlock b) p.setAsInsidePortal(b, at); p.doTick(); }
                if (t > 400) { log("trip: stuck"); cancel(); }
                return;
            }
            if (since < 0) log("trip: arrived at " + p.blockPosition() + " expected " + Arrays.toString(toNether.exit));
            since++;
            if (since == 10) { p.teleportTo(p.level(), toOver.min[0] + 1, toOver.min[1], toOver.min[2] + 7.5, java.util.Set.of(), 0, 0, true); p.setPortalCooldown(100000); }
            if (since % 20 == 0 && (since <= 200 || since % 200 == 0)) {
                long n = dev.ducky.rime.RimePortalView.NANOS.get(), j = dev.ducky.rime.RimePortalView.JOBS.get(), b = c.updates.get(), u = dev.ducky.rime.RimePortalView.UPDATES.get(), wk = dev.ducky.rime.RimePortalView.WORK.get();
                log("trip t=" + since / 20 + "s depth=" + dev.ducky.rime.RimePortalView.shownDepth(p) + " ms/tick=" + String.format(Locale.ROOT, "%.3f", (n - nanos) / 1e6 / Math.max(1, u - ticks)) + " pictures=" + (j - jobs) + " work=" + (wk - work) / 1000000 + "ms failed=" + dev.ducky.rime.RimePortalView.FAILURES.get()
                    + " blocks=" + (b - blocks) + " panels=" + c.panels.size() + " longestTick=" + max / 1000000 + "ms preloads=" + dev.ducky.rime.RimePortals.PRELOADS.get() + " loaded=" + w.getLoadedChunks().length + "/" + nether.getLoadedChunks().length);
                nanos = n; jobs = j; blocks = b; ticks = u; work = wk; max = 0;
            }
            if (since == seconds * 20) { cancel(); log("trip picture " + shot(c, toOver, nether, dev.ducky.rime.RimePortalView.shownDepth(p), "trip.png", true));
                if (dev.ducky.rime.RimePortalView.lastFailure != null) dev.ducky.rime.RimePortalView.lastFailure.printStackTrace(System.out); log("trip done"); }
        } }.runTaskTimer(this, 1, 1);
    }

    /** The Nether portal stands in solid netherrack with a small room, the usual case. Walks up to it, stops, sprints past. */
    void rock() throws Exception {
        World nether = Bukkit.getWorlds().get(1); int nx = toOver.min[0], ny = toOver.min[1], nz = toOver.min[2];
        for (int x = -60; x <= 60; x++) for (int z = -60; z <= 60; z++) for (int y = 5; y < 122; y++) {
            var b = nether.getBlockAt(nx + x, y, nz + z); if (b.getType() == Material.OBSIDIAN || b.getType() == Material.NETHER_PORTAL) continue;
            boolean room = y >= ny && y < ny + 4 && Math.abs(x - 1) <= 4 && z >= -2 && z <= 10; b.setType(room ? Material.AIR : Material.NETHERRACK, false);
        }
        log("rock built");
        Client c = clients.isEmpty() ? join("TTView", nether, nx + 1, ny, nz + 9.5) : clients.get(0); ServerLevel lv = ((org.bukkit.craftbukkit.CraftWorld) nether).getHandle();
        c.player.setPortalCooldown(1000000); c.player.teleportTo(lv, nx + 1, ny, nz + 9.5, java.util.Set.of(), 0, 0, true);
        new BukkitRunnable() { int t = -200; long blocks, sum, peak; int wrong; @Override public void run() {
            t++; if (t < 0) return; long b = c.updates.get(); if (t > 0) { sum += b - blocks; peak = Math.max(peak, b - blocks); }
            // 0-60 walk up from 9 to 1.5 blocks away, stand, then sprint sideways in front of it
            double away = t <= 40 ? 9 - 7.5 * t / 40 : 1.5, side = t <= 100 ? 0 : 3.5 * Math.sin((t - 100) * 0.08);
            if (t <= 220) c.player.absSnapTo(nx + 1 + side, ny, nz + 0.5 + away, 0, 0);
            if (t == 0 || t == 20 || t == 40 || t == 44 || t == 50 || t == 60 || t == 100 || t == 130 || t == 160 || t == 219 || t == 230 || t == 260) {
                log("rock t=" + t + " away=" + String.format(java.util.Locale.ROOT, "%.1f side=%.1f", away, side) + " blocksSinceLast=" + sum + " peakPerTick=" + peak + " " + shot(c, toOver, nether, 32, "rock-" + t + ".png", true)); sum = 0; peak = 0;
            }
            blocks = c.updates.get(); if (t == 261) { sum = 0; peak = 0; c.player.teleportTo(lv, nx + 1, ny + 30, nz + 55, java.util.Set.of(), 0, 0, true); }
            if (t == 340) { cancel(); int left = 0; for (var e : c.blocks.entrySet()) { var bp = BlockPos.of(e.getKey()); if (lv.hasChunk(bp.getX() >> 4, bp.getZ() >> 4) && lv.getBlockState(bp) != e.getValue()) { if (left++ < 12) log("left " + bp + " client " + e.getValue() + " real " + lv.getBlockState(bp)); } }
                log("rock away: blocks=" + sum + " peakPerTick=" + peak + " fakeBlocksLeft=" + left + " panels=" + c.panels.size()); log("rock done"); }
        } }.runTaskTimer(this, 1, 1);
    }
}
