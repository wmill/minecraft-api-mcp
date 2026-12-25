package ca.waltermiller.mcpapi.terrain;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.endpoints.StructurePlacementEffect;
import ca.waltermiller.mcpapi.preview.SurfaceCategory;
import ca.waltermiller.mcpapi.snapshot.RegionSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** Server-thread world access for terrain smoothing. */
public final class WorldTerrainAccess implements TerrainAccess {
    /** Deepest walk through vegetation before a column is treated as unknown (giant trees are ~30). */
    static final int MAX_VEGETATION_DEPTH = 48;
    private static final int VEGETATION_FLAGS = Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS;
    private static final int TERRAIN_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final Set<String> ICE = Set.of("ice", "packed_ice", "blue_ice", "frosted_ice");
    private static final Set<SurfaceCategory> NATURAL = Set.of(
        SurfaceCategory.GRASS_DIRT, SurfaceCategory.SAND_GRAVEL, SurfaceCategory.STONE, SurfaceCategory.SNOW_ICE);

    private final ServerLevel world;
    private final Map<String, BlockState> states = new HashMap<>();

    public WorldTerrainAccess(ServerLevel world) { this.world = world; }

    public boolean chunkLoaded(int chunkX, int chunkZ) {
        return world.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
    }

    public GroundColumn sample(int x, int z) {
        if (!chunkLoaded(x >> 4, z >> 4)) return GroundColumn.UNLOADED_COLUMN;
        int surface = world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, surface - 1, z);
        int y = surface;
        while (y > world.getMinY() + 1 && isVegetation(world.getBlockState(pos.setY(y - 1)))) {
            if (surface - y >= MAX_VEGETATION_DEPTH) {
                return new GroundColumn(GroundColumn.Kind.BUILT, surface, surface, null, null);
            }
            y--;
        }
        BlockState topState = world.getBlockState(pos.setY(y - 1));
        String top = id(topState);
        String name = top.substring(top.indexOf(':') + 1);
        SurfaceCategory category = SurfaceCategory.classify(top);
        if (!topState.getFluidState().isEmpty() || ICE.contains(name)
                || category == SurfaceCategory.WATER || category == SurfaceCategory.LAVA) {
            return new GroundColumn(GroundColumn.Kind.FLUID, y, surface, top, null);
        }
        if (!NATURAL.contains(category)) return new GroundColumn(GroundColumn.Kind.BUILT, y, surface, top, null);
        return new GroundColumn(GroundColumn.Kind.GROUND, y, surface, top, fillFor(top, id(world.getBlockState(pos.setY(y - 2)))));
    }

    /** The block below the top when it is natural ground, otherwise a sensible stand-in. */
    static String fillFor(String top, String below) {
        String b = below.substring(below.indexOf(':') + 1);
        if (NATURAL.contains(SurfaceCategory.classify(below)) && !ICE.contains(b)) {
            if (b.endsWith("_ore")) return b.startsWith("deepslate_") ? "minecraft:deepslate" : "minecraft:stone";
            if (!b.equals("grass_block") && !b.equals("podzol") && !b.equals("mycelium") && !b.startsWith("snow")) {
                return below;
            }
        }
        String t = top.substring(top.indexOf(':') + 1);
        return switch (t) {
            case "grass_block", "podzol", "mycelium", "moss_block", "rooted_dirt", "coarse_dirt", "mud",
                 "snow_block", "powder_snow" -> "minecraft:dirt";
            default -> top;
        };
    }

    /** Plants, trees and snow layers sitting on the ground; never fluids or player-shaped wood. */
    static boolean isVegetation(BlockState state) {
        if (!state.getFluidState().isEmpty()) return false;
        if (state.isAir()) return true;
        Block block = state.getBlock();
        String id = BuiltInRegistries.BLOCK.getKey(block).getPath();
        if (id.startsWith("stripped_")) return false;
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) return true;
        if (block instanceof VegetationBlock || block instanceof SugarCaneBlock || block instanceof VineBlock
                || block instanceof SnowLayerBlock || block instanceof CactusBlock || block instanceof BambooStalkBlock
                || block instanceof BambooSaplingBlock || block instanceof CocoaBlock) {
            return true;
        }
        return state.canBeReplaced() || SurfaceCategory.classify(id) == SurfaceCategory.TREES;
    }

    public void clearVegetation(int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        if (!world.getBlockState(pos).isAir()) world.setBlock(pos, Blocks.AIR.defaultBlockState(), VEGETATION_FLAGS);
    }

    public void setTerrain(int x, int y, int z, String blockId) {
        BlockState state = blockId == null ? Blocks.AIR.defaultBlockState()
            : states.computeIfAbsent(blockId, id -> {
                Identifier parsed = Identifier.tryParse(id);
                return parsed == null ? Blocks.DIRT.defaultBlockState() : BuiltInRegistries.BLOCK.getValue(parsed).defaultBlockState();
            });
        world.setBlock(new BlockPos(x, y, z), state, TERRAIN_FLAGS);
    }

    public CompoundTag capture(AreaBounds bounds) {
        return RegionSnapshot.capture(world, bounds);
    }

    public void placed(AreaBounds bounds) {
        StructurePlacementEffect.emit(world, bounds);
    }

    private static String id(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }
}
