package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import net.minecraft.nbt.CompoundTag;

/** What a direct write changed: snapshots of only the changed cells, relative to the minimum corner of {@code bounds}. */
record BlockEdit(String world, AreaBounds bounds, int blocks, String mainBlock, CompoundTag before, CompoundTag after) {}
