package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.minecraft.server.MinecraftServer;

public class PrefabEndpoint extends APIEndpoint {
    private static final int TIMEOUT_SECONDS = 10;

    private final PrefabEndpointCore core;
    private final BlockEditRecorder recorder;

    public PrefabEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger) {
        this(routes, server, logger, new AreaLockService(), null);
    }

    public PrefabEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger, AreaLockService locks,
                          SnapshotStore snapshots) {
        this(routes, server, logger, new PrefabEndpointCore(server, logger, locks, snapshots), snapshots);
    }

    PrefabEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger, PrefabEndpointCore core,
                   SnapshotStore snapshots) {
        super(routes, server, logger);
        this.core = core;
        this.recorder = new BlockEditRecorder(snapshots, logger);
        init();
    }

    /** Enables recording prefabs as undoable builds. */
    public void setBuildService(BuildService buildService) {
        recorder.setBuildService(buildService);
    }

    /** Records the finished placement as a build named after its MCP tool, then responds with how to undo it. */
    private <T extends OperationResult> void place(Context ctx, CompletableFuture<Edited<T>> placement, String tool,
                                                   String operation, Function<T, Map<String, Object>> fields) {
        var recorded = placement.thenApplyAsync(edited -> recorder.record(edited, tool), OperationHttp.persistenceExecutor(ctx));
        respond(ctx, recorded, TIMEOUT_SECONDS, operation, BlockEditRecorder.Recorded::success,
            BlockEditRecorder.Recorded::error, r -> r.body(fields.apply(r.result())));
    }

    private void init() {
        routes.post("/api/world/prefabs/door", ctx -> {
            DoorRequest req = ctx.bodyAsClass(DoorRequest.class);
            place(ctx, core.placeDoor(req, ctx.header(AreaLockService.HEADER)), "place_door_line", "door placement",
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "doors_placed", result.doors_placed(),
                    "facing", result.facing(),
                    "hinge", result.hinge(),
                    "open", result.open()
                ));
        });

        routes.post("/api/world/prefabs/stairs", ctx -> {
            StairRequest req = ctx.bodyAsClass(StairRequest.class);
            place(ctx, core.placeStairs(req, ctx.header(AreaLockService.HEADER)), "place_stairs", "stair placement",
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "blocks_placed", result.blocks_placed(),
                    "staircase_direction", result.staircase_direction(),
                    "fill_support", result.fill_support()
                ));
        });

        routes.post("/api/world/prefabs/window-pane", ctx -> {
            WindowPaneRequest req = ctx.bodyAsClass(WindowPaneRequest.class);
            place(ctx, core.placeWindowPane(req, ctx.header(AreaLockService.HEADER)), "place_window_pane_wall", "window pane placement",
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "panes_placed", result.panes_placed(),
                    "orientation", result.orientation(),
                    "waterlogged", result.waterlogged()
                ));
        });

        routes.post("/api/world/prefabs/torch", ctx -> {
            TorchRequest req = ctx.bodyAsClass(TorchRequest.class);
            place(ctx, core.placeTorch(req, ctx.header(AreaLockService.HEADER)), "place_torch", "torch placement",
                result -> {
                    Map<String, Object> response = new HashMap<>(Map.of(
                        "success", true,
                        "world", result.world(),
                        "position", result.position(),
                        "block_type", result.block_type(),
                        "wall_mounted", result.wall_mounted()
                    ));
                    if (result.wall_mounted() && result.facing() != null) {
                        response.put("facing", result.facing());
                    }
                    return response;
                });
        });

        routes.post("/api/world/prefabs/sign", ctx -> {
            SignRequest req = ctx.bodyAsClass(SignRequest.class);
            place(ctx, core.placeSign(req, ctx.header(AreaLockService.HEADER)), "place_sign", "sign placement",
                result -> {
                    Map<String, Object> response = new HashMap<>(Map.of(
                        "success", true,
                        "world", result.world(),
                        "position", result.position(),
                        "block_type", result.block_type(),
                        "sign_type", result.sign_type(),
                        "glowing", result.glowing()
                    ));
                    if (result.facing() != null) {
                        response.put("facing", result.facing());
                    } else if (result.rotation() != null) {
                        response.put("rotation", result.rotation());
                    }
                    return response;
                });
        });

        routes.post("/api/world/prefabs/ladder", ctx -> {
            LadderRequest req = ctx.bodyAsClass(LadderRequest.class);
            place(ctx, core.placeLadder(req, ctx.header(AreaLockService.HEADER)), "place_ladder", "ladder placement",
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "blocks_placed", result.blocks_placed(),
                    "facing", result.facing(),
                    "start_position", result.start_position(),
                    "end_position", result.end_position()
                ));
        });
    }

    /**
     * Get access to the core prefab operations for programmatic use
     */
    public PrefabEndpointCore getCore() {
        return core;
    }
}

class DoorRequest {
    public String world; // optional, defaults to overworld
    public int start_x;
    public int start_y;
    public int start_z;
    public int width = 1; // number of doors to place in a row
    public String facing; // direction door faces (e.g. "north")
    public String block_type; // block identifier (e.g., "minecraft:oak_door")
    public String hinge = "left"; // "left" or "right"
    public Boolean open = false; // whether the door starts open
    public Boolean double_doors = false; // pair up the doors by reversing hinges
}

class StairRequest {
    public String world; // optional, defaults to overworld
    public int start_x;
    public int start_y;
    public int start_z;
    public int end_x;
    public int end_y;
    public int end_z;
    public String block_type; // block identifier (e.g., "minecraft:oak_block")
    public String stair_type; // block identifier (e.g., "minecraft:oak_stairs")
    public String staircase_direction; // orientation of the staircase structure (e.g. "north")
    public boolean fill_support = false; // fill underneath the staircase
}

class WindowPaneRequest {
    public String world; // optional, defaults to overworld
    public int start_x;
    public int start_y;
    public int start_z;
    public int end_x;   // defines the wall endpoint
    public int end_z;   // defines the wall endpoint
    public int height; // Y dimension (how tall the wall is)
    public String block_type; // e.g., "minecraft:glass_pane", "minecraft:iron_bars"
    public boolean waterlogged = false;
}

class TorchRequest {
    public String world; // optional, defaults to overworld
    public int x;
    public int y;
    public int z;
    public String block_type; // e.g., "minecraft:torch", "minecraft:wall_torch", "minecraft:soul_wall_torch"
    public String facing; // optional for wall torches - "north", "south", "east", "west" - auto-detects if not provided
}

class SignRequest {
    public String world; // optional, defaults to overworld
    public int x;
    public int y;
    public int z;
    public String block_type; // e.g., "minecraft:oak_wall_sign", "minecraft:oak_sign", "minecraft:oak_hanging_sign", "minecraft:oak_wall_hanging_sign"
    public String[] front_lines; // 0-4 lines of text for front of sign
    public String[] back_lines; // 0-4 lines of text for back of sign (optional)
    public String facing; // optional for wall and wall hanging signs - "north", "south", "east", "west" - auto-detects if not provided
    public Integer rotation; // for standing and ceiling hanging signs - 0-15 (optional, defaults to 0)
    public Boolean glowing; // whether text glows (optional, defaults to false)
}

class LadderRequest {
    public String world; // optional, defaults to overworld
    public int x; // ladder base X coordinate
    public int y; // ladder base Y coordinate
    public int z; // ladder base Z coordinate
    public int height; // number of ladder blocks to place vertically
    public String block_type; // ladder block identifier (e.g., "minecraft:ladder")
    public String facing; // optional - direction ladder faces ("north", "south", "east", "west")
}
