package ca.waltermiller.mcpapi.snapshot;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** World-facing snapshot helpers. Every method must run on the server thread. */
public final class RegionSnapshot {
    /** Restores block updates to listeners without dropping items from replaced blocks. */
    private static final int RESTORE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS;

    private RegionSnapshot() {}

    /** Blocks, air, and block entities in the inclusive bounds; entities are not captured. */
    public static CompoundTag capture(ServerLevel world, AreaBounds bounds) {
        return StructureTemplate.createFromWorld(world, min(bounds), size(bounds), "", false, List.of())
            .save(new CompoundTag());
    }

    /**
     * The snapshot reduced to the given world positions. Restoring it writes only those cells, so an edit
     * scattered through a cuboid can be undone without reverting what lies between its blocks.
     */
    public static CompoundTag only(CompoundTag snapshot, AreaBounds bounds, Set<BlockPos> positions) {
        BlockPos origin = min(bounds);
        CompoundTag reduced = snapshot.copy();
        ListTag kept = new ListTag();
        snapshot.getListOrEmpty("blocks").compoundStream()
            .filter(entry -> positions.contains(worldPos(entry, origin))).forEach(entry -> kept.add(entry.copy()));
        reduced.put("blocks", kept);
        return reduced;
    }

    /** World positions a snapshot of these bounds holds. */
    public static Set<BlockPos> positions(CompoundTag snapshot, AreaBounds bounds) {
        BlockPos origin = min(bounds);
        return snapshot.getListOrEmpty("blocks").compoundStream().map(entry -> worldPos(entry, origin))
            .collect(Collectors.toSet());
    }

