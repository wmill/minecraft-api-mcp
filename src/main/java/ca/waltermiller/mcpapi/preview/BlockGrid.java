package ca.waltermiller.mcpapi.preview;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Sparse voxel container built from RecordingBlockSink.placedBlocks(). Stores
 * block identifier strings (e.g. "minecraft:stone") keyed by BlockPos, along
 * with the enclosing bounding box and the {@link LightFixture} of each torch or lantern.
 */
public final class BlockGrid {
    private final Map<BlockPos, String> cells;
    private final Map<BlockPos, LightFixture> fixtures;
    private final int minX, minY, minZ;
    private final int maxX, maxY, maxZ;

    public BlockGrid(Map<BlockPos, String> cells, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        this(cells, Map.of(), minX, minY, minZ, maxX, maxY, maxZ);
    }

    private BlockGrid(Map<BlockPos, String> cells, Map<BlockPos, LightFixture> fixtures,
                      int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        this.cells = cells;
        this.fixtures = fixtures;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
    }

    /** An empty grid sentinel with an inverted (invalid) bounding box. */
    public static BlockGrid empty() {
        return new BlockGrid(Map.of(), 0, 0, 0, -1, -1, -1);
    }

    public static BlockGrid from(Map<BlockPos, BlockState> placed) {
        return from(placed, (Function<BlockPos, BlockState>) null, 0);
    }

    public static BlockGrid from(Map<BlockPos, BlockState> placed, ServerLevel world, int terrainMargin) {
        return from(placed, terrainMargin > 0 && world != null ? world::getBlockState : null, terrainMargin);
    }

    static BlockGrid from(Map<BlockPos, BlockState> placed, Function<BlockPos, BlockState> terrainLookup, int terrainMargin) {
        Map<BlockPos, String> placedIds = new LinkedHashMap<>(placed.size());
        // Terrain is looked up first, then overridden by the placed blocks.
        Map<BlockPos, LightFixture> fixtures = new HashMap<>();
        Function<BlockPos, String> terrainIdLookup = terrainLookup == null
                ? null
                : pos -> {
                    BlockState state = terrainLookup.apply(pos);
                    if (state == null) return null;
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    if (!placed.containsKey(pos)) addFixture(fixtures, pos, id, state);
                    return id;
                };
        for (Map.Entry<BlockPos, BlockState> entry : placed.entrySet()) {
            String id = BuiltInRegistries.BLOCK.getKey(entry.getValue().getBlock()).toString();
            if (!isAir(id)) {
                placedIds.put(entry.getKey(), id);
                addFixture(fixtures, entry.getKey(), id, entry.getValue());
            }
        }
        return fromIds(placedIds, terrainIdLookup, terrainMargin).withFixtures(fixtures);
    }

    private static void addFixture(Map<BlockPos, LightFixture> fixtures, BlockPos pos, String id, BlockState state) {
        Map<String, String> properties = new HashMap<>();
        for (Property<?> property : state.getProperties()) {
            properties.put(property.getName(), state.getValue(property).toString());
        }
        LightFixture fixture = LightFixture.of(id, properties);
        if (fixture != null) {
            fixtures.put(pos, fixture);
        }
    }

    /** This grid with some of its cells drawn as torches or lanterns. */
    BlockGrid withFixtures(Map<BlockPos, LightFixture> fixtures) {
        return new BlockGrid(cells, Map.copyOf(fixtures), minX, minY, minZ, maxX, maxY, maxZ);
    }

    static BlockGrid fromIds(Map<BlockPos, String> placed, Function<BlockPos, String> terrainLookup, int terrainMargin) {
        if (placed.isEmpty()) {
            return empty();
        }

        Map<BlockPos, String> cells = terrainMargin > 0 && terrainLookup != null
                ? sampleTerrain(placed, terrainLookup, terrainMargin)
                : new LinkedHashMap<>(placed.size());

        for (Map.Entry<BlockPos, String> entry : placed.entrySet()) {
            if (isAir(entry.getValue())) continue;
            cells.put(entry.getKey(), entry.getValue());
        }

        if (cells.isEmpty()) {
            return empty();
        }

        return fromResolvedCells(cells);
    }

    public boolean isEmpty() {
        return cells.isEmpty();
    }

