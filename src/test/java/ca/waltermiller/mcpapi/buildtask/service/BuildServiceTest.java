package ca.waltermiller.mcpapi.buildtask.service;

import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildStatus;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.repository.BuildRepository;
import ca.waltermiller.mcpapi.buildtask.repository.TaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class BuildServiceTest {

    @Mock
    private BuildRepository buildRepository;
    @Mock
    private TaskRepository taskRepository;
    private BuildService buildService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        buildService = new BuildService(buildRepository, taskRepository);
        objectMapper = new ObjectMapper();
    }

    private BuildTask nbtTask(UUID buildId) {
        ObjectNode data = objectMapper.createObjectNode().put("x", 1).put("y", 64).put("z", 2)
            .put("size_x", 3).put("size_y", 4).put("size_z", 5).put("rotation", "CLOCKWISE_180");
        return new BuildTask(buildId, 0, TaskType.NBT_STRUCTURE, data, "NBT structure placement");
    }

    @Test
    void getNbtPlacementReadsRecordedPlacement() throws Exception {
        Build build = new Build("NBT: hut.nbt", "", "minecraft:overworld");
        when(buildRepository.findById(build.getId())).thenReturn(Optional.of(build));
        when(taskRepository.findByBuildIdOrdered(build.getId())).thenReturn(List.of(nbtTask(build.getId())));

        var placement = buildService.getNbtPlacement(build.getId()).orElseThrow();

        assertThat(placement.build()).isSameAs(build);
        assertThat(List.of(placement.x(), placement.y(), placement.z(), placement.sizeX(), placement.sizeY(), placement.sizeZ()))
            .containsExactly(1, 64, 2, 3, 4, 5);
        assertThat(placement.rotation()).isEqualTo("CLOCKWISE_180");
    }

    @Test
    void getNbtPlacementRejectsTaskBuildsAndRevertedBuilds() throws Exception {
        Build taskBuild = new Build("house", "", "minecraft:overworld");
        when(buildRepository.findById(taskBuild.getId())).thenReturn(Optional.of(taskBuild));
        when(taskRepository.findByBuildIdOrdered(taskBuild.getId())).thenReturn(List.of(
            new BuildTask(taskBuild.getId(), 0, TaskType.BLOCK_FILL, objectMapper.createObjectNode(), "fill")));
        assertThrows(IllegalArgumentException.class, () -> buildService.getNbtPlacement(taskBuild.getId()));

        Build reverted = new Build("NBT: hut.nbt", "", "minecraft:overworld");
        reverted.setStatus(BuildStatus.REVERTED);
        when(buildRepository.findById(reverted.getId())).thenReturn(Optional.of(reverted));
        assertThrows(IllegalStateException.class, () -> buildService.getNbtPlacement(reverted.getId()));

        UUID missing = UUID.randomUUID();
        when(buildRepository.findById(missing)).thenReturn(Optional.empty());
        assertThat(buildService.getNbtPlacement(missing)).isEmpty();
    }

    private Build completedParent() {
        Build parent = new Build("NBT: hut.nbt", "", "minecraft:overworld");
        parent.setStatus(BuildStatus.COMPLETED);
        return parent;
    }

    @Test
    void recordingARevisionStoresProvenanceAndSupersedesTheParent() throws Exception {
        var sources = org.mockito.Mockito.mock(ca.waltermiller.mcpapi.buildtask.repository.BuildSourceRepository.class);
        BuildService service = new BuildService(buildRepository, taskRepository, sources);
        Build parent = completedParent();
        when(buildRepository.findById(parent.getId())).thenReturn(Optional.of(parent));
        when(buildRepository.create(any(Build.class))).thenAnswer(call -> call.getArgument(0));
        var provenance = ca.waltermiller.mcpapi.buildtask.model.BuildSource.fromJson(
            objectMapper.readTree("{\"kind\": \"starlark\", \"source\": \"def build(): pass\"}"));
        var box = new ca.waltermiller.mcpapi.buildtask.model.BoundingBox(0, 60, 0, 9, 70, 9);

        Build child = service.recordNbtPlacement(new BuildService.PlacementRecord("slk_a.nbt", "minecraft:overworld",
            1, 64, 2, 3, 4, 5, "NONE", provenance, parent.getId(), box));

        assertThat(child.getParentBuildId()).isEqualTo(parent.getId());
        // The parent's automatic name is not inherited; this provenance names nothing either.
        assertThat(child.getName()).isEqualTo("NBT: slk_a.nbt");
        assertThat(child.getStatus()).isEqualTo(BuildStatus.COMPLETED);
        assertThat(parent.getStatus()).isEqualTo(BuildStatus.SUPERSEDED);
        verify(buildRepository).update(parent);
        ArgumentCaptor<ca.waltermiller.mcpapi.buildtask.model.BuildSource> stored =
            ArgumentCaptor.forClass(ca.waltermiller.mcpapi.buildtask.model.BuildSource.class);
        verify(sources).create(stored.capture());
        assertThat(stored.getValue().buildId()).isEqualTo(child.getId());
        ArgumentCaptor<BuildTask> task = ArgumentCaptor.forClass(BuildTask.class);
        verify(taskRepository).create(task.capture());
        assertThat(task.getValue().getTaskData().get("restore_bounds").get("max_y").asInt()).isEqualTo(70);
        assertThat(task.getValue().getCoordinates().getMinY()).isEqualTo(60);
    }

    @Test
    void revisionOfANonCompletedParentIsRejected() throws Exception {
        Build parent = completedParent();
        parent.setStatus(BuildStatus.REVERTED);
        when(buildRepository.findById(parent.getId())).thenReturn(Optional.of(parent));
        assertThrows(IllegalStateException.class, () -> buildService.recordNbtPlacement(new BuildService.PlacementRecord(
            "a.nbt", "minecraft:overworld", 0, 64, 0, 1, 1, 1, "NONE", null, parent.getId(), null)));
        verify(buildRepository, never()).create(any());
    }

    @Test
    void supersededBuildsPointAtTheirActiveRevision() throws Exception {
        Build parent = completedParent();
        parent.setStatus(BuildStatus.SUPERSEDED);
        Build undone = new Build("NBT: v2", "", "minecraft:overworld");
        undone.setStatus(BuildStatus.REVERTED);
        Build active = new Build("NBT: v3", "", "minecraft:overworld");
        active.setStatus(BuildStatus.COMPLETED);
        when(buildRepository.findById(parent.getId())).thenReturn(Optional.of(parent));
        when(buildRepository.findChildren(parent.getId())).thenReturn(List.of(undone, active));

        IllegalStateException undo = assertThrows(IllegalStateException.class, () -> buildService.getNbtPlacement(parent.getId()));
        assertThat(undo.getMessage()).contains(active.getId().toString()).doesNotContain(undone.getId().toString());
        assertThrows(IllegalStateException.class, () -> buildService.getNbtPlacement(parent.getId(), true));
    }

    @Test
    void undoingARevisionRestoresTheParentAndRedoSupersedesItAgain() throws Exception {
        Build parent = completedParent();
        parent.setStatus(BuildStatus.SUPERSEDED);
        Build child = new Build("NBT: v2", "", "minecraft:overworld");
        child.setParentBuildId(parent.getId());
        child.setStatus(BuildStatus.COMPLETED);
        when(buildRepository.findById(parent.getId())).thenReturn(Optional.of(parent));
        when(buildRepository.findChildren(parent.getId())).thenReturn(List.of(child));

        buildService.markReverted(child);
        assertThat(child.getStatus()).isEqualTo(BuildStatus.REVERTED);
        assertThat(parent.getStatus()).isEqualTo(BuildStatus.COMPLETED);

        buildService.markRestored(child);
        assertThat(child.getStatus()).isEqualTo(BuildStatus.COMPLETED);
        assertThat(parent.getStatus()).isEqualTo(BuildStatus.SUPERSEDED);
    }

    @Test
    void undoingOneRevisionKeepsTheParentSupersededWhileAnotherIsActive() throws Exception {
        Build parent = completedParent();
        parent.setStatus(BuildStatus.SUPERSEDED);
        Build child = new Build("NBT: v2", "", "minecraft:overworld");
        child.setParentBuildId(parent.getId());
        Build other = new Build("NBT: v3", "", "minecraft:overworld");
        other.setParentBuildId(parent.getId());
        other.setStatus(BuildStatus.COMPLETED);
        when(buildRepository.findById(parent.getId())).thenReturn(Optional.of(parent));
        when(buildRepository.findChildren(parent.getId())).thenReturn(List.of(child, other));

        buildService.markReverted(child);
        assertThat(parent.getStatus()).isEqualTo(BuildStatus.SUPERSEDED);
    }

    @Test
    void blockEditsAreUndoableButNotRevisable() throws Exception {
        when(buildRepository.create(any())).thenAnswer(i -> i.getArgument(0));
        Build edit = buildService.recordBlockEdit("minecraft:overworld", 1, 64, 2, 3, 1, 4, 2, "minecraft:oak_door", "place_door_line");
        assertThat(edit.getName()).isEqualTo("Block edit: oak_door (2 blocks)");
        assertThat(edit.getDescription()).isEqualTo("Auto-recorded place_door_line edit");
        assertThat(edit.getStatus()).isEqualTo(BuildStatus.COMPLETED);
        ArgumentCaptor<BuildTask> task = ArgumentCaptor.forClass(BuildTask.class);
        verify(taskRepository).create(task.capture());
        assertThat(task.getValue().getCoordinates().getMaxZ()).isEqualTo(5);

        when(buildRepository.findById(edit.getId())).thenReturn(Optional.of(edit));
        when(taskRepository.findByBuildIdOrdered(edit.getId())).thenReturn(List.of(task.getValue()));
        assertThat(buildService.getNbtPlacement(edit.getId()).orElseThrow().type()).isEqualTo(TaskType.BLOCK_EDIT);
        assertThrows(IllegalArgumentException.class, () -> buildService.getRevisablePlacement(edit.getId()));
    }

    @Test
    void onlyCompletedNbtPlacementsAreRevisable() throws Exception {
        Build terrain = completedParent();
        when(buildRepository.findById(terrain.getId())).thenReturn(Optional.of(terrain));
        when(taskRepository.findByBuildIdOrdered(terrain.getId())).thenReturn(List.of(new BuildTask(terrain.getId(), 0,
            TaskType.TERRAIN_SMOOTH, nbtTask(terrain.getId()).getTaskData(), "Terrain smoothing")));
        assertThrows(IllegalArgumentException.class, () -> buildService.getRevisablePlacement(terrain.getId()));

        Build placed = completedParent();
        when(buildRepository.findById(placed.getId())).thenReturn(Optional.of(placed));
        when(taskRepository.findByBuildIdOrdered(placed.getId())).thenReturn(List.of(nbtTask(placed.getId())));
        assertThat(buildService.getRevisablePlacement(placed.getId())).isPresent();
        // Placement records are readable whatever the status, for inspection.
        placed.setStatus(BuildStatus.REVERTED);
        assertThat(buildService.getPlacementRecord(placed.getId())).isPresent();
    }

    @Test
    void laterOverlappingBuildsExcludeSupersededBuilds() throws Exception {
        Build target = new Build("NBT: a", "", "minecraft:overworld");
        target.setCreatedAt(java.time.Instant.parse("2026-10-01T00:00:00Z"));
        Build superseded = new Build("later superseded", "", "minecraft:overworld");
        superseded.setCreatedAt(java.time.Instant.parse("2026-10-02T00:00:00Z"));
        superseded.setStatus(BuildStatus.SUPERSEDED);
        var box = new ca.waltermiller.mcpapi.buildtask.model.BoundingBox(0, 0, 0, 1, 1, 1);
        when(buildRepository.findByLocationIntersection("minecraft:overworld", box)).thenReturn(List.of(target, superseded));
        assertThat(buildService.findLaterOverlappingBuilds(target, box)).isEmpty();
    }

    @Test
    void laterOverlappingBuildsExcludeSelfEarlierAndReverted() throws Exception {
        Build target = new Build("NBT: a", "", "minecraft:overworld");
        target.setCreatedAt(java.time.Instant.parse("2026-10-01T00:00:00Z"));
        Build earlier = new Build("earlier", "", "minecraft:overworld");
        earlier.setCreatedAt(java.time.Instant.parse("2026-09-01T00:00:00Z"));
        Build later = new Build("later", "", "minecraft:overworld");
        later.setCreatedAt(java.time.Instant.parse("2026-10-02T00:00:00Z"));
        Build laterReverted = new Build("later reverted", "", "minecraft:overworld");
        laterReverted.setCreatedAt(java.time.Instant.parse("2026-10-03T00:00:00Z"));
        laterReverted.setStatus(BuildStatus.REVERTED);
        var box = new ca.waltermiller.mcpapi.buildtask.model.BoundingBox(0, 0, 0, 1, 1, 1);
        when(buildRepository.findByLocationIntersection("minecraft:overworld", box))
            .thenReturn(List.of(earlier, target, later, laterReverted));

        assertThat(buildService.findLaterOverlappingBuilds(target, box)).containsExactly(later);
    }
}