    /** World positions whose block state or block entity data differs between two snapshots of the same bounds. */
    public static Set<BlockPos> changed(CompoundTag before, CompoundTag after, AreaBounds bounds) {
        Map<BlockPos, List<CompoundTag>> old = contents(before, bounds);
        return contents(after, bounds).entrySet().stream().filter(e -> !e.getValue().equals(old.get(e.getKey())))
            .map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    private static Map<BlockPos, List<CompoundTag>> contents(CompoundTag snapshot, AreaBounds bounds) {
        ListTag palette = firstPalette(snapshot);
        BlockPos origin = min(bounds);
        Map<BlockPos, List<CompoundTag>> byPos = new HashMap<>();
        snapshot.getListOrEmpty("blocks").compoundStream().forEach(entry -> byPos.put(worldPos(entry, origin),
            List.of(palette.getCompoundOrEmpty(entry.getIntOr("state", 0)), entry.getCompoundOrEmpty("nbt"))));
        return byPos;
    }

    private static BlockPos worldPos(CompoundTag entry, BlockPos origin) {
        ListTag local = entry.getListOrEmpty("pos");
        return origin.offset(local.getIntOr(0, 0), local.getIntOr(1, 0), local.getIntOr(2, 0));
    }

    /** Places a snapshot back at its minimum corner without rotation. */
    public static boolean restore(ServerLevel world, StructureTemplate snapshot, AreaBounds bounds) {
        BlockPos origin = min(bounds);
        return snapshot.placeInWorld(world, origin, origin, new StructurePlaceSettings(), RandomSource.create(), RESTORE_FLAGS);
    }

    /** Chunk coordinates in the bounds that are not loaded; never loads or generates chunks. */
    public static List<Map<String, Integer>> missingChunks(ServerLevel world, AreaBounds bounds) {
        List<Map<String, Integer>> missing = new ArrayList<>();
        for (int cx = bounds.min_x() >> 4; cx <= bounds.max_x() >> 4; cx++) {
            for (int cz = bounds.min_z() >> 4; cz <= bounds.max_z() >> 4; cz++) {
                if (world.getChunkSource().getChunkNow(cx, cz) == null) missing.add(Map.of("x", cx, "z", cz));
            }
        }
        return missing;
    }

    /**
     * Compares the template's first palette, as placed at {@code pos}, with the world. Mirrors
     * StructureTemplate.placeInWorld's position transform; processors and random palettes are ignored.
     */
    public static OverwriteTally.Report scan(ServerLevel world, CompoundTag templateNbt, BlockPos pos,
                                             StructurePlaceSettings placement) {
        return scan(world, templateNbt, pos, placement, Map.of());
    }

    /**
     * As {@link #scan(ServerLevel, CompoundTag, BlockPos, StructurePlaceSettings)}, but positions in
     * {@code overlay} read from it instead of the world: a revision previews against the terrain its
     * predecessor's undo snapshot would restore.
     */
    public static OverwriteTally.Report scan(ServerLevel world, CompoundTag templateNbt, BlockPos pos,
                                             StructurePlaceSettings placement, Map<BlockPos, BlockState> overlay) {
        OverwriteTally tally = new OverwriteTally();
        forEachBlock(templateNbt, pos, placement, (target, incoming) -> {
            BlockState existing = overlay.getOrDefault(target, null);
            if (existing == null) existing = world.getBlockState(target);
            tally.record(BuiltInRegistries.BLOCK.getKey(existing.getBlock()).toString(), categorize(world, target, existing),
                incoming, OverwriteTally.isAirId(incoming));
        });
        return tally.report();
    }

    /** How much of a placed template is still in the world; block ids only. */
    public static TemplateDrift.Report verify(ServerLevel world, CompoundTag templateNbt, BlockPos pos,
                                              StructurePlaceSettings placement) {
        TemplateDrift drift = new TemplateDrift();
        forEachBlock(templateNbt, pos, placement, (target, expected) -> drift.record(target.getX(), target.getY(),
            target.getZ(), expected, BuiltInRegistries.BLOCK.getKey(world.getBlockState(target).getBlock()).toString()));
        return drift.report();
    }

    /** A placed template's non-air block ids by world position (structure voids skipped). */
    public static Map<BlockPos, String> templateBlocks(CompoundTag templateNbt, BlockPos pos, StructurePlaceSettings placement) {
        Map<BlockPos, String> blocks = new HashMap<>();
        forEachBlock(templateNbt, pos, placement, (target, block) -> {
            if (!OverwriteTally.isAirId(block)) blocks.put(target.immutable(), block);
        });
        return blocks;
    }

    /** The block id at a position, as compared by verify and restore conflict checks. */
    public static String blockId(ServerLevel world, BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(world.getBlockState(pos).getBlock()).toString();
    }

    /** A captured snapshot's block states by world position, given the bounds it was captured from. */
    public static Map<BlockPos, BlockState> states(CompoundTag snapshot, AreaBounds bounds) {
        ListTag palette = firstPalette(snapshot);
        List<BlockState> states = new ArrayList<>(palette.size());
        for (int i = 0; i < palette.size(); i++) {
            states.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK, palette.getCompoundOrEmpty(i)));
        }
        BlockPos origin = min(bounds);
        Map<BlockPos, BlockState> byPos = new HashMap<>();
        snapshot.getListOrEmpty("blocks").compoundStream().forEach(entry -> {
            int index = entry.getIntOr("state", 0);
            if (index < 0 || index >= states.size()) return;
            byPos.put(worldPos(entry, origin), states.get(index));
        });
        return byPos;
    }

    private static ListTag firstPalette(CompoundTag templateNbt) {
        return templateNbt.getList("palettes")
            .map(palettes -> palettes.getListOrEmpty(0))
            .orElseGet(() -> templateNbt.getListOrEmpty("palette"));
    }

    /** Each template block's world position and block id, skipping structure voids. */
    private static void forEachBlock(CompoundTag templateNbt, BlockPos pos, StructurePlaceSettings placement,
                                     BiConsumer<BlockPos, String> visit) {
        ListTag palette = firstPalette(templateNbt);
        List<String> names = new ArrayList<>(palette.size());
        for (int i = 0; i < palette.size(); i++) names.add(palette.getCompoundOrEmpty(i).getStringOr("id", "minecraft:air"));
        templateNbt.getListOrEmpty("blocks").compoundStream().forEach(entry -> {
            int index = entry.getIntOr("state", 0);
            String block = index >= 0 && index < names.size() ? names.get(index) : "minecraft:air";
            if ("minecraft:structure_void".equals(block)) return;
            ListTag local = entry.getListOrEmpty("pos");
            BlockPos target = StructureTemplate.calculateRelativePosition(placement,
                new BlockPos(local.getIntOr(0, 0), local.getIntOr(1, 0), local.getIntOr(2, 0))).offset(pos);
            visit.accept(target, block);
        });
    }

    static OverwriteTally.Category categorize(ServerLevel world, BlockPos pos, BlockState state) {
        if (state.isAir()) return OverwriteTally.Category.AIR;
        if (state.hasBlockEntity()) return OverwriteTally.Category.BLOCK_ENTITIES;
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) return OverwriteTally.Category.LOGS_LEAVES;
        if (state.getBlock() instanceof LiquidBlock) return OverwriteTally.Category.FLUIDS;
        Block block = state.getBlock();
        if (state.getCollisionShape(world, pos).isEmpty()
                && (block instanceof VegetationBlock || block instanceof SugarCaneBlock || block instanceof VineBlock
                    || state.canBeReplaced())) {
            return OverwriteTally.Category.VEGETATION;
        }
        if (state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) || state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.BASE_STONE_NETHER) || state.is(BlockTags.TERRACOTTA)
                || state.is(BlockTags.SNOW) || state.is(Blocks.GRAVEL) || state.is(Blocks.CLAY)) {
            return OverwriteTally.Category.TERRAIN;
        }
        return OverwriteTally.Category.OTHER;
    }

    private static BlockPos min(AreaBounds b) {
        return new BlockPos(b.min_x(), b.min_y(), b.min_z());
    }

    private static Vec3i size(AreaBounds b) {
        return new Vec3i(b.max_x() - b.min_x() + 1, b.max_y() - b.min_y() + 1, b.max_z() - b.min_z() + 1);
    }
}
