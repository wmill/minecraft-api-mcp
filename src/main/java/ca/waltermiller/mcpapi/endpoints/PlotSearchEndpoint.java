package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.endpoints.SiteSurveyEndpoint.WorldTerrain;
import ca.waltermiller.mcpapi.survey.PlotFinder;
import ca.waltermiller.mcpapi.survey.SiteSurvey;
import ca.waltermiller.mcpapi.survey.SurveyOccupancy;
import ca.waltermiller.mcpapi.survey.WorldSurveyTerrain;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.config.RoutesConfig;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Read-only plot search ({@code POST /api/world/blocks/plots}): ranks sites for a footprint inside a search
 * area by earthwork, avoiding water, lava, recorded builds and reservations. Columns are sampled on the server
 * thread from already-loaded chunks only (unloaded parts of the area are skipped and reported); ranking runs on
 * the HTTP thread. Never modifies blocks or reserves land.
 */
public final class PlotSearchEndpoint {
    public static final String PATH = "/api/world/blocks/plots";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Sample(String world, SiteSurvey.Column[][] columns, AreaBounds volume, List<PlotFinder.Obstacle> reserved) {}

    public PlotSearchEndpoint(RoutesConfig routes, MinecraftServer server, AreaLockService locks, SurveyOccupancy occupancy) {
        this(routes, server::execute, name -> {
            var key = WorldResolver.resolveWorldKey(name);
            var world = key == null ? null : server.getLevel(key);
            if (world == null) throw new IllegalArgumentException("Unknown world: " + name);
            return new WorldTerrain(key.identifier().toString(), new WorldSurveyTerrain(world));
        }, locks, occupancy);
    }

