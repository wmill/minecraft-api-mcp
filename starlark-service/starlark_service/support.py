"""Support lint: blocks that Minecraft would drop when the structure is placed.

Structure placement post-processes every placed block (`Block.postProcessState`), so a torch,
lantern, door, button, carpet, rail, plant ... whose support is missing or the wrong shape turns
into air (or falls, for sand and gravel) the moment the build is pasted. This checks the
compiled build against the same rules (`canPlaceAt` of each block class in 1.21.7) so the
mistake shows up at compile time instead of after placement.

Support faces are approximated from the vanilla sides shapes:
- "full": the face is a full square (`isSideSolidFullSquare`): wall torches, ladders, buttons,
  levers, door bottoms, redstone wire.
- "center": the face covers the 2x2-pixel centre (`sideCoversSmallSquare`): standing torches,
  lanterns, candles, pressure plates, hanging signs.
- "rigid": the face has a solid rim (`hasTopRim`): rails, repeaters, pressure plates.
Unknown blocks count as full cubes, so the lint stays quiet rather than guess.

Cells the build never wrote keep whatever the world has there (placement skips them). As in the
compiler's own redstone check, an unwritten cell inside the build at or above its ground level is
taken to be air (the site above ground is clear when pasted); one below ground level or outside
the build is unknown terrain and never reported. The compiler already fails builds with
unsupported redstone parts, torches, levers, buttons and pressure plates (`unsupported_block`);
this lint covers the rest and never fails a build.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from typing import Iterable, Mapping

# Bump when rules change so cached artifacts are re-linted.
VERSION = 2
MAX_ISSUES = 20

FULL = frozenset({"full", "rigid", "center"})
CENTER = frozenset({"center"})
RIGID = frozenset({"rigid"})
NONE: frozenset[str] = frozenset()

OFFSETS = {
    "up": (0, 1, 0), "down": (0, -1, 0),
    "north": (0, 0, -1), "south": (0, 0, 1), "west": (-1, 0, 0), "east": (1, 0, 0),
}
OPPOSITE = {"up": "down", "down": "up", "north": "south", "south": "north", "west": "east", "east": "west"}
HORIZONTAL = ("north", "south", "west", "east")

# Block tags (1.21.7 data): minecraft:dirt, small_flowers, saplings, crops, replaceable.
DIRT = {"dirt", "grass_block", "podzol", "coarse_dirt", "mycelium", "rooted_dirt", "moss_block",
        "pale_moss_block", "mud", "muddy_mangrove_roots"}
SMALL_FLOWERS = {"dandelion", "open_eyeblossom", "closed_eyeblossom", "poppy", "blue_orchid", "allium",
                 "azure_bluet", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip", "oxeye_daisy",
                 "cornflower", "lily_of_the_valley", "wither_rose", "torchflower"}
SAPLINGS = {"oak_sapling", "spruce_sapling", "birch_sapling", "jungle_sapling", "acacia_sapling",
            "dark_oak_sapling", "pale_oak_sapling", "cherry_sapling", "azalea", "flowering_azalea"}
GROUND_PLANTS = {"short_grass", "fern", "bush", "firefly_bush", "pink_petals", "wildflowers", "leaf_litter"}
TALL_PLANTS = {"tall_grass", "large_fern", "sunflower", "lilac", "rose_bush", "peony"}
CROPS = {"wheat", "carrots", "potatoes", "beetroots", "melon_stem", "pumpkin_stem", "torchflower_crop",
         "pitcher_crop"}
REPLACEABLE = {"air", "cave_air", "void_air", "water", "lava", "short_grass", "fern", "dead_bush", "bush",
               "short_dry_grass", "tall_dry_grass", "seagrass", "tall_seagrass", "fire", "soul_fire",
               "vine", "glow_lichen", "resin_clump", "light", "tall_grass", "large_fern", "bubble_column",
               "warped_roots", "nether_sprouts", "crimson_roots", "leaf_litter", "hanging_roots"}
GRAVITY = {"sand", "red_sand", "gravel", "suspicious_sand", "suspicious_gravel", "anvil", "chipped_anvil",
           "damaged_anvil", "dragon_egg"}

# No collision: nothing can rest on them and they are not "solid" for signs and banners.
PASSABLE = (REPLACEABLE | SMALL_FLOWERS | SAPLINGS - {"azalea", "flowering_azalea"} | GROUND_PLANTS
            | TALL_PLANTS | CROPS | {
                "structure_void", "redstone_wire", "tripwire", "tripwire_hook", "lever", "cobweb", "ladder",
                "sculk_vein", "kelp", "kelp_plant", "sugar_cane", "sweet_berry_bush", "cactus_flower",
                "spore_blossom", "pitcher_plant", "brown_mushroom", "red_mushroom", "crimson_fungus",
                "warped_fungus", "nether_wart", "twisting_vines", "twisting_vines_plant", "weeping_vines",
                "weeping_vines_plant", "cave_vines", "cave_vines_plant", "small_dripleaf", "big_dripleaf_stem",
                "mangrove_propagule", "powder_snow"})
PASSABLE_SUFFIXES = ("torch", "_sign", "_banner", "_button", "_pressure_plate", "rail", "_coral", "_coral_fan")

# Small blocks with a top face too low, narrow or uneven to carry anything, and not "solid".
SMALL = {"lantern", "soul_lantern", "candle", "flower_pot", "sea_pickle", "turtle_egg", "conduit", "cake",
         "bell", "brewing_stand", "pointed_dripstone", "amethyst_cluster", "lily_pad", "frogspawn",
         "big_dripleaf", "bamboo", "heavy_core", "sniffer_egg", "grindstone", "decorated_pot"}
SMALL_SUFFIXES = ("_candle", "candle_cake", "_head", "_skull", "_amethyst_bud", "_bed")
SMALL_PREFIXES = ("potted_",)
# Flat on the ground: the bottom face is full but nothing fits on top.
LOW = {"daylight_detector", "enchanting_table", "stonecutter", "campfire", "soul_campfire", "repeater",
       "comparator", "sculk_sensor", "calibrated_sculk_sensor", "sculk_shrieker", "lectern", "farmland",
       "dirt_path", "honey_block"}
CONTAINERS = {"chest", "trapped_chest", "ender_chest"}
POSTS = {"glass_pane", "iron_bars"}
NOT_WALLS = ("_wall_torch", "_wall_sign", "_wall_hanging_sign", "_wall_banner", "_wall_head", "_wall_skull",
             "_wall_fan")


def short(name: str) -> str:
    return name.removeprefix("minecraft:")


def passable(name: str) -> bool:
    return name in PASSABLE or name.endswith(PASSABLE_SUFFIXES) or name.endswith("_carpet")


def small(name: str) -> bool:
    return name in SMALL or name.endswith(SMALL_SUFFIXES) or name.startswith(SMALL_PREFIXES)


def is_solid(name: str, props: Mapping[str, str]) -> bool:
    """`BlockState.isSolid()`: a reasonably large collision box (signs and banners need one)."""
    if passable(name) or small(name):
        return False
    if name == "snow":
        return int(props.get("layers", "1")) >= 2
    return True


def face(name: str, props: Mapping[str, str], side: str) -> frozenset[str]:
    """What the given face of a block can carry ("full", "center", "rigid"), from its sides shape."""
    vertical = side in ("up", "down")
    if passable(name) or small(name) or name.endswith("_leaves") or name.endswith("_door"):
        return NONE
    if name.endswith("_slab"):
        kind = props.get("type", "bottom")
        if kind == "double":
            return FULL
        return FULL if (kind, side) in (("bottom", "down"), ("top", "up")) else NONE
    if name.endswith("_stairs"):
        half_face = "up" if props.get("half") == "top" else "down"
        if side == half_face:
            return FULL
        back = props.get("facing", "north")
        return FULL if side == back and not props.get("shape", "straight").startswith("outer") else NONE
    if name.endswith("_trapdoor"):
        if props.get("open") == "true":
            return NONE
        return FULL if side == ("up" if props.get("half") == "top" else "down") else NONE
    if name.endswith("_fence_gate"):
        # Closed gates carry a centred item on top; hanging from a gate is ruled out by tag.
        return CENTER if side == "up" and props.get("open") != "true" else NONE
    if name.endswith("_fence") or name in POSTS or name.endswith("_glass_pane") or (
            name.endswith("_wall") and not name.endswith(NOT_WALLS)):
        return CENTER if vertical else NONE
    if name in ("chain", "iron_chain"):
        return CENTER if vertical and props.get("axis", "y") == "y" else NONE
    if name in ("end_rod", "lightning_rod"):
        return CENTER if vertical and props.get("facing", "up") in ("up", "down") else NONE
    if name in ("anvil", "chipped_anvil", "damaged_anvil", "dragon_egg"):
        return CENTER if vertical else NONE
    if name == "cactus":
        return CENTER if side == "down" else NONE
    if name in CONTAINERS:
        return CENTER if side == "down" else NONE
    if name == "hopper":
        return RIGID if side == "up" else CENTER if side == "down" else NONE
    if name in ("cauldron", "water_cauldron", "lava_cauldron", "powder_snow_cauldron"):
        return RIGID if side == "up" else NONE
    if name == "composter":
        return RIGID if side == "up" else FULL if side == "down" else NONE
    if name in LOW:
        return FULL if side == "down" else NONE
    if name == "snow":
        if int(props.get("layers", "1")) >= 8:
            return FULL
        return FULL if side == "down" else NONE
    return FULL


@dataclass
class Issue:
    pos: tuple[int, int, int]
    block: str
    needs: str
    found: str
    support_pos: tuple[int, int, int]
    cascade: bool = False
    component: str | None = None
    line: int | None = None

    def to_dict(self) -> dict:
        value = {"block": self.block, "pos": list(self.pos), "needs": self.needs, "found": self.found,
                 "support_pos": list(self.support_pos)}
        if self.cascade:
            value["cascade"] = True
        if self.component:
            value["component"] = self.component
        if self.line is not None:
            value["line"] = self.line
        return value


@dataclass(frozen=True)
class Cell:
    name: str
    props: Mapping[str, str] = field(default_factory=dict)
    component: str | None = None
    line: int | None = None


def _offset(pos: tuple[int, int, int], side: str) -> tuple[int, int, int]:
    dx, dy, dz = OFFSETS[side]
    return pos[0] + dx, pos[1] + dy, pos[2] + dz


def _attached(name: str, props: Mapping[str, str]) -> str:
    """The side a wall-mounted button or lever is attached to."""
    mount = props.get("face", "wall")
    if mount == "floor":
        return "down"
    if mount == "ceiling":
        return "up"
    return OPPOSITE.get(props.get("facing", "north"), "south")


# A requirement: the neighbour on `side`, what its facing face must offer, and the message.
Rule = tuple[str, str, str]


def requirement(name: str, props: Mapping[str, str]) -> Rule | None:
    """(side, check, needs-text) for blocks that need support, else None.

    check is "full"/"center"/"rigid" (face capability on the neighbour's facing side),
    "rim_or_center", "solid", "not_air", "wire", "falls", "dirt", "farmland", "door", or "lower".
    """
    if name in ("torch", "soul_torch", "redstone_torch", "copper_torch"):
        return "down", "center", "a block below whose top covers its centre"
    if name.endswith("wall_torch"):
        side = OPPOSITE.get(props.get("facing", "north"), "south")
        return side, "full", f"a full block face behind it (to the {side})"
    if name.endswith("lantern") and name not in ("jack_o_lantern", "sea_lantern"):
        if props.get("hanging") == "true":
            return "up", "center", "a block above whose underside covers its centre (chain, fence, full block)"
        return "down", "center", "a block below whose top covers its centre"
    if name == "ladder":
        side = OPPOSITE.get(props.get("facing", "north"), "south")
        return side, "full", f"a full block face behind it (to the {side})"
    if name.endswith("_button") or name == "lever":
        side = _attached(name, props)
        where = {"down": "below", "up": "above"}.get(side, f"behind it (to the {side})")
        return side, "full", f"a full block face {where}"
    if name.endswith("_pressure_plate"):
        return "down", "rim_or_center", "a block below with a solid top"
    if name.endswith("_carpet"):
        return "down", "not_air", "any block below (not air)"
    if name.endswith("_door"):
        if props.get("half") == "upper":
            return "down", "door", "its lower half below"
        return "down", "full", "a full block top below"
    if name == "candle" or (name.endswith("_candle") and not name.endswith("candle_cake")):
        return "down", "center", "a block below whose top covers its centre"
    if name.endswith("rail"):
        return "down", "rigid", "a block below with a solid top rim"
    if name == "redstone_wire":
        return "down", "wire", "a full block top (or a hopper) below"
    if name in ("repeater", "comparator"):
        return "down", "rigid", "a block below with a solid top rim"
    if name.endswith("_wall_hanging_sign"):
        return None
    if name.endswith("_hanging_sign"):
        return "up", "center", "a block above whose underside covers its centre"
    if name.endswith("_wall_sign") or name.endswith("_wall_banner"):
        side = OPPOSITE.get(props.get("facing", "north"), "south")
        return side, "solid", f"a solid block behind it (to the {side})"
    if name.endswith("_sign") or name.endswith("_banner"):
        return "down", "solid", "a solid block below"
    if name in CROPS:
        return "down", "farmland", "farmland below"
    if name in TALL_PLANTS:
        if props.get("half") == "upper":
            return "down", "lower", "its lower half below"
        return "down", "dirt", "dirt, grass, moss or farmland below"
    if name in SMALL_FLOWERS or name in SAPLINGS or name in GROUND_PLANTS:
        return "down", "dirt", "dirt, grass, moss or farmland below"
    if name in GRAVITY or name.endswith("_concrete_powder"):
        return "down", "falls", "a block below (it falls onto air, water or plants)"
    return None


def _satisfied(check: str, cell: Cell, side: str, block: str) -> bool:
    facing = OPPOSITE[side]
    name, props = cell.name, cell.props
    if check in ("full", "center", "rigid"):
        offered = face(name, props, facing)
        if check == "center" and facing == "down" and name.endswith("_fence_gate"):
            return False
        return check in offered
    if check == "rim_or_center":
        offered = face(name, props, facing)
        return "rigid" in offered or "center" in offered
    if check == "solid":
        return is_solid(name, props)
    if check == "not_air":
        return name not in ("air", "cave_air", "void_air")
    if check == "wire":
        return name == "hopper" or "full" in face(name, props, facing)
    if check == "falls":
        return name not in REPLACEABLE
    if check == "dirt":
        return name in DIRT or name == "farmland"
    if check == "farmland":
        return name == "farmland"
    if check in ("door", "lower"):
        return name == block and cell.props.get("half") == "lower"
    return True


AIR = Cell("air")


UNWRITTEN = "nothing (unwritten cell, air when pasted)"


def lint(cells: Mapping[tuple[int, int, int], Cell], size: tuple[int, int, int] | None = None,
         ground_level: int = 0) -> list[Issue]:
    """Unsupported blocks, including ones that only fail because their own support breaks.

    `cells` holds the written cells only. With the build's `size`, an unwritten cell inside it at
    or above `ground_level` counts as air; without it (or below/outside) unwritten is unknown.
    """

    def unwritten_air(pos: tuple[int, int, int]) -> bool:
        return size is not None and all(0 <= pos[i] < size[i] for i in range(3)) and pos[1] >= ground_level

    removed: set[tuple[int, int, int]] = set()
    issues: list[Issue] = []
    pending: list[tuple[int, int, int]] = [pos for pos, cell in cells.items()
                                           if requirement(cell.name, cell.props) is not None]
    first_pass = True
    while pending:
        failed: list[tuple[int, int, int]] = []
        for pos in pending:
            if pos in removed:
                continue
            cell = cells[pos]
            rule = requirement(cell.name, cell.props)
            if rule is None:
                continue
            side, check, needs = rule
            support_pos = _offset(pos, side)
            if support_pos in removed:
                support = AIR
            else:
                support = cells.get(support_pos)
                if support is None:
                    if not unwritten_air(support_pos):
                        continue  # terrain or the world's block: unknown
                    support = AIR
            if _satisfied(check, support, side, cell.name):
                continue
            if support_pos in removed:
                found = f"{cells[support_pos].name} (itself unsupported)"
            else:
                found = support.name if support_pos in cells else UNWRITTEN
            issues.append(Issue(pos, cell.name, needs, found, support_pos, cascade=not first_pass,
                                component=cell.component, line=cell.line))
            failed.append(pos)
        removed.update(failed)
        # Re-check only the blocks resting on what just broke.
        pending = sorted({_offset(pos, side) for pos in failed for side in OFFSETS} - removed)
        pending = [pos for pos in pending if pos in cells]
        first_pass = False
    return issues


def report(issues: Iterable[Issue]) -> dict:
    """JSON summary: count, per-block counts and the first MAX_ISSUES issues (direct ones first)."""
    ordered = sorted(issues, key=lambda issue: (issue.cascade, issue.pos[1], issue.pos[2], issue.pos[0]))
    by_block = Counter(issue.block for issue in ordered)
    return {"version": VERSION, "count": len(ordered), "by_block": dict(by_block.most_common()),
            "issues": [issue.to_dict() for issue in ordered[:MAX_ISSUES]]}


def lint_volume(volume, ground_level: int | None) -> dict:
    """Report for a starlark-to-nbt build volume."""
    size = volume.bounds.size
    return report(lint(cells_from_volume(volume), (size.x, size.y, size.z), ground_level or 0))


def lint_nbt(path, ground_level: int | None) -> dict:
    """Report for a structure .nbt (no component paths)."""
    cells, size = cells_from_nbt(path)
    return report(lint(cells, size, ground_level or 0))


def cells_from_volume(volume) -> dict[tuple[int, int, int], Cell]:
    """Written cells of a starlark-to-nbt volume, relative to its minimum corner, with provenance."""
    origin = volume.bounds.min
    cells = {}
    for point, voxel in volume.voxels.items():
        source = voxel.provenance.source
        cells[(point.x - origin.x, point.y - origin.y, point.z - origin.z)] = Cell(
            short(voxel.block.block_type), dict(voxel.block.block_state),
            voxel.provenance.component_path, source.line if source else None)
    return cells


def cells_from_nbt(path) -> tuple[dict[tuple[int, int, int], Cell], tuple[int, int, int]]:
    """Cells and size of a vanilla structure .nbt (no provenance), e.g. for artifacts cached before the lint."""
    import nbtlib

    root = nbtlib.load(str(path))
    if "size" not in root and len(root) == 1:
        root = next(iter(root.values()))
    palette = [Cell(short(str(entry["Name"])), {str(k): str(v) for k, v in entry.get("Properties", {}).items()})
               for entry in root["palette"]]
    cells = {tuple(int(v) for v in block["pos"]): palette[int(block["state"])] for block in root["blocks"]}
    return cells, tuple(int(v) for v in root["size"])
