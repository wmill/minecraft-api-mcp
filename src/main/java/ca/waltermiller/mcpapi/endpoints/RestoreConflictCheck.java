package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.buildtask.model.BoundingBox;
import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.snapshot.RegionSnapshot;
import ca.waltermiller.mcpapi.snapshot.RestoreConflicts;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;

/**
 * Per-block check of what restoring {@code restoreTo} over {@code bounds} would erase of builds recorded after
 * {@code build} (undo, redo, clearing a build for revise_build). Runs on the server thread.
 */
final class RestoreConflictCheck {
    private RestoreConflictCheck() {}

    static RestoreConflicts.Report check(BuildService builds, SnapshotStore snapshots, ServerLevel world, Build build,
                                         AreaBounds bounds, CompoundTag restoreTo) throws Exception {
        List<Build> found = builds.findLaterOverlappingBuilds(build, new BoundingBox(bounds.min_x(), bounds.min_y(),
            bounds.min_z(), bounds.max_x(), bounds.max_y(), bounds.max_z()));
        List<RestoreConflicts.Later> later = new ArrayList<>();
        for (Build other : found) {
            later.add(new RestoreConflicts.Later(other.getId(), other.getName(), other.getStatus().name(),
                template(builds, snapshots, other)));
        }
        if (later.isEmpty()) return new RestoreConflicts.Report(List.of(), List.of());
        // Reading unloaded chunks would load them; judge by bounding boxes instead.
        if (world == null || restoreTo == null || !RegionSnapshot.missingChunks(world, bounds).isEmpty()) {
            return RestoreConflicts.Report.boundingBoxOnly(later);
        }
        Map<BlockPos, String> restored = new HashMap<>();
        for (Map.Entry<BlockPos, BlockState> entry : RegionSnapshot.states(restoreTo, bounds).entrySet()) {
            restored.put(entry.getKey(), BuiltInRegistries.BLOCK.getKey(entry.getValue().getBlock()).toString());
        }
        return RestoreConflicts.check(bounds, later, pos -> RegionSnapshot.blockId(world, pos),
            // Cells a block edit's snapshot leaves out are not written, so they stay as they are.
            pos -> restored.containsKey(pos) ? restored.get(pos) : RegionSnapshot.blockId(world, pos));
    }

    /** A later NBT placement's or block edit's template blocks in world coordinates; null when it has none saved. */
    private static Map<BlockPos, String> template(BuildService builds, SnapshotStore snapshots, Build other) {
        if (snapshots == null) return null;
        try {
            var placement = builds.getPlacementRecord(other.getId()).orElse(null);
            if (placement == null || placement.type() == TaskType.TERRAIN_SMOOTH) return null;
            var template = snapshots.loadTemplate(other.getId()).orElse(null);
            if (template == null) return null;
            var data = new StructurePlaceSettings().setRotation(Rotation.valueOf(placement.rotation()));
            return RegionSnapshot.templateBlocks(template, new BlockPos(placement.x(), placement.y(), placement.z()), data);
        } catch (Exception e) {
            // Task-queue builds, unreadable records or templates: fall back to the bounding box.
            return null;
        }
    }
}
