package ca.waltermiller.mcpapi.access;

import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** Server-thread adapter; never loads or generates chunks (callers check {@link #chunkLoaded} first). */
public final class WorldAccessTerrain implements AccessTerrain {
    private final ServerLevel world;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private final Map<BlockState, AccessCell> byState = new IdentityHashMap<>();

    public WorldAccessTerrain(ServerLevel world) { this.world = world; }

    public ServerLevel world() { return world; }
    public int bottomY() { return world.getMinY(); }
    public int topYInclusive() { return world.getMaxY(); }
    public boolean chunkLoaded(int chunkX, int chunkZ) { return world.getChunkSource().getChunkNow(chunkX, chunkZ) != null; }
    public int skyY(int x, int z) { return world.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z); }

    public AccessCell cell(int x, int y, int z) {
        cursor.set(x, y, z);
        BlockState state = world.getBlockState(cursor);
        AccessCell cached = byState.get(state);
        if (cached != null) return cached;
        AccessCell cell = describe(state);
        byState.put(state, cell);
        return cell;
    }

    private AccessCell describe(BlockState state) {
        var shape = state.getCollisionShape(world, cursor);
        boolean solid = !shape.isEmpty();
        double top = solid ? shape.max(Direction.Axis.Y) : 0;
        var fluid = state.getFluidState();
        boolean water = fluid.is(FluidTags.WATER) && !solid;
        boolean lava = fluid.is(FluidTags.LAVA);
        boolean hazard = state.is(BlockTags.FIRE)
            || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH)
            || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.WITHER_ROSE)
            || state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)
            || (state.is(BlockTags.CAMPFIRES) && state.hasProperty(CampfireBlock.LIT) && state.getValue(CampfireBlock.LIT));
        AccessCell.Openable openable = AccessCell.Openable.NONE;
        boolean open = false;
        if (state.getBlock() instanceof DoorBlock door) {
            openable = door.type().canOpenByHand() ? AccessCell.Openable.WOOD : AccessCell.Openable.IRON;
            open = state.getValue(DoorBlock.OPEN);
        } else if (state.getBlock() instanceof TrapDoorBlock) {
            openable = state.is(Blocks.IRON_TRAPDOOR) ? AccessCell.Openable.IRON : AccessCell.Openable.WOOD;
            open = state.getValue(TrapDoorBlock.OPEN);
        } else if (state.getBlock() instanceof FenceGateBlock) {
            openable = AccessCell.Openable.WOOD;
            open = state.getValue(FenceGateBlock.OPEN);
        }
        return new AccessCell(solid, top, state.is(BlockTags.CLIMBABLE), water, lava, hazard,
            state.is(BlockTags.STAIRS), openable, open);
    }
}
