package ca.waltermiller.mcpapi.snapshot;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class RestoreConflictsTest {
    private static final AreaBounds HOUSE = new AreaBounds(0, 64, 0, 9, 70, 9);

    @Test void laterBuildLosesOnlyItsStandingBlocksThatTheRestoreChanges() {
        Map<BlockPos, String> world = new HashMap<>();
        Map<BlockPos, String> path = new HashMap<>();
        // A path laid after the house: three blocks inside the house's cuboid, one outside it.
        for (int x = 7; x <= 10; x++) {
            path.put(new BlockPos(x, 64, 5), "minecraft:dirt_path");
            world.put(new BlockPos(x, 64, 5), "minecraft:dirt_path");
        }
        // One path block was since mined out, so it is not the path's any more.
        world.put(new BlockPos(9, 64, 5), "minecraft:air");
        // Gravel where the snapshot also has gravel is left as it is.
        path.put(new BlockPos(1, 64, 1), "minecraft:gravel");
        world.put(new BlockPos(1, 64, 1), "minecraft:gravel");
        Map<BlockPos, String> snapshot = Map.of(new BlockPos(1, 64, 1), "minecraft:gravel");

        var report = RestoreConflicts.check(HOUSE, List.of(
                later("path", path),
                later("lamp outside", Map.of(new BlockPos(20, 64, 20), "minecraft:lantern")),
                later("queued build", null)),
            p -> world.getOrDefault(p, "minecraft:air"), p -> snapshot.getOrDefault(p, "minecraft:grass_block"));

        assertThat(report.blocking()).isTrue();
        assertThat(report.erasedBlocks()).isEqualTo(2);
        var conflict = report.conflicts().getFirst();
        assertThat(conflict.name()).isEqualTo("path");
        assertThat(conflict.basis()).isEqualTo("blocks");
        assertThat(conflict.samples()).containsExactly(
            new RestoreConflicts.Erased(7, 64, 5, "minecraft:dirt_path", "minecraft:grass_block"),
            new RestoreConflicts.Erased(8, 64, 5, "minecraft:dirt_path", "minecraft:grass_block"));
        assertThat(report.conflicts().get(1).basis()).isEqualTo("bounding_box");
        assertThat(report.conflicts().get(1).erasedBlocks()).isNull();
        assertThat(report.unaffected()).extracting(RestoreConflicts.Conflict::name).containsExactly("lamp outside");

        var fields = report.fields();
        assertThat(fields).containsEntry("total", 2).containsEntry("erased_blocks", 2).containsEntry("unaffected_total", 1);
        @SuppressWarnings("unchecked")
        var first = ((List<Map<String, Object>>) fields.get("builds")).getFirst();
        assertThat(first).containsEntry("erased_blocks", 2).containsKey("samples");
    }

    @Test void overlappingBoxesThatShareNoChangedBlockDoNotConflict() {
        var report = RestoreConflicts.check(HOUSE,
            List.of(later("fence beside it", Map.of(new BlockPos(9, 65, 9), "minecraft:oak_fence"))),
            p -> "minecraft:oak_fence", p -> "minecraft:oak_fence");
        assertThat(report.blocking()).isFalse();
        assertThat(report.unaffected()).hasSize(1);
        assertThat(report.unaffected().getFirst().erasedBlocks()).isZero();
    }

    @Test void samplesAreCapped() {
        Map<BlockPos, String> wall = new HashMap<>();
        for (int x = 0; x < 10; x++) for (int y = 64; y < 67; y++) wall.put(new BlockPos(x, y, 0), "minecraft:stone_bricks");
        var report = RestoreConflicts.check(HOUSE, List.of(later("wall", wall)), p -> "minecraft:stone_bricks",
            p -> "minecraft:air");
        assertThat(report.erasedBlocks()).isEqualTo(30);
        assertThat(report.conflicts().getFirst().samples()).hasSize(RestoreConflicts.SAMPLE_LIMIT)
            .allSatisfy(e -> assertThat(e.y()).isEqualTo(64));
    }

    private static RestoreConflicts.Later later(String name, Map<BlockPos, String> template) {
        return new RestoreConflicts.Later(UUID.randomUUID(), name, "COMPLETED", template);
    }
}
