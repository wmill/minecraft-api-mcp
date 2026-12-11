load("../lib/structural.star", "TimberFrameWall")
load("../lib/openings.star", "SingleDoor", "DoubleDoor", "Window", "ShutteredWindow")
load("../lib/roofs.star", "GableRoof")
load("../lib/fixtures.star", "Bed", "Chair", "Table", "Fireplace", "Barrel", "Chest", "Furnace", "DiningTable", "Bench", "KitchenCounter", "Carpet", "BookshelfWall")
load("../lib/outdoor.star", "MarketStall", "HayBaleStack")

LOG = "minecraft:spruce_log"
PLASTER = "minecraft:calcite"
STAIR = "minecraft:spruce_stairs"
RIDGE = "minecraft:spruce_planks"
FOUND = "minecraft:cobblestone"
FLOOR = "minecraft:spruce_planks"
DOOR = "minecraft:spruce_door"
SHUTTER = "minecraft:spruce_trapdoor"

def b(name, states = {}):
    return block(name, states)

def P(x, y, z):
    return [x + 1, y, z + 1]

def base_parts(width, length, wall_height, infill, open_sides):
    base = 1 + wall_height
    parts = [
        fill_region(P(0, 0, 0), P(width, 1, 1), b(FOUND)),
        fill_region(P(0, 0, length - 1), P(width, 1, length), b(FOUND)),
        fill_region(P(0, 0, 1), P(1, 1, length - 1), b(FOUND)),
        fill_region(P(width - 1, 0, 1), P(width, 1, length - 1), b(FOUND)),
        fill_region(P(1, 0, 1), P(width - 1, 1, length - 1), b(FLOOR)),
        at([0, base, 0], GableRoof(width + 2, length + 2, stair = STAIR, ridge = RIDGE)),
    ]
    if open_sides:
        xs = [0, width // 4, width // 2, width - 1 - width // 4, width - 1]
        zs = [0, length // 2, length - 1]
        for x in xs:
            parts.append(fill_region(P(x, 1, 0), P(x + 1, base, 1), b(LOG)))
            parts.append(fill_region(P(x, 1, length - 1), P(x + 1, base, length), b(LOG)))
        for z in zs:
            parts.append(fill_region(P(0, 1, z), P(1, base, z + 1), b(LOG)))
            parts.append(fill_region(P(width - 1, 1, z), P(width, base, z + 1), b(LOG)))
        parts.append(fill_region(P(0, wall_height, 0), P(width, base, 1), b(LOG)))
        parts.append(fill_region(P(0, wall_height, length - 1), P(width, base, length), b(LOG)))
        parts.append(fill_region(P(0, wall_height, 1), P(1, base, length - 1), b(LOG)))
        parts.append(fill_region(P(width - 1, wall_height, 1), P(width, base, length - 1), b(LOG)))
    else:
        parts += [
            at(P(0, 1, 0), TimberFrameWall(width, wall_height, log = LOG, infill = infill)),
            at(P(0, 1, length - 1), TimberFrameWall(width, wall_height, log = LOG, infill = infill)),
            at(P(0, 1, 1), TimberFrameWall(length - 2, wall_height, log = LOG, infill = infill), rotation = 90),
            at(P(width - 1, 1, 1), TimberFrameWall(length - 2, wall_height, log = LOG, infill = infill), rotation = 90),
            at(P(2, 2, 0), Window()),
            at(P(width - 3, 2, 0), Window()),
            at(P(0, 2, length // 2 - 1), ShutteredWindow(shutter = SHUTTER), rotation = 90),
            at(P(width - 1, 2, length // 2 - 1), ShutteredWindow(shutter = SHUTTER), rotation = 270),
        ]
    return parts

def lantern(x, y, z):
    return place_block(P(x, y, z), b("minecraft:lantern"), phase = "fixture")

def house(width, length, wall_height, bed):
    dx = width // 2
    return base_parts(width, length, wall_height, PLASTER, False) + [
        at(P(dx, 1, length - 1), SingleDoor(material = DOOR)),
        at(P(1, 2, length - 1), Window()),
        at(P(width - 2, 2, length - 1), Window()),
        at(P(dx - 1, 1, 1), Fireplace(4)),
        at(P(1, 1, 1), Bed(material = bed)),
        at(P(width - 2, 1, 1), Chest()),
        at(P(width - 3, 1, length - 4), Table()),
        at(P(width - 3, 1, length - 3), Chair(stair = STAIR), rotation = 180),
        at(P(1, 1, length - 4), Carpet(2, 2, material = "minecraft:brown_carpet")),
        at(P(1, 1, length - 2), Barrel()),
        lantern(1, 2, length - 2),
    ]

def tavern(width, length, wall_height):
    dx = width // 2 - 1
    return base_parts(width, length, wall_height, PLASTER, False) + [
        at(P(dx, 1, length - 1), DoubleDoor(material = DOOR)),
        at(P(2, 2, length - 1), Window()),
        at(P(width - 3, 2, length - 1), Window()),
        at(P(dx, 1, 1), Fireplace(5)),
        at(P(1, 1, 3), KitchenCounter(4, top = "minecraft:spruce_slab")),
        at(P(1, 1, 1), Barrel()),
        at(P(2, 1, 1), Barrel()),
        at(P(3, 1, 1), Barrel()),
        lantern(1, 2, 1),
        lantern(3, 2, 1),
        at(P(width - 5, 1, 3), Bench(3, stair = STAIR)),
        at(P(width - 5, 1, 4), DiningTable(3, top = "minecraft:spruce_slab")),
        at(P(width - 5, 1, 5), Bench(3, stair = STAIR), rotation = 180),
        at(P(1, 1, length - 3), Bench(3, stair = STAIR)),
        at(P(1, 1, length - 2), DiningTable(3, top = "minecraft:spruce_slab")),
        at(P(width - 2, 1, length - 2), Barrel()),
        lantern(width - 2, 2, length - 2),
    ]

def workshop(width, length, wall_height):
    dx = width // 2
    return base_parts(width, length, wall_height, FOUND, False) + [
        at(P(dx - 1, 1, length - 1), DoubleDoor(material = DOOR)),
        at(P(1, 2, length - 1), Window()),
        at(P(width - 2, 2, length - 1), Window()),
        at(P(1, 1, 1), Furnace()),
        at(P(2, 1, 1), Furnace()),
        place_block(P(3, 1, 1), b("minecraft:blast_furnace"), phase = "fixture"),
        place_block(P(width - 4, 1, 1), b("minecraft:crafting_table"), phase = "fixture"),
        place_block(P(width - 3, 1, 1), b("minecraft:smithing_table"), phase = "fixture"),
        place_block(P(width - 2, 1, 1), b("minecraft:anvil"), phase = "fixture"),
        place_block(P(1, 1, length // 2), b("minecraft:grindstone", {"face": "floor"}), phase = "fixture"),
        at(P(width - 2, 1, length - 3), Barrel()),
        at(P(width - 2, 1, length - 2), Barrel()),
        lantern(width - 2, 2, length - 2),
        at(P(1, 1, length - 2), Chest()),
    ]

def market(width, length, wall_height):
    return base_parts(width, length, wall_height, PLASTER, True) + [
        at(P(2, 1, 1), MarketStall(canopy = "minecraft:red_wool")),
        at(P(width - 7, 1, 1), MarketStall(canopy = "minecraft:blue_wool")),
        at(P(1, 1, length - 2), HayBaleStack(3, 2, 1)),
        at(P(width - 2, 1, length - 2), Barrel()),
        at(P(width - 3, 1, length - 2), Barrel()),
        lantern(width - 2, 2, length - 2),
    ]

def VillageBuilding(kind = "house", width = 9, length = 8, wall_height = 5, bed = "minecraft:red_bed"):
    if kind == "tavern":
        parts = tavern(width, length, wall_height)
    elif kind == "workshop":
        parts = workshop(width, length, wall_height)
    elif kind == "market":
        parts = market(width, length, wall_height)
    else:
        parts = house(width, length, wall_height, bed)
    W = width + 2
    L = length + 2
    H = 1 + wall_height + (W + 1) // 2
    return component(
        name = "Village_" + kind,
        props = {"kind": kind, "width": width, "length": length, "wall_height": wall_height},
        min_size = [W, H, L],
        metadata = {"ground_level": 1},
        body = group(parts),
    )

def build(kind = "house", width = 9, length = 8, wall_height = 5, bed = "minecraft:red_bed"):
    return VillageBuilding(kind, width, length, wall_height, bed)
