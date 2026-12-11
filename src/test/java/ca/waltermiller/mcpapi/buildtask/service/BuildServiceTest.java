package ca.waltermiller.mcpapi.buildtask.service;

import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildStatus;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskStatus;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.repository.BuildRepository;
import ca.waltermiller.mcpapi.buildtask.repository.TaskRepository;
import ca.waltermiller.mcpapi.endpoints.TaskExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class BuildServiceTest {

    @Mock
    private BuildRepository buildRepository;
    @Mock
    private TaskRepository taskRepository;
    @Mock
    private TaskExecutor taskExecutor;

    private BuildService buildService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        buildService = new BuildService(buildRepository, taskRepository, taskExecutor);
        objectMapper = new ObjectMapper();
        org.mockito.Mockito.lenient().when(taskExecutor.executeTaskAsync(any(BuildTask.class), org.mockito.ArgumentMatchers.nullable(String.class)))
            .thenAnswer(call -> java.util.concurrent.CompletableFuture.completedFuture(call.getArgument(1) == null
                ? taskExecutor.executeTask(call.getArgument(0)) : taskExecutor.executeTask(call.getArgument(0), (String) call.getArgument(1))));
    }

    @AfterEach
    void tearDown() {
        buildService.shutdown();
    }

    @Test
    void addTaskRejectsCompletedBuild() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("done", "desc");
        build.setId(buildId);
        build.setStatus(BuildStatus.COMPLETED);
        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () ->
            buildService.addTask(buildId, new BuildService.AddTaskRequest(TaskType.BLOCK_FILL, validFillData(), "desc")));

        assertThat(exception.getMessage()).contains("Cannot add tasks to completed build");
    }

    @Test
    void updateTaskMergesPartialTaskDataAndDescription() throws Exception {
        UUID buildId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);

        ObjectNode existing = validFillData();
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, existing, "old");
        task.setId(taskId);

        ObjectNode partial = objectMapper.createObjectNode();
        partial.put("block_type", "minecraft:dirt");
        partial.put("notify_neighbors", true);

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(taskRepository.findById(taskId)).thenReturn(Optional.of(task));
        when(taskRepository.update(any(BuildTask.class))).thenAnswer(invocation -> invocation.getArgument(0));

        BuildTask updated = buildService.updateTask(buildId, taskId, partial, "new description");

        assertThat(updated.getDescription()).isEqualTo("new description");
        assertThat(updated.getTaskData().get("block_type").asText()).isEqualTo("minecraft:dirt");
        assertThat(updated.getTaskData().get("x1").asInt()).isEqualTo(existing.get("x1").asInt());
        assertThat(updated.getTaskData().get("notify_neighbors").asBoolean()).isTrue();
    }

    @Test
    void deleteTaskReordersRemainingTasks() throws Exception {
        UUID buildId = UUID.randomUUID();
        UUID deleteId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);

        BuildTask toDelete = new BuildTask(buildId, 1, TaskType.BLOCK_FILL, validFillData(), "delete");
        toDelete.setId(deleteId);
        BuildTask remainingA = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "a");
        BuildTask remainingB = new BuildTask(buildId, 2, TaskType.BLOCK_FILL, validFillData(), "b");

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(taskRepository.findById(deleteId)).thenReturn(Optional.of(toDelete));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(remainingA, remainingB));

        buildService.deleteTask(buildId, deleteId);

        ArgumentCaptor<List<BuildTask>> queueCaptor = ArgumentCaptor.forClass(List.class);
        verify(taskRepository).updateTaskQueue(eq(buildId), queueCaptor.capture());
        List<BuildTask> reordered = queueCaptor.getValue();
        assertThat(reordered).hasSize(2);
        assertThat(reordered.get(0).getTaskOrder()).isEqualTo(0);
        assertThat(reordered.get(1).getTaskOrder()).isEqualTo(1);
    }

    @Test
    void executeBuildMarksCompletedWhenAllTasksSucceed() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(buildRepository.update(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(task));
        doAnswer(invocation -> {
            task.markCompleted();
            return new TaskExecutor.TaskExecutionResult(true, null, "ok");
        }).when(taskExecutor).executeTask(task);

        BuildService.BuildExecutionResult result = buildService.executeBuild(buildId).get(5, TimeUnit.SECONDS);

        assertThat(result.success).isTrue();
        assertThat(result.tasksExecuted).isEqualTo(1);
        assertThat(result.tasksFailed).isZero();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(build.getStatus()).isEqualTo(BuildStatus.COMPLETED);
        verify(taskRepository, org.mockito.Mockito.times(2)).update(task);
    }

    @Test
    void executeBuildMarksFailedWhenTaskFails() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(buildRepository.update(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(task));
        when(taskExecutor.executeTask(task)).thenReturn(new TaskExecutor.TaskExecutionResult(false, "boom", null));

        BuildService.BuildExecutionResult result = buildService.executeBuild(buildId).get(5, TimeUnit.SECONDS);

        assertThat(result.success).isFalse();
        assertThat(result.tasksExecuted).isZero();
        assertThat(result.tasksFailed).isEqualTo(1);
        assertThat(build.getStatus()).isEqualTo(BuildStatus.FAILED);
    }

    @Test
    void replayBuildResetsTasksBeforeExecutingAgain() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);
        build.setStatus(BuildStatus.FAILED);
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");
        task.markFailed("old");

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build), Optional.of(build));
        when(buildRepository.update(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(task), List.of(task));
        doAnswer(invocation -> {
            task.markCompleted();
            return new TaskExecutor.TaskExecutionResult(true, null, "ok");
        }).when(taskExecutor).executeTask(task);

        BuildService.BuildExecutionResult result = buildService.replayBuild(buildId).get(5, TimeUnit.SECONDS);

        assertThat(result.success).isTrue();
        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        verify(taskRepository, atLeastOnce()).update(task);
    }

    @Test
    void nbtReplayAndExecutionCannotChangeRevertedStatus() throws Exception {
        UUID id = UUID.randomUUID();
        Build build = new Build("placement", "");
        build.setId(id);
        build.setStatus(BuildStatus.REVERTED);
        BuildTask task = new BuildTask(id, 0, TaskType.NBT_STRUCTURE, validFillData(), "nbt");
        task.markCompleted();
        when(buildRepository.findById(id)).thenReturn(Optional.of(build));
        when(taskRepository.findByBuildIdOrdered(id)).thenReturn(List.of(task));
        assertThrows(IllegalStateException.class, () -> buildService.validateTaskExecution(id, true));
        assertThrows(IllegalStateException.class, () -> buildService.validateTaskExecution(id, false));
        assertThrows(IllegalStateException.class, () -> buildService.replayBuild(id));
        assertThrows(IllegalStateException.class, () -> buildService.executeBuild(id));
        assertThat(build.getStatus()).isEqualTo(BuildStatus.REVERTED);
        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        verify(buildRepository, never()).update(any());
        verify(taskRepository, never()).update(any());
    }

    @Test
    void revertedPlacementHistoryCannotBeEditedBeforeRedo() throws Exception {
        UUID id = UUID.randomUUID();
        Build build = new Build("placement", "");
        build.setStatus(BuildStatus.REVERTED);
        when(buildRepository.findById(id)).thenReturn(Optional.of(build));
        var request = new BuildService.AddTaskRequest(TaskType.BLOCK_FILL, validFillData(), "");
        assertThrows(IllegalStateException.class, () -> buildService.addTask(id, request));
        assertThrows(IllegalStateException.class, () -> buildService.insertTaskAt(id, request, 0));
        assertThrows(IllegalStateException.class, () -> buildService.updateTaskQueue(id, List.of()));
        assertThrows(IllegalStateException.class, () -> buildService.updateTask(id, UUID.randomUUID(), validFillData(), ""));
        assertThrows(IllegalStateException.class, () -> buildService.deleteTask(id, UUID.randomUUID()));
        assertThrows(IllegalStateException.class, () -> buildService.translateBuild(id, 1, 0, 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"owner-token"})
    void lockFailureStopsQueueAndPreservesCompletedTasks(String token) throws Exception {
        UUID id = UUID.randomUUID();
        Build build = new Build("reserved house", "desc");
        build.setId(id);
        BuildTask done = new BuildTask(id, 0, TaskType.BLOCK_FILL, validFillData(), "done");
        done.markCompleted();
        BuildTask blocked = new BuildTask(id, 1, TaskType.BLOCK_FILL, validFillData(), "blocked");
        BuildTask pending = new BuildTask(id, 2, TaskType.BLOCK_FILL, validFillData(), "pending");
        when(buildRepository.findById(id)).thenReturn(Optional.of(build));
        when(taskRepository.findByBuildIdOrdered(id)).thenReturn(List.of(done, blocked, pending));
        var conflict = java.util.Map.<String, Object>of("code", "invalid_area_lock", "error", "expired");
        org.mockito.stubbing.Answer<TaskExecutor.TaskExecutionResult> failure = invocation -> {
            blocked.markFailed("expired");
            return new TaskExecutor.TaskExecutionResult(false, "expired", null, conflict);
        };
        if (token == null) when(taskExecutor.executeTask(blocked)).thenAnswer(failure);
        else when(taskExecutor.executeTask(blocked, token)).thenAnswer(failure);

        var result = buildService.executeBuild(id, token).get(5, TimeUnit.SECONDS);

        assertThat(result.success).isFalse();
        assertThat(result.tasksExecuted).isEqualTo(1);
        assertThat(result.tasksFailed).isEqualTo(1);
        assertThat(done.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(blocked.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(pending.getStatus()).isEqualTo(TaskStatus.QUEUED);
        assertThat(build.getStatus()).isEqualTo(BuildStatus.FAILED);
        verify(taskRepository, org.mockito.Mockito.times(2)).update(blocked);
        if (token == null) verify(taskExecutor).executeTask(blocked);
        else verify(taskExecutor).executeTask(blocked, token);
        verify(taskExecutor).executeTaskAsync(blocked, token);
        verify(taskExecutor, never()).executeTaskAsync(done, token);
        verify(taskExecutor, never()).executeTaskAsync(pending, token);
    }

    @Test
    void translateBuildShiftsTaskCoordinates() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(task));

        List<BuildTask> translated = buildService.translateBuild(buildId, 5, -1, 10);

        assertThat(translated).hasSize(1);
        com.fasterxml.jackson.databind.JsonNode data = translated.get(0).getTaskData();
        assertThat(data.get("x1").asInt()).isEqualTo(5);
        assertThat(data.get("y1").asInt()).isEqualTo(63);
        assertThat(data.get("z1").asInt()).isEqualTo(10);
        assertThat(data.get("x2").asInt()).isEqualTo(7);
        assertThat(data.get("y2").asInt()).isEqualTo(63);
        assertThat(data.get("z2").asInt()).isEqualTo(12);
        assertThat(translated.get(0).getCoordinates().getMinX()).isEqualTo(5);
        verify(taskRepository).updateTaskQueue(buildId, translated);
    }

    @Test
    void translateBuildRejectsCompletedBuild() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("done", "desc");
        build.setId(buildId);
        build.setStatus(BuildStatus.COMPLETED);
        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () ->
            buildService.translateBuild(buildId, 1, 0, 0));

        assertThat(exception.getMessage()).contains("Cannot translate completed build");
    }

    @Test
    void translateBuildRejectsAlreadyExecutedTask() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("build", "desc");
        build.setId(buildId);
        BuildTask task = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");
        task.markCompleted();

        when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));
        when(taskRepository.findByBuildIdOrdered(buildId)).thenReturn(List.of(task));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () ->
            buildService.translateBuild(buildId, 1, 0, 0));

        assertThat(exception.getMessage()).contains("already executed");
    }

    @Test
    void cloneBuildCreatesNewBuildWithCopiedTasks() throws Exception {
        UUID sourceId = UUID.randomUUID();
        Build source = new Build("build", "desc", "minecraft:overworld");
        source.setId(sourceId);
        source.setStatus(BuildStatus.COMPLETED);
        BuildTask task = new BuildTask(sourceId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");
        task.markCompleted();

        when(buildRepository.findById(sourceId)).thenReturn(Optional.of(source));
        when(taskRepository.findByBuildIdOrdered(sourceId)).thenReturn(List.of(task));
        when(buildRepository.create(any(Build.class))).thenAnswer(invocation -> {
            Build b = invocation.getArgument(0);
            b.setId(UUID.randomUUID());
            return b;
        });
        when(taskRepository.addToQueue(any(UUID.class), any(BuildTask.class)))
            .thenAnswer(invocation -> invocation.getArgument(1));

        Build newBuild = buildService.cloneBuild(sourceId);

        assertThat(newBuild.getId()).isNotEqualTo(sourceId);
        assertThat(newBuild.getName()).isEqualTo("build");
        assertThat(source.getStatus()).isEqualTo(BuildStatus.COMPLETED); // source unchanged
        verify(buildRepository).create(any(Build.class));
        verify(taskRepository).addToQueue(eq(newBuild.getId()), any(BuildTask.class));
    }

    @Test
    void cloneBuildSkipsNbtStructureTasks() throws Exception {
        UUID sourceId = UUID.randomUUID();
        Build source = new Build("build", "desc", "minecraft:overworld");
        source.setId(sourceId);
        source.setStatus(BuildStatus.COMPLETED);
        BuildTask fillTask = new BuildTask(sourceId, 0, TaskType.BLOCK_FILL, validFillData(), "fill");
        fillTask.markCompleted();
        BuildTask nbtTask = new BuildTask(sourceId, 1, TaskType.NBT_STRUCTURE, validFillData(), "nbt");
        nbtTask.markCompleted();

        when(buildRepository.findById(sourceId)).thenReturn(Optional.of(source));
        when(taskRepository.findByBuildIdOrdered(sourceId)).thenReturn(List.of(fillTask, nbtTask));
        when(buildRepository.create(any(Build.class))).thenAnswer(invocation -> {
            Build b = invocation.getArgument(0);
            b.setId(UUID.randomUUID());
            return b;
        });
        when(taskRepository.addToQueue(any(UUID.class), any(BuildTask.class)))
            .thenAnswer(invocation -> invocation.getArgument(1));

        buildService.cloneBuild(sourceId);

        // addToQueue called once for BLOCK_FILL, not for NBT_STRUCTURE
        verify(taskRepository, org.mockito.Mockito.times(1)).addToQueue(any(UUID.class), any(BuildTask.class));
    }

    @Test
    void cloneBuildRejectsInProgressBuild() throws Exception {
        UUID sourceId = UUID.randomUUID();
        Build source = new Build("build", "desc");
        source.setId(sourceId);
        source.setStatus(BuildStatus.IN_PROGRESS);
        when(buildRepository.findById(sourceId)).thenReturn(Optional.of(source));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () ->
            buildService.cloneBuild(sourceId));

        assertThat(exception.getMessage()).contains("currently executing");
    }

    private ObjectNode validFillData() {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("x1", 0);
        node.put("y1", 64);
        node.put("z1", 0);
        node.put("x2", 2);
        node.put("y2", 64);
        node.put("z2", 2);
        node.put("block_type", "minecraft:stone");
        return node;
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
        BuildService service = new BuildService(buildRepository, taskRepository, sources, taskExecutor);
        try {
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
        } finally {
            service.shutdown();
        }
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
