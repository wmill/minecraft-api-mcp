package ca.waltermiller.mcpapi.snapshot;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;

/**
 * Which blocks of later builds a restore (undo, redo, or clearing a build for revise) would erase. Pure.
 *
 * <p>A later build's block at {@code p} is erased when {@code p} is inside the restored cuboid, the build's
 * saved template has a non-air block there, the world still shows that block (by id), and the snapshot being
 * restored has a different block there. Later builds without a saved template can only be judged by their
 * bounding box and are reported with {@code basis = "bounding_box"}.
 */
public final class RestoreConflicts {
    public static final int SAMPLE_LIMIT = 10;
    public static final int BUILD_LIMIT = 20;

    private RestoreConflicts() {}

    /** One later build whose task box overlaps the restored cuboid. */
    /** {@code template}: the build's non-air template block ids by world position, or null when not saved. */
    public record Later(UUID id, String name, String status, Map<BlockPos, String> template) {}

    public record Erased(int x, int y, int z, String block, String restored) {}

    /** {@code erasedBlocks} and {@code samples} are null for {@code basis = "bounding_box"}. */
    public record Conflict(UUID id, String name, String status, String basis, Integer erasedBlocks, List<Erased> samples) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("build_id", id.toString());
            map.put("name", name == null ? "" : name);
            map.put("status", status);
            map.put("basis", basis);
            if (erasedBlocks != null) {
                map.put("erased_blocks", erasedBlocks);
                map.put("samples", samples.stream().map(e -> Map.of("x", e.x(), "y", e.y(), "z", e.z(),
                    "block", e.block(), "restored", e.restored())).toList());
            }
            return map;
        }
    }

    /**
     * {@code conflicts} block the restore unless forced: builds that would lose blocks, and builds judged only
     * by their bounding box. {@code unaffected} overlap the cuboid but lose nothing.
     */
    public record Report(List<Conflict> conflicts, List<Conflict> unaffected) {
        public boolean blocking() { return !conflicts.isEmpty(); }

        public int erasedBlocks() {
            return conflicts.stream().mapToInt(c -> c.erasedBlocks() == null ? 0 : c.erasedBlocks()).sum();
        }

        /** JSON fields shared by the 409 bodies and dry runs: total, builds, unaffected, erased_blocks. */
        public Map<String, Object> fields() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("total", conflicts.size());
            map.put("builds", conflicts.stream().limit(BUILD_LIMIT).map(Conflict::toMap).toList());
            map.put("erased_blocks", erasedBlocks());
            map.put("unaffected", unaffected.stream().limit(BUILD_LIMIT).map(Conflict::toMap).toList());
            map.put("unaffected_total", unaffected.size());
            return map;
        }

        public static Report boundingBoxOnly(List<Later> later) {
            return new Report(later.stream().map(RestoreConflicts::boxConflict).toList(), List.of());
        }
    }

    /**
     * @param current  block id now in the world at a position
     * @param restored block id the restore writes at a position (only asked inside {@code bounds})
     */
    public static Report check(AreaBounds bounds, List<Later> later, Function<BlockPos, String> current,
                               Function<BlockPos, String> restored) {
        List<Conflict> conflicts = new ArrayList<>();
        List<Conflict> unaffected = new ArrayList<>();
        for (Later build : later) {
            if (build.template() == null) {
                conflicts.add(boxConflict(build));
                continue;
            }
            int count = 0;
            List<Erased> samples = new ArrayList<>();
            // Sorted so samples are stable from call to call.
            var positions = build.template().keySet().stream()
                .filter(p -> inside(bounds, p))
                .sorted(java.util.Comparator.comparingInt((BlockPos p) -> p.getY()).thenComparingInt(BlockPos::getX)
                    .thenComparingInt(BlockPos::getZ))
                .toList();
            for (BlockPos p : positions) {
                String block = build.template().get(p);
                if (!block.equals(current.apply(p))) continue;
                String back = restored.apply(p);
                if (block.equals(back)) continue;
                count++;
                if (samples.size() < SAMPLE_LIMIT) samples.add(new Erased(p.getX(), p.getY(), p.getZ(), block, back));
            }
            Conflict result = new Conflict(build.id(), build.name(), build.status(), "blocks", count, List.copyOf(samples));
            (count > 0 ? conflicts : unaffected).add(result);
        }
        return new Report(List.copyOf(conflicts), List.copyOf(unaffected));
    }

    private static Conflict boxConflict(Later build) {
        return new Conflict(build.id(), build.name(), build.status(), "bounding_box", null, null);
    }

    private static boolean inside(AreaBounds b, BlockPos p) {
        return p.getX() >= b.min_x() && p.getX() <= b.max_x() && p.getY() >= b.min_y() && p.getY() <= b.max_y()
            && p.getZ() >= b.min_z() && p.getZ() <= b.max_z();
    }
}
