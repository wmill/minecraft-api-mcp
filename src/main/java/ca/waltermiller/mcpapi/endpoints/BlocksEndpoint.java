package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.preview.TerrainMapRenderer;
import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import io.javalin.Javalin;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;

public class BlocksEndpoint extends APIEndpoint {
    private static final int WRITE_TIMEOUT_SECONDS = 10;
    private static final int BULK_TIMEOUT_SECONDS = 30;

    private final BlocksEndpointCore core;
    private final SnapshotStore snapshots;
    private volatile BuildService buildService;

    public BlocksEndpoint(Javalin app, MinecraftServer server, org.slf4j.Logger logger) {
        this(app, server, logger, new AreaLockService(), null);
    }

    public BlocksEndpoint(Javalin app, MinecraftServer server, org.slf4j.Logger logger, AreaLockService locks,
                          SnapshotStore snapshots) {
        this(app, server, logger, new BlocksEndpointCore(server, logger, locks), snapshots);
    }

    BlocksEndpoint(Javalin app, MinecraftServer server, org.slf4j.Logger logger, BlocksEndpointCore core,
                   SnapshotStore snapshots) {
        super(app, server, logger);
        this.core = core;
        this.snapshots = snapshots;
        init();
    }

    /** Enables recording block sets as undoable builds. */
    public void setBuildService(BuildService buildService) {
        this.buildService = buildService;
    }

    private void init() {
        // note, payload will be a JSON three-dimensional array indicating the new block values along with coordinates for where to place the block array
        // that is one set of coordinates for the block, and then a three-dimensional array of block values
        // null will be used to indicate blocks that will not be changed.
        app.post("/api/world/blocks/set", ctx -> {
            BlockSetRequest req = ctx.bodyAsClass(BlockSetRequest.class);
            var recorded = core.setBlocks(req, ctx.header(AreaLockService.HEADER))
                .thenApplyAsync(this::record, OperationHttp.persistenceExecutor(ctx));
            respond(ctx, recorded, WRITE_TIMEOUT_SECONDS, "block operation",
                r -> r.result().success(), RecordedSet::error, RecordedSet::body);
        });

        // get a chunk of blocks, payload will be a JSON object with the chunk coordinates and size to grab
        // response will be a three-dimensional array of block values, plus the text of any signs in it
        app.post("/api/world/blocks/chunk", ctx -> {
            ChunkRequest req = ctx.bodyAsClass(ChunkRequest.class);
            respond(ctx, core.getChunk(req), WRITE_TIMEOUT_SECONDS, "chunk operation",
                ChunkResult::success, ChunkResult::error,
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "start_position", result.startPosition(),
                    "size", result.size(),
                    "blocks", result.blocks(),
                    "signs", result.signs()
                ));
        });