    /**
     * Returns a copy of this grid rotated 0/90/180/270° around the Y axis so that the
     * requested view direction projects correctly under the renderer's south-facing
     * iso projection. Cells are renormalized to origin (0, minY, 0).
     */
    public BlockGrid rotated(PreviewViewDirection viewDirection) {
        if (viewDirection == PreviewViewDirection.SOUTH || isEmpty()) {
            return this;
        }
        int w = width();
        int d = depth();
        int newWidth = viewDirection == PreviewViewDirection.NORTH ? w : d;
        int newDepth = viewDirection == PreviewViewDirection.NORTH ? d : w;

        Map<BlockPos, String> rotatedCells = new HashMap<>(cells.size());
        Map<BlockPos, LightFixture> rotatedFixtures = new HashMap<>(fixtures.size());
        for (Map.Entry<BlockPos, String> entry : cells.entrySet()) {
            BlockPos pos = entry.getKey();
            int cx = pos.getX() - minX;
            int cz = pos.getZ() - minZ;
            int rx;
            int rz;
            switch (viewDirection) {
                case WEST -> { rx = cz;          rz = w - 1 - cx; }
                case NORTH -> { rx = w - 1 - cx; rz = d - 1 - cz; }
                case EAST -> { rx = d - 1 - cz;  rz = cx; }
                default -> throw new IllegalStateException("unreachable");
            }
            BlockPos rotatedPos = new BlockPos(rx, pos.getY(), rz);
            rotatedCells.put(rotatedPos, entry.getValue());
            LightFixture fixture = fixtures.get(pos);
            if (fixture != null) {
                rotatedFixtures.put(rotatedPos, fixture.rotated(viewDirection));
            }
        }
        return new BlockGrid(rotatedCells, rotatedFixtures, 0, minY, 0, newWidth - 1, maxY, newDepth - 1);
    }

    public String blockAt(int x, int y, int z) {
        return cells.get(new BlockPos(x, y, z));
    }

    public boolean isAir(int x, int y, int z) {
        String id = blockAt(x, y, z);
        return id == null || isAir(id);
    }

    /** The torch or lantern in this cell, or null. */
    LightFixture fixtureAt(int x, int y, int z) {
        return fixtures.get(new BlockPos(x, y, z));
    }

    /** Whether the faces of neighbouring blocks show through this cell. */
    boolean isSeeThrough(int x, int y, int z) {
        return isAir(x, y, z) || fixtureAt(x, y, z) != null;
    }

    public int width() {
        return maxX - minX + 1;
    }

    public int height() {
        return maxY - minY + 1;
    }

    public int depth() {
        return maxZ - minZ + 1;
    }

    public int minX() { return minX; }
    public int minY() { return minY; }
    public int minZ() { return minZ; }

    private record Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        static Bounds of(Iterable<BlockPos> positions) {
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (BlockPos pos : positions) {
                if (pos.getX() < minX) minX = pos.getX();
                if (pos.getY() < minY) minY = pos.getY();
                if (pos.getZ() < minZ) minZ = pos.getZ();
                if (pos.getX() > maxX) maxX = pos.getX();
                if (pos.getY() > maxY) maxY = pos.getY();
                if (pos.getZ() > maxZ) maxZ = pos.getZ();
            }
            return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    private static BlockGrid fromResolvedCells(Map<BlockPos, String> cells) {
        Bounds b = Bounds.of(cells.keySet());
        return new BlockGrid(new HashMap<>(cells), b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
    }

    private static Map<BlockPos, String> sampleTerrain(
            Map<BlockPos, String> placed,
            Function<BlockPos, String> terrainLookup,
            int terrainMargin) {
        Bounds b = Bounds.of(placed.keySet());

        Map<BlockPos, String> cells = new LinkedHashMap<>();
        for (int x = b.minX - terrainMargin; x <= b.maxX + terrainMargin; x++) {
            for (int y = b.minY - terrainMargin; y <= b.maxY + terrainMargin; y++) {
                for (int z = b.minZ - terrainMargin; z <= b.maxZ + terrainMargin; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    String id = terrainLookup.apply(pos);
                    if (!isAir(id)) {
                        cells.put(pos, id);
                    }
                }
            }
        }
        return cells;
    }

    private static boolean isAir(String id) {
        return id == null
                || id.equals("minecraft:air")
                || id.equals("minecraft:cave_air")
                || id.equals("minecraft:void_air");
    }
}
