package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.preview.BlockSink;
import ca.waltermiller.mcpapi.preview.WorldBlockSink;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Core block operations that can be used both programmatically and by HTTP endpoints.
 * This class contains the business logic for block operations without Javalin Context dependencies.
 */
public class BlocksEndpointCore {
    static final int MAX_CHUNK_SIZE = 64;         // per dimension
    static final int MAX_FILL_BLOCKS = 100_000;
    static final int MAX_HEIGHTMAP_POINTS = 10_000;

    private final AreaLockService locks;
    private final MinecraftServer server;
    private final org.slf4j.Logger logger;

    public BlocksEndpointCore(MinecraftServer server, org.slf4j.Logger logger) {
        this(server, logger, new AreaLockService());
    }

    public BlocksEndpointCore(MinecraftServer server, org.slf4j.Logger logger, AreaLockService locks) {
        this.locks = locks;
        this.server = server;
        this.logger = logger;
    }

    /**
     * Set blocks in a 3D array pattern
     */
    public CompletableFuture<BlockSetResult> setBlocks(BlockSetRequest request) {
        return setBlocks(request, null);
    }

    public CompletableFuture<BlockSetResult> setBlocks(BlockSetRequest request, String lockId) {
        CompletableFuture<BlockSetResult> future = new CompletableFuture<>();

        // Validate world
        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new BlockSetResult(false, "Unknown world: " + worldKey, 0, 0, null, 400));
            return future;
        }

        logger.info("Setting blocks in world {} starting at ({}, {}, {})",
            worldKey.identifier(), request.start_x, request.start_y, request.start_z);

        // Execute on server thread
        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> setBlocksInto(new WorldBlockSink(world), request, worldKey), BlockSetResult::success, future);

        return future;
    }

    /**
     * Core block-setting loop against a sink. Runs synchronously on the caller's thread —
     * the sink is responsible for thread-safety if it touches the world. Split from setBlocks
     * so dry-run callers can pass a recording sink.
     */
    public BlockSetResult setBlocksInto(BlockSink sink, BlockSetRequest request, ResourceKey<Level> worldKey) {
        try {
            int blocksSet = 0;
            int blocksSkipped = 0;

            for (int x = 0; x < request.blocks.length; x++) {
                for (int y = 0; y < request.blocks[x].length; y++) {
                    for (int z = 0; z < request.blocks[x][y].length; z++) {
                        BlockData blockData = request.blocks[x][y][z];

                        if (blockData == null) {
                            blocksSkipped++;
                            continue;
                        }

                        BlockState blockState = blockData.toBlockState();
                        if (blockState == null) {
                            logger.warn("Invalid block data: {}", blockData.block_name);
                            blocksSkipped++;
                            continue;
                        }

                        BlockPos pos = new BlockPos(request.start_x + x, request.start_y + y, request.start_z + z);

                        if (sink.setBlockState(pos, blockState)) {
                            blocksSet++;
                        } else {
                            logger.warn("Failed to set block {} at {}", blockData.block_name, pos);
                            blocksSkipped++;
                        }
                    }
                }
            }

            logger.info("Block operation completed: {} blocks set, {} blocks skipped",
                blocksSet, blocksSkipped);

            return new BlockSetResult(true, null, blocksSet, blocksSkipped, worldKey.identifier().toString());
        } catch (Exception e) {
            logger.error("Error setting blocks", e);
            return new BlockSetResult(false, "Exception during block setting: " + e.getMessage(), 0, 0, null);
        }
    }

    /**
     * Get a chunk of blocks from the world
     */
    public CompletableFuture<ChunkResult> getChunk(ChunkRequest request) {
        CheckedDimensions.volume(MAX_CHUNK_SIZE, request.size_x);
        CheckedDimensions.volume(MAX_CHUNK_SIZE, request.size_y);
        CheckedDimensions.volume(MAX_CHUNK_SIZE, request.size_z);
        CheckedDimensions.end(request.start_x, request.size_x);
        CheckedDimensions.end(request.start_y, request.size_y);
        CheckedDimensions.end(request.start_z, request.size_z);
        CompletableFuture<ChunkResult> future = new CompletableFuture<>();
        
        // Validate world
        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);
        
        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new ChunkResult(false, "Unknown world: " + worldKey, null, null, null, null, 400));
            return future;
        }
        
        // Validate chunk size limits (prevent huge requests)
        if (request.size_x > MAX_CHUNK_SIZE || request.size_y > MAX_CHUNK_SIZE || request.size_z > MAX_CHUNK_SIZE) {
            future.complete(new ChunkResult(false, "Chunk size too large. Maximum size is " + MAX_CHUNK_SIZE + " per dimension", null, null, null, null, 400));
            return future;
        }
        
        logger.info("Getting chunk from world {} at ({}, {}, {}) with size {}x{}x{}", 
            worldKey.identifier(), request.start_x, request.start_y, request.start_z, request.size_x, request.size_y, request.size_z);
        
        // Execute on server thread
        ca.waltermiller.mcpapi.operation.OperationHttp.dispatch(server::execute, () -> {
            try {
                // Create 3D array to hold block data
                BlockData[][][] blocks = new BlockData[request.size_x][request.size_y][request.size_z];
                List<SignData> signs = new ArrayList<>();
                
                // Iterate through the requested chunk area
                for (int x = 0; x < request.size_x; x++) {
                    for (int y = 0; y < request.size_y; y++) {
                        for (int z = 0; z < request.size_z; z++) {
                            // Calculate world position
                            BlockPos pos = new BlockPos(request.start_x + x, request.start_y + y, request.start_z + z);
                            
                            // Get block state at position
                            BlockState blockState = world.getBlockState(pos);
                            
                            // Convert to BlockData format
                            blocks[x][y][z] = BlockData.fromBlockState(blockState);
                            if (blockState.hasBlockEntity() && world.getBlockEntity(pos) instanceof SignBlockEntity sign) {
                                signs.add(SignData.of(pos, sign));
                            }
                        }
                    }
                }
                
                logger.info("Successfully retrieved chunk data: {}x{}x{} blocks", 
                    request.size_x, request.size_y, request.size_z);
                
                Map<String, Integer> startPosition = Map.of("x", request.start_x, "y", request.start_y, "z", request.start_z);
                Map<String, Integer> size = Map.of("x", request.size_x, "y", request.size_y, "z", request.size_z);
                
                future.complete(new ChunkResult(true, null, worldKey.identifier().toString(), startPosition, size, blocks, signs, 500));
                
            } catch (Exception e) {
                logger.error("Error getting chunk data", e);
                future.complete(new ChunkResult(false, "Exception during chunk retrieval: " + e.getMessage(), null, null, null, null));
            }
        }, future);
        
        return future;
    }

    /**
     * Fill a box/cuboid with a specific block type
     */
    public CompletableFuture<FillResult> fillBox(FillBoxRequest request) {
        return fillBox(request, null);
    }

    public CompletableFuture<FillResult> fillBox(FillBoxRequest request, String lockId) {
        int checkedTotal = CheckedDimensions.fill(request.x1, request.y1, request.z1, request.x2, request.y2, request.z2);
        CompletableFuture<FillResult> future = new CompletableFuture<>();
        
        // Validate world
        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);
        
        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new FillResult(false, "Unknown world: " + worldKey, 0, 0, 0, null, null, 400));
            return future;
        }
        
        // Calculate box bounds (ensure min/max are correct)
        int minX = Math.min(request.x1, request.x2);
        int maxX = Math.max(request.x1, request.x2);
        int minY = Math.min(request.y1, request.y2);
        int maxY = Math.max(request.y1, request.y2);
        int minZ = Math.min(request.z1, request.z2);
        int maxZ = Math.max(request.z1, request.z2);
        
        // Calculate box size for validation
        int totalBlocks = checkedTotal;
        
        // Validate box size (prevent huge operations)
        if (totalBlocks > MAX_FILL_BLOCKS) {
            future.complete(new FillResult(false, "Box too large. Maximum " + MAX_FILL_BLOCKS + " blocks allowed", 0, 0, 0, null, null, 400));
            return future;
        }
        
        logger.info("Filling box in world {} from ({}, {}, {}) to ({}, {}, {}) with {} blocks of type {}",
            worldKey.identifier(), minX, minY, minZ, maxX, maxY, maxZ, totalBlocks, request.block_type);

        // Execute on server thread
        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> fillBoxInto(new WorldBlockSink(world), request, worldKey, minX, minY, minZ, maxX, maxY, maxZ, totalBlocks), FillResult::success, future);

        return future;
    }

    /**
     * Core box-fill loop against a sink. Validates block identifier, expands into writes,
     * returns a FillResult. Runs synchronously on the caller's thread.
     */
    public FillResult fillBoxInto(BlockSink sink, FillBoxRequest request, ResourceKey<Level> worldKey,
                                  int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int totalBlocks) {
        CheckedDimensions.fill(minX, minY, minZ, maxX, maxY, maxZ);
        try {
            Identifier blockIdentifier = Identifier.tryParse(request.block_type);
            if (blockIdentifier == null) {
                return new FillResult(false, "Invalid block identifier: " + request.block_type, 0, 0, 0, null, null, 400);
            }

            Block block = BuiltInRegistries.BLOCK.getValue(blockIdentifier);
            if (block == null) {
                return new FillResult(false, "Unknown block: " + request.block_type, 0, 0, 0, null, null, 400);
            }

            BlockState blockState = block.defaultBlockState();
            int blocksSet = 0;
            int blocksFailed = 0;

            int flags = request.notify_neighbors ? Block.UPDATE_ALL : Block.UPDATE_CLIENTS;

            for (long lx = minX; lx <= maxX; lx++) {
                int x = (int) lx;
                for (long ly = minY; ly <= maxY; ly++) {
                    int y = (int) ly;
                    for (long lz = minZ; lz <= maxZ; lz++) {
                        int z = (int) lz;
                        BlockPos pos = new BlockPos(x, y, z);
                        if (sink.setBlockState(pos, blockState, flags)) {
                            blocksSet++;
                        } else {
                            blocksFailed++;
                        }
                    }
                }
            }

            logger.info("Box fill completed: {} blocks set, {} blocks failed", blocksSet, blocksFailed);

            Map<String, Map<String, Integer>> boxBounds = Map.of(
                "min", Map.of("x", minX, "y", minY, "z", minZ),
                "max", Map.of("x", maxX, "y", maxY, "z", maxZ)
            );

            return new FillResult(true, null, blocksSet, blocksFailed, totalBlocks, worldKey.identifier().toString(), boxBounds);
        } catch (Exception e) {
            logger.error("Error filling box", e);
            return new FillResult(false, "Exception during box fill: " + e.getMessage(), 0, 0, 0, null, null);
        }
    }

    /**
     * Get heightmap/topography for a rectangular area
     */
    public CompletableFuture<HeightmapResult> getHeightmap(HeightmapRequest request) {
        CheckedDimensions.volume(MAX_HEIGHTMAP_POINTS, CheckedDimensions.span(request.x1, request.x2), CheckedDimensions.span(request.z1, request.z2));
        CompletableFuture<HeightmapResult> future = new CompletableFuture<>();
        
        // Validate world
        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);
        
        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new HeightmapResult(false, "Unknown world: " + worldKey, null, null, null, null, null, null, 400));
            return future;
        }
        
        // Calculate area bounds (ensure min/max are correct)
        int minX = Math.min(request.x1, request.x2);
        int maxX = Math.max(request.x1, request.x2);
        int minZ = Math.min(request.z1, request.z2);
        int maxZ = Math.max(request.z1, request.z2);
        
        // Calculate area size for validation
        int sizeX = Math.toIntExact(CheckedDimensions.span(minX, maxX));
        int sizeZ = Math.toIntExact(CheckedDimensions.span(minZ, maxZ));
        int totalPoints = sizeX * sizeZ;
        
        // Validate area size (prevent huge operations)
        if (totalPoints > MAX_HEIGHTMAP_POINTS) {
            future.complete(new HeightmapResult(false, "Area too large. Maximum " + MAX_HEIGHTMAP_POINTS + " height points allowed", null, null, null, null, null, null, 400));
            return future;
        }
        
        // Parse heightmap type
        Heightmap.Types heightmapType;
        try {
            heightmapType = request.heightmap_type != null 
                ? Heightmap.Types.valueOf(request.heightmap_type.toUpperCase())
                : Heightmap.Types.WORLD_SURFACE;
        } catch (IllegalArgumentException e) {
            future.complete(new HeightmapResult(false, "Invalid heightmap type: " + request.heightmap_type + 
                ". Valid types: WORLD_SURFACE, MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES, OCEAN_FLOOR", null, null, null, null, null, null, 400));
            return future;
        }
        
        logger.info("Getting heightmap for world {} from ({}, {}) to ({}, {}) using {}", 
            worldKey.identifier(), minX, minZ, maxX, maxZ, heightmapType);
        
        // Execute on server thread
        ca.waltermiller.mcpapi.operation.OperationHttp.dispatch(server::execute, () -> {
            try {
                // Create 2D array to hold height data
                int[][] heights = new int[sizeX][sizeZ];
                int minHeight = Integer.MAX_VALUE;
                int maxHeight = Integer.MIN_VALUE;
                
                // Iterate through the area and get height at each point
                for (int x = 0; x < sizeX; x++) {
                    for (int z = 0; z < sizeZ; z++) {
                        int worldX = minX + x;
                        int worldZ = minZ + z;
                        
                        // Get height using Minecraft's heightmap
                        int height = world.getHeight(heightmapType, worldX, worldZ);
                        heights[x][z] = height;
                        
                        // Track min/max for statistics
                        minHeight = Math.min(minHeight, height);
                        maxHeight = Math.max(maxHeight, height);
                    }
                }
                
                logger.info("Successfully generated heightmap: {}x{} points, height range {}-{}", 
                    sizeX, sizeZ, minHeight, maxHeight);
                
                Map<String, Map<String, Integer>> areaBounds = Map.of(
                    "min", Map.of("x", minX, "z", minZ),
                    "max", Map.of("x", maxX, "z", maxZ)
                );
                Map<String, Integer> size = Map.of("x", sizeX, "z", sizeZ);
                Map<String, Integer> heightRange = Map.of("min", minHeight, "max", maxHeight);
                
                future.complete(new HeightmapResult(true, null, worldKey.identifier().toString(), areaBounds, size, heightmapType.toString(), heightRange, heights));
                
            } catch (Exception e) {
                logger.error("Error generating heightmap", e);
                future.complete(new HeightmapResult(false, "Exception during heightmap generation: " + e.getMessage(), null, null, null, null, null, null));
            }
        }, future);
        
        return future;
    }

    public CompletableFuture<int[][]> getHeightmapHeights(int x1, int z1, int x2, int z2, String worldName, String heightmapTypeName) {
        HeightmapRequest request = new HeightmapRequest();
        request.x1 = x1;
        request.z1 = z1;
        request.x2 = x2;
        request.z2 = z2;
        request.world = worldName;
        request.heightmap_type = heightmapTypeName;
        return getHeightmap(request).thenCompose(result -> {
            if (!result.success()) {
                return CompletableFuture.failedFuture(new IllegalStateException(result.error()));
            }
            return CompletableFuture.completedFuture(result.heights());
        });
    }

    /**
     * Heightmap plus the id of the top block in each column (the block just below the
     * heightmap Y), sampled on the server thread for the terrain map renderer.
     */
    public CompletableFuture<TerrainSampleResult> getTerrainSample(HeightmapRequest request) {
        return getHeightmap(request).thenCompose(heightmap -> {
            if (!heightmap.success()) {
                return CompletableFuture.completedFuture(
                    new TerrainSampleResult(false, heightmap.error(), heightmap, null));
            }
            CompletableFuture<TerrainSampleResult> future = new CompletableFuture<>();
            ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(heightmap.world());
            ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
            if (world == null) {
                future.complete(new TerrainSampleResult(false, "Unknown world: " + heightmap.world(), heightmap, null, 400));
                return future;
            }
            int minX = heightmap.areaBounds().get("min").get("x");
            int minZ = heightmap.areaBounds().get("min").get("z");
            int[][] heights = heightmap.heights();
            ca.waltermiller.mcpapi.operation.OperationHttp.dispatch(server::execute, () -> {
                try {
                    String[][] blocks = new String[heights.length][];
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    for (int x = 0; x < heights.length; x++) {
                        blocks[x] = new String[heights[x].length];
                        for (int z = 0; z < heights[x].length; z++) {
                            pos.set(minX + x, heights[x][z] - 1, minZ + z);
                            blocks[x][z] = BuiltInRegistries.BLOCK.getKey(world.getBlockState(pos).getBlock()).toString();
                        }
                    }
                    future.complete(new TerrainSampleResult(true, null, heightmap, blocks));
                } catch (Exception e) {
                    logger.error("Error sampling surface blocks", e);
                    future.complete(new TerrainSampleResult(false,
                        "Exception during surface sampling: " + e.getMessage(), heightmap, null));
                }
            }, future);
            return future;
        });
    }
}

