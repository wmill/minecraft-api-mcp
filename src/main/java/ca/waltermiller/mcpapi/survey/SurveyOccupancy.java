package ca.waltermiller.mcpapi.survey;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.buildtask.model.BoundingBox;
import ca.waltermiller.mcpapi.buildtask.model.BuildStatus;
import ca.waltermiller.mcpapi.buildtask.repository.BuildRepository;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Optional build-history integration. Query on the HTTP thread, never the world thread. */
public final class SurveyOccupancy {
    private volatile BuildRepository builds;
    private volatile ca.waltermiller.mcpapi.buildtask.repository.TaskRepository tasks;

    public void setBuildRepository(BuildRepository repository) { builds = repository; }
    public void setTaskRepository(ca.waltermiller.mcpapi.buildtask.repository.TaskRepository repository) { tasks = repository; }

    /** Column rectangles of recorded builds still in the world; {@code status} is unavailable without history. */
    public record Footprints(String status, int builds, List<PlotFinder.Obstacle> boxes) {}

    /** The task boxes of builds intersecting {@code bounds} that are still in the world. */
    public Footprints buildFootprints(String world, AreaBounds bounds) {
        var buildRepository = builds;
        var taskRepository = tasks;
        if (buildRepository == null || taskRepository == null) return new Footprints("unavailable", 0, List.of());
        var box = new BoundingBox(bounds.min_x(), bounds.min_y(), bounds.min_z(), bounds.max_x(), bounds.max_y(), bounds.max_z());
        try {
            var present = buildRepository.findByLocationIntersection(world, box).stream()
                .filter(b -> !b.getStatus().removedFromWorld()).map(b -> b.getId()).collect(java.util.stream.Collectors.toSet());
            var boxes = taskRepository.findByLocationIntersection(world, box).stream()
                .filter(t -> present.contains(t.getBuildId()) && t.getCoordinates() != null)
                .map(t -> new PlotFinder.Obstacle(t.getCoordinates().getMinX(), t.getCoordinates().getMinZ(),
                    t.getCoordinates().getMaxX(), t.getCoordinates().getMaxZ()))
                .toList();
            return new Footprints("available", present.size(), boxes);
        } catch (java.sql.SQLException | RuntimeException e) {
            // e.g. a task row whose type no longer exists; report builds as unknown rather than fail the search
            return new Footprints("unavailable", 0, List.of());
        }
    }

    public record Overlaps(String status, Integer total, boolean truncated, List<Map<String, Object>> entries) {}

    public static Overlaps reservations(AreaLockService locks, String world, AreaBounds bounds) {
        return reservations(locks, world, bounds, null);
    }

    /** Reservations overlapping {@code bounds}, leaving out the caller's own ({@code ownLockId}). */
    public static Overlaps reservations(AreaLockService locks, String world, AreaBounds bounds, String ownLockId) {
        var matches = locks.list(world, bounds, ownLockId);
        var entries = matches.stream().limit(5).map(row -> Map.<String, Object>of(
            "label", compact((String) row.get("label")), "bounds", row.get("bounds"), "expires_at", row.get("expires_at"))).toList();
        return new Overlaps("available", matches.size(), matches.size() > entries.size(), entries);
    }

    /**
     * The caller's own reservation, reported apart from the overlaps: null when no token was given,
     * {@code status=unknown_or_expired} for a token that matches nothing, otherwise its bounds and whether
     * it covers every surveyed column (same world, footprint inside its X/Z range). Never renews it.
     */
    public static Map<String, Object> ownReservation(AreaLockService locks, String world, AreaBounds footprint,
                                                     String ownLockId) {
        if (ownLockId == null) return null;
        var lease = locks.peek(ownLockId);
        if (lease == null) return Map.of("status", "unknown_or_expired");
        var bounds = (AreaBounds) lease.get("bounds");
        boolean covers = world.equals(lease.get("world"))
            && bounds.min_x() <= footprint.min_x() && footprint.max_x() <= bounds.max_x()
            && bounds.min_z() <= footprint.min_z() && footprint.max_z() <= bounds.max_z();
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("status", "active");
        result.put("world", lease.get("world"));
        result.put("label", compact((String) lease.get("label")));
        result.put("bounds", bounds);
        result.put("expires_at", lease.get("expires_at"));
        result.put("covers_footprint", covers);
        return result;
    }

    public Overlaps builds(String world, AreaBounds bounds) {
        return builds(world, bounds, null);
    }

    /** As {@link #builds(String, AreaBounds)}, leaving out {@code exclude} (a build being revised). */
    public Overlaps builds(String world, AreaBounds bounds, java.util.UUID exclude) {
        var repository = builds;
        if (repository == null) return new Overlaps("unavailable", null, false, List.of());
        try {
            var matches = repository.findByLocationIntersection(world, new BoundingBox(
                bounds.min_x(), bounds.min_y(), bounds.min_z(), bounds.max_x(), bounds.max_y(), bounds.max_z()))
                .stream().filter(b -> !b.getStatus().removedFromWorld() && !b.getId().equals(exclude)).toList();
            var entries = matches.stream().sorted(Comparator.comparing(b -> b.getId().toString())).limit(5)
                .map(b -> Map.<String, Object>of("build_id", b.getId().toString(), "name", compact(b.getName()),
                    "status", b.getStatus().name())).toList();
            return new Overlaps("available", matches.size(), matches.size() > entries.size(), entries);
        } catch (java.sql.SQLException e) {
            return new Overlaps("unavailable", null, false, List.of());
        }
    }

    private static String compact(String value) {
        return value == null ? "" : value.substring(0, Math.min(80, value.length()));
    }
}