        // Get heightmap/topography for a rectangular area
        app.post("/api/world/blocks/heightmap", ctx -> {
            HeightmapRequest req = ctx.bodyAsClass(HeightmapRequest.class);
            respond(ctx, core.getHeightmap(req), BULK_TIMEOUT_SECONDS, "heightmap operation",
                HeightmapResult::success, HeightmapResult::error,
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "area_bounds", result.areaBounds(),
                    "size", result.size(),
                    "heightmap_type", result.heightmapType(),
                    "height_range", result.heightRange(),
                    "heights", result.heights()
                ));
        });

        // Top-down relief (contours, spot heights) and surface-material maps as base64 PNGs
        app.post("/api/world/blocks/heightmap/map", ctx -> {
            TerrainMapRequest req = ctx.bodyAsClass(TerrainMapRequest.class);
            String invalid = req.validate();
            if (invalid != null) {
                ctx.status(400).json(Map.of("error", invalid));
                return;
            }
            boolean relief = req.wantsLayer("relief");
            boolean surface = req.wantsLayer("surface");
            // Surface blocks are sampled even for relief-only maps: they mark water.
            respond(ctx, core.getTerrainSample(req), BULK_TIMEOUT_SECONDS, "terrain map operation",
                TerrainSampleResult::success, TerrainSampleResult::error,
                result -> terrainMapBody(result, new TerrainMapRenderer.Options(
                    req.px_per_block, req.contour_interval, relief, surface)));
        });
    }

    /** A block set and how it was recorded; {@code reason} (null when undoable) says why undo is unavailable. */
    private record RecordedSet(BlockSetResult result, String buildId, String reason) implements OperationResult {
        public boolean success() { return result.success(); }
        public int failureStatus() { return result.failureStatus(); }

        /** A set that failed part-way still wrote blocks, so its error says how to take them back. */
        public String error() {
            return buildId == null || reason != null ? result.error()
                : result.error() + "; undo_build " + buildId + " restores the blocks already written";
        }

        Object body() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("blocks_set", result.blocksSet());
            body.put("blocks_skipped", result.blocksSkipped());
            body.put("world", result.world());
            if (buildId != null) body.put("build_id", buildId);
            body.put("undo_available", reason == null);
            if (reason != null) body.put("undo_unavailable_reason", reason);
            return body;
        }
    }

    /** Records the edit and saves its snapshots off the server thread; the blocks stay whatever happens here. */
    private RecordedSet record(BlockSetResult result) {
        BlockEdit edit = result.edit();
        if (edit == null) return new RecordedSet(result, null, "nothing_changed");
        if (snapshots == null) return new RecordedSet(result, null, "snapshots_disabled");
        BuildService builds = buildService;
        if (builds == null) return new RecordedSet(result, null, "build_not_recorded");
        AreaBounds b = edit.bounds();
        String buildId;
        try {
            buildId = builds.recordBlockEdit(edit.world(), b.min_x(), b.min_y(), b.min_z(), b.max_x() - b.min_x() + 1,
                b.max_y() - b.min_y() + 1, b.max_z() - b.min_z() + 1, edit.blocks(), edit.mainBlock()).getId().toString();
        } catch (Exception e) {
            LOGGER.warn("Failed to record block edit in build system: {}", e.getMessage());
            return new RecordedSet(result, null, "build_not_recorded");
        }
        UUID id = UUID.fromString(buildId);
        try {
            snapshots.save(id, edit.before());
        } catch (Exception e) {
            LOGGER.warn("Failed to write undo snapshot for build {}: {}", buildId, e.getMessage());
            return new RecordedSet(result, buildId, "snapshot_write_failed");
        }
        try {
            // Lets undo of an earlier build check block by block what it would erase of this edit.
            snapshots.saveTemplate(id, edit.after());
        } catch (Exception e) {
            LOGGER.warn("Failed to save written blocks for build {}: {}", buildId, e.getMessage());
        }
        return new RecordedSet(result, buildId, null);
    }

    private static Map<String, Object> terrainMapBody(TerrainSampleResult result, TerrainMapRenderer.Options options) {
        HeightmapResult hm = result.heightmap();
        Map<String, Map<String, Integer>> bounds = hm.areaBounds();
        TerrainMapRenderer.Result map;
        try {
            map = TerrainMapRenderer.render(hm.heights(), result.surfaceBlocks(),
                bounds.get("min").get("x"), bounds.get("min").get("z"), options);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        TerrainMapRenderer.Meta meta = map.meta();
        Base64.Encoder base64 = Base64.getEncoder();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("world", hm.world());
        body.put("area_bounds", bounds);
        body.put("size", hm.size());
        body.put("heightmap_type", hm.heightmapType());
        body.put("px_per_block", meta.pxPerBlock());
        body.put("contour_interval", meta.contourInterval());
        body.put("grid_step", meta.gridStep());
        body.put("y", Map.of("min", meta.minY(), "median", meta.medianY(), "max", meta.maxY()));
        body.put("coverage", meta.coverage());
        body.put("labels", meta.labels());
        if (map.reliefPng() != null) body.put("relief_png", base64.encodeToString(map.reliefPng()));
        if (map.surfacePng() != null) body.put("surface_png", base64.encodeToString(map.surfacePng()));
        return body;
    }

    /**
     * Get access to the core block operations for programmatic use
     */
    public BlocksEndpointCore getCore() {
        return core;
    }
}