// Result classes for core operations
record BlockSetResult(boolean success, String error, int blocksSet, int blocksSkipped, String world, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    BlockSetResult(boolean success, String error, int blocksSet, int blocksSkipped, String world) { this(success, error, blocksSet, blocksSkipped, world, 500); }
}
record ChunkResult(boolean success, String error, String world, Map<String, Integer> startPosition, Map<String, Integer> size, BlockData[][][] blocks, List<SignData> signs, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    ChunkResult(boolean success, String error, String world, Map<String, Integer> startPosition, Map<String, Integer> size, BlockData[][][] blocks) { this(success, error, world, startPosition, size, blocks, List.of(), 500); }
    ChunkResult(boolean success, String error, String world, Map<String, Integer> startPosition, Map<String, Integer> size, BlockData[][][] blocks, int failureStatus) { this(success, error, world, startPosition, size, blocks, List.of(), failureStatus); }
}
/** Text of one sign (standing, wall or hanging); each side is its lines top to bottom. */
record SignData(int x, int y, int z, List<String> front_lines, List<String> back_lines) {
    static SignData of(BlockPos pos, SignBlockEntity sign) {
        return new SignData(pos.getX(), pos.getY(), pos.getZ(),
            lines(sign.getText(SignTextSlot.FRONT)), lines(sign.getText(SignTextSlot.BACK)));
    }

