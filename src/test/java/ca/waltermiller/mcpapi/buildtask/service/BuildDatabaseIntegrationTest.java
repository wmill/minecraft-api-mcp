package ca.waltermiller.mcpapi.buildtask.service;

import ca.waltermiller.mcpapi.buildtask.Json;
import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildStatus;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskStatus;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.repository.BuildTransaction;
import ca.waltermiller.mcpapi.buildtask.repository.InterruptedExecutions;
import ca.waltermiller.mcpapi.buildtask.repository.PostgreSQLBuildRepository;
import ca.waltermiller.mcpapi.buildtask.repository.PostgreSQLTaskRepository;
import ca.waltermiller.mcpapi.database.DatabaseManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "DB_TEST", matches = "true")
class BuildDatabaseIntegrationTest {
    private PostgreSQLBuildRepository builds;
    private PostgreSQLTaskRepository tasks;
    private Build build;

    @BeforeEach
    void start() throws Exception {
        assertThat(System.getenv("DB_NAME")).as("Use an isolated test database").contains("test");
        var manager = DatabaseManager.getInstance();
        manager.initialize();
        builds = new PostgreSQLBuildRepository(manager.getDatabaseConfig());
        tasks = new PostgreSQLTaskRepository(manager.getDatabaseConfig());
        build = builds.create(new Build("database test", "isolated test", "minecraft:overworld"));
    }

    @AfterEach
    void stop() throws Exception {
        if (build != null) builds.deleteById(build.getId());
    }

    /** A row as the removed task queue wrote it. */
    private BuildTask queuedFill(int order, TaskStatus status) throws SQLException {
        BuildTask task = new BuildTask(build.getId(), order, TaskType.BLOCK_FILL, Json.MAPPER.createObjectNode()
            .put("x1", 1).put("y1", 64).put("z1", 2).put("x2", 2).put("y2", 64).put("z2", 3)
            .put("block_type", "minecraft:stone"), "fill " + order);
        task.setStatus(status);
        return tasks.create(task);
    }

    @Test
    void oldQueueTasksStayReadable() throws Exception {
        BuildTask stored = queuedFill(0, TaskStatus.COMPLETED);
        BuildTask read = tasks.findByBuildIdOrdered(build.getId()).getFirst();
        assertThat(read.getId()).isEqualTo(stored.getId());
        assertThat(read.getTaskType()).isEqualTo(TaskType.BLOCK_FILL);
        assertThat(read.getTaskData()).isEqualTo(stored.getTaskData());
        assertThat(read.getCoordinates()).isEqualTo(stored.getCoordinates());
        assertThat(tasks.findByLocationIntersection("minecraft:overworld", stored.getCoordinates()))
            .extracting(BuildTask::getId).contains(stored.getId());
    }

    @Test
    void failedTransactionRollsBackBothRepositories() throws Exception {
        var config = DatabaseManager.getInstance().getDatabaseConfig();
        assertThatThrownBy(() -> BuildTransaction.run(config, build.getId(), (buildRepo, taskRepo) -> {
            build.setStatus(BuildStatus.COMPLETED);
            buildRepo.update(build);
            taskRepo.create(new BuildTask(build.getId(), 0, TaskType.BLOCK_FILL, Json.MAPPER.createObjectNode(), ""));
            throw new SQLException("forced rollback");
        })).isInstanceOf(SQLException.class);
        assertThat(builds.findById(build.getId()).orElseThrow().getStatus()).isEqualTo(BuildStatus.CREATED);
        assertThat(tasks.findByBuildIdOrdered(build.getId())).isEmpty();
    }

    @Test
    void startupSweepFailsInterruptedExecution() throws Exception {
        queuedFill(0, TaskStatus.COMPLETED);
        queuedFill(1, TaskStatus.EXECUTING);
        build.setStatus(BuildStatus.IN_PROGRESS);
        builds.update(build);

        var recovered = InterruptedExecutions.fail(DatabaseManager.getInstance().getDatabaseConfig());

        assertThat(recovered.builds()).isGreaterThanOrEqualTo(1);
        assertThat(recovered.tasks()).isGreaterThanOrEqualTo(1);
        assertThat(builds.findById(build.getId()).orElseThrow().getStatus()).isEqualTo(BuildStatus.FAILED);
        var rows = tasks.findByBuildIdOrdered(build.getId());
        assertThat(rows).extracting(BuildTask::getStatus).containsExactly(TaskStatus.COMPLETED, TaskStatus.FAILED);
        assertThat(rows.get(1).getErrorMessage()).isEqualTo(InterruptedExecutions.TASK_ERROR);
    }
}