class BlockData {
    public String block_name;
    public Map<String, String> block_states; // optional, uses default states if not provided
    
    // Helper method to create BlockState from this data
    public BlockState toBlockState() {
        Identifier blockId = Identifier.tryParse(block_name);
        if (blockId == null) return null;

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        if (block == null) return null;

        BlockState state = block.defaultBlockState();

        // Apply block states if provided
        if (block_states != null) {
            for (Map.Entry<String, String> entry : block_states.entrySet()) {
                String propertyName = entry.getKey();
                String value = entry.getValue();
                
                // Find the property in the block's state definition
                for (Property<?> property : state.getProperties()) {
                    if (property.getName().equals(propertyName)) {
                        try {
                            var parsedValue = property.getValue(value);
                            if (parsedValue.isPresent()) {
                                state = setBlockStateProperty(state, property, parsedValue.get());
                            }
                        } catch (Exception e) {
                            // Invalid property value, skip this property
                        }
                        break;
                    }
                }
            }
        }
        
        return state;
    }
    
    // Helper method to create BlockData from BlockState
    public static BlockData fromBlockState(BlockState blockState) {
        BlockData data = new BlockData();
        data.block_name = BuiltInRegistries.BLOCK.getKey(blockState.getBlock()).toString();
        data.block_states = new HashMap<>();

        // Extract all block state properties
        for (Property<?> property : blockState.getProperties()) {
            data.block_states.put(property.getName(), blockState.getValue(property).toString());
        }

        return data;
    }
    
    // Helper method to handle generic type casting for block state properties
    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> BlockState setBlockStateProperty(BlockState state, Property<T> property, Comparable<?> value) {
        return state.setValue(property, (T) value);
    }
}

class BlockSetRequest {
    public String world; // optional, defaults to overworld
    public int start_x;
    public int start_y;
    public int start_z;
    public BlockData[][][] blocks; // 3D array of block data objects, null means no change
}

class ChunkRequest {
    public String world; // optional, defaults to overworld
    public int start_x;
    public int start_y;
    public int start_z;
    public int size_x;
    public int size_y;
    public int size_z;
}

class HeightmapRequest {
    public String world; // optional, defaults to overworld
    public int x1, z1; // first corner coordinate (only X and Z needed for heightmap)
    public int x2, z2; // second corner coordinate (only X and Z needed for heightmap)
    public String heightmap_type; // optional, defaults to WORLD_SURFACE
    // Valid types: WORLD_SURFACE, MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES, OCEAN_FLOOR
}

class TerrainMapRequest extends HeightmapRequest {
    public Integer px_per_block; // optional, auto-fit to ~768 px
    public Integer contour_interval; // optional, auto from the height range
    public List<String> layers; // optional subset of ["relief", "surface"], defaults to both

    boolean wantsLayer(String layer) {
        return layers == null || layers.isEmpty() || layers.contains(layer);
    }

    /** Returns an error message for out-of-range options, or null when valid. */
    String validate() {
        if (px_per_block != null && (px_per_block < TerrainMapRenderer.MIN_PX_PER_BLOCK
                || px_per_block > TerrainMapRenderer.MAX_PX_PER_BLOCK)) {
            return "px_per_block must be between " + TerrainMapRenderer.MIN_PX_PER_BLOCK
                + " and " + TerrainMapRenderer.MAX_PX_PER_BLOCK;
        }
        if (contour_interval != null && (contour_interval < TerrainMapRenderer.MIN_CONTOUR_INTERVAL
                || contour_interval > TerrainMapRenderer.MAX_CONTOUR_INTERVAL)) {
            return "contour_interval must be between " + TerrainMapRenderer.MIN_CONTOUR_INTERVAL
                + " and " + TerrainMapRenderer.MAX_CONTOUR_INTERVAL;
        }
        if (layers != null && layers.stream().anyMatch(l -> !"relief".equals(l) && !"surface".equals(l))) {
            return "layers may only contain \"relief\" and \"surface\"";
        }
        return null;
    }
}
