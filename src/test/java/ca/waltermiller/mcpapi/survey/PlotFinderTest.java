package ca.waltermiller.mcpapi.survey;

import ca.waltermiller.mcpapi.survey.SiteSurvey.Column;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.*;

class PlotFinderTest {
    private static PlotFinder.Request request(int width, int length) {
        return new PlotFinder.Request(width, length, true, null, null, 0, 2, 5, 1);
    }

    private static Column[][] grid(int w, int d, BiFunction<Integer, Integer, Column> cell) {
        Column[][] out = new Column[w][d];
        for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) out[x][z] = cell.apply(x, z);
        return out;
    }

    private static Column ground(int y) { return new Column(y, false, false, false, null); }

    @Test void prefersFlatGroundAndReturnsDistinctPlots() {
        // 30x10 area: x < 15 is a ramp rising 1 per column, x >= 15 is flat at 70.
        var columns = grid(30, 10, (x, z) -> ground(x < 15 ? 55 + x : 70));
        var result = PlotFinder.find(100, 200, columns, List.of(), request(5, 5));
        var best = result.plots().getFirst();
        assertThat(best.bounds().min_x()).isGreaterThanOrEqualTo(115);
        assertThat(best.earthwork()).isZero();
        assertThat(best.walking_y()).isEqualTo(70);
        assertThat(best.max_step()).isZero();
        // Plots never overlap one another.
        var plots = result.plots();
        for (int i = 0; i < plots.size(); i++) {
            for (int j = i + 1; j < plots.size(); j++) {
                var a = plots.get(i).bounds();
                var b = plots.get(j).bounds();
                assertThat(a.max_x() < b.min_x() || b.max_x() < a.min_x() || a.max_z() < b.min_z() || b.max_z() < a.min_z()).isTrue();
            }
        }
        // Ramp plots come last: sorted by earthwork per column.
        assertThat(plots.getLast().earthwork()).isGreaterThanOrEqualTo(best.earthwork());
    }

    @Test void waterLavaUnresolvedAndUnloadedAreRejected() {
        var columns = grid(12, 6, (x, z) -> switch (x / 3) {
            case 0 -> new Column(64, true, false, false, null);
            case 1 -> new Column(64, false, true, false, null);
            case 2 -> new Column(null, false, false, false, "unsupported_surface");
            default -> null;
        });
        var result = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(3, 3, false, null, null, 0, 0, 5, 1));
        assertThat(result.plots()).isEmpty();
        assertThat(result.unloaded_columns()).isEqualTo(18);
        // 10 x 4 positions, each counted under its first failure (checked unloaded, unresolved, lava, water).
        assertThat(result.rejected()).containsEntry("water", 4L).containsEntry("lava", 12L)
            .containsEntry("unresolved_ground", 12L).containsEntry("unloaded", 12L);
        // Allowing any water still needs one dry column to level from.
        var wet = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(3, 3, false, null, null, 1, 0, 5, 1));
        assertThat(wet.plots()).isEmpty();
        assertThat(wet.rejected().get("water")).isEqualTo(4L);
    }

    @Test void partlyFloodedPlotsNeedMaxWater() {
        var columns = grid(4, 4, (x, z) -> new Column(64, x == 0, false, false, null));
        var strict = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(4, 4, false, null, null, 0, 0, 5, 1));
        assertThat(strict.plots()).isEmpty();
        var loose = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(4, 4, false, null, null, 0.25, 0, 5, 1));
        assertThat(loose.plots()).hasSize(1);
        assertThat(loose.plots().getFirst().water_columns()).isEqualTo(4);
    }

    @Test void obstaclesAreAvoidedWithClearance() {
        var columns = grid(20, 5, (x, z) -> ground(64));
        // A build at x 8..9 with clearance 2 blocks x 6..11.
        var result = PlotFinder.find(0, 0, columns, List.of(new PlotFinder.Obstacle(8, 0, 9, 4)),
            new PlotFinder.Request(5, 5, false, null, null, 0, 2, 5, 1));
        assertThat(result.plots()).hasSize(2).allSatisfy(p ->
            assertThat(p.bounds().max_x() < 6 || p.bounds().min_x() > 11).isTrue());
        // Footprints starting at x 2..11 touch the cleared band.
        assertThat(result.rejected().get("occupied")).isEqualTo(10L);
    }

    @Test void rotatesTheFootprintWhenOnlyThatFits() {
        var columns = grid(4, 20, (x, z) -> ground(64));
        var result = PlotFinder.find(0, 0, columns, List.of(), request(10, 3));
        assertThat(result.plots()).isNotEmpty().allSatisfy(p -> {
            assertThat(p.rotated()).isTrue();
            assertThat(p.bounds().width()).isEqualTo(3);
            assertThat(p.bounds().depth()).isEqualTo(10);
        });
        var fixed = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(10, 3, false, null, null, 0, 0, 5, 1));
        assertThat(fixed.plots()).isEmpty();
        assertThat(fixed.candidates()).isZero();
    }

    @Test void reliefAndSlopeLimits() {
        // A 2-block cliff in the middle of otherwise flat ground.
        var columns = grid(6, 6, (x, z) -> ground(x < 3 ? 64 : 66));
        var cliff = new PlotFinder.Request(6, 6, false, null, 1, 0, 0, 5, 1);
        assertThat(PlotFinder.find(0, 0, columns, List.of(), cliff).rejected()).containsEntry("slope", 1L);
        var relief = new PlotFinder.Request(6, 6, false, 1, null, 0, 0, 5, 1);
        assertThat(PlotFinder.find(0, 0, columns, List.of(), relief).rejected()).containsEntry("relief", 1L);
        var any = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(6, 6, false, null, null, 0, 0, 5, 1));
        var plot = any.plots().getFirst();
        // Lower median of 18 columns at 64 and 18 at 66 is 64: fill 18 columns by 2.
        assertThat(plot.walking_y()).isEqualTo(64);
        assertThat(plot.fill_blocks()).isZero();
        assertThat(plot.cut_blocks()).isEqualTo(36);
        assertThat(plot.max_step()).isEqualTo(2);
    }

    @Test void positionsCoverTheFarEdgeAndStepGrowsWithinBudget() {
        assertThat(PlotFinder.positions(10, 4)).containsExactly(0, 4, 8, 10);
        assertThat(PlotFinder.positions(8, 4)).containsExactly(0, 4, 8);
        assertThat(PlotFinder.positions(-1, 1)).isEmpty();
        var columns = grid(256, 256, (x, z) -> ground(64));
        var result = PlotFinder.find(0, 0, columns, List.of(), new PlotFinder.Request(40, 40, true, null, null, 0, 0, 3, 0));
        assertThat(result.step()).isGreaterThan(1);
        assertThat(result.candidates() * 1600).isLessThanOrEqualTo(PlotFinder.WORK_BUDGET);
        assertThat(result.plots()).hasSize(3);
    }

    @Test void validatesRequests() {
        assertThatThrownBy(() -> new PlotFinder.Request(101, 100, true, null, null, 0, 0, 5, 0)).hasMessageContaining("10000");
        assertThatThrownBy(() -> new PlotFinder.Request(5, 5, true, null, null, 2, 0, 5, 0)).hasMessageContaining("max_water");
        assertThatThrownBy(() -> new PlotFinder.Request(5, 5, true, null, null, 0, 0, 21, 0)).hasMessageContaining("limit");
        assertThatThrownBy(() -> PlotFinder.find(0, 0, new Column[300][300], List.of(), request(5, 5)))
            .hasMessageContaining("65536");
    }
}
