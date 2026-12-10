package ca.waltermiller.mcpapi.snapshot;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtInt;
import net.minecraft.nbt.NbtList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class StructureCompositeTest {
    /** Stand-in for BlockState.rotate: turns facing=east into facing=south. */
    private static NbtCompound turn(NbtCompound entry) {
        entry.getCompound("Properties").ifPresent(props -> {
            if ("east".equals(props.getString("facing", ""))) props.putString("facing", "south");
        });
        return entry;
    }

    @Test void overlaysTemplateLikeNbtPlacement() {
        // Region 4x2x4: stone floor at y=0, air above; a chest with block-entity data at (1,1,2).
        var region = structure(4, 2, 4, state("minecraft:stone"), state("minecraft:air"), state("minecraft:chest"));
        NbtList blocks = region.getListOrEmpty("blocks");
        for (int x = 0; x < 4; x++) for (int y = 0; y < 2; y++) for (int z = 0; z < 4; z++) {
            NbtCompound block = block(x, y, z, y == 0 ? 0 : (x == 1 && z == 2 ? 2 : 1));
            if (x == 1 && y == 1 && z == 2) block.put("nbt", new NbtCompound());
            blocks.add(block);
        }
        region.putInt("DataVersion", 4438);

        // Template 3x1x1 along +x: planks, east-facing stairs, structure void.
        var stairs = state("minecraft:oak_stairs");
        var props = new NbtCompound();
        props.putString("facing", "east");
        stairs.put("Properties", props);
        var template = structure(3, 1, 1, state("minecraft:oak_planks"), stairs, state("minecraft:structure_void"));
        template.getListOrEmpty("blocks").add(block(0, 0, 0, 0));
        template.getListOrEmpty("blocks").add(block(1, 0, 0, 1));
        template.getListOrEmpty("blocks").add(block(2, 0, 0, 2));

        // CLOCKWISE_90 at region (1,1,1): local x runs along +z.
        var out = StructureComposite.apply(region, template, 1, 1, 1, "CLOCKWISE_90", StructureCompositeTest::turn);
        var cells = cells(out);

        assertThat(out.getInt("DataVersion", 0)).isEqualTo(4438);
        assertThat(out.getListOrEmpty("blocks").size()).isEqualTo(32);
        assertThat(cells.get("1,1,1")).isEqualTo("minecraft:oak_planks");
        assertThat(cells.get("1,1,2")).isEqualTo("minecraft:oak_stairs[facing=south]");
        // Structure void leaves the world alone; untouched cells keep their state.
        assertThat(cells.get("1,1,3")).isEqualTo("minecraft:air");
        assertThat(cells.get("0,0,0")).isEqualTo("minecraft:stone");
        // The chest the stairs replaced loses its block entity.
        assertThat(out.getListOrEmpty("blocks").stream().map(e -> (NbtCompound) e).filter(b -> b.contains("nbt")))
            .isEmpty();
        // Palette is deduplicated: stone, air, chest (still listed), planks, stairs.
        assertThat(out.getListOrEmpty("palette").size()).isEqualTo(5);
    }

    @Test void airReplacesAndOutsideIsDropped() {
        var region = structure(2, 1, 1, state("minecraft:stone"));
        region.getListOrEmpty("blocks").add(block(0, 0, 0, 0));
        region.getListOrEmpty("blocks").add(block(1, 0, 0, 0));
        var template = structure(2, 1, 1, state("minecraft:air"));
        template.getListOrEmpty("blocks").add(block(0, 0, 0, 0));
        template.getListOrEmpty("blocks").add(block(1, 0, 0, 0));
        // Starting at x=1, the template's second block falls outside the region.
        var cells = cells(StructureComposite.apply(region, template, 1, 0, 0, "NONE", e -> e));
        assertThat(cells).containsEntry("0,0,0", "minecraft:stone").containsEntry("1,0,0", "minecraft:air").hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"NONE,2,1", "CLOCKWISE_90,-1,2", "CLOCKWISE_180,-2,-1", "COUNTERCLOCKWISE_90,1,-2"})
    void rotatesLikeBlockPos(String rotation, int x, int z) {
        assertThat(StructureComposite.rotate(2, 1, rotation)).containsExactly(x, z);
    }

    private static Map<String, String> cells(NbtCompound structure) {
        NbtList palette = structure.getListOrEmpty("palette");
        Map<String, String> out = new HashMap<>();
        NbtList blocks = structure.getListOrEmpty("blocks");
        for (int i = 0; i < blocks.size(); i++) {
            NbtCompound block = blocks.getCompoundOrEmpty(i);
            NbtList pos = block.getListOrEmpty("pos");
            NbtCompound state = palette.getCompoundOrEmpty(block.getInt("state", 0));
            String name = state.getString("Name", "");
            var props = state.getCompound("Properties");
            if (props.isPresent()) name += "[facing=" + props.get().getString("facing", "") + "]";
            out.put(pos.getInt(0, 0) + "," + pos.getInt(1, 0) + "," + pos.getInt(2, 0), name);
        }
        return out;
    }

    private static NbtCompound structure(int sx, int sy, int sz, NbtCompound... palette) {
        var nbt = new NbtCompound();
        nbt.put("size", ints(sx, sy, sz));
        var list = new NbtList();
        for (var entry : palette) list.add(entry);
        nbt.put("palette", list);
        nbt.put("blocks", new NbtList());
        return nbt;
    }

    private static NbtCompound state(String name) {
        var nbt = new NbtCompound();
        nbt.putString("Name", name);
        return nbt;
    }

    private static NbtCompound block(int x, int y, int z, int state) {
        var nbt = new NbtCompound();
        nbt.put("pos", ints(x, y, z));
        nbt.putInt("state", state);
        return nbt;
    }

    private static NbtList ints(int... values) {
        var list = new NbtList();
        for (int value : values) list.add(NbtInt.of(value));
        return list;
    }
}
