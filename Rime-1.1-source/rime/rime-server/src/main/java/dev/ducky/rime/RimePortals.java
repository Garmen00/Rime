package dev.ducky.rime;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;

/** Nether portals without waiting: no delay, and the other side is loaded while a player walks up to the portal. */
public final class RimePortals {
    public static volatile boolean INSTANT = !"false".equalsIgnoreCase(System.getProperty("rime.instantPortals"));
    private static final int NEAR = 16, INTERVAL = 5, RADIUS = 3, REMEMBER = 1200, RETRY = 100;
    public static final AtomicLong PRELOADS = new AtomicLong();

    private record Key(Level level, long portal) {}
    private record Exit(BlockPos pos, int tick, RimePortalView.Frame frame) {} // pos null: no portal over there yet
    private static final Object2ObjectOpenHashMap<Key, Exit> EXITS = new Object2ObjectOpenHashMap<>();

    private RimePortals() {}

    public static void tick(final MinecraftServer server) {
        final int now = MinecraftServer.currentTick;
        if (!Rime.ENABLED) return;
        RimeHotspots.begin();
        RimePlugins.tick();
        if (now % REMEMBER == 0) EXITS.values().removeIf(exit -> now - exit.tick > REMEMBER + RETRY * 2); // those in use are renewed before
        if (now % INTERVAL == 0 && (INSTANT || RimePortalView.ENABLED)) {
            for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                RimePortalView.look(player, near(server, player, now));
            }
        }
        RimePortalView.tick(server);
    }

    /** Prepares the other side of the closest portal; returns what can be seen through it, or null. */
    private static RimePortalView.Frame near(final MinecraftServer server, final ServerPlayer player, final int now) {
        final ServerLevel level = player.level();
        final boolean nether = level.getTypeKey() == LevelStem.NETHER;
        if (player.isSpectator() || (!nether && level.dimension() != Level.OVERWORLD)) return null;
        final ServerLevel target = server.getLevel(nether ? Level.OVERWORLD : Level.NETHER);
        if (target == null || target == level) return null;
        final int range = RimePortalView.ENABLED ? Math.max(NEAR, RimePortalView.RANGE) : NEAR;
        final BlockPos portal = level.getPoiManager()
            .findClosest(type -> type.is(PoiTypes.NETHER_PORTAL), player.blockPosition(), range, PoiManager.Occupancy.ANY).orElse(null);
        if (portal == null) return null;
        final BlockState state = level.getBlockState(portal);
        if (!state.is(Blocks.NETHER_PORTAL)) return null;
        final Direction.Axis axis = state.getValue(BlockStateProperties.HORIZONTAL_AXIS);
        final BlockUtil.FoundRectangle area = BlockUtil.getLargestRectangleAround(portal, axis, 21, Direction.Axis.Y, 21, pos -> level.getBlockState(pos) == state);
        final Exit exit = preload(level, target, area, axis, !nether, now);
        return exit != null && RimePortalView.ENABLED ? exit.frame : null;
    }

    private static Exit preload(final ServerLevel level, final ServerLevel target, final BlockUtil.FoundRectangle area, final Direction.Axis axis, final boolean toNether, final int now) {
        final BlockPos portal = area.minCorner;
        final double scale = DimensionType.getTeleportationScale(level.dimensionType(), target.dimensionType());
        final BlockPos approximate = target.getWorldBorder().clampToBounds(portal.getX() * scale, portal.getY(), portal.getZ() * scale);
        final Key key = new Key(level, portal.asLong());
        Exit exit = EXITS.get(key);
        if (exit != null && exit.pos != null && target.getChunkSource().getChunkNow(exit.pos.getX() >> 4, exit.pos.getZ() >> 4) == null) {
            // known, but unloaded meanwhile: load it instead of searching again and again
            target.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(exit.pos), RADIUS);
            return null;
        }
        if (exit == null || now - exit.tick > (exit.pos == null ? RETRY : REMEMBER) || (exit.frame != null && (!exit.frame.valid()
            || exit.frame.width != area.axis1Size || exit.frame.height != area.axis2Size || exit.frame.axis != axis))) {
            // the ticket loads in the background; search only once that is done, so the search itself has little to load
            target.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(approximate), RADIUS);
            if (target.getChunkSource().getChunkNow(approximate.getX() >> 4, approximate.getZ() >> 4) == null) {
                // real portals are rarely exactly aligned: keep the known exit while the place to search from loads
                return exit != null && exit.frame != null && exit.frame.valid() && exit.frame.width == area.axis1Size && exit.frame.height == area.axis2Size && exit.frame.axis == axis ? keep(target, exit) : null;
            }
            int radius = target.paperConfig().environment.portalSearchRadius;
            if (level.paperConfig().environment.portalSearchVanillaDimensionScaling && toNether) radius = (int) (radius / target.dimensionType().coordinateScale());
            final BlockPos found = target.getPortalForcer().findClosestPortalPosition(approximate, target.getWorldBorder(), radius).orElse(null);
            final RimePortalView.Frame old = exit == null ? null : exit.frame;
            RimePortalView.Frame frame = found == null ? null : RimePortalView.frame(level, target, area, axis, found);
            if (old != null && frame != null && frame.same(old)) frame = old; // nothing to show anew
            exit = new Exit(found, now, frame);
            EXITS.put(key, exit);
            PRELOADS.incrementAndGet();
        }
        target.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(exit.pos == null ? approximate : exit.pos), RADIUS);
        if (exit.pos != null && RimePortalView.ENABLED) { // loaded only, nothing ticks there
            target.getChunkSource().addTicketWithRadius(TicketType.RIME_VIEW, ChunkPos.containing(exit.pos), RimePortalView.chunkRadius());
        }
        return exit;
    }

    private static Exit keep(final ServerLevel target, final Exit exit) {
        target.getChunkSource().addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(exit.pos), RADIUS);
        if (RimePortalView.ENABLED) target.getChunkSource().addTicketWithRadius(TicketType.RIME_VIEW, ChunkPos.containing(exit.pos), RimePortalView.chunkRadius());
        return exit;
    }
}
