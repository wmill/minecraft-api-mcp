package ca.waltermiller.mcpapi.snapshot;

import com.mojang.datafixers.DataFixer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * Structure NBT from outside this server version. {@link StructureTemplate#load} does not data-fix, so
 * uploads and stored snapshots must be upgraded first. Palette entries were {@code Name}/{@code Properties}
 * before 26.x and are {@code id}/{@code properties} now, so an old structure loaded as is becomes all air;
 * the upgrade also renames blocks ({@code chain} is now {@code iron_chain}).
 */
public final class StructureNbt {
    /** Assumed by vanilla for structures without a DataVersion. */
    private static final int UNVERSIONED = 500;

    private StructureNbt() {}

    /** Upgrades to the running version and restamps it, so upgrading twice is harmless. */
    public static CompoundTag upgrade(DataFixer fixer, CompoundTag nbt) {
        return NbtUtils.addCurrentDataVersion(
            DataFixTypes.STRUCTURE.updateToCurrentVersion(fixer, nbt, NbtUtils.getDataVersion(nbt, UNVERSIONED)));
    }

    /** Loads NBT that {@link #upgrade} or a capture on this server produced. */
    public static StructureTemplate load(CompoundTag current) {
        return StructureTemplate.load(BuiltInRegistries.BLOCK, current);
    }
}
