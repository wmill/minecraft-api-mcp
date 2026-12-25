package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.operation.OperationRegistry;

import ca.waltermiller.mcpapi.buildtask.model.BoundingBox;
import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildSource;
import ca.waltermiller.mcpapi.buildtask.model.BuildStatus;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.buildtask.service.LocationQueryService;
import com.fasterxml.jackson.databind.JsonNode;
import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.arealock.AreaLockException;
import ca.waltermiller.mcpapi.snapshot.RegionSnapshot;
import ca.waltermiller.mcpapi.snapshot.RestoreConflicts;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import ca.waltermiller.mcpapi.snapshot.SnapshotRestorer;
import io.javalin.Javalin;
import io.javalin.http.Context;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Routes over recorded builds: status, provenance, verification, undo/redo and location queries.
 */
public class BuildTaskEndpoint extends APIEndpoint {
    private static final int UNDO_TIMEOUT_SECONDS = 30;

    private final BuildService buildService;
    private final LocationQueryService locationQueryService;
    private final AreaLockService locks;
    private final SnapshotStore snapshots;

    public BuildTaskEndpoint(Javalin app, MinecraftServer server, org.slf4j.Logger logger,
                           BuildService buildService, LocationQueryService locationQueryService) {
        this(app, server, logger, buildService, locationQueryService,
            new AreaLockService(), null);
    }

    /** {@code snapshots} null disables the undo route (503). */
    public BuildTaskEndpoint(Javalin app, MinecraftServer server, org.slf4j.Logger logger,
                           BuildService buildService, LocationQueryService locationQueryService,
                           AreaLockService locks, SnapshotStore snapshots) {
        super(app, server, logger);
        this.locks = locks;
        this.snapshots = snapshots;
        this.buildService = buildService;
        this.locationQueryService = locationQueryService;
        init();
    }

    private void init() {
        registerGetBuild();
        registerRestoreBuild(false);
        registerRestoreBuild(true);
        registerGetSource();
        registerVerifyBuild();
        registerQueryLocation();
    }

    @FunctionalInterface
    private interface RouteLogic {
        void run() throws Exception;
    }

