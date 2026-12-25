package ca.waltermiller.mcpapi.access;

import net.minecraft.world.entity.EntityTypes;
import ca.waltermiller.mcpapi.access.PlayerAccessSearch.Box;
import ca.waltermiller.mcpapi.access.PlayerAccessSearch.Doors;
import ca.waltermiller.mcpapi.access.PlayerAccessSearch.Pos;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;

/**
 * Vanilla land pathfinding with a villager that is never added to the world. Bypasses EntityNavigation
 * (which needs the mob on the ground in the world and moves the target) and calls the A* navigator directly,
 * over a ChunkCache of already-loaded chunks. Server thread only.
 */
public final class VanillaAccessProbe implements MobProbe {
    private final ServerLevel world;
    private final Box box;
    private final Doors doors;

    public VanillaAccessProbe(ServerLevel world, Box box, Doors doors) {
        this.world = world;
        this.box = box;
        this.doors = doors;
    }

    @Override
    public Result find(Pos start, double startFeet, Pos target, int maxNodes) {
        var mob = EntityTypes.VILLAGER.create(world, EntitySpawnReason.COMMAND);
        if (mob == null) return null;
        try {
            mob.snapTo(start.x() + 0.5, startFeet, start.z() + 0.5, 0, 0);
            mob.setOnGround(true);
            var maker = new WalkNodeEvaluator();
            maker.setCanPassDoors(true);
            maker.setCanOpenDoors(doors != Doors.NONE);
            maker.setCanFloat(true);
            var navigator = new PathFinder(maker, maxNodes);
            var cache = new PathNavigationRegion(world, new BlockPos(box.minX(), box.minY(), box.minZ()),
                new BlockPos(box.maxX(), box.maxY(), box.maxZ()));
            double dx = box.maxX() - box.minX(), dy = box.maxY() - box.minY(), dz = box.maxZ() - box.minZ();
            float followRange = (float) Math.max(64, 4 * Math.sqrt(dx * dx + dy * dy + dz * dz));
            BlockPos goal = new BlockPos(target.x(), target.y(), target.z());
            Path path = navigator.findPath(cache, mob, Set.of(goal), followRange, 0, 1.0f);
            if (path == null || path.getNodeCount() == 0) return new Result(false, null, List.of());
            List<Pos> nodes = new ArrayList<>(path.getNodeCount());
            for (int i = 0; i < path.getNodeCount(); i++) {
                BlockPos p = path.getNodePos(i);
                nodes.add(new Pos(p.getX(), p.getY(), p.getZ()));
            }
            Pos end = nodes.get(nodes.size() - 1);
            return new Result(path.canReach() && end.equals(target), end, nodes);
        } finally {
            mob.discard();
        }
    }
}
