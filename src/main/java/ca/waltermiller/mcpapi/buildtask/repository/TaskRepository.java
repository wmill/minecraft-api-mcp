package ca.waltermiller.mcpapi.buildtask.repository;

import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.BoundingBox;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * Repository interface for BuildTask entity CRUD and queue operations.
 * Requirements: 2.1, 2.3, 2.5, 4.3
 */
public interface TaskRepository {
    
    /**
     * Create a new task in the database.
     * Requirements: 2.1
     */
    BuildTask create(BuildTask task) throws SQLException;
    
    /**
     * Find all tasks for a specific build, ordered by task_order.
     * Requirements: 2.3
     */
    List<BuildTask> findByBuildIdOrdered(UUID buildId) throws SQLException;

    /**
     * Find tasks that intersect with the given bounding box.
     * Requirements: 4.3
     */
    List<BuildTask> findByLocationIntersection(String world, BoundingBox boundingBox) throws SQLException;
}