    /**
     * Runs a route handler with the standard error mapping: IllegalArgumentException to 400,
     * IllegalStateException to 409, SQLException to 500 (database error), anything else to 500.
     */
    private void handle(Context ctx, String operation, RouteLogic logic) {
        try {
            logic.run();
        } catch (AreaLockException e) {
            ctx.status(409).json(e.payload());
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", Objects.toString(e.getMessage(), "Invalid request")));
        } catch (IllegalStateException e) {
            ctx.status(409).json(Map.of("error", Objects.toString(e.getMessage(), "Conflict")));
        } catch (SQLException e) {
            LOGGER.error("Database error {}", operation, e);
            ctx.status(500).json(Map.of("error", "Database error: " + e.getMessage()));
        } catch (OperationRegistry.Failure failure) {
            ctx.status(failure.status).json(Map.of("error", failure.getMessage()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", OperationHttp.invalidJson(e)));
        } catch (Exception e) {
            LOGGER.error("Unexpected error {}", operation, e);
            ctx.status(500).json(Map.of("error", "Unexpected error: " + e.getMessage()));
        }
    }

    /**
     * Parses a UUID path parameter, writing a 400 response and returning null when malformed.
     */
    private UUID pathUuid(Context ctx, String param, String label) {
        try {
            return UUID.fromString(ctx.pathParam(param));
        } catch (IllegalArgumentException e) {
            ctx.status(400).json(Map.of("error", "Invalid " + label + " format"));
            return null;
        }
    }

    private Map<String, Object> buildToMap(Build build) {
        Map<String, Object> buildJson = new LinkedHashMap<>();
        buildJson.put("id", build.getId().toString());
        buildJson.put("name", build.getName());
        buildJson.put("description", Objects.toString(build.getDescription(), ""));
        buildJson.put("world", build.getWorld());
        buildJson.put("status", build.getStatus().toString());
        buildJson.put("created_at", build.getCreatedAt().toString());
        if (build.getCompletedAt() != null) {
            buildJson.put("completed_at", build.getCompletedAt().toString());
        }
        if (build.getParentBuildId() != null) {
            buildJson.put("parent_build_id", build.getParentBuildId().toString());
        }
        return buildJson;
    }

    private Map<String, Object> taskToMap(BuildTask task) {
        Map<String, Object> taskMap = new LinkedHashMap<>();
        taskMap.put("id", task.getId().toString());
        taskMap.put("build_id", task.getBuildId().toString());
        taskMap.put("task_order", task.getTaskOrder());
        taskMap.put("task_type", task.getTaskType().toString());
        taskMap.put("status", task.getStatus().toString());
        taskMap.put("task_data", task.getTaskData());
        taskMap.put("description", Objects.toString(task.getDescription(), ""));
        if (task.getExecutedAt() != null) {
            taskMap.put("executed_at", task.getExecutedAt().toString());
        }
        if (task.getErrorMessage() != null) {
            taskMap.put("error_message", task.getErrorMessage());
            if (task.getErrorMessage().startsWith("{")) {
                try {
                    JsonNode error = new com.fasterxml.jackson.databind.ObjectMapper().readTree(task.getErrorMessage());
                    if (java.util.Set.of("area_locked", "outside_area_lock", "invalid_area_lock")
                        .contains(error.path("code").asText()) && error.has("error")) {
                        taskMap.put("lock_error", error);
                        taskMap.put("error_message", error.get("error").asText());
                    }
                } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                    // Older task errors remain plain text.
                }
            }
        }
        return taskMap;
    }

    // GET /api/builds/{id} - Get build details
    private void registerGetBuild() {
        app.get("/api/builds/{id}", ctx -> handle(ctx, "retrieving build", () -> {
            UUID buildId = pathUuid(ctx, "id", "build ID");
            if (buildId == null) {
                return;
            }

            Optional<Build> buildOpt = buildService.getBuild(buildId);
            if (buildOpt.isEmpty()) {
                ctx.status(404).json(Map.of("error", "Build not found"));
                return;
            }
            Build build = buildOpt.get();

            List<BuildTask> tasks = buildService.getTasks(buildId);
            List<Map<String, Object>> taskMaps = tasks.stream()
                .map(this::taskToMap)
                .collect(Collectors.toList());

            // Compute aggregate bounding box across all tasks
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            boolean hasBounds = false;
            for (BuildTask task : tasks) {
                BoundingBox bb = task.getCoordinates();
                if (bb != null) {
                    minX = Math.min(minX, bb.getMinX()); minY = Math.min(minY, bb.getMinY()); minZ = Math.min(minZ, bb.getMinZ());
                    maxX = Math.max(maxX, bb.getMaxX()); maxY = Math.max(maxY, bb.getMaxY()); maxZ = Math.max(maxZ, bb.getMaxZ());
                    hasBounds = true;
                }
            }
            Map<String, Object> boundingBox = hasBounds ? Map.of(
                "min_x", minX, "min_y", minY, "min_z", minZ,
                "max_x", maxX, "max_y", maxY, "max_z", maxZ,
                "size_x", maxX - minX + 1, "size_y", maxY - minY + 1, "size_z", maxZ - minZ + 1
            ) : null;

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", true);
            response.put("build", buildToMap(build));
            BuildSource source = buildService.getSourceSummaries(List.of(buildId)).get(buildId);
            if (source != null) response.put("source", source.toMap(false));
            response.put("tasks", taskMaps);
            if (boundingBox != null) {
                response.put("bounding_box", boundingBox);
            }
            ctx.json(response);
        }));
    }

    private record RestoreResponse(int status, Map<String, Object> body) {}

    private void registerRestoreBuild(boolean redo) {
        String action = redo ? "redo" : "undo";
        app.post("/api/builds/{id}/" + action, ctx -> handle(ctx, action + " build", () -> {
            UUID buildId = pathUuid(ctx, "id", "build ID");
            if (buildId == null) return;
            if (snapshots == null) {
                ctx.status(503).json(Map.of("error", "Build snapshots are not configured on this server"));
                return;
            }
            boolean force = false;
            if (!ctx.body().isBlank()) {
                JsonNode body = ca.waltermiller.mcpapi.buildtask.Json.MAPPER.readTree(ctx.body());
                if (!body.isObject()) throw new IllegalArgumentException("Expected a JSON object");
                if (body.has("force") && !body.get("force").isBoolean()) throw new IllegalArgumentException("force must be a boolean");
                force = body.path("force").asBoolean(false);
            }
            boolean forced = force;
            String lockId = ctx.header(AreaLockService.HEADER);
            CompletableFuture<RestoreResponse> future = new CompletableFuture<>();
            // State checks, capture, restore and status commit are serialized on the server thread.
            OperationHttp.dispatch(server::execute, () -> {
                try {
                    future.complete(restoreBuild(buildId, redo, forced, lockId));
                } catch (java.util.concurrent.CompletionException e) {
                    future.completeExceptionally(e.getCause());
                } catch (Exception e) {
                    future.completeExceptionally(e);
                }
            }, future);
            if (OperationHttp.tracked(ctx)) {
                OperationHttp.respond(ctx, future, UNDO_TIMEOUT_SECONDS, result -> new OperationRegistry.Response(result.status(), result.body()));
                return;
            }
            try {
                RestoreResponse result = future.get(UNDO_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                ctx.status(result.status()).json(result.body());
            } catch (TimeoutException e) {
                ctx.status(504).json(Map.of("error", "Timed out waiting for " + action + "; inspect build status and the world before retrying"));
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception cause) throw cause;
                throw e;
            }
        }));
    }

    private RestoreResponse restoreBuild(UUID buildId, boolean redo, boolean force, String lockId) throws Exception {
        String action = redo ? "redo" : "undo";
        if (snapshots.pending(buildId)) {
            throw new IllegalStateException("An earlier restore is unresolved; inspect the world and saved snapshots before recovery");
        }
        Optional<BuildService.NbtPlacement> found = redo
            ? buildService.getNbtPlacement(buildId, true) : buildService.getNbtPlacement(buildId);
        if (found.isEmpty()) return new RestoreResponse(404, Map.of("error", "Build not found"));
        BuildService.NbtPlacement placement = found.get();
        Build build = placement.build();
        AreaBounds bounds = PlacementBounds.recorded(placement);
        if (!snapshots.exists(buildId, redo)) {
            throw new IllegalArgumentException("No " + action + " snapshot exists for this build");
        }
        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(build.getWorld());
        ServerLevel world = worldKey == null ? null : server.getLevel(worldKey);
        // Per block (by bounding box when the world can't be read): a later build conflicts only if the restore would erase blocks of it that are still standing.
        RestoreConflicts.Report conflicts = RestoreConflictCheck.check(buildService, snapshots, world, build, bounds,
            snapshots.load(buildId, redo).orElse(null));
        if (conflicts.blocking() && !force) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", action + "_conflict");
            body.put("error", action + " would erase blocks of " + conflicts.conflicts().size()
                + " later build(s); pass force=true to restore anyway");
            body.putAll(conflicts.fields());
            return new RestoreResponse(409, body);
        }
        if (world == null) throw new IllegalArgumentException("Unknown world: " + build.getWorld());
        return locks.execute(worldKey.identifier().toString(), bounds, lockId, () -> {
            try {
                new SnapshotRestorer(snapshots).restore(buildId, redo,
                    () -> {
                        var current = RegionSnapshot.capture(world, bounds);
                        if (placement.type() != TaskType.BLOCK_EDIT) return current;
                        // Block edits restore only the cells they wrote, in both directions.
                        return RegionSnapshot.only(current, bounds,
                            RegionSnapshot.positions(snapshots.load(buildId, redo).orElseThrow(), bounds));
                    },
                    snapshot -> RegionSnapshot.restore(world, ca.waltermiller.mcpapi.snapshot.StructureNbt.load(snapshot), bounds),
                    () -> {
                        if (redo) buildService.markRestored(build);
                        else buildService.markReverted(build);
                    });
                try {
                    StructurePlacementEffect.emit(world, bounds);
                } catch (Exception e) {
                    LOGGER.warn("Failed to emit {} effect", action, e);
                }
                LOGGER.info("{} build {} via API", action, buildId);
                Map<String, Object> body = new LinkedHashMap<>(Map.of(
                    "success", true, "build_id", buildId.toString(),
                    "status", (redo ? BuildStatus.COMPLETED : BuildStatus.REVERTED).name(),
                    "world", build.getWorld(), "bounds", bounds,
                    "overwrote_later_builds", force ? conflicts.conflicts().size() : 0,
                    "erased_later_blocks", force ? conflicts.erasedBlocks() : 0,
                    "undo_available", redo, "redo_available", !redo,
                    "message", "Restored the " + action + " snapshot; entities were not changed"));
                if (build.getParentBuildId() != null) {
                    // Undoing a revision brings back the build it replaced; redo supersedes it again.
                    body.put("parent_build_id", build.getParentBuildId().toString());
                    buildService.getBuild(build.getParentBuildId())
                        .ifPresent(parent -> body.put("parent_status", parent.getStatus().name()));
                }
                return new RestoreResponse(200, body);
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, result -> result.status() == 200);
    }

    // GET /api/builds/{id}/source - Provenance, placement, lineage and snapshot availability of a placement
    private void registerGetSource() {
        app.get("/api/builds/{id}/source", ctx -> handle(ctx, "retrieving build source", () -> {
            UUID buildId = pathUuid(ctx, "id", "build ID");
            if (buildId == null) return;
            Optional<BuildService.NbtPlacement> found = buildService.getPlacementRecord(buildId);
            if (found.isEmpty()) {
                ctx.status(404).json(Map.of("error", "Build not found"));
                return;
            }
            BuildService.NbtPlacement placement = found.get();
            Build build = placement.build();

            Map<String, Object> placed = new LinkedHashMap<>();
            placed.put("type", placement.type().name());
            if (placement.filename() != null) placed.put("filename", placement.filename());
            placed.put("origin", Map.of("x", placement.x(), "y", placement.y(), "z", placement.z()));
            placed.put("size", Map.of("x", placement.sizeX(), "y", placement.sizeY(), "z", placement.sizeZ()));
            placed.put("rotation", placement.rotation());
            placed.put("structure_bounds", PlacementBounds.structure(placement.x(), placement.y(), placement.z(),
                placement.sizeX(), placement.sizeY(), placement.sizeZ(), placement.rotation()));
            placed.put("snapshot_bounds", PlacementBounds.recorded(placement));

            Map<String, Object> lineage = new LinkedHashMap<>();
            if (build.getParentBuildId() != null) {
                lineage.put("parent_build_id", build.getParentBuildId().toString());
                buildService.getBuild(build.getParentBuildId())
                    .ifPresent(parent -> lineage.put("parent_status", parent.getStatus().name()));
            }
            lineage.put("children", buildService.getChildren(buildId).stream().map(child -> Map.<String, Object>of(
                "build_id", child.getId().toString(), "status", child.getStatus().name(),
                "created_at", child.getCreatedAt().toString())).toList());

            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("undo_snapshot", snapshots != null && snapshots.exists(buildId));
            stored.put("redo_snapshot", snapshots != null && snapshots.exists(buildId, true));
            stored.put("placed_template", snapshots != null && snapshots.templateExists(buildId));
            if (build.getParentBuildId() != null) {
                stored.put("revision_base", snapshots != null && snapshots.baseExists(buildId));
            }

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", true);
            response.put("build", buildToMap(build));
            response.put("placement", placed);
            Optional<BuildSource> source = buildService.getSource(buildId);
            response.put("source", source.map(value -> (Object) value.toMap(true)).orElse(null));
            response.put("lineage", lineage);
            response.put("stored", stored);
            response.put("undo_available", build.getStatus() == BuildStatus.COMPLETED && Boolean.TRUE.equals(stored.get("undo_snapshot")));
            response.put("redo_available", build.getStatus() == BuildStatus.REVERTED && Boolean.TRUE.equals(stored.get("redo_snapshot")));
            response.put("revisable", build.getStatus() == BuildStatus.COMPLETED && placement.type() == TaskType.NBT_STRUCTURE
                && source.isPresent() && Boolean.TRUE.equals(stored.get(build.getParentBuildId() == null ? "undo_snapshot" : "revision_base")));
            ctx.json(response);
        }));
    }

    // GET /api/builds/{id}/verify - Compare a placement's saved template with the world (read-only)
    private void registerVerifyBuild() {
        app.get("/api/builds/{id}/verify", ctx -> handle(ctx, "verifying build", () -> {
            UUID buildId = pathUuid(ctx, "id", "build ID");
            if (buildId == null) return;
            if (snapshots == null) {
                ctx.status(503).json(Map.of("error", "Build snapshots are not configured on this server"));
                return;
            }
            Optional<BuildService.NbtPlacement> found = buildService.getPlacementRecord(buildId);
            if (found.isEmpty()) {
                ctx.status(404).json(Map.of("error", "Build not found"));
                return;
            }
            BuildService.NbtPlacement placement = found.get();
            if (placement.type() != TaskType.NBT_STRUCTURE) throw new IllegalArgumentException("Only NBT structure placements can be verified");
            net.minecraft.nbt.CompoundTag template = snapshots.loadTemplate(buildId).orElseThrow(() -> new IllegalArgumentException(
                "No placed template was saved for this build (placed before verification support, or the save failed)"));
            Build build = placement.build();
            ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(build.getWorld());
            ServerLevel world = worldKey == null ? null : server.getLevel(worldKey);
            if (world == null) throw new IllegalArgumentException("Unknown world: " + build.getWorld());
            AreaBounds bounds = PlacementBounds.structure(placement.x(), placement.y(), placement.z(),
                placement.sizeX(), placement.sizeY(), placement.sizeZ(), placement.rotation());
            net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings data = new net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings()
                .setRotation(net.minecraft.world.level.block.Rotation.valueOf(placement.rotation()));
            net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(placement.x(), placement.y(), placement.z());

            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            OperationHttp.dispatch(server::execute, () -> {
                if (future.isCancelled()) return;
                try {
                    var missing = RegionSnapshot.missingChunks(world, bounds);
                    if (!missing.isEmpty()) {
                        future.complete(Map.of("success", false, "code", "unloaded_chunks",
                            "error", "Chunks in the build's bounds are not loaded", "missing_chunks", missing));
                        return;
                    }
                    future.complete(Map.of("success", true, "report", RegionSnapshot.verify(world, template, pos, data)));
                } catch (Exception e) {
                    future.completeExceptionally(e);
                }
            }, future);
            Map<String, Object> result;
            try {
                result = future.get(UNDO_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(false);
                ctx.status(504).json(Map.of("error", "Timed out waiting for verification"));
                return;
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception cause) throw cause;
                throw e;
            }
            if (!Boolean.TRUE.equals(result.get("success"))) {
                ctx.status(400).json(result);
                return;
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", true);
            response.put("build_id", buildId.toString());
            response.put("status", build.getStatus().name());
            if (build.getStatus() != BuildStatus.COMPLETED) {
                response.put("note", "This build is " + build.getStatus() + ", so its blocks are not expected to be in the world");
            }
            response.put("bounds", bounds);
            response.put("rotation", placement.rotation());
            response.put("report", result.get("report"));
            response.put("compared", "block ids without block states; template air cells count, structure voids do not");
            ctx.json(response);
        }));
    }

    // POST /api/builds/query-location - Query builds by location
    private void registerQueryLocation() {
        app.post("/api/builds/query-location", ctx -> handle(ctx, "during location query", () -> {
            LocationQueryService.LocationQueryRequest request =
                ctx.bodyAsClass(LocationQueryService.LocationQueryRequest.class);

            if (request.world == null || request.world.trim().isEmpty()) {
                request.world = "minecraft:overworld";
            }

            if (request.min_x > request.max_x || request.min_y > request.max_y || request.min_z > request.max_z) {
                ctx.status(400).json(Map.of("error", "Invalid coordinate range: min values must be <= max values"));
                return;
            }

            LocationQueryService.LocationQueryResult result = locationQueryService.queryBuildsByLocation(request);
            Map<UUID, BuildSource> sources = buildService.getSourceSummaries(
                result.builds.stream().map(found -> found.build.getId()).toList());

            // Convert result to JSON-friendly format (this route's wire format uses camelCase keys)
            List<Map<String, Object>> buildResults = result.builds.stream()
                .map(buildResult -> {
                    Map<String, Object> buildMap = new LinkedHashMap<>();
                    buildMap.put("id", buildResult.build.getId().toString());
                    buildMap.put("name", buildResult.build.getName());
                    buildMap.put("description", Objects.toString(buildResult.build.getDescription(), ""));
                    buildMap.put("world", buildResult.build.getWorld());
                    buildMap.put("status", buildResult.build.getStatus().toString());
                    buildMap.put("createdAt", buildResult.build.getCreatedAt().toString());
                    if (buildResult.build.getCompletedAt() != null) {
                        buildMap.put("completedAt", buildResult.build.getCompletedAt().toString());
                    }
                    if (buildResult.build.getParentBuildId() != null) {
                        buildMap.put("parentBuildId", buildResult.build.getParentBuildId().toString());
                    }
                    BuildSource source = sources.get(buildResult.build.getId());
                    if (source != null) buildMap.put("source", source.toMap(false));

                    List<Map<String, Object>> taskMaps = buildResult.intersecting_tasks.stream()
                        .map(task -> {
                            Map<String, Object> taskMap = new LinkedHashMap<>();
                            taskMap.put("id", task.getId().toString());
                            taskMap.put("task_order", task.getTaskOrder());
                            taskMap.put("task_type", task.getTaskType().toString());
                            taskMap.put("status", task.getStatus().toString());
                            if (task.getCoordinates() != null) {
                                taskMap.put("coordinates", boundingBoxToMap(task.getCoordinates()));
                            }
                            return taskMap;
                        })
                        .collect(Collectors.toList());

                    return Map.<String, Object>of(
                        "build", buildMap,
                        "intersectingTasks", taskMaps
                    );
                })
                .collect(Collectors.toList());

            Map<String, Object> queryArea = new LinkedHashMap<>();
            queryArea.put("world", request.world);
            queryArea.putAll(boundingBoxToMap(result.query_area));

            ctx.json(Map.of(
                "success", true,
                "query_area", queryArea,
                "build_count", result.getBuildCount(),
                "total_task_count", result.getTotalTaskCount(),
                "builds", buildResults
            ));

            LOGGER.info("Location query returned {} builds in world {} for area ({},{},{}) to ({},{},{})",
                result.getBuildCount(), request.world, request.min_x, request.min_y, request.min_z,
                request.max_x, request.max_y, request.max_z);
        }));
    }

    private Map<String, Object> boundingBoxToMap(BoundingBox box) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("min_x", box.getMinX());
        map.put("min_y", box.getMinY());
        map.put("min_z", box.getMinZ());
        map.put("max_x", box.getMaxX());
        map.put("max_y", box.getMaxY());
        map.put("max_z", box.getMaxZ());
        return map;
    }
}
