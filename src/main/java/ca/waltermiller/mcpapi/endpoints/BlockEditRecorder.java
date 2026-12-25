package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;

/** Records small direct writes (block sets, prefabs) as undoable BLOCK_EDIT builds. */
final class BlockEditRecorder {
    private final SnapshotStore snapshots;
    private final org.slf4j.Logger logger;
    private volatile BuildService buildService;

    BlockEditRecorder(SnapshotStore snapshots, org.slf4j.Logger logger) {
        this.snapshots = snapshots;
        this.logger = logger;
    }

    void setBuildService(BuildService buildService) {
        this.buildService = buildService;
    }

    /**
     * Records the edit and saves its snapshots; call it off the server thread. The blocks stay whatever happens
     * here. {@code tool} is the MCP name of the tool that made the edit.
     */
    <T extends OperationResult> Recorded<T> record(Edited<T> edited, String tool) {
        T result = edited.result();
        BlockEdit edit = edited.edit();
        if (snapshots == null) return new Recorded<>(result, null, "snapshots_disabled");
        if (edit == null) return new Recorded<>(result, null, edited.reason() == null ? "nothing_changed" : edited.reason());
        BuildService builds = buildService;
        if (builds == null) return new Recorded<>(result, null, "build_not_recorded");
        AreaBounds b = edit.bounds();
        UUID id;
        try {
            id = builds.recordBlockEdit(edit.world(), b.min_x(), b.min_y(), b.min_z(), b.max_x() - b.min_x() + 1,
                b.max_y() - b.min_y() + 1, b.max_z() - b.min_z() + 1, edit.blocks(), edit.mainBlock(), tool).getId();
        } catch (Exception e) {
            logger.warn("Failed to record block edit in build system: {}", e.getMessage());
            return new Recorded<>(result, null, "build_not_recorded");
        }
        try {
            snapshots.save(id, edit.before());
        } catch (Exception e) {
            logger.warn("Failed to write undo snapshot for build {}: {}", id, e.getMessage());
            return new Recorded<>(result, id.toString(), "snapshot_write_failed");
        }
        try {
            // Lets undo of an earlier build check block by block what it would erase of this edit.
            snapshots.saveTemplate(id, edit.after());
        } catch (Exception e) {
            logger.warn("Failed to save written blocks for build {}: {}", id, e.getMessage());
        }
        return new Recorded<>(result, id.toString(), null);
    }

    /** A write and how it was recorded; {@code reason} (null when undoable) says why undo is unavailable. */
    record Recorded<T extends OperationResult>(T result, String buildId, String reason) implements OperationResult {
        public boolean success() { return result.success(); }
        public int failureStatus() { return result.failureStatus(); }

        /** A write that failed part-way still changed blocks, so its error says how to take them back. */
        public String error() {
            return buildId == null || reason != null ? result.error()
                : result.error() + "; undo_build " + buildId + " restores the blocks already written";
        }

        /** The response fields plus {@code build_id}, {@code undo_available} and {@code undo_unavailable_reason}. */
        Map<String, Object> body(Map<String, Object> fields) {
            Map<String, Object> body = new LinkedHashMap<>(fields);
            if (buildId != null) body.put("build_id", buildId);
            body.put("undo_available", reason == null);
            if (reason != null) body.put("undo_unavailable_reason", reason);
            return body;
        }
    }
}

/** What a direct write changed: snapshots of only the changed cells, relative to the minimum corner of {@code bounds}. */
record BlockEdit(String world, AreaBounds bounds, int blocks, String mainBlock, CompoundTag before, CompoundTag after) {}

/** A write's result and what it changed; {@code edit} is null when nothing changed or {@code reason} says it wasn't captured. */
record Edited<T extends OperationResult>(T result, BlockEdit edit, String reason) implements OperationResult {
    public boolean success() { return result.success(); }
    public String error() { return result.error(); }
    public int failureStatus() { return result.failureStatus(); }
}
