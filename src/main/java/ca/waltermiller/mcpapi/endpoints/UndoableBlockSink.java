package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.preview.WorldBlockSink;
import ca.waltermiller.mcpapi.snapshot.RegionSnapshot;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Writes to the world, capturing the write's bounds just before the first block changes so that a request
 * rejected by validation costs nothing. Use it for one operation, on the server thread inside the area lock.
 */
final class UndoableBlockSink extends WorldBlockSink {
    private final AreaBounds bounds;
    private final SnapshotStore snapshots;
    private boolean started;
    private CompoundTag before;
    private String reason;

    /** {@code bounds} must hold every cell the operation can write; {@code snapshots} is null when undo is off. */
    UndoableBlockSink(ServerLevel world, AreaBounds bounds, SnapshotStore snapshots) {
        super(world);
        this.bounds = clip(bounds, world.getMinY(), world.getMaxY());
        this.snapshots = snapshots;
    }

    /** The bounds within the world's height, or null when they lie outside it. */
    static AreaBounds clip(AreaBounds b, int minY, int maxY) {
        int low = Math.max(b.min_y(), minY), high = Math.min(b.max_y(), maxY);
        return low > high ? null : new AreaBounds(b.min_x(), low, b.min_z(), b.max_x(), high, b.max_z());
    }

    @Override
    public boolean setBlockState(BlockPos pos, BlockState state, int flags) {
        if (!started) {
            started = true;
            if (bounds != null && snapshots != null) {
                if (snapshots.fits(bounds)) before = RegionSnapshot.capture(world(), bounds);
                else reason = "snapshot_too_large";
            }
        }
        return super.setBlockState(pos, state, flags);
    }

    /**
     * Pairs the result with every cell in the bounds that now differs, block entity data included: a sign
     * rewritten in place changes no block state, and a torch may drop when the block behind it goes.
     */
    <T extends OperationResult> Edited<T> finish(T result, String worldName, String mainBlock) {
        if (before == null) return new Edited<>(result, null, reason);
        CompoundTag after = RegionSnapshot.capture(world(), bounds);
        Set<BlockPos> changed = RegionSnapshot.changed(before, after, bounds);
        if (changed.isEmpty()) return new Edited<>(result, null, null);
        return new Edited<>(result, new BlockEdit(worldName, bounds, changed.size(), mainBlock,
            RegionSnapshot.only(before, bounds, changed), RegionSnapshot.only(after, bounds, changed)), null);
    }
}