    static List<String> lines(SignText text) {
        return text.getMessages(false).stream().map(Component::getString).toList();
    }
}
record FillResult(boolean success, String error, int blocksSet, int blocksFailed, int totalBlocks, String world, Map<String, Map<String, Integer>> boxBounds, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    FillResult(boolean success, String error, int blocksSet, int blocksFailed, int totalBlocks, String world, Map<String, Map<String, Integer>> boxBounds) { this(success, error, blocksSet, blocksFailed, totalBlocks, world, boxBounds, 500); }
}
record HeightmapResult(boolean success, String error, String world, Map<String, Map<String, Integer>> areaBounds, Map<String, Integer> size, String heightmapType, Map<String, Integer> heightRange, int[][] heights, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    HeightmapResult(boolean success, String error, String world, Map<String, Map<String, Integer>> areaBounds, Map<String, Integer> size, String heightmapType, Map<String, Integer> heightRange, int[][] heights) { this(success, error, world, areaBounds, size, heightmapType, heightRange, heights, 500); }
}
record TerrainSampleResult(boolean success, String error, HeightmapResult heightmap, String[][] surfaceBlocks, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    TerrainSampleResult(boolean success, String error, HeightmapResult heightmap, String[][] surfaceBlocks) { this(success, error, heightmap, surfaceBlocks, 500); }
}
