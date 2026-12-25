package ca.waltermiller.mcpapi.marker;

import net.minecraft.world.entity.EntityTypes;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.phys.Vec3;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Server-thread only. Labels exist solely on clients and are never spawned or saved in a world. */
public final class AreaMarkerService {
    private final TemporaryMarkers<Marker> markers = new TemporaryMarkers<>(Clock.systemUTC(), Marker::clear);

    public Map<String, Object> create(ServerLevel world, MarkerSpec spec, String player) {
        if (spec.bounds().min_y() < world.getMinY() || spec.bounds().max_y() >= world.getMaxY()) {
            throw new IllegalArgumentException("Marker bounds must leave room for the outline inside the world's height limits");
        }
        var entry = markers.add(spec.durationSeconds(), () -> new Marker(world, spec, player));
        return Map.of("success", true, "marker_id", entry.id(), "world", world.dimension().identifier().toString(),
            "bounds", spec.bounds(), "label", spec.label(), "color", spec.color(),
            "duration_seconds", spec.durationSeconds(), "expires_at", entry.expires().toString());
    }

    public Map<String, Object> remove(String id) {
        return Map.of("success", true, "marker_id", id, "removed", markers.remove(id));
    }

    public void tick(MinecraftServer server) {
        markers.expire();
        if (server.getTickCount() % 10 == 0) {
            for (var entry : markers.entries()) entry.value().show(server.getTickCount() % 40 == 0);
        }
    }

    public void clear() {
        markers.clear();
    }

    private static final class Marker {
        final ServerLevel world;
        final MarkerSpec spec;
        final String player;
        final Display.TextDisplay label;
        final Map<UUID, ServerPlayer> viewers = new HashMap<>();
        final java.util.List<MarkerSpec.Point> points;
        final DustParticleOptions dust;

        Marker(ServerLevel world, MarkerSpec spec, String player) {
            this.world = world;
            this.spec = spec;
            this.player = player;
            points = spec.points(world.getMaxY());
            dust = new DustParticleOptions(MarkerSpec.COLORS.get(spec.color()), 1.5f);
            label = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, world);
            label.setPos(spec.centerX(), Math.min(world.getMaxY(), spec.bounds().max_y() + 2.0), spec.centerZ());
            label.setText(Component.literal(spec.label()).withColor(MarkerSpec.COLORS.get(spec.color())));
            label.setBillboardConstraints(Display.BillboardConstraints.CENTER);
            label.setBrightnessOverride(new Brightness(15, 15));
            label.setViewRange(2);
            label.setFlags((byte) (Display.TextDisplay.FLAG_SHADOW | Display.TextDisplay.FLAG_SEE_THROUGH));
        }

        void show(boolean refresh) {
            viewers.values().removeIf(viewer -> {
                if (!visible(viewer)) { hide(viewer); return true; }
                return false;
            });
            for (var viewer : world.getPlayers(this::visible)) {
                if (!spec.label().isEmpty() && (refresh || viewers.get(viewer.getUUID()) != viewer)) {
                    // Refresh also repairs labels cleared by respawn/dimension packets.
                    hide(viewer);
                    viewer.connection.send(new ClientboundAddEntityPacket(label.getId(), label.getUUID(),
                        label.getX(), label.getY(), label.getZ(), 0, 0, EntityTypes.TEXT_DISPLAY, 0, Vec3.ZERO, 0));
                    viewer.connection.send(new ClientboundSetEntityDataPacket(label.getId(), label.getEntityData().getNonDefaultValues()));
                }
                viewers.put(viewer.getUUID(), viewer);
                for (var point : points) world.sendParticles(viewer, dust, true, false,
                    point.x(), point.y(), point.z(), 1, 0, 0, 0, 0);
            }
        }

        boolean visible(ServerPlayer viewer) {
            return !viewer.hasDisconnected() && viewer.level() == world
                && (player == null || viewer.getName().getString().equalsIgnoreCase(player))
                && viewer.distanceToSqr(spec.centerX(), ((double) spec.bounds().min_y() + spec.bounds().max_y()) / 2, spec.centerZ()) <= 128 * 128;
        }

        void hide(ServerPlayer viewer) {
            if (!viewer.hasDisconnected()) viewer.connection.send(new ClientboundRemoveEntitiesPacket(label.getId()));
        }

        void clear() { viewers.values().forEach(this::hide); viewers.clear(); }
    }
}
