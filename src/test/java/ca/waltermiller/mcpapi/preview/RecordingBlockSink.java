package ca.waltermiller.mcpapi.preview;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * BlockSink that records writes in memory without touching the world.
 * Reads return the recorded state if the position has been written; otherwise they
 * fall back to the underlying world so task logic that inspects existing terrain
 * (support fills, pane connections, torch attachment) continues to work.
 *
 * Insertion order is preserved for downstream consumers that care about task order.
 */
public final class RecordingBlockSink implements BlockSink {
    private final ServerLevel world;
    private final LinkedHashMap<BlockPos, BlockState> placed = new LinkedHashMap<>();

    public RecordingBlockSink(ServerLevel world) {
        this.world = world;
    }

    @Override
    public boolean setBlockState(BlockPos pos, BlockState state, int flags) {
        placed.put(pos.immutable(), state);
        return true;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        BlockState recorded = placed.get(pos);
        if (recorded != null) {
            return recorded;
        }
        return world.getBlockState(pos);
    }

    @Override
    public ServerLevel world() {
        return world;
    }

    /**
     * Ordered view of all blocks the sink has recorded. The returned map is
     * unmodifiable; the underlying data is not copied, so do not mutate the sink
     * while iterating.
     */
    public Map<BlockPos, BlockState> placedBlocks() {
        return Collections.unmodifiableMap(placed);
    }
}
