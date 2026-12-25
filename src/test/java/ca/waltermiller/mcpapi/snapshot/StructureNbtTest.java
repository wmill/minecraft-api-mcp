package ca.waltermiller.mcpapi.snapshot;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.util.datafix.DataFixers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StructureNbtTest {
    private static final int V1_21_7 = 4438;

    @BeforeAll
    static void detectVersion() {
        SharedConstants.tryDetectVersion();
    }

    private static CompoundTag structure(int version, String block) {
        var state = new CompoundTag();
        state.putString("Name", block);
        var palette = new ListTag();
        palette.add(state);
        var nbt = new CompoundTag();
        nbt.putInt("DataVersion", version);
        nbt.put("palette", palette);
        return nbt;
    }

    private static String block(CompoundTag nbt) {
        return nbt.getListOrEmpty("palette").getCompoundOrEmpty(0).getStringOr("id", "");
    }

    @Test
    void renamesBlocksFromOlderVersionsAndRestamps() {
        CompoundTag upgraded = StructureNbt.upgrade(DataFixers.getDataFixer(), structure(V1_21_7, "minecraft:chain"));
        assertThat(block(upgraded)).isEqualTo("minecraft:iron_chain");
        assertThat(NbtUtils.getDataVersion(upgraded)).isEqualTo(
            SharedConstants.getCurrentVersion().dataVersion().version());
        assertThat(StructureNbt.upgrade(DataFixers.getDataFixer(), upgraded)).isEqualTo(upgraded);
    }

    @Test
    void keepsNewBlocksStampedWithAnOlderVersion() {
        // The Starlark compiler may emit a newer block under the 1.21.7 stamp.
        assertThat(block(StructureNbt.upgrade(DataFixers.getDataFixer(), structure(V1_21_7, "minecraft:poplar_planks"))))
            .isEqualTo("minecraft:poplar_planks");
    }

    @Test
    void snapshotStoreUpgradesFilesWrittenByAnOlderServer(@TempDir Path dir) throws Exception {
        UUID id = UUID.randomUUID();
        new SnapshotStore(dir, 100).save(id, structure(V1_21_7, "minecraft:chain"));
        var store = new SnapshotStore(dir, 100, nbt -> StructureNbt.upgrade(DataFixers.getDataFixer(), nbt));
        assertThat(block(store.load(id).orElseThrow())).isEqualTo("minecraft:iron_chain");
    }
}
