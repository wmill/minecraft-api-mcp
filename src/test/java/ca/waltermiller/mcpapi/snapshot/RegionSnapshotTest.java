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
    }
}
