package ca.waltermiller.mcpapi.survey;

import ca.waltermiller.mcpapi.survey.SiteSurvey.Column;
import ca.waltermiller.mcpapi.survey.SiteSurvey.Footprint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ranks building sites for a width x length footprint inside a sampled search area. Pure: works on the
 * columns {@link SiteSurvey#sample} produces (null where the chunk is not loaded) plus obstacle rectangles
 * (recorded builds, reservations). Candidates are rejected by cheap prefix-sum checks first (unloaded,
 * unresolved, lava, water, occupied), then graded exactly like a survey: walking Y is the lower median of
 * dry ground and earthwork is the cut plus fill to it. Ranking is by earthwork per column, then vegetation,
 * steepest step and distance from the area's centre; returned plots never overlap each other.
 */
public final class PlotFinder {
    /** Largest search area that is sampled in one request. */
    public static final int MAX_AREA_COLUMNS = 65_536;
    /** Column visits spent grading candidates; the candidate step grows to stay under it. */
    static final long WORK_BUDGET = 25_000_000L;

    private PlotFinder() {}

    /**
     * @param maxRelief  highest minus lowest walking Y allowed inside a plot, or null for no limit
     * @param maxStep    largest height difference between adjacent columns allowed, or null
     * @param maxWater   fraction of columns with water allowed (0 = none)
     * @param clearance  columns kept free around obstacles
     * @param step       candidate spacing; 0 picks the smallest spacing within the work budget
     */
    public record Request(int width, int length, boolean allowRotation, Integer maxRelief, Integer maxStep,
                          double maxWater, int clearance, int limit, int step) {
        public Request {
            if (width < 1 || length < 1 || (long) width * length > SiteSurvey.MAX_COLUMNS) {
                throw new IllegalArgumentException("width x length must be 1 to " + SiteSurvey.MAX_COLUMNS + " columns");
            }
            if (maxRelief != null && maxRelief < 0) throw new IllegalArgumentException("max_relief must be >= 0");
            if (maxStep != null && maxStep < 0) throw new IllegalArgumentException("max_step must be >= 0");
            if (!(maxWater >= 0 && maxWater <= 1)) throw new IllegalArgumentException("max_water must be between 0 and 1");
            if (clearance < 0 || clearance > 32) throw new IllegalArgumentException("clearance must be between 0 and 32");
            if (limit < 1 || limit > 20) throw new IllegalArgumentException("limit must be between 1 and 20");
            if (step < 0 || step > 64) throw new IllegalArgumentException("step must be between 0 and 64");
        }
    }

    /** An inclusive column rectangle that plots must keep clear of. */
    public record Obstacle(int min_x, int min_z, int max_x, int max_z) {}

    /** {@code rotated}: the footprint's x extent is the requested length (placed with CLOCKWISE_90). */
    public record Plot(Footprint bounds, boolean rotated, int walking_y, int min_y, int max_y, int max_step,
                       long cut_blocks, long fill_blocks, int vegetation_columns, int water_columns) {
        public long earthwork() { return cut_blocks + fill_blocks; }
        public int columns() { return bounds.width() * bounds.depth(); }
    }

    public record Result(List<Plot> plots, int step, long candidates, Map<String, Long> rejected,
                         int unloaded_columns) {}

    /** {@code columns[x][z]} is world column (minX + x, minZ + z), null where its chunk is not loaded. */
    public static Result find(int minX, int minZ, Column[][] columns, List<Obstacle> obstacles, Request request) {
        int aw = columns.length, al = aw == 0 ? 0 : columns[0].length;
        if ((long) aw * al > MAX_AREA_COLUMNS || aw == 0 || al == 0) {
            throw new IllegalArgumentException("The search area must contain 1 to " + MAX_AREA_COLUMNS + " columns");
        }
        int[][] unloaded = new int[aw + 1][al + 1], unresolved = new int[aw + 1][al + 1], lava = new int[aw + 1][al + 1],
            water = new int[aw + 1][al + 1], vegetation = new int[aw + 1][al + 1], blocked = new int[aw + 1][al + 1];
        boolean[][] obstacle = new boolean[aw][al];
        for (Obstacle o : obstacles) {
            int x1 = Math.max(0, o.min_x() - request.clearance() - minX);
            int x2 = Math.min(aw - 1, o.max_x() + request.clearance() - minX);
            int z1 = Math.max(0, o.min_z() - request.clearance() - minZ);
            int z2 = Math.min(al - 1, o.max_z() + request.clearance() - minZ);
            for (int x = x1; x <= x2; x++) for (int z = z1; z <= z2; z++) obstacle[x][z] = true;
        }
        int unloadedColumns = 0;
        for (int x = 0; x < aw; x++) {
            for (int z = 0; z < al; z++) {
                Column c = columns[x][z];
                if (c == null) unloadedColumns++;
                set(unloaded, x, z, c == null);
                set(unresolved, x, z, c != null && c.walking_y() == null);
                set(lava, x, z, c != null && c.lava());
                set(water, x, z, c != null && c.water());
                set(vegetation, x, z, c != null && c.vegetation());
                set(blocked, x, z, obstacle[x][z]);
            }
        }

        List<int[]> shapes = new ArrayList<>();
        if (request.width() <= aw && request.length() <= al) shapes.add(new int[] {request.width(), request.length(), 0});
        if (request.allowRotation() && request.width() != request.length()
                && request.length() <= aw && request.width() <= al) {
            shapes.add(new int[] {request.length(), request.width(), 1});
        }
        int step = request.step() > 0 ? request.step() : 1;
        if (request.step() == 0) {
            while (step < 64 && work(shapes, aw, al, step) > WORK_BUDGET) step++;
        }

        Map<String, Long> rejected = new LinkedHashMap<>();
        for (String reason : new String[] {"unloaded", "unresolved_ground", "lava", "water", "occupied", "relief", "slope"}) {
            rejected.put(reason, 0L);
        }
        List<Plot> candidates = new ArrayList<>();
        long evaluated = 0;
        int[] heights = new int[request.width() * request.length()];
        int[] dry = new int[heights.length];
        for (int[] shape : shapes) {
            int w = shape[0], l = shape[1];
            for (int x0 : positions(aw - w, step)) {
                for (int z0 : positions(al - l, step)) {
                    evaluated++;
                    int x1 = x0 + w, z1 = z0 + l;
                    String reason = sum(unloaded, x0, z0, x1, z1) > 0 ? "unloaded"
                        : sum(unresolved, x0, z0, x1, z1) > 0 ? "unresolved_ground"
                        : sum(lava, x0, z0, x1, z1) > 0 ? "lava"
                        : sum(water, x0, z0, x1, z1) > request.maxWater() * w * l ? "water"
                        : sum(blocked, x0, z0, x1, z1) > 0 ? "occupied" : null;
                    if (reason != null) {
                        rejected.merge(reason, 1L, Long::sum);
                        continue;
                    }
                    Plot plot = grade(minX, minZ, columns, x0, z0, w, l, shape[2] == 1, heights, dry,
                        sum(vegetation, x0, z0, x1, z1), sum(water, x0, z0, x1, z1));
                    if (plot == null) {
                        rejected.merge("water", 1L, Long::sum);
                    } else if (request.maxRelief() != null && plot.max_y() - plot.min_y() > request.maxRelief()) {
                        rejected.merge("relief", 1L, Long::sum);
                    } else if (request.maxStep() != null && plot.max_step() > request.maxStep()) {
                        rejected.merge("slope", 1L, Long::sum);
                    } else {
                        candidates.add(plot);
                    }
                }
            }
        }

        double cx = minX + aw / 2.0, cz = minZ + al / 2.0;
        candidates.sort(Comparator.<Plot>comparingDouble(p -> (double) p.earthwork() / p.columns())
            .thenComparingDouble(p -> (double) p.vegetation_columns() / p.columns())
            .thenComparingInt(Plot::max_step)
            .thenComparingDouble(p -> distance(p, cx, cz)));
        List<Plot> chosen = new ArrayList<>();
        for (Plot plot : candidates) {
            if (chosen.size() >= request.limit()) break;
            if (chosen.stream().noneMatch(other -> overlaps(other.bounds(), plot.bounds()))) chosen.add(plot);
        }
        return new Result(chosen, step, evaluated, rejected, unloadedColumns);
    }

    /** Exact grading of one candidate; null when it has no dry column to take a level from. */
    private static Plot grade(int minX, int minZ, Column[][] columns, int x0, int z0, int w, int l, boolean rotated,
                              int[] heights, int[] dry, int vegetation, int water) {
        int n = 0, dryCount = 0, maxStep = 0;
        for (int x = x0; x < x0 + w; x++) {
            for (int z = z0; z < z0 + l; z++) {
                Column c = columns[x][z];
                int y = c.walking_y();
                heights[n++] = y;
                if (!c.water()) dry[dryCount++] = y;
                if (x > x0) maxStep = Math.max(maxStep, Math.abs(y - columns[x - 1][z].walking_y()));
                if (z > z0) maxStep = Math.max(maxStep, Math.abs(y - columns[x][z - 1].walking_y()));
            }
        }
        if (dryCount == 0) return null;
        Arrays.sort(dry, 0, dryCount);
        int target = dry[(dryCount - 1) / 2];
        long cut = 0, fill = 0;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            cut += Math.max(0, heights[i] - target);
            fill += Math.max(0, target - heights[i]);
            min = Math.min(min, heights[i]);
            max = Math.max(max, heights[i]);
        }
        var bounds = new Footprint(minX + x0, minZ + z0, minX + x0 + w - 1, minZ + z0 + l - 1);
        return new Plot(bounds, rotated, target, min, max, maxStep, cut, fill, vegetation, water);
    }

    /** Offsets 0, step, 2*step ... always ending at {@code last} so the far edge is covered. */
    static int[] positions(int last, int step) {
        if (last < 0) return new int[0];
        int count = last / step + 1;
        boolean extra = last % step != 0;
        int[] out = new int[count + (extra ? 1 : 0)];
        for (int i = 0; i < count; i++) out[i] = i * step;
        if (extra) out[count] = last;
        return out;
    }

    private static long work(List<int[]> shapes, int aw, int al, int step) {
        long total = 0;
        for (int[] s : shapes) {
            total += (long) positions(aw - s[0], step).length * positions(al - s[1], step).length * s[0] * s[1];
        }
        return total;
    }

    private static void set(int[][] prefix, int x, int z, boolean value) {
        prefix[x + 1][z + 1] = (value ? 1 : 0) + prefix[x][z + 1] + prefix[x + 1][z] - prefix[x][z];
    }

    /** Count over columns [x0, x1) x [z0, z1). */
    private static int sum(int[][] prefix, int x0, int z0, int x1, int z1) {
        return prefix[x1][z1] - prefix[x0][z1] - prefix[x1][z0] + prefix[x0][z0];
    }

    private static boolean overlaps(Footprint a, Footprint b) {
        return a.min_x() <= b.max_x() && b.min_x() <= a.max_x() && a.min_z() <= b.max_z() && b.min_z() <= a.max_z();
    }

    private static double distance(Plot p, double cx, double cz) {
        double px = (p.bounds().min_x() + p.bounds().max_x() + 1) / 2.0, pz = (p.bounds().min_z() + p.bounds().max_z() + 1) / 2.0;
        return Math.hypot(px - cx, pz - cz);
    }
}
