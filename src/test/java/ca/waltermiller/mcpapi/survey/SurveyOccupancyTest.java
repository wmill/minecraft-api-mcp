package ca.waltermiller.mcpapi.survey;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.repository.BuildRepository;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SurveyOccupancyTest {
    @Test void reservationsFilterCapAndDoNotRenewOrExposeTokens() {
        var locks = new AreaLockService();
        var first = locks.acquire("world", new AreaBounds(0, 10, 0, 0, 20, 0), "a".repeat(200));
        for (int x = 1; x < 22; x++) locks.acquire("world", new AreaBounds(x, 10, 0, x, 20, 0), "parcel");
        locks.acquire("other", new AreaBounds(0, 10, 0, 0, 20, 0), "other world");
        var result = SurveyOccupancy.reservations(locks, "world", new AreaBounds(0, -64, 0, 21, 319, 0));
        assertThat(result.total()).isEqualTo(22);
        assertThat(result.truncated()).isTrue();
        assertThat(result.entries()).hasSize(SurveyOccupancy.ENTRY_LIMIT).allSatisfy(e -> assertThat(e).doesNotContainKey("lock_id"));
        assertThat(result.entries().getFirst().get("label").toString()).hasSize(80);
        assertThat(locks.list("world", null).getFirst().get("expires_at")).isEqualTo(first.get("expires_at"));
        assertThat(SurveyOccupancy.reservations(locks, "world", new AreaBounds(100, -64, 0, 101, 319, 0)).total()).isZero();
    }

    @Test void buildHistoryIncludesNonCompletedRecordsAndReportsFailures() throws Exception {
        var service = new SurveyOccupancy();
        var bounds = new AreaBounds(0, -64, 0, 39, 319, 39);
        assertThat(service.builds("world", bounds).status()).isEqualTo("unavailable");
        var repository = mock(BuildRepository.class);
        when(repository.findByLocationIntersection(eq("world"), any())).thenReturn(
            IntStream.range(0, 22).mapToObj(i -> new Build("build " + i, "", "world")).toList());
        service.setBuildRepository(repository);
        var result = service.builds("world", bounds);
        assertThat(result.total()).isEqualTo(22);
        assertThat(result.terrain()).isNull();
        assertThat(result.entries()).hasSize(SurveyOccupancy.ENTRY_LIMIT).allSatisfy(e -> assertThat(e.get("status")).isEqualTo("CREATED"));
        assertThat(result.truncated()).isTrue();
        when(repository.findByLocationIntersection(any(), any())).thenThrow(new SQLException("offline"));
        assertThat(service.builds("world", bounds).total()).isNull();
        assertThat(service.builds("world", bounds).status()).isEqualTo("unavailable");
    }

    @Test void removedAndExcludedBuildsAreLeftOut() throws Exception {
        var service = new SurveyOccupancy();
        var repository = mock(BuildRepository.class);
        Build revised = new Build("revised", "", "world");
        Build superseded = new Build("superseded", "", "world");
        superseded.setStatus(ca.waltermiller.mcpapi.buildtask.model.BuildStatus.SUPERSEDED);
        Build neighbour = new Build("neighbour", "", "world");
        when(repository.findByLocationIntersection(eq("world"), any())).thenReturn(java.util.List.of(revised, superseded, neighbour));
        service.setBuildRepository(repository);
        var result = service.builds("world", new AreaBounds(0, 0, 0, 1, 1, 1), revised.getId());
        assertThat(result.total()).isEqualTo(1);
        assertThat(result.entries().getFirst().get("name")).isEqualTo("neighbour");
    }

    @Test void ownReservationIsLeftOutOfOverlaps() {
        var locks = new AreaLockService();
        var own = (String) locks.acquire("world", new AreaBounds(0, 0, 0, 4, 9, 9), "mine").get("lock_id");
        locks.acquire("world", new AreaBounds(5, 0, 0, 12, 9, 12), "neighbour");
        var bounds = new AreaBounds(2, 0, 2, 6, 5, 6);
        assertThat(SurveyOccupancy.reservations(locks, "world", bounds).total()).isEqualTo(2);
        var others = SurveyOccupancy.reservations(locks, "world", bounds, own);
        assertThat(others.total()).isEqualTo(1);
        assertThat(others.entries().getFirst().get("label")).isEqualTo("neighbour");
        assertThat(SurveyOccupancy.ownReservation(locks, "world", bounds, own).get("covers_footprint")).isEqualTo(false);
    }

    @Test void terrainSmoothingAndBlockEditsAreReportedApart() throws Exception {
        var service = new SurveyOccupancy();
        var builds = mock(BuildRepository.class);
        var tasks = mock(ca.waltermiller.mcpapi.buildtask.repository.TaskRepository.class);
        Build house = new Build("NBT: slk_1.nbt", "", "world");
        Build graded = new Build("Terrain: pad", "", "world");
        Build mixed = new Build("manual", "", "world");
        Build fix = new Build("Block edit: torch (1 block)", "", "world");
        when(builds.findByLocationIntersection(eq("world"), any())).thenReturn(java.util.List.of(house, graded, mixed, fix));
        java.util.function.BiFunction<Build, TaskType, BuildTask> task = (b, type) -> {
            var t = new BuildTask();
            t.setBuildId(b.getId());
            t.setTaskType(type);
            return t;
        };
        when(tasks.findByLocationIntersection(eq("world"), any())).thenReturn(java.util.List.of(
            task.apply(house, TaskType.NBT_STRUCTURE), task.apply(graded, TaskType.TERRAIN_SMOOTH),
            task.apply(mixed, TaskType.TERRAIN_SMOOTH), task.apply(mixed, TaskType.BLOCK_FILL),
            task.apply(fix, TaskType.BLOCK_EDIT)));
        service.setBuildRepository(builds);
        var bounds = new AreaBounds(0, 0, 0, 9, 9, 9);
        assertThat(service.builds("world", bounds).total()).isEqualTo(4);
        service.setTaskRepository(tasks);
        var result = service.builds("world", bounds);
        assertThat(result.total()).isEqualTo(2);
        assertThat(result.entries()).extracting(e -> e.get("name")).containsExactlyInAnyOrder("NBT: slk_1.nbt", "manual");
        assertThat(result.terrain().total()).isEqualTo(1);
        assertThat(result.edits().entries()).extracting(e -> e.get("name")).containsExactly("Block edit: torch (1 block)");
        assertThat(result.terrain().entries().getFirst().get("name")).isEqualTo("Terrain: pad");
        when(tasks.findByLocationIntersection(any(), any())).thenThrow(new SQLException("offline"));
        assertThat(service.builds("world", bounds).total()).isEqualTo(4);
    }

    @Test void buildFootprintsAreTaskBoxesOfBuildsStillInTheWorld() throws Exception {
        var service = new SurveyOccupancy();
        var bounds = new AreaBounds(0, -64, 0, 99, 319, 99);
        assertThat(service.buildFootprints("world", bounds).status()).isEqualTo("unavailable");
        var builds = mock(BuildRepository.class);
        var tasks = mock(ca.waltermiller.mcpapi.buildtask.repository.TaskRepository.class);
        Build standing = new Build("standing", "", "world");
        Build undone = new Build("undone", "", "world");
        undone.setStatus(ca.waltermiller.mcpapi.buildtask.model.BuildStatus.REVERTED);
        when(builds.findByLocationIntersection(eq("world"), any())).thenReturn(java.util.List.of(standing, undone));
        var kept = new ca.waltermiller.mcpapi.buildtask.model.BuildTask();
        kept.setBuildId(standing.getId());
        kept.setCoordinates(new ca.waltermiller.mcpapi.buildtask.model.BoundingBox(1, 60, 2, 5, 70, 8));
        var dropped = new ca.waltermiller.mcpapi.buildtask.model.BuildTask();
        dropped.setBuildId(undone.getId());
        dropped.setCoordinates(new ca.waltermiller.mcpapi.buildtask.model.BoundingBox(20, 60, 20, 30, 70, 30));
        when(tasks.findByLocationIntersection(eq("world"), any())).thenReturn(java.util.List.of(kept, dropped));
        service.setBuildRepository(builds);
        service.setTaskRepository(tasks);
        var footprints = service.buildFootprints("world", bounds);
        assertThat(footprints.status()).isEqualTo("available");
        assertThat(footprints.builds()).isEqualTo(1);
        assertThat(footprints.boxes()).containsExactly(new PlotFinder.Obstacle(1, 2, 5, 8));
        when(tasks.findByLocationIntersection(any(), any())).thenThrow(new SQLException("offline"));
        assertThat(service.buildFootprints("world", bounds).status()).isEqualTo("unavailable");
        org.mockito.Mockito.doThrow(new IllegalArgumentException("No enum constant TaskType.RAIL_TUNNEL_SEGMENT"))
            .when(tasks).findByLocationIntersection(any(), any());
        assertThat(service.buildFootprints("world", bounds).status()).isEqualTo("unavailable");
    }
}
