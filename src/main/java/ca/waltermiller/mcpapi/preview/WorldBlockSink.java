package ca.waltermiller.mcpapi.preview;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Pass-through BlockSink that applies writes directly to a ServerLevel.
 * This preserves current task execution behavior.
 */
public final class WorldBlockSink implements BlockSink {
    private final ServerLevel world;

    public WorldBlockSink(ServerLevel world) {
        this.world = world;
    }

    @Override
    public boolean setBlockState(BlockPos pos, BlockState state, int flags) {
        return world.setBlock(pos, state, flags);
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return world.getBlockState(pos);
    }

    @Override
    public ServerLevel world() {
        return world;
    }
}
