package ca.waltermiller.mcpapi.buildtask.model;

/**
 * What a recorded build task wrote. Only NBT_STRUCTURE, TERRAIN_SMOOTH and BLOCK_EDIT are written now;
 * the others come from the removed task queue (git tag last-build-queue) and must stay so stored
 * builds remain readable.
 */
public enum TaskType {
    BLOCK_SET,
    BLOCK_FILL,
    PREFAB_DOOR,
    PREFAB_STAIRS,
    PREFAB_WINDOW,
    PREFAB_TORCH,
    PREFAB_SIGN,
    PREFAB_LADDER,
    NBT_STRUCTURE,  // Auto-recorded by NBTStructureEndpoint
    TERRAIN_SMOOTH, // Auto-recorded by TerrainSmoothEndpoint
    BLOCK_EDIT      // Auto-recorded by BlocksEndpoint (set_blocks); snapshots hold only the written cells
}
