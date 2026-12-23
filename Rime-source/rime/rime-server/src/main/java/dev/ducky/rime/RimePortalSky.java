package dev.ducky.rime;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Color;
import org.bukkit.craftbukkit.entity.CraftTextDisplay;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * The sky of the other side: a wall of evenly lit, colored panels right behind the last fake block, exactly as large as the
 * opening looks from the eye. The panels are backgrounds of blank text displays that only this player's client knows.
 */
final class RimePortalSky {
    /** Upper edges of the panels, degrees above the horizon. The sky changes fastest right above it. */
    private static final double[] EDGES = {0.0, 1.5, 3.0, 4.5, 6.0, 8.0, 10.5, 14.0, 19.0, 26.0, 34.0, 43.0, 53.0, 90.0};
    private static final double SKY_HEIGHT = 16.0; // the client's sky is a disc this far above the eye
    private static final double GAP = 0.1; // in front of the next row of real blocks, or both would flicker

    private final RimePortalView.Frame frame;
    private final Vec3 origin;
    private final CraftTextDisplay[] panels = new CraftTextDisplay[EDGES.length];
    private final Display.TextDisplay[] entities = new Display.TextDisplay[EDGES.length];
    private final int[] colors = new int[EDGES.length];
    private boolean spawned;
    private int lastSide, lastDepth, colored = Integer.MIN_VALUE;
    private double lastU = Double.NaN, lastV, lastN;