    PlotSearchEndpoint(RoutesConfig routes, Executor executor, Function<String, WorldTerrain> resolve,
                       AreaLockService locks, SurveyOccupancy occupancy) {
        routes.post(PATH, ctx -> {
            try {
                JsonNode body = JSON.readTree(ctx.body());
                if (body == null || !body.isObject()) throw new IllegalArgumentException("Expected a JSON object");
                int x1 = integer(body, "x1", null), z1 = integer(body, "z1", null);
                int x2 = integer(body, "x2", null), z2 = integer(body, "z2", null);
                int minX = Math.min(x1, x2), minZ = Math.min(z1, z2);
                long width = (long) Math.max(x1, x2) - minX + 1, depth = (long) Math.max(z1, z2) - minZ + 1;
                if (width * depth > PlotFinder.MAX_AREA_COLUMNS) {
                    throw new IllegalArgumentException("The search area is " + width + "x" + depth + " columns; the maximum is "
                        + PlotFinder.MAX_AREA_COLUMNS + " (e.g. 256x256)");
                }
                Integer maxRelief = body.hasNonNull("max_relief") ? integer(body, "max_relief", null) : null;
                Integer maxStep = body.hasNonNull("max_step") ? integer(body, "max_step", null) : null;
                if (body.hasNonNull("max_water") && !body.get("max_water").isNumber()) {
                    throw new IllegalArgumentException("max_water must be a number");
                }
                var request = new PlotFinder.Request(integer(body, "width", null), integer(body, "length", null),
                    bool(body, "allow_rotation", true), maxRelief, maxStep, body.path("max_water").asDouble(0),
                    integer(body, "clearance", 2), integer(body, "limit", 5), integer(body, "step", 0));
                boolean avoidBuilds = bool(body, "avoid_builds", true);
                boolean avoidReservations = bool(body, "avoid_reservations", true);
                if (body.hasNonNull("world") && !body.get("world").isTextual()) throw new IllegalArgumentException("world must be a string");
                if (body.hasNonNull("lock_id") && (!body.get("lock_id").isTextual() || body.get("lock_id").asText().isEmpty())) {
                    throw new IllegalArgumentException("lock_id must be a non-empty string");
                }
                String worldName = body.path("world").asText(null);
                String ownLockId = body.hasNonNull("lock_id") ? body.get("lock_id").asText() : null;
                int w = (int) width, d = (int) depth;

                CompletableFuture<Sample> future = new CompletableFuture<>();
                executor.execute(() -> {
                    if (future.isCancelled()) return;
                    try {
                        var target = resolve.apply(worldName);
                        var columns = SiteSurvey.sampleLoaded(target.terrain(), minX, minZ, w, d);
                        var volume = new AreaBounds(minX, target.terrain().bottomY(), minZ, minX + w - 1,
                            target.terrain().topYInclusive(), minZ + d - 1);
                        List<PlotFinder.Obstacle> reserved = new ArrayList<>();
                        if (avoidReservations) {
                            for (var lease : locks.list(target.world(), volume, ownLockId)) {
                                var b = (AreaBounds) lease.get("bounds");
                                reserved.add(new PlotFinder.Obstacle(b.min_x(), b.min_z(), b.max_x(), b.max_z()));
                            }
                        }
                        future.complete(new Sample(target.world(), columns, volume, reserved));
                    } catch (Exception e) { future.completeExceptionally(e); }
                });
                Sample sample;
                try { sample = future.get(30, TimeUnit.SECONDS); }
                catch (TimeoutException e) {
                    future.cancel(false);
                    ctx.status(504).json(Map.of("success", false, "code", "search_timeout", "error", "Timed out sampling the search area; try a smaller area"));
                    return;
                }
                int loaded = 0;
                for (var column : sample.columns()) for (var cell : column) if (cell != null) loaded++;
                if (loaded == 0) {
                    ctx.status(400).json(Map.of("success", false, "code", "unloaded_chunks",
                        "error", "No chunk in the search area is loaded; move a player there first"));
                    return;
                }

                List<PlotFinder.Obstacle> obstacles = new ArrayList<>(sample.reserved());
                SurveyOccupancy.Footprints footprints = avoidBuilds ? occupancy.buildFootprints(sample.world(), sample.volume())
                    : new SurveyOccupancy.Footprints("skipped", 0, List.of());
                obstacles.addAll(footprints.boxes());
                var result = PlotFinder.find(minX, minZ, sample.columns(), obstacles, request);
                ctx.json(response(sample, request, result, footprints, avoidReservations, minX, minZ, w, d));
            } catch (ExecutionException e) {
                if (e.getCause() instanceof SiteSurvey.SurveyException survey) {
                    ctx.status(400).json(survey.payload());
                } else if (e.getCause() instanceof IllegalArgumentException invalid) {
                    ctx.status(400).json(Map.of("success", false, "code", "invalid_request", "error", invalid.getMessage()));
                } else throw e;
            } catch (IllegalArgumentException e) {
                ctx.status(400).json(Map.of("success", false, "code", "invalid_request", "error", e.getMessage()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                ctx.status(400).json(Map.of("success", false, "code", "invalid_request", "error", "Invalid JSON body"));
            }
        });
    }

    private static Map<String, Object> response(Sample sample, PlotFinder.Request request, PlotFinder.Result result,
                                                SurveyOccupancy.Footprints footprints, boolean avoidReservations,
                                                int minX, int minZ, int w, int d) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", true);
        response.put("world", sample.world());
        response.put("area", Map.of("min_x", minX, "min_z", minZ, "max_x", minX + w - 1, "max_z", minZ + d - 1));
        response.put("footprint", Map.of("width", request.width(), "length", request.length()));
        List<Map<String, Object>> plots = new ArrayList<>();
        int rank = 1;
        for (var plot : result.plots()) plots.add(plot(rank++, plot));
        response.put("plots", plots);
        Map<String, Object> search = new LinkedHashMap<>();
        search.put("step", result.step());
        search.put("candidates", result.candidates());
        search.put("rejected", result.rejected());
        search.put("unloaded_columns", result.unloaded_columns());
        search.put("builds", Map.of("status", footprints.status(), "count", footprints.builds()));
        search.put("reservations", avoidReservations ? sample.reserved().size() : "skipped");
        response.put("search", search);
        response.put("limitations", "Surface observations, not a reservation: reserve before building. Ranked by "
            + "earthwork to the plot's median dry ground; logs/leaves count as vegetation, not ground. Builds are "
            + "avoided by their recorded task boxes; unrecorded construction is not detected.");
        return response;
    }

    private static Map<String, Object> plot(int rank, PlotFinder.Plot plot) {
        var b = plot.bounds();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rank", rank);
        out.put("bounds", b);
        out.put("rotated", plot.rotated());
        // NBT placement origin for the footprint: CLOCKWISE_90 runs local x along +z from the east edge.
        out.put("placement", Map.of("x", plot.rotated() ? b.max_x() : b.min_x(), "y", plot.walking_y(),
            "z", b.min_z(), "rotation", plot.rotated() ? "CLOCKWISE_90" : "NONE"));
        out.put("walking_y", plot.walking_y());
        out.put("ground", Map.of("min_y", plot.min_y(), "max_y", plot.max_y(), "range", plot.max_y() - plot.min_y()));
        out.put("max_step", plot.max_step());
        out.put("cut_blocks", plot.cut_blocks());
        out.put("fill_blocks", plot.fill_blocks());
        out.put("earthwork_per_column", Math.round(100.0 * plot.earthwork() / plot.columns()) / 100.0);
        out.put("vegetation_fraction", Math.round(1000.0 * plot.vegetation_columns() / plot.columns()) / 1000.0);
        out.put("water_fraction", Math.round(1000.0 * plot.water_columns() / plot.columns()) / 1000.0);
        return out;
    }

    private static int integer(JsonNode body, String name, Integer fallback) {
        JsonNode node = body.get(name);
        if (node == null || node.isNull()) {
            if (fallback == null) throw new IllegalArgumentException(name + " is required");
            return fallback;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) throw new IllegalArgumentException(name + " must be a 32-bit integer");
        return node.intValue();
    }

    private static boolean bool(JsonNode body, String name, boolean fallback) {
        JsonNode node = body.get(name);
        if (node == null || node.isNull()) return fallback;
        if (!node.isBoolean()) throw new IllegalArgumentException(name + " must be a boolean");
        return node.booleanValue();
    }
}
