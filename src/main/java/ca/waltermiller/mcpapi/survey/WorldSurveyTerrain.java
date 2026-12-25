package ca.waltermiller.mcpapi.survey;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.levelgen.Heightmap;

/** Only used on the server thread; preflight never waits for or creates chunks. */
public final class WorldSurveyTerrain implements SiteSurvey.Terrain {
    private final ServerLevel world;

    public WorldSurveyTerrain(ServerLevel world) { this.world = world; }
    public int bottomY() { return world.getMinY(); }
    public int topYInclusive() { return world.getMaxY(); }
    public boolean ceiling() { return world.dimensionType().hasCeiling(); }
    public boolean chunkLoaded(int x, int z) {
        return world.getChunkSource().getChunkNow(x, z) != null;
    }
    public int surfaceY(int x, int z) { return world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z); }
    public SiteSurvey.Cell cell(int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        var state = world.getBlockState(pos);
        var fluid = state.getFluidState();
        boolean collision = !state.getCollisionShape(world, pos).isEmpty();
        boolean vegetation = state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)
            || (!collision && (state.getBlock() instanceof VegetationBlock
                || state.getBlock() instanceof SugarCaneBlock || state.getBlock() instanceof VineBlock));
        return new SiteSurvey.Cell(state.isAir(), vegetation, fluid.is(FluidTags.WATER), fluid.is(FluidTags.LAVA),
            collision, state.isFaceSturdy(world, pos, Direction.UP));
    }
}