    RimePortalSky(final RimePortalView.Frame frame) {
        this.frame = frame;
        this.origin = Vec3.atLowerCornerOf(frame.min);
        for (int i = 0; i < EDGES.length; i++) {
            final Display.TextDisplay entity = this.entities[i] = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, frame.level);
            entity.setPosRaw(this.origin.x, this.origin.y, this.origin.z);
            entity.setText(Component.literal(" "));
            final CraftTextDisplay panel = this.panels[i] = (CraftTextDisplay) entity.getBukkitEntity();
            panel.setBrightness(new org.bukkit.entity.Display.Brightness(15, 15));
            panel.setInterpolationDuration(1);
            panel.setViewRange(4.0F);
            this.colors[i] = -1;
        }
    }

    void remove(final ServerPlayer player) {
        if (!this.spawned) return;
        final int[] ids = new int[this.entities.length];
        for (int i = 0; i < ids.length; i++) ids[i] = this.entities[i].getId();
        player.connection.send(new ClientboundRemoveEntitiesPacket(ids));
        this.spawned = false;
    }

    void update(final ServerPlayer player, final int side, final int depth, final double eu, final double ev, final double en) {
        final int now = MinecraftServer.currentTick;
        final boolean moved = side != this.lastSide || depth != this.lastDepth || Double.isNaN(this.lastU)
            || Math.abs(eu - this.lastU) + Math.abs(ev - this.lastV) + Math.abs(en - this.lastN) > 0.01;
        final double distance = en + depth + 0.5 - GAP;
        if (moved && depth != this.lastDepth || now - this.colored >= 20 || this.colored == Integer.MIN_VALUE) {
            this.colored = now;
            this.color(player, distance);
        }
        if (moved) {
            this.place(side, depth, eu, ev, en, distance);
            this.lastSide = side;
            this.lastDepth = depth;
            this.lastU = eu;
            this.lastV = ev;
            this.lastN = en;
        }
        final List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        for (final Display.TextDisplay entity : this.entities) {
            if (!this.spawned) {
                packets.add(new ClientboundAddEntityPacket(entity.getId(), entity.getUUID(), this.origin.x, this.origin.y, this.origin.z, 0.0F, 0.0F,
                    EntityTypes.TEXT_DISPLAY, 0, Vec3.ZERO, 0.0));
            }
            final List<SynchedEntityData.DataValue<?>> dirty = entity.getEntityData().packDirty();
            final List<SynchedEntityData.DataValue<?>> values = this.spawned ? dirty : entity.getEntityData().getNonDefaultValues();
            if (values != null) packets.add(new ClientboundSetEntityDataPacket(entity.getId(), values));
        }
        this.spawned = true;
        if (!packets.isEmpty()) player.connection.send(new ClientboundBundlePacket(packets));
    }

    private void place(final int side, final int depth, final double eu, final double ev, final double en, final double distance) {
        // half a block larger than the opening on every side; the frame hides that
        final double scale = distance / (en + 0.5);
        final double u0 = eu + (-0.5 - eu) * scale, u1 = eu + (this.frame.width + 0.5 - eu) * scale;
        final double v0 = ev + (-0.5 - ev) * scale, v1 = ev + (this.frame.height + 0.5 - ev) * scale;
        final boolean xAxis = this.frame.axis == Direction.Axis.X;
        // panels face +z when not turned; turn them towards the viewer
        final float yaw = (float) Math.toRadians(xAxis ? (side > 0 ? 180.0 : 0.0) : (side > 0 ? -90.0 : 90.0));
        final Quaternionf turn = new Quaternionf().rotationY(yaw);
        final Vector3f right = turn.transform(new Vector3f(1.0F, 0.0F, 0.0F));
        final boolean along = (xAxis ? right.x : right.z) > 0.0F; // does the panel's x run with u?
        final double normal = 0.5 + side * (depth + 0.5 - GAP);
        for (int i = 0; i < EDGES.length; i++) {
            final double low = i == 0 ? v0 : Math.max(v0, ev + distance * Math.tan(Math.toRadians(EDGES[i - 1])));
            final double high = i == EDGES.length - 1 ? v1 : Math.min(v1, ev + distance * Math.tan(Math.toRadians(EDGES[i])));
            final float width = high > low ? (float) (u1 - u0) : 0.0F, height = (float) Math.max(0.0, high - low);
            final double start = along ? u0 : u1; // lower left corner as the viewer sees it
            final Vector3f corner = xAxis ? new Vector3f((float) start, (float) low, (float) normal) : new Vector3f((float) normal, (float) low, (float) start);
            // a blank text has a background of 5x10 pixels of 1/40 block, starting 2 pixels left of the entity
            corner.add(new Vector3f(right).mul(0.4F * width));
            final Vector3f size = new Vector3f(8.0F * width, 4.0F * height, 1.0F);
            final Transformation old = this.panels[i].getTransformation();
            if (old.getScale().equals(size, 1.0E-4F) && old.getTranslation().equals(corner, 1.0E-4F)) continue;
            this.panels[i].setTransformation(new Transformation(corner, turn, size, new Quaternionf()));
            this.panels[i].setInterpolationDelay(0);
        }
    }

    private void color(final ServerPlayer player, final double distance) {
        final ServerLevel target = this.frame.target;
        final Vec3 there = Vec3.atCenterOf(this.frame.exitMin), here = player.position();
        final Vector3fc rawFog = target.environmentAttributes().getValue(EnvironmentAttributes.FOG_COLOR, there);
        final Vector3fc sky = target.dimension() == Level.NETHER ? rawFog : target.environmentAttributes().getValue(EnvironmentAttributes.SKY_COLOR, there);
        // like the client: the shorter the view distance, the closer the horizon is to the sky color
        final double view = Math.min(32.0, player.getBukkitEntity().getViewDistance()) / 32.0;
        final Vector3fc fog = new Vector3f(rawFog).lerp(sky, (float) (1.0 - Math.pow(0.25 + 0.75 * view, 0.25)));
        final double end = Math.min(player.getBukkitEntity().getViewDistance() * 16.0, target.environmentAttributes().getValue(EnvironmentAttributes.SKY_FOG_END_DISTANCE, there));
        // the client mixes the fog of the player's own dimension into the panels; take that out beforehand
        final var local = this.frame.level.environmentAttributes();
        final Vector3fc localFog = local.getValue(EnvironmentAttributes.FOG_COLOR, here);
        final double localStart = local.getValue(EnvironmentAttributes.FOG_START_DISTANCE, here), localEnd = local.getValue(EnvironmentAttributes.FOG_END_DISTANCE, here);
        for (int i = 0; i < EDGES.length; i++) {
            final double angle = i == 0 ? 0.0 : Math.toRadians((EDGES[i - 1] + Math.min(EDGES[i], 60.0)) / 2.0);
            final float mix = i == 0 ? 1.0F : (float) Math.min(1.0, SKY_HEIGHT / Math.sin(angle) / Math.max(32.0, end));
            final Vector3f color = new Vector3f(sky).lerp(fog, mix);
            final double seen = distance / Math.cos(angle);
            final float haze = (float) Math.max(0.0, Math.min(0.8, (seen - localStart) / Math.max(1.0, localEnd - localStart)));
            // a channel cannot get brighter than full, so darken evenly instead of losing the hue
            float dim = 1.0F;
            for (int c = 0; c < 3; c++) if (color.get(c) > 0.0F) dim = Math.min(dim, (1.0F - haze + localFog.get(c) * haze) / color.get(c));
            color.mul(dim).sub(new Vector3f(localFog).mul(haze)).div(1.0F - haze);
            final int rgb = channel(color.x) << 16 | channel(color.y) << 8 | channel(color.z);
            if (rgb == this.colors[i]) continue;
            this.colors[i] = rgb;
            this.panels[i].setBackgroundColor(Color.fromARGB(255, rgb >> 16, rgb >> 8 & 255, rgb & 255));
        }
    }

    private static int channel(final float value) {
        return Math.max(0, Math.min(255, Math.round(value * 255.0F)));
    }
}
