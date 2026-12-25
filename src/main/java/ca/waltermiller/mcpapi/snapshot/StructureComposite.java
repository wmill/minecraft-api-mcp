package ca.waltermiller.mcpapi.snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;

/**
 * Overlays a structure template on a captured region, as {@code StructureTemplate.place} would write it (pivot at
 * the placement position, no processors: air in the template replaces what is there, structure voids leave it),
 * and returns the result as structure NBT. Used to preview a build on its site before placing it. Pure NBT, so it
 * runs without a world; block-state rotation is passed in.
 */
public final class StructureComposite {
    private static final String VOID = "minecraft:structure_void";

    private StructureComposite() {}

    /**
     * @param region      captured region (single {@code palette}), its minimum corner is local 0,0,0
     * @param template    structure to place; its first palette is used
     * @param dx dy dz    placement position relative to the region's minimum corner
     * @param rotation    a {@code Rotation} name
     * @param rotateState rotates one palette entry ({@code id}/{@code properties}) by {@code rotation}
     */
    public static CompoundTag apply(CompoundTag region, CompoundTag template, int dx, int dy, int dz,
                                    String rotation, UnaryOperator<CompoundTag> rotateState) {
        int[] size = size(region);
        int sx = size[0], sy = size[1], sz = size[2];
        int volume = Math.multiplyExact(Math.multiplyExact(sx, sy), sz);
        int[] cells = new int[volume];
        java.util.Arrays.fill(cells, -1);
        Map<Integer, CompoundTag> blockEntities = new HashMap<>();

        Palette palette = new Palette();
        List<Integer> regionStates = new ArrayList<>();
        ListTag regionPalette = firstPalette(region);
        for (int i = 0; i < regionPalette.size(); i++) regionStates.add(palette.index(regionPalette.getCompoundOrEmpty(i)));
        ListTag regionBlocks = region.getListOrEmpty("blocks");
        for (int i = 0; i < regionBlocks.size(); i++) {
            CompoundTag block = regionBlocks.getCompoundOrEmpty(i);
            int state = block.getIntOr("state", -1);
            int cell = cell(block.getListOrEmpty("pos"), 0, 0, 0, "NONE", sx, sy, sz);
            if (cell < 0 || state < 0 || state >= regionStates.size()) continue;
            cells[cell] = regionStates.get(state);
            block.getCompound("nbt").ifPresent(nbt -> blockEntities.put(cell, nbt));
        }

        ListTag templatePalette = firstPalette(template);
        Map<Integer, Integer> rotated = new HashMap<>();
        ListTag templateBlocks = template.getListOrEmpty("blocks");
        for (int i = 0; i < templateBlocks.size(); i++) {
            CompoundTag block = templateBlocks.getCompoundOrEmpty(i);
            int state = block.getIntOr("state", -1);
            if (state < 0 || state >= templatePalette.size()) continue;
            CompoundTag entry = templatePalette.getCompoundOrEmpty(state);
            if (VOID.equals(entry.getStringOr("id", ""))) continue;
            int cell = cell(block.getListOrEmpty("pos"), dx, dy, dz, rotation, sx, sy, sz);
            if (cell < 0) continue;
            cells[cell] = rotated.computeIfAbsent(state, s -> palette.index(rotateState.apply(entry.copy())));
            var nbt = block.getCompound("nbt");
            if (nbt.isPresent()) blockEntities.put(cell, nbt.get());
            else blockEntities.remove(cell);
        }

        ListTag blocks = new ListTag();
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    int cell = (y * sz + z) * sx + x;
                    if (cells[cell] < 0) continue;
                    CompoundTag block = new CompoundTag();
                    block.put("pos", ints(x, y, z));
                    block.putInt("state", cells[cell]);
                    CompoundTag nbt = blockEntities.get(cell);
                    if (nbt != null) block.put("nbt", nbt.copy());
                    blocks.add(block);
                }
            }
        }
        CompoundTag out = new CompoundTag();
        region.getInt("DataVersion").ifPresent(version -> out.putInt("DataVersion", version));
        out.put("size", ints(sx, sy, sz));
        out.put("palette", palette.entries);
        out.put("blocks", blocks);
        out.put("entities", new ListTag());
        return out;
    }

    /** Local (x, z) rotated about the origin like {@code BlockPos.rotate}. */
    static int[] rotate(int x, int z, String rotation) {
        return switch (rotation) {
            case "NONE" -> new int[] {x, z};
            case "CLOCKWISE_90" -> new int[] {-z, x};
            case "CLOCKWISE_180" -> new int[] {-x, -z};
            case "COUNTERCLOCKWISE_90" -> new int[] {z, -x};
            default -> throw new IllegalArgumentException("Invalid rotation: " + rotation);
        };
    }

    private static int cell(ListTag pos, int dx, int dy, int dz, String rotation, int sx, int sy, int sz) {
        int[] xz = rotate(pos.getIntOr(0, 0), pos.getIntOr(2, 0), rotation);
        long x = (long) xz[0] + dx, y = (long) pos.getIntOr(1, 0) + dy, z = (long) xz[1] + dz;
        if (x < 0 || y < 0 || z < 0 || x >= sx || y >= sy || z >= sz) return -1;
        return (int) ((y * sz + z) * sx + x);
    }

    private static int[] size(CompoundTag nbt) {
        ListTag size = nbt.getListOrEmpty("size");
        int[] out = {size.getIntOr(0, 0), size.getIntOr(1, 0), size.getIntOr(2, 0)};
        for (int value : out) if (value <= 0) throw new IllegalArgumentException("Region has no size");
        return out;
    }

    private static ListTag firstPalette(CompoundTag nbt) {
        return nbt.getList("palettes").map(palettes -> palettes.getListOrEmpty(0))
            .orElseGet(() -> nbt.getListOrEmpty("palette"));
    }

    private static ListTag ints(int x, int y, int z) {
        ListTag list = new ListTag();
        list.add(IntTag.valueOf(x));
        list.add(IntTag.valueOf(y));
        list.add(IntTag.valueOf(z));
        return list;
    }

    /** Merged palette, deduplicated by NBT equality. */
    private static final class Palette {
        final ListTag entries = new ListTag();
        final Map<CompoundTag, Integer> indexes = new HashMap<>();

        int index(CompoundTag state) {
            return indexes.computeIfAbsent(state, s -> {
                entries.add(s);
                return entries.size() - 1;
            });
        }
    }
}
