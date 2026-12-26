package ca.waltermiller.mcpapi.snapshot;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RegionSnapshotTest {
    @Test void onlyKeepsTheGivenCellsAndTheirBlockEntities() {
        var bounds = new AreaBounds(10, 64, -5, 12, 64, -5);
        var snapshot = new CompoundTag();
        var blocks = new ListTag();
        for (int x = 0; x < 3; x++) {
            var pos = new ListTag();
            for (int v : new int[] {x, 0, 0}) pos.add(IntTag.valueOf(v));
            var block = new CompoundTag();
            block.put("pos", pos);
            block.putInt("state", x);
            if (x == 2) block.put("nbt", new CompoundTag());
            blocks.add(block);
        }
        snapshot.put("blocks", blocks);
        snapshot.putInt("DataVersion", 1);

        var ends = Set.of(new BlockPos(10, 64, -5), new BlockPos(12, 64, -5));
        var reduced = RegionSnapshot.only(snapshot, bounds, ends);

        assertThat(RegionSnapshot.positions(reduced, bounds)).isEqualTo(ends);
        assertThat(reduced.getIntOr("DataVersion", 0)).isEqualTo(1);
        assertThat(reduced.getListOrEmpty("blocks").getCompoundOrEmpty(1).contains("nbt")).isTrue();
        assertThat(RegionSnapshot.positions(snapshot, bounds)).hasSize(3);

        // The gap between the ends is outside a sparse restore but inside a full one.
        var middle = new BlockPos(11, 64, -5);
        assertThat(RegionSnapshot.restoredCells(reduced, bounds)).accepts(new BlockPos(10, 64, -5)).rejects(middle);
        assertThat(RegionSnapshot.restoredCells(snapshot, bounds)).accepts(middle)
            .rejects(new BlockPos(13, 64, -5), new BlockPos(11, 65, -5));
    }

    @Test void changedSeesBlockEntityDataAndIgnoresPaletteOrder() {
        var bounds = new AreaBounds(10, 64, -5, 13, 64, -5);
        var before = row(new String[] {"stone", "oak_sign", "torch", "dirt"}, "old");
        var after = row(new String[] {"air", "oak_sign", "torch", "dirt"}, "new");
        // Same cells, but written with the palette reversed.
        assertThat(RegionSnapshot.changed(before, after, bounds))
            .containsExactlyInAnyOrder(new BlockPos(10, 64, -5), new BlockPos(11, 64, -5));
        assertThat(RegionSnapshot.changed(before, before.copy(), bounds)).isEmpty();
    }

    /** One block per x with a palette of its own; the sign at x=1 holds {@code text}, and "new" reverses the palette. */
    private static CompoundTag row(String[] names, String text) {
        boolean reversed = text.equals("new");
        var palette = new ListTag();
        var blocks = new ListTag();
        for (int i = 0; i < names.length; i++) {
            var state = new CompoundTag();
            state.putString("id", "minecraft:" + names[reversed ? names.length - 1 - i : i]);
            palette.add(state);
            var pos = new ListTag();
            for (int v : new int[] {i, 0, 0}) pos.add(IntTag.valueOf(v));
            var block = new CompoundTag();
            block.put("pos", pos);
            block.putInt("state", reversed ? names.length - 1 - i : i);
            if (i == 1) {
                var nbt = new CompoundTag();
                nbt.putString("front_text", text);
                block.put("nbt", nbt);
            }
            blocks.add(block);
        }
        var snapshot = new CompoundTag();
        snapshot.put("palette", palette);
        snapshot.put("blocks", blocks);
        return snapshot;
    }
}
