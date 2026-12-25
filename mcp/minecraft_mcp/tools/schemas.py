"""
Tool schema definitions for the Minecraft MCP Server.

This module contains all tool schemas separated from their implementations.
Each schema defines the tool's name, description, and input parameters.
"""

from mcp.types import Tool, ToolAnnotations
from ..utils.starlark_models import BUILD_NAME_DESCRIPTION, GroundSpec, Placement, StarlarkResult
from ..utils.survey_models import SurveyResult
from ..utils.access_models import AccessResult
from .area_locks import AREA_LOCK_TOOLS, LOCK_ID_SCHEMA, LOCK_WRITE_TOOLS
from .markers import MARKER_TOOLS
from ..feedback import KINDS, MAX_DETAILS_CHARS, MAX_SUMMARY_CHARS, MAX_TOOLS, REF_KEYS, SEVERITIES

ANCHOR_DESCRIPTION = Placement.model_fields["anchor"].description
BUILD_NAME_SCHEMA = {"type": "string", "maxLength": 255, "description": BUILD_NAME_DESCRIPTION}


# World Tools
TOOL_GET_PLAYERS = Tool(
    name="get_players",
    description="Get list of all players currently online with their positions and rotations",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": []
    }
)

TOOL_GET_ENTITIES = Tool(
    name="get_entities",
    description="Get list of all available entity types that can be spawned",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": []
    }
)

_SPAWN_OPTION_PROPERTIES = {
    "custom_name": {"type": "string", "description": "Name tag text (max 64 chars); shown above the entity unless name_visible is false"},
    "name_visible": {"type": "boolean", "description": "Always show the name tag (default true when custom_name is set)"},
    "glowing": {"type": "boolean", "description": "Glowing outline visible through walls"},
    "silent": {"type": "boolean", "description": "Make no sounds"},
    "no_gravity": {"type": "boolean", "description": "Float in place"},
    "invulnerable": {"type": "boolean", "description": "Immune to damage (except /kill and the void)"},
    "no_ai": {"type": "boolean", "description": "Mobs only: frozen like a statue, never moves or attacks"},
    "persistent": {"type": "boolean", "description": "Mobs only: never despawns"},
    "baby": {"type": "boolean", "description": "Spawn as a baby (animals, zombies, piglins, villagers...)"},
    "fire_seconds": {"type": "integer", "minimum": 0, "maximum": 600, "description": "Set on fire for this many seconds"},
    "yaw": {"type": "number", "description": "Facing in degrees: 0=south, 90=west, 180=north, -90=east"},
    "pitch": {"type": "number", "minimum": -90, "maximum": 90, "description": "Head pitch in degrees (negative looks up)"},
    "velocity": {
        "type": "object",
        "description": "Launch velocity in blocks/tick (each component within +/-10; y=1 is a big hop)",
        "properties": {"x": {"type": "number"}, "y": {"type": "number"}, "z": {"type": "number"}},
    },
    "max_health": {"type": "number", "minimum": 1, "maximum": 1024, "description": "Max health in half-hearts (spawns at full health)"},
    "health": {"type": "number", "minimum": 1, "maximum": 1024, "description": "Current health in half-hearts"},
    "equipment": {
        "type": "object",
        "description": "Item id per slot, e.g. {\"mainhand\": \"minecraft:diamond_sword\", \"head\": \"minecraft:carved_pumpkin\"}. "
                       "Slots: mainhand, offhand, head, chest, legs, feet, body (horse/wolf armor), saddle. "
                       "Armor stands get arms when given a mainhand or offhand item. "
                       "Slots the entity cannot use are reported as ignored.",
        "propertyNames": {"enum": ["mainhand", "offhand", "head", "chest", "legs", "feet", "body", "saddle"]},
        "additionalProperties": {"type": "string"},
    },
    "drop_equipment": {"type": "boolean", "description": "Let mobs drop the given gear on death (default false)"},
    "effects": {
        "type": "array",
        "maxItems": 16,
        "description": "Status effects, e.g. [{\"id\": \"minecraft:speed\", \"amplifier\": 1}]",
        "items": {
            "type": "object",
            "properties": {
                "id": {"type": "string", "description": "Effect id, e.g. minecraft:speed, minecraft:invisibility, minecraft:levitation, minecraft:strength"},
                "duration_seconds": {"type": "integer", "minimum": 1, "maximum": 3600, "description": "Default 30"},
                "amplifier": {"type": "integer", "minimum": 0, "maximum": 9, "description": "0 = level I, 1 = level II..."},
                "particles": {"type": "boolean", "description": "Show effect particles (default true)"},
            },
            "required": ["id"],
        },
    },
    "variant": {
        "type": "string",
        "description": "Mob variant. Cat: tabby, black, red, siamese, british_shorthair, calico, persian, ragdoll, white, jellie, all_black. "
                       "Wolf: pale, woods, ashen, black, chestnut, rusty, spotted, striped, snowy. Frog: temperate, warm, cold. "
                       "Pig/cow/chicken: temperate, warm, cold. Fox: red, snow. Parrot: red_blue, blue, green, yellow_blue, gray. "
                       "Rabbit: brown, white, black, white_splotched, gold, salt, evil. Axolotl: lucy, wild, gold, cyan, blue. "
                       "Llama: creamy, white, brown, gray. Horse: white, creamy, chestnut, brown, black, gray, dark_brown. "
                       "Mooshroom: red, brown. Salmon: small, medium, large. Villager/zombie villager biome type: "
                       "plains, desert, jungle, savanna, snow, swamp, taiga.",
    },
    "color": {"type": "string", "description": "Dye color (white, orange, magenta, light_blue, yellow, lime, pink, gray, light_gray, cyan, purple, blue, brown, green, red, black) "
                                              "for sheep wool, wolf/cat collar (visible when tamed), or tropical fish body"},
    "profession": {"type": "string", "description": "Villager / zombie villager profession: armorer, butcher, cartographer, cleric, farmer, fisherman, "
                                                   "fletcher, leatherworker, librarian, mason, nitwit, shepherd, toolsmith, weaponsmith"},
    "villager_level": {"type": "integer", "minimum": 1, "maximum": 5, "description": "Villager level (1 novice .. 5 master)"},
    "size": {"type": "integer", "minimum": 1, "maximum": 16, "description": "Slime / magma cube size (vanilla max 4)"},
    "charged": {"type": "boolean", "description": "Creeper: charged (blue aura, bigger explosion)"},
    "tamed_by": {"type": "string", "description": "Online player name to own a wolf, cat, parrot, horse, donkey, llama..."},
    "passengers": {
        "type": "array",
        "description": "Entities riding this one. Each passenger can have its own options and passengers, so stacks "
                       "(mob towers, chicken jockeys) are possible. Max depth 8.",
        "items": {
            "type": "object",
            "properties": {
                "entity_type": {"type": "string", "description": "Passenger entity type, e.g. minecraft:zombie (use options.baby for a baby zombie)"},
                "options": {"type": "object", "description": "Same fields as the top-level options, including nested passengers"},
            },
            "required": ["entity_type"],
        },
    },
}

TOOL_SPAWN_ENTITY = Tool(
    name="spawn_entity",
    description=(
        "Spawn one or more entities, optionally customised. Options can name, equip, buff, recolour, freeze, "
        "launch or stack them. Ideas: a glowing named cat with variant 'black' and a red collar; a charged creeper "
        "with no_ai as a statue; a zombie in diamond armor with speed II; minecraft:spider count 3 with a skeleton "
        "passenger (spider jockeys); a chicken with a baby zombie passenger (chicken jockey); a 5-high tower of "
        "nested passengers; a master librarian villager. Options that do not apply to an entity type are listed "
        "as ignored rather than failing. Max 32 roots and 64 entities per call."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "entity_type": {
                "type": "string",
                "description": "Entity type (e.g., 'minecraft:zombie', 'minecraft:cow')"
            },
            "x": {
                "type": "number",
                "description": "X coordinate (east positive, west negative). A whole number means the centre of that block; a fractional one is used exactly"
            },
            "y": {
                "type": "number", 
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "number",
                "description": "Z coordinate (south positive, north negative). Whole and fractional numbers work as for x"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "count": {
                "type": "integer",
                "minimum": 1,
                "maximum": 32,
                "description": "How many to spawn (default 1); extras are scattered around the point"
            },
            "spread": {
                "type": "number",
                "minimum": 0,
                "maximum": 16,
                "description": "Scatter radius in blocks when count > 1 (default 2)"
            },
            "options": {
                "type": "object",
                "description": "Customisation applied to every spawned entity",
                "properties": _SPAWN_OPTION_PROPERTIES,
            },
        },
        "required": ["entity_type", "x", "y", "z"]
    }
)


# Block Tools
TOOL_SET_BLOCKS = Tool(
    name="set_blocks",
    description="Set blocks in the world using a 3D array of block objects with optional block states. Remember to set any non default states needed.",
    inputSchema={
        "type": "object",
        "properties": {
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "blocks": {
                "type": "array",
                "description": "3D array of block objects (use null for no change). Each block object has blockName and optional blockStates. The array should be x, y, z, where y is height.",
                "items": {
                    "type": "array",
                    "items": {
                        "type": "array",
                        "items": {
                            "oneOf": [
                                {"type": "null"},
                                {
                                    "type": "object",
                                    "properties": {
                                        "blockName": {
                                            "type": "string",
                                            "description": "Block identifier (e.g., 'minecraft:oak_door')"
                                        },
                                        "blockStates": {
                                            "type": "object",
                                            "description": "Optional block state properties (e.g., {'facing': 'north', 'open': 'false'})",
                                            "additionalProperties": {"type": "string"}
                                        }
                                    },
                                    "required": ["blockName"]
                                }
                            ]
                        }
                    }
                }
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["start_x", "start_y", "start_z", "blocks"]
    }
)

TOOL_GET_BLOCKS_CHUNK = Tool(
    name="get_blocks_chunk",
    description="Get a chunk of blocks from the world. Maximum 125 total blocks (e.g., 5x5x5). Sign text is returned in 'signs' (position, front_lines, back_lines), so use this to read signs.",
    inputSchema={
        "type": "object",
        "properties": {
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "size_x": {
                "type": "integer",
                "description": "Size in X dimension (max 64)"
            },
            "size_y": {
                "type": "integer",
                "description": "Size in Y dimension (max 64)"
            },
            "size_z": {
                "type": "integer",
                "description": "Size in Z dimension (max 64)"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["start_x", "start_y", "start_z", "size_x", "size_y", "size_z"]
    }
)

TOOL_FILL_BOX = Tool(
    name="fill_box",
    description="Fill a cuboid/box with a specific block type between two coordinates. Can also be used to clear space by filling with minecraft:air.",
    inputSchema={
        "type": "object",
        "properties": {
            "x1": {
                "type": "integer",
                "description": "First corner X coordinate (east positive, west negative)"
            },
            "y1": {
                "type": "integer",
                "description": "First corner Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z1": {
                "type": "integer",
                "description": "First corner Z coordinate (south positive, north negative)"
            },
            "x2": {
                "type": "integer",
                "description": "Second corner X coordinate (east positive, west negative)"
            },
            "y2": {
                "type": "integer",
                "description": "Second corner Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z2": {
                "type": "integer",
                "description": "Second corner Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Block type identifier (e.g., 'minecraft:stone', 'minecraft:oak_wood'). 'minecraft:air' can be used to clear an area."
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "notify_neighbors": {
                "type": "boolean",
                "description": "Whether to notify neighboring blocks of changes (default: false). Enable for redstone or physics-dependent blocks.",
                "default": False
            }
        },
        "required": ["x1", "y1", "z1", "x2", "y2", "z2", "block_type"]
    }
)

TOOL_SURVEY_SITE = Tool(
    name="survey_site",
    description=(
        "Survey a chosen footprint in one read-only call: ground below vegetation, elevation/slope, "
        "water/lava/vegetation coverage, balanced-grading walking-plane Y and estimated cut/fill, "
        "plus reservation and recorded-build overlaps. Pass your own lock_id to leave your reservation out of the "
        "overlaps and check that it covers the footprint. Inclusive corners; maximum 10000 columns. "
        "Requires already-loaded chunks and a dimension without a ceiling. Scans at most 64 blocks "
        "down from each surface. Logs/leaves may be construction and roofs may count as ground. "
        "Does not reserve land or guarantee it is unused. Returns compact statistics, not a grid."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            **{key: {"type": "integer", "minimum": -2147483648, "maximum": 2147483647}
               for key in ("x1", "z1", "x2", "z2")},
            "world": {"type": "string", "default": "minecraft:overworld"},
            "lock_id": {"type": "string", "minLength": 1,
                        "description": ("Your own reservation's token (from acquire_area_lock): reported separately "
                                        "instead of as an overlap. Read-only: does not renew it.")},
        },
        "required": ["x1", "z1", "x2", "z2"],
        "additionalProperties": False,
    },
    outputSchema=SurveyResult.model_json_schema(),
)

_INT32 = {"type": "integer", "minimum": -2147483648, "maximum": 2147483647}

TOOL_FIND_PLOT = Tool(
    name="find_plot",
    description=(
        "Find where to build: rank sites for a width x length footprint inside a search area (up to 65,536 "
        "columns, e.g. 256x256) by how much earth must move to level them, skipping water, lava, unresolved "
        "ground, recorded builds and reservations (with clearance). Each plot gives its bounds, walking Y (median "
        "dry ground: the y to place at), cut/fill, max step, vegetation, and the exact placement x/y/z/rotation; "
        "plots never overlap, so the list doubles as sites for several buildings. Tries the footprint rotated too "
        "(rotated plots place with CLOCKWISE_90). Only loaded chunks are searched; unloaded parts are skipped "
        "and reported. Read-only: reserves nothing. Follow with render_region(proposed=...) and acquire_area_lock."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            **{key: dict(_INT32, description="Search area corner (inclusive)") for key in ("x1", "z1", "x2", "z2")},
            "width": {"type": "integer", "minimum": 1, "maximum": 10000, "description": "Footprint X extent (unrotated)"},
            "length": {"type": "integer", "minimum": 1, "maximum": 10000, "description": "Footprint Z extent (unrotated)"},
            "world": {"type": "string", "default": "minecraft:overworld"},
            "allow_rotation": {"type": "boolean", "default": True, "description": "Also try the footprint turned 90 degrees"},
            "max_relief": {"type": "integer", "minimum": 0, "description": "Highest minus lowest ground allowed in a plot (default: no limit)"},
            "max_step": {"type": "integer", "minimum": 0, "description": "Largest height jump between adjacent columns allowed (default: no limit)"},
            "max_water": {"type": "number", "minimum": 0, "maximum": 1, "default": 0, "description": "Fraction of columns with water allowed"},
            "clearance": {"type": "integer", "minimum": 0, "maximum": 32, "default": 2, "description": "Columns kept free around builds and reservations"},
            "limit": {"type": "integer", "minimum": 1, "maximum": 20, "default": 5},
            "avoid_builds": {"type": "boolean", "default": True},
            "avoid_reservations": {"type": "boolean", "default": True},
            "lock_id": {"type": "string", "minLength": 1, "description": "Your own reservation's token: its land counts as free. Read-only; does not renew it."},
        },
        "required": ["x1", "z1", "x2", "z2", "width", "length"],
        "additionalProperties": False,
    },
)

TOOL_RENDER_REGION = Tool(
    name="render_region",
    description=(
        "See what is actually in the world: render a placed build in context (build_id, widened by a margin so "
        "terrain and neighbours show) or any cuboid, with the same renderer as get_starlark_preview. Use it after "
        "place_starlark_structure, place_schematic, revise_build or block edits to check how a build sits on the "
        "terrain, seams with neighbours, and interiors. The default 'sheet' is one labelled image (about 600 "
        "tokens): iso from the south-east, top-down plan (north up) and the four elevations. view='floors' gives "
        "a plan of every detected storey; cut_y/cut_x/cut_z (WORLD coordinates) slice it open. A single "
        "top/side/section view is framed like map_terrain's maps, with a world-coordinate grid and (top) spot "
        "heights, so positions can be read off it. 'proposed' previews a placement BEFORE making it: a Starlark "
        "artifact_id or schematic_id at the x/y/z/rotation you would pass to place_starlark_structure or "
        "place_schematic (same offsets), overlaid on the live site exactly as the placement would write it, so you "
        "can check terrain fit, buried or floating foundations and clashes with neighbours, then adjust and "
        "re-render. Read-only; only "
        "already-loaded chunks can be rendered; at most 1,000,000 blocks. Needs the starlark service."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Recorded build to render with its surroundings (instead of a cuboid)"},
            "proposed": {
                "type": "object",
                "description": ("Preview a placement that has not been made: the structure is overlaid on its site "
                                "(footprint widened by margin/below/above). Give instead of build_id or a cuboid"),
                "properties": {
                    "artifact_id": {"type": "string", "description": "Compiled Starlark artifact (slk_...)"},
                    "schematic_id": {"type": "string", "description": "Catalog schematic"},
                    **{key: dict(_INT32, description="Placement position, as for the place tool")
                       for key in ("x", "y", "z")},
                    "rotation": {"type": "string", "enum": ["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"],
                                 "default": "NONE"},
                    "anchor": {"type": "string", "enum": ["origin", "corner"], "default": "origin",
                               "description": ANCHOR_DESCRIPTION},
                    "apply_offset": {"type": "boolean", "default": True,
                                     "description": ("Apply the artifact's y_offset / the schematic's ground offset, "
                                                     "like the place tools' apply_y_offset / apply_ground_offset")},
                },
                "required": ["x", "y", "z"],
                "additionalProperties": False,
            },
            **{key: dict(_INT32, description="Cuboid corner (inclusive); give all six instead of build_id")
               for key in ("x1", "y1", "z1", "x2", "y2", "z2")},
            "world": {"type": "string", "default": "minecraft:overworld"},
            "margin": {"type": "integer", "minimum": 0, "maximum": 32, "default": 6,
                       "description": "With build_id or proposed: blocks of surroundings on each horizontal side"},
            "below": {"type": "integer", "minimum": 0, "maximum": 32, "default": 3,
                      "description": "With build_id or proposed: blocks of ground under the build's lowest block"},
            "above": {"type": "integer", "minimum": 0, "maximum": 32,
                      "description": ("With build_id or proposed: blocks over the build's highest block. When "
                                      "omitted: 4, raised (by up to 32 more, within the volume cap) to the highest "
                                      "block in the region's columns so neighbouring roofs are not cut off. Pass it "
                                      "to fix the top")},
            "view": {
                "type": "string",
                "enum": ["sheet", "iso", "top", "north", "south", "east", "west", "section", "floors"],
                "default": "sheet",
                "description": ("sheet = all views in one image (or cutaway + section with a cut); section needs "
                                "a cut; floors = plan of each storey"),
            },
            "cut_y": dict(_INT32, description="World Y to slice at; removes everything above (floor + 2 cuts through doors and furniture)"),
            "cut_x": dict(_INT32, description="World X to slice at; removes everything east of it"),
            "cut_z": dict(_INT32, description="World Z to slice at; removes everything south of it"),
            "max_px": {"type": "integer", "minimum": 64, "maximum": 1024,
                       "description": "Longest edge for a single view (default 768), or tile size for a sheet (default 256)"},
            "annotate": {"type": "boolean", "default": True,
                         "description": ("Frame single top/side/section views like a map: coordinate grid, scale "
                                         "bar and (top view) spot heights. false = bare image")},
        },
        "additionalProperties": False,
    },
)

_ACCESS_POINT = {"type": "object", "properties": {k: {"type": "integer"} for k in ("x", "y", "z")}, "required": ["x", "y", "z"], "additionalProperties": False}

TOOL_CHECK_ACCESS = Tool(
    name="check_access",
    description=(
        "Read-only path check for placed structures: can a player walk from a start position (e.g. a road or path "
        "outside) to named targets (inside the door, the second floor, a balcony), and which standing areas of a "
        "region are reachable. Positions are FEET positions (the air block a player stands in, one above the floor "
        "block); a floor-block Y is adjusted up automatically. Give a target a 'via' (the doorway's lower block) to "
        "require the route to use that entrance. 'map' (a build_id or a cuboid) floods from the start and reports "
        "reachable positions per Y level plus unreached groups, indoor first: an indoor group on an upper level "
        "means that floor has no working stairs/ladder. The default player profile walks, jumps 1 block, climbs "
        "stairs, slabs and ladders/vines/scaffolding, drops up to 3, swims, and opens wooden doors/trapdoors/gates "
        "(doors='all' also iron, 'none' only already-open ones). profile='villager' uses vanilla mob pathfinding "
        "(no ladders; targets only). 'unknown' means the search ran out of nodes or hit unloaded chunks. "
        "Chunks holding the start, targets and map must be loaded. An estimate, not a guarantee."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "start": {**_ACCESS_POINT, "description": "Feet position to start from, outside the building"},
            "targets": {
                "type": "array", "maxItems": 16,
                "items": {
                    "type": "object",
                    "properties": {
                        "name": {"type": "string", "description": "Label, e.g. 'front door', 'floor 2'"},
                        "x": {"type": "integer"}, "y": {"type": "integer"}, "z": {"type": "integer"},
                        "via": {**_ACCESS_POINT, "description": "Doorway (lower door block) the route must pass through"},
                    },
                    "required": ["x", "y", "z"],
                    "additionalProperties": False,
                },
            },
            "map": {
                "type": "object",
                "description": "Reachability map region: {build_id} of a recorded build, or inclusive x1,y1,z1,x2,y2,z2 "
                               "(at most 256 per side and 250000 cells). Player profile only.",
                "properties": {"build_id": {"type": "string"},
                               **{k: {"type": "integer"} for k in ("x1", "y1", "z1", "x2", "y2", "z2")}},
                "additionalProperties": False,
            },
            "profile": {"type": "string", "enum": ["player", "villager"], "default": "player"},
            "doors": {"type": "string", "enum": ["wooden", "all", "none"], "default": "wooden"},
            "max_nodes": {"type": "integer", "minimum": 1, "maximum": 200000, "default": 50000},
            "margin": {"type": "integer", "minimum": 0, "maximum": 64, "default": 16,
                       "description": "Blocks of padding around start/targets/map that the search may use"},
            "include_route": {"type": "boolean", "default": False,
                              "description": "Return each reachable target's route as turn points"},
            "world": {"type": "string", "default": "minecraft:overworld"},
        },
        "required": ["start"],
        "additionalProperties": False,
    },
    outputSchema=AccessResult.model_json_schema(),
)

TOOL_GET_HEIGHTMAP = Tool(
    name="get_heightmap",
    description="Get heightmap values for an inclusive area as compact text: one line per Z (north first, labelled with its world z), values west to east in groups of 10 separated by '|', with the world x where each group starts. Each value is first-air Y above the surface selected by heightmap_type, not necessarily safe walking ground (e.g. treetops or water). Use survey_site for compact ground assessment and map_terrain to see the terrain.",
    inputSchema={
        "type": "object",
        "properties": {
            "x1": {
                "type": "integer",
                "description": "First corner X coordinate (east positive, west negative)"
            },
            "z1": {
                "type": "integer",
                "description": "First corner Z coordinate (south positive, north negative)"
            },
            "x2": {
                "type": "integer",
                "description": "Second corner X coordinate (east positive, west negative)"
            },
            "z2": {
                "type": "integer",
                "description": "Second corner Z coordinate (south positive, north negative)"
            },
            "heightmap_type": {
                "type": "string",
                "description": "Type of heightmap to generate",
                "enum": ["WORLD_SURFACE", "MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR"],
                "default": "WORLD_SURFACE"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x1", "z1", "x2", "z2"]
    }
)

TOOL_SUMMARIZE_HEIGHTMAP = Tool(
    name="summarize_heightmap",
    description="Get a summarized terrain analysis for a rectangular heightmap area, including basic elevation statistics for quick assessment.",
    inputSchema={
        "type": "object",
        "properties": {
            "x1": {
                "type": "integer",
                "description": "First corner X coordinate (east positive, west negative)"
            },
            "z1": {
                "type": "integer",
                "description": "First corner Z coordinate (south positive, north negative)"
            },
            "x2": {
                "type": "integer",
                "description": "Second corner X coordinate (east positive, west negative)"
            },
            "z2": {
                "type": "integer",
                "description": "Second corner Z coordinate (south positive, north negative)"
            },
            "heightmap_type": {
                "type": "string",
                "description": "Type of heightmap to generate",
                "enum": ["WORLD_SURFACE", "MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR"],
                "default": "WORLD_SURFACE"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x1", "z1", "x2", "z2"]
    }
)

TOOL_MAP_TERRAIN = Tool(
    name="map_terrain",
    description=(
        "First choice for reading a site's terrain. Returns two top-down PNG maps (north up, "
        "+X east to the right) with world-coordinate grid labels: a greyscale relief map with "
        "labelled contour lines and spot heights (lighter = higher, water tinted blue), and a "
        "surface-material map (water, sand, grass, trees, stone, snow, farm, path, plus built "
        "blocks split into 'building' when raised above nearby natural ground and 'paving' when "
        "within 1 block of it) with a legend. A text summary gives bounds, scale, Y min/median/max and material coverage. "
        "Heights are standing Y (first air above the surface). Maximum 10000 columns. Use "
        "MOTION_BLOCKING_NO_LEAVES to see the ground under trees."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "x1": {"type": "integer", "description": "First corner X coordinate (east positive, west negative)"},
            "z1": {"type": "integer", "description": "First corner Z coordinate (south positive, north negative)"},
            "x2": {"type": "integer", "description": "Second corner X coordinate (east positive, west negative)"},
            "z2": {"type": "integer", "description": "Second corner Z coordinate (south positive, north negative)"},
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "heightmap_type": {
                "type": "string",
                "description": "Surface used for heights and the top block",
                "enum": ["WORLD_SURFACE", "MOTION_BLOCKING", "MOTION_BLOCKING_NO_LEAVES", "OCEAN_FLOOR"],
                "default": "WORLD_SURFACE"
            },
            "layers": {
                "type": "array",
                "description": "Which maps to return (default both)",
                "items": {"type": "string", "enum": ["relief", "surface"]},
                "minItems": 1,
                "uniqueItems": True
            },
            "px_per_block": {
                "type": "integer",
                "description": "Pixels per block (1-16). Default fits the map to about 768 px.",
                "minimum": 1,
                "maximum": 16
            },
            "contour_interval": {
                "type": "integer",
                "description": "Blocks between contour lines (1-100). Default picks 1/2/5/10/20/50 from the height range.",
                "minimum": 1,
                "maximum": 100
            }
        },
        "required": ["x1", "z1", "x2", "z2"],
        "additionalProperties": False
    }
)

TOOL_SMOOTH_TERRAIN = Tool(
    name="smooth_terrain",
    description=(
        "Reshape a region's natural ground for a build site instead of flattening it with fill_box. "
        "Always call with dry_run=true first: it writes nothing and returns before/after relief maps "
        "plus a change map (blue raised, red lowered) and cut/fill numbers. Then repeat without dry_run "
        "to apply. Methods: 'bilateral' smooths bumps but keeps cliffs and terraces (good default); "
        "'gaussian' gives soft rolling ground; 'median' removes spikes, pillars and pits while keeping "
        "ridge lines; 'pad' makes a flat footprint at pad.y and eases the surroundings into it over "
        "pad.blend blocks (the region must include that blend zone). "
        "All vegetation (trees, plants, snow layers) in the region is cleared. Buildings, paths, "
        "farmland, water, lava and ice are masked: they and their neighbouring columns are never "
        "changed. Edges are feathered so the result joins the terrain outside. Writes are snapshotted: "
        "the response's build_id works with undo_build/redo_build. Maximum 10000 columns; chunks must "
        "be loaded. Heights are standing Y (first air above the ground), as in survey_site."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "x1": {"type": "integer", "description": "First corner X of the region (inclusive)"},
            "z1": {"type": "integer", "description": "First corner Z of the region (inclusive)"},
            "x2": {"type": "integer", "description": "Second corner X of the region (inclusive)"},
            "z2": {"type": "integer", "description": "Second corner Z of the region (inclusive)"},
            "method": {"type": "string", "enum": ["bilateral", "gaussian", "median", "pad"]},
            "world": {"type": "string", "description": "World name (default minecraft:overworld)"},
            "sigma": {"type": "number", "minimum": 0.5, "maximum": 5,
                      "description": "gaussian/bilateral: spatial spread in blocks (default 2). Larger = broader smoothing."},
            "sigma_range": {"type": "number", "minimum": 0.25, "maximum": 32,
                            "description": "bilateral: height difference in blocks that still counts as the same surface "
                                           "(default 2). Steps much bigger than this are kept."},
            "radius": {"type": "integer", "minimum": 1, "maximum": 8,
                       "description": "median: window radius in blocks (default 2)"},
            "iterations": {"type": "integer", "minimum": 1, "maximum": 5,
                           "description": "gaussian/bilateral/median: passes (default 1)"},
            "pad": {
                "type": "object",
                "description": "pad method only: flat footprint (inclusive world corners) inside the region",
                "properties": {
                    "y": {"type": "integer", "description": "Standing Y of the pad (first air above the new ground)"},
                    "x1": {"type": "integer"}, "z1": {"type": "integer"},
                    "x2": {"type": "integer"}, "z2": {"type": "integer"},
                    "blend": {"type": "integer", "minimum": 0, "maximum": 32,
                              "description": "Blocks over which the surroundings ease into the pad (default 6)"}
                },
                "required": ["y", "x1", "z1", "x2", "z2"],
                "additionalProperties": False
            },
            "strength": {"type": "number", "exclusiveMinimum": 0, "maximum": 1,
                         "description": "Fraction of the change to apply (default 1). Pad footprints always reach full strength."},
            "feather": {"type": "integer", "minimum": 0, "maximum": 32,
                        "description": "Blocks over which the effect fades in from the region edge (default 3, pad 0)"},
            "max_change": {"type": "integer", "minimum": 1, "maximum": 64,
                           "description": "Largest cut or fill per column in blocks (default 16)"},
            "dry_run": {"type": "boolean", "default": False,
                        "description": "Plan and return preview images without writing"},
            "px_per_block": {"type": "integer", "minimum": 1, "maximum": 16,
                             "description": "Dry-run map scale (default fits about 768 px)"},
            "contour_interval": {"type": "integer", "minimum": 1, "maximum": 100,
                                 "description": "Dry-run contour spacing (default automatic)"}
        },
        "required": ["x1", "z1", "x2", "z2", "method"],
        "additionalProperties": False
    }
)

# Message Tools
TOOL_BROADCAST_MESSAGE = Tool(
    name="broadcast_message",
    description="Send a message to all players on the server",
    inputSchema={
        "type": "object",
        "properties": {
            "message": {
                "type": "string",
                "description": "Message text to send to all players"
            },
            "action_bar": {
                "type": "boolean",
                "description": "If true, shows message in action bar above hotbar. If false, shows in chat",
                "default": False
            }
        },
        "required": ["message"]
    }
)

TOOL_SEND_MESSAGE_TO_PLAYER = Tool(
    name="send_message_to_player",
    description="Send a message to a specific player",
    inputSchema={
        "type": "object",
        "properties": {
            "message": {
                "type": "string",
                "description": "Message text to send to the player"
            },
            "player_uuid": {
                "type": "string",
                "description": "Player's UUID (takes priority over name if both provided)"
            },
            "player_name": {
                "type": "string",
                "description": "Player's name (used if UUID not provided)"
            },
            "action_bar": {
                "type": "boolean",
                "description": "If true, shows message in action bar above hotbar. If false, shows in chat",
                "default": False
            }
        },
        "required": ["message"]
    }
)


# Prefab Tools
TOOL_PLACE_NBT_STRUCTURE = Tool(
    name="place_nbt_structure",
    description="Place an NBT structure file at specified coordinates in the world. Records a build whose pre-placement terrain can be restored with undo_build; use dry_run first to see what would be overwritten.",
    inputSchema={
        "type": "object",
        "properties": {
            "nbt_file_data": {
                "type": "string",
                "description": "Base64-encoded NBT structure file data"
            },
            "filename": {
                "type": "string",
                "description": "Original filename of the NBT structure (for reference)"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate to place structure (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate to place structure (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate to place structure (south positive, north negative)"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "rotation": {
                "type": "string",
                "description": "Structure rotation (optional, defaults to NONE)",
                "enum": ["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"],
                "default": "NONE"
            },
            "include_entities": {
                "type": "boolean",
                "description": "Whether to include entities from the NBT structure (default: true)",
                "default": True
            },
            "replace_blocks": {
                "type": "boolean",
                "description": "Whether to replace existing blocks (default: true)",
                "default": True
            },
            "dry_run": {
                "type": "boolean",
                "description": "Only report what the placement would overwrite (by category, carved-to-air count, overlapping reservations/builds); the world is not changed",
                "default": False
            }
        },
        "required": ["nbt_file_data", "filename", "x", "y", "z"]
    }
)

TOOL_PLACE_DOOR_LINE = Tool(
    name="place_door_line",
    description="Place a line of doors with specified width, facing direction, and properties. Can do single doors.",
    inputSchema={
        "type": "object",
        "properties": {
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "width": {
                "type": "integer",
                "description": "Number of doors to place in a row (default: 1)",
                "default": 1,
                "minimum": 1
            },
            "facing": {
                "type": "string",
                "description": "Direction the doors should face",
                "enum": ["north", "south", "east", "west"]
            },
            "block_type": {
                "type": "string",
                "description": "Door block type (e.g., 'minecraft:oak_door', 'minecraft:iron_door')",
                "default": "minecraft:oak_door"
            },
            "hinge": {
                "type": "string",
                "description": "Door hinge position",
                "enum": ["left", "right"],
                "default": "left"
            },
            "double_doors": {
                "type": "boolean",
                "decription": "Whether to alternate door hinges so they pair up to double doors",
                "default": False
            },
            "open": {
                "type": "boolean",
                "description": "Whether doors start in open position",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["start_x", "start_y", "start_z", "facing", "block_type"]
    }
)

TOOL_PLACE_STAIRS = Tool(
    name="place_stairs",
    description="Build a wide staircase between two points with automatically calculated stair block facing",
    inputSchema={
        "type": "object",
        "properties": {
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "end_x": {
                "type": "integer",
                "description": "Ending X coordinate (east positive, west negative)"
            },
            "end_y": {
                "type": "integer",
                "description": "Ending Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "end_z": {
                "type": "integer",
                "description": "Ending Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Base block type for solid sections (e.g., 'minecraft:oak_planks')",
                "default": "minecraft:stone"
            },
            "stair_type": {
                "type": "string",
                "description": "Stair block type (e.g., 'minecraft:oak_stairs')",
                "default": "minecraft:stone_stairs"
            },
            "staircase_direction": {
                "type": "string",
                "description": "Orientation of the staircase structure (determines width calculation). Only the axis is used; staircase facing is automatically set based on ascending/descending.",
                "enum": ["north", "south", "east", "west"]
            },
            "fill_support": {
                "type": "boolean",
                "description": "Whether to fill underneath the staircase for support",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["start_x", "start_y", "start_z", "end_x", "end_y", "end_z", "block_type", "stair_type", "staircase_direction"]
    }
)

TOOL_PLACE_WINDOW_PANE_WALL = Tool(
    name="place_window_pane_wall",
    description="Create a vertical wall of window panes between two points with automatic connection states",
    inputSchema={
        "type": "object",
        "properties": {
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "end_x": {
                "type": "integer",
                "description": "Ending X coordinate (east positive, west negative)"
            },
            "end_z": {
                "type": "integer",
                "description": "Ending Z coordinate (south positive, north negative)"
            },
            "height": {
                "type": "integer",
                "description": "Height of the window pane wall in blocks",
                "minimum": 1
            },
            "block_type": {
                "type": "string",
                "description": "Pane block type (e.g., 'minecraft:glass_pane', 'minecraft:iron_bars')",
                "default": "minecraft:glass_pane"
            },
            "waterlogged": {
                "type": "boolean",
                "description": "Whether the panes should be waterlogged",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["start_x", "start_y", "start_z", "end_x", "end_z", "height", "block_type"]
    }
)

TOOL_PLACE_TORCH = Tool(
    name="place_torch",
    description="Place a single torch (ground or wall-mounted) at specified coordinates. For wall torches, facing can be auto-detected or manually specified. Note, wall torches are in the block next to the wall they are attachd to.",
    inputSchema={
        "type": "object",
        "properties": {
            "x": {
                "type": "integer",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Torch type (e.g., 'minecraft:torch' for ground, 'minecraft:wall_torch' for wall-mounted, 'minecraft:soul_wall_torch', 'minecraft:redstone_wall_torch')",
                "default": "minecraft:wall_torch"
            },
            "facing": {
                "type": "string",
                "description": "For wall torches: direction the torch faces OUT from the wall (north/south/east/west). If not provided, auto-detects based on adjacent solid blocks.",
                "enum": ["north", "south", "east", "west"]
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x", "y", "z", "block_type"]
    }
)

TOOL_PLACE_SIGN = Tool(
    name="place_sign",
    description="Place a single sign (wall, standing or hanging) with custom text on front and back. Supports glowing text.",
    inputSchema={
        "type": "object",
        "properties": {
            "x": {
                "type": "integer",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Sign type (e.g., 'minecraft:oak_wall_sign' for wall, 'minecraft:oak_sign' for standing, 'minecraft:oak_hanging_sign' under a block, 'minecraft:oak_wall_hanging_sign' on a bracket beside a wall). Hanging signs fit fewer characters per line.",
                "default": "minecraft:oak_wall_sign"
            },
            "front_lines": {
                "type": "array",
                "description": "Array of 0-4 text lines for the front of the sign",
                "items": {"type": "string"},
                "maxItems": 4
            },
            "back_lines": {
                "type": "array",
                "description": "Array of 0-4 text lines for the back of the sign (optional)",
                "items": {"type": "string"},
                "maxItems": 4
            },
            "facing": {
                "type": "string",
                "description": "For wall signs: direction the sign faces OUT from the wall (north/south/east/west). Wall hanging signs face along the wall instead, so the wall is to their left or right. If not provided, auto-detects based on adjacent solid blocks.",
                "enum": ["north", "south", "east", "west"]
            },
            "rotation": {
                "type": "integer",
                "description": "For standing and ceiling hanging signs: rotation angle 0-15 (0=south, 4=west, 8=north, 12=east). Default: 0",
                "minimum": 0,
                "maximum": 15,
                "default": 0
            },
            "glowing": {
                "type": "boolean",
                "description": "Whether the sign text should glow (visible in darkness)",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x", "y", "z", "block_type"]
    }
)

TOOL_PLACE_LADDER = Tool(
    name="place_ladder",
    description="Place a vertical ladder structure at specified coordinates with automatic attachment validation",
    inputSchema={
        "type": "object",
        "properties": {
            "x": {
                "type": "integer",
                "description": "X coordinate for ladder base (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate for ladder base (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate for ladder base (south positive, north negative)"
            },
            "height": {
                "type": "integer",
                "description": "Number of ladder blocks to place vertically",
                "minimum": 1
            },
            "block_type": {
                "type": "string",
                "description": "Ladder block type (e.g., 'minecraft:ladder')",
                "default": "minecraft:ladder"
            },
            "facing": {
                "type": "string",
                "description": "Direction the ladder faces (north/south/east/west). If not provided, auto-detects based on adjacent solid blocks for attachment.",
                "enum": ["north", "south", "east", "west"]
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x", "y", "z", "height"]
    }
)


# System Tools
TOOL_TELEPORT_PLAYER = Tool(
    name="teleport_player",
    description="Teleport a player to specified coordinates with optional rotation and dimension",
    inputSchema={
        "type": "object",
        "properties": {
            "player_name": {
                "type": "string",
                "description": "Name of the player to teleport"
            },
            "x": {
                "type": "number",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "number",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "number",
                "description": "Z coordinate (south positive, north negative)"
            },
            "dimension": {
                "type": "string",
                "description": "World dimension (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "yaw": {
                "type": "number",
                "description": "Horizontal rotation in degrees (optional, 0=south, 90=west, 180=north, -90=east)",
                "default": 0.0
            },
            "pitch": {
                "type": "number",
                "description": "Vertical rotation in degrees (optional, 0=horizontal, 90=down, -90=up)",
                "default": 0.0
            }
        },
        "required": ["player_name", "x", "y", "z"]
    }
)

TOOL_TEST_SERVER_CONNECTION = Tool(
    name="test_server_connection",
    description="Test if the Minecraft server API is running and responding to requests",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": []
    }
)


# Build Management Tools
TOOL_CREATE_BUILD = Tool(
    name="create_build",
    description="Create a new build with metadata for organizing building tasks",
    inputSchema={
        "type": "object",
        "properties": {
            "name": {
                "type": "string",
                "description": "Build name"
            },
            "description": {
                "type": "string",
                "description": "Build description"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["name"]
    }
)

TOOL_ADD_BUILD_TASK = Tool(
    name="add_build_task",
    description="deprecated, use add_build_task_* tools for clearer inputs",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": []
    }
)

TOOL_ADD_BUILD_TASK_SINGLE_BLOCK_SET = Tool(
    name="add_build_task_single_block_set",
    description="Add a task to place a single block with optional block states to a build queue. This is a simpler alternative to add_build_task_block_set when you only need to place one block.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate (south positive, north negative)"
            },
            "block_name": {
                "type": "string",
                "description": "Block identifier (e.g., 'minecraft:stone', 'minecraft:oak_door')"
            },
            "block_states": {
                "type": "string",
                "description": "Optional JSON string of block state properties (e.g., '{\"facing\": \"south\", \"open\": \"false\"}'). Leave empty or omit for default block states.",
                "default": "{}"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""
            }
        },
        "required": ["build_id", "x", "y", "z", "block_name"]
    }
)

TOOL_ADD_BUILD_TASK_BLOCK_SET = Tool(
    name="add_build_task_block_set",
    description="Add a BLOCK_SET task to a build queue for placing multiple blocks in a 3D array. For single blocks, use add_build_task_single_block_set instead.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "blocks": {
                "type": "array",
                "description": "3D array of block objects (use null for no change). Each block object has block_name and optional block_states.",
                "items": {
                    "type": "array",
                    "items": {
                        "type": "array",
                        "items": {
                            "oneOf": [
                                {"type": "null"},
                                {
                                    "type": "object",
                                    "properties": {
                                        "block_name": {
                                            "type": "string",
                                            "description": "Block identifier (e.g., 'minecraft:oak_door')"
                                        },
                                        "block_states": {
                                            "type": "object",
                                            "description": "Optional block state properties (e.g., {'facing': 'north', 'open': 'false'})",
                                            "additionalProperties": {"type": "string"}
                                        }
                                    },
                                    "required": ["block_name"]
                                }
                            ]
                        }
                    }
                }
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""
            }
        },
        "required": ["build_id", "start_x", "start_y", "start_z", "blocks"]
    }
)

TOOL_ADD_BUILD_TASK_BLOCK_FILL = Tool(
    name="add_build_task_block_fill",
    description="Add a BLOCK_FILL task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "x1": {
                "type": "integer",
                "description": "First corner X coordinate (east positive, west negative)"
            },
            "y1": {
                "type": "integer",
                "description": "First corner Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z1": {
                "type": "integer",
                "description": "First corner Z coordinate (south positive, north negative)"
            },
            "x2": {
                "type": "integer",
                "description": "Second corner X coordinate (east positive, west negative)"
            },
            "y2": {
                "type": "integer",
                "description": "Second corner Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z2": {
                "type": "integer",
                "description": "Second corner Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Block type identifier (e.g., 'minecraft:stone', 'minecraft:oak_wood'). 'minecraft:air' can be used to clear an area."
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "notify_neighbors": {
                "type": "boolean",
                "description": "Whether to notify neighboring blocks of changes (default: false). Enable for redstone or physics-dependent blocks.",
                "default": False
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""
            }
        },
        "required": ["build_id", "x1", "y1", "z1", "x2", "y2", "z2", "block_type"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_DOOR = Tool(
    name="add_build_task_prefab_door",
    description="Add a PREFAB_DOOR task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "width": {
                "type": "integer",
                "description": "Number of doors to place in a row (default: 1)",
                "default": 1,
                "minimum": 1
            },
            "facing": {
                "type": "string",
                "description": "Direction the doors should face",
                "enum": ["north", "south", "east", "west"]
            },
            "block_type": {
                "type": "string",
                "description": "Door block type (e.g., 'minecraft:oak_door', 'minecraft:iron_door')",
                "default": "minecraft:oak_door"
            },
            "hinge": {
                "type": "string",
                "description": "Door hinge position",
                "enum": ["left", "right"],
                "default": "left"
            },
            "double_doors": {
                "type": "boolean",
                "description": "Whether to alternate door hinges so they pair up to double doors",
                "default": False
            },
            "open": {
                "type": "boolean",
                "description": "Whether doors start in open position",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "start_x", "start_y", "start_z", "facing", "block_type"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_STAIRS = Tool(
    name="add_build_task_prefab_stairs",
    description="Add a PREFAB_STAIRS task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "end_x": {
                "type": "integer",
                "description": "Ending X coordinate (east positive, west negative)"
            },
            "end_y": {
                "type": "integer",
                "description": "Ending Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "end_z": {
                "type": "integer",
                "description": "Ending Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Base block type for solid sections (e.g., 'minecraft:oak_planks')",
                "default": "minecraft:stone"
            },
            "stair_type": {
                "type": "string",
                "description": "Stair block type (e.g., 'minecraft:oak_stairs')",
                "default": "minecraft:stone_stairs"
            },
            "staircase_direction": {
                "type": "string",
                "description": "Orientation of the staircase structure (determines width calculation). Orientation of the staircase structure (determines width calculation). Only the axis is used; staircase facing is automatically set based on ascending/descending.",
                "enum": ["north", "south", "east", "west"]
            },
            "fill_support": {
                "type": "boolean",
                "description": "Whether to fill underneath the staircase for support",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "start_x", "start_y", "start_z", "end_x", "end_y", "end_z", "block_type", "stair_type", "staircase_direction"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_WINDOW = Tool(
    name="add_build_task_prefab_window",
    description="Add a PREFAB_WINDOW task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "start_x": {
                "type": "integer",
                "description": "Starting X coordinate (east positive, west negative)"
            },
            "start_y": {
                "type": "integer",
                "description": "Starting Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "start_z": {
                "type": "integer",
                "description": "Starting Z coordinate (south positive, north negative)"
            },
            "end_x": {
                "type": "integer",
                "description": "Ending X coordinate (east positive, west negative)"
            },
            "end_z": {
                "type": "integer",
                "description": "Ending Z coordinate (south positive, north negative)"
            },
            "height": {
                "type": "integer",
                "description": "Height of the window pane wall in blocks",
                "minimum": 1
            },
            "block_type": {
                "type": "string",
                "description": "Pane block type (e.g., 'minecraft:glass_pane', 'minecraft:iron_bars')",
                "default": "minecraft:glass_pane"
            },
            "waterlogged": {
                "type": "boolean",
                "description": "Whether the panes should be waterlogged",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "start_x", "start_y", "start_z", "end_x", "end_z", "height", "block_type"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_TORCH = Tool(
    name="add_build_task_prefab_torch",
    description="Add a PREFAB_TORCH task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Torch type (e.g., 'minecraft:torch' for ground, 'minecraft:wall_torch' for wall-mounted, 'minecraft:soul_wall_torch', 'minecraft:redstone_wall_torch')",
                "default": "minecraft:wall_torch"
            },
            "facing": {
                "type": "string",
                "description": "For wall torches: direction the torch faces OUT from the wall (north/south/east/west). If not provided, auto-detects based on adjacent solid blocks.",
                "enum": ["north", "south", "east", "west"]
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "x", "y", "z", "block_type"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_SIGN = Tool(
    name="add_build_task_prefab_sign",
    description="Add a PREFAB_SIGN task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate (south positive, north negative)"
            },
            "block_type": {
                "type": "string",
                "description": "Sign type (e.g., 'minecraft:oak_wall_sign' for wall, 'minecraft:oak_sign' for standing, 'minecraft:oak_hanging_sign' under a block, 'minecraft:oak_wall_hanging_sign' on a bracket beside a wall). Hanging signs fit fewer characters per line.",
                "default": "minecraft:oak_wall_sign"
            },
            "front_lines": {
                "type": "array",
                "description": "Array of 0-4 text lines for the front of the sign",
                "items": {"type": "string"},
                "maxItems": 4
            },
            "back_lines": {
                "type": "array",
                "description": "Array of 0-4 text lines for the back of the sign (optional)",
                "items": {"type": "string"},
                "maxItems": 4
            },
            "facing": {
                "type": "string",
                "description": "For wall signs: direction the sign faces OUT from the wall (north/south/east/west). Wall hanging signs face along the wall instead, so the wall is to their left or right. If not provided, auto-detects based on adjacent solid blocks.",
                "enum": ["north", "south", "east", "west"]
            },
            "rotation": {
                "type": "integer",
                "description": "For standing and ceiling hanging signs: rotation angle 0-15 (0=south, 4=west, 8=north, 12=east). Default: 0",
                "minimum": 0,
                "maximum": 15,
                "default": 0
            },
            "glowing": {
                "type": "boolean",
                "description": "Whether the sign text should glow (visible in darkness)",
                "default": False
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "x", "y", "z", "block_type"]
    }
)

TOOL_ADD_BUILD_TASK_PREFAB_LADDER = Tool(
    name="add_build_task_prefab_ladder",
    description="Add a PREFAB_LADDER task to a build queue",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate for ladder base (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate for ladder base (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate for ladder base (south positive, north negative)"
            },
            "height": {
                "type": "integer",
                "description": "Number of ladder blocks to place vertically",
                "minimum": 1
            },
            "block_type": {
                "type": "string",
                "description": "Ladder block type (e.g., 'minecraft:ladder')",
                "default": "minecraft:ladder"
            },
            "facing": {
                "type": "string",
                "description": "Direction the ladder faces (north/south/east/west). If not provided, auto-detects based on adjacent solid blocks for attachment.",
                "enum": ["north", "south", "east", "west"]
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "description": {
                "type": "string",
                "description": "Description of task (optional)",
                "default": ""               
            }
        },
        "required": ["build_id", "x", "y", "z", "height"]
    }
)

TOOL_EXECUTE_BUILD = Tool(
    name="execute_build",
    description="Execute all queued tasks in a build",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            }
        },
        "required": ["build_id"]
    }
)

TOOL_REPLAY_BUILD = Tool(
    name="replay_build",
    description="Replay a completed or failed task build by resetting its tasks and re-executing them. NBT placements cannot be replayed; use redo_build after undo_build.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            }
        },
        "required": ["build_id"]
    }
)

BUILD_IDS_SCHEMA = {
    "type": "array",
    "items": {"type": "string"},
    "minItems": 1,
    "maxItems": 32,
    "description": "Several build UUIDs, restored in this order (instead of build_id). All are checked first; "
                   "nothing is restored if any check fails.",
}

TOOL_UNDO_BUILD = Tool(
    name="undo_build",
    description=(
        "Undo an NBT placement (place_nbt_structure, place_schematic, place_starlark_structure) by restoring "
        "its saved blocks. The build becomes REVERTED; redo_build restores the state just before undo. Entities the "
        "placement spawned are not removed. Fails with undo_conflict when later recorded builds overlap, since "
        "restoring would erase them; pass force=true only when that is intended. "
        "Pass build_ids instead of build_id to undo several builds (e.g. place_many's undo_order, last placed "
        "first): every build is checked before any is touched, then they are undone in the order given, "
        "stopping at the first failure; the result says which were undone and how to redo them."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True, idempotentHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Build UUID returned by the placement"},
            "build_ids": BUILD_IDS_SCHEMA,
            "force": {
                "type": "boolean",
                "description": "Restore even if it would erase blocks of later builds (the 409 lists which builds and blocks)",
                "default": False
            }
        },
    }
)

TOOL_REDO_BUILD = Tool(
    name="redo_build",
    description=(
        "Redo an undone NBT placement by restoring the region exactly as it was immediately before undo, "
        "including edits made before undo. Saves the current region for another undo_build. "
        "Requires a REVERTED build with a redo snapshot; entities are not changed. Later overlapping "
        "builds cause redo_conflict unless force=true. Force does not bypass area locks. "
        "Pass build_ids to redo several builds, checked first and then redone in the order given (use the "
        "reverse of the undo order, which a group undo_build returns as reverse_order)."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True, idempotentHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Build UUID returned by the original placement"},
            "build_ids": BUILD_IDS_SCHEMA,
            "force": {"type": "boolean", "default": False,
                      "description": "Restore even if later recorded builds overlap."},
        },
    },
)

TOOL_GET_BUILD_SOURCE = Tool(
    name="get_build_source",
    description=(
        "Inspect a recorded NBT placement (place_starlark_structure, build_starlark_structure with placement, "
        "place_schematic): the Starlark script, props and artifact or the schematic id it came from, where and how it "
        "was placed, its revision lineage, and whether undo_build, redo_build, verify_build and revise_build apply. "
        "Find build IDs near a location with query_builds_by_location."
    ),
    annotations=ToolAnnotations(readOnlyHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Build UUID of the placement"},
            "include_source": {"type": "boolean", "default": True,
                               "description": "Include the Starlark script text (it can be long)."},
        },
        "required": ["build_id"],
    },
)

TOOL_VERIFY_BUILD = Tool(
    name="verify_build",
    description=(
        "Check how much of a placed structure is still intact: compares the saved template with the world block by "
        "block (block ids only) and reports match %, missing/extra/changed blocks, the most common differences and "
        "example coordinates. Read-only; chunks must be loaded. Use before revise_build or undo_build, which overwrite "
        "edits made after placement."
    ),
    annotations=ToolAnnotations(readOnlyHint=True),
    inputSchema={
        "type": "object",
        "properties": {"build_id": {"type": "string", "description": "Build UUID of the placement"}},
        "required": ["build_id"],
    },
)

TOOL_REVISE_BUILD = Tool(
    name="revise_build",
    description=(
        "Change a placed Starlark or schematic structure in place. Recompiles the recorded script with your changes "
        "(new source or library script, props merged into the recorded props, entry, root_size) or swaps the "
        "schematic, then in one "
        "locked step clears the old structure back to the terrain saved before it was placed and places the new one "
        "at the same position and rotation (override with x/y/z/rotation). The old build becomes SUPERSEDED and the "
        "revision is a new build; undo_build on the revision brings the old version back. Use get_build_source to see "
        "the current script and dry_run=true to preview. Fails with revision_conflict when clearing the old "
        "structure would erase blocks of later builds; the error and the dry run list each build's lost blocks "
        "(pass force=true only if erasing them is intended). Edits made in the area after placement "
        "are overwritten; check with verify_build."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True, idempotentHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Build UUID of the COMPLETED placement to revise"},
            "source": {"type": "string", "description": "Starlark: full replacement script. Omit to recompile the recorded script."},
            "library": {"type": "string", "description": (
                "Starlark: replace the script with a saved library script, by name (latest) or name@version, instead "
                "of source. Props start from the ones it was saved with; the recorded ground grid is kept, and for "
                "another version of the script the build came from, so are your earlier props, where the new version "
                "accepts them. props given here override both.")},
            "props": {"type": "object", "description": "Starlark: props merged over the recorded props."},
            "entry": {"type": "string", "description": "Starlark: entry function (default: the recorded one)."},
            "root_size": {"type": "array", "items": {"type": "integer"}, "minItems": 3, "maxItems": 3,
                          "description": "Starlark: root size override."},
            "schematic_id": {"type": "string", "description": "Schematic placements: the replacement schematic."},
            "rotation": {"type": "string", "enum": ["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"],
                         "description": "New rotation (default: unchanged)."},
            "x": {"type": "integer", "description": "New requested x (default: unchanged)."},
            "y": {"type": "integer", "description": "New requested walking-plane y; ground offset is reapplied (default: unchanged)."},
            "z": {"type": "integer", "description": "New requested z (default: unchanged)."},
            "anchor": {"type": "string", "enum": ["origin", "corner"], "default": "origin", "description": (
                "What x/z name, as for the place tools. 'origin' (default): the rotation pivot, so a new rotation "
                "swings the build about it. 'corner': the north-west corner of the revised footprint; x/z default "
                "to the current footprint's north-west corner, so rotating or resizing keeps that corner fixed.")},
            "dry_run": {"type": "boolean", "default": False,
                        "description": "Compile and report what the revision would change without touching the world."},
            "force": {"type": "boolean", "default": False,
                      "description": "Revise even though blocks of later builds would be erased."},
            "include_preview": {"type": "boolean", "default": False,
                                "description": "Starlark: attach a small iso render of the revised structure."},
            "name": {**BUILD_NAME_SCHEMA, "description": (
                "Name for the revision. By default it keeps a name someone chose for the build, else gets one from "
                "its new script or schematic. Naming alone is not a change; pass it with one.")},
        },
        "required": ["build_id"],
    },
)

TOOL_CLONE_BUILD = Tool(
    name="clone_build",
    description="Create a copy of an existing build with a new UUID. All non-NBT tasks are copied as QUEUED. The original build is preserved unchanged as a placement record. Use this before translate_build when you want to place the same structure at a different location without losing the original. Rejected if the build is currently executing.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Source build UUID to clone"
            }
        },
        "required": ["build_id"]
    }
)

TOOL_QUERY_BUILDS_BY_LOCATION = Tool(
    name="query_builds_by_location",
    description="Find builds that intersect with a specified area. Useful to review and build upon existing builds.",
    inputSchema={
        "type": "object",
        "properties": {
            "min_x": {
                "type": "integer",
                "description": "Minimum X coordinate (east positive, west negative)"
            },
            "min_y": {
                "type": "integer",
                "description": "Minimum Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "min_z": {
                "type": "integer",
                "description": "Minimum Z coordinate (south positive, north negative)"
            },
            "max_x": {
                "type": "integer",
                "description": "Maximum X coordinate (east positive, west negative)"
            },
            "max_y": {
                "type": "integer",
                "description": "Maximum Y coordinate (elevation: -64 to 320, sea level at 63)"
            },
            "max_z": {
                "type": "integer",
                "description": "Maximum Z coordinate (south positive, north negative)"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "include_in_progress": {
                "type": "boolean",
                "description": "Whether to include builds that are still in progress (default: false)",
                "default": False
            }
        },
        "required": ["min_x", "min_y", "min_z", "max_x", "max_y", "max_z"]
    }
)

TOOL_GET_BUILD_STATUS = Tool(
    name="get_build_status",
    description="Get build details, status, and task information",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            }
        },
        "required": ["build_id"]
    }
)

TOOL_AUDIT_BUILD = Tool(
    name="audit_build",
    description="Audit a build's task queue for common mistakes like stair direction mismatches or fills that overwrite earlier structures",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            }
        },
        "required": ["build_id"]
    }
)

TOOL_TRANSLATE_BUILD = Tool(
    name="translate_build",
    description="Shift every task in a build by (dx, dy, dz) before execution, to resolve an overlap found by audit_build without re-specifying the whole build. Rejected if the build is completed or any task has already executed/is executing.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "dx": {
                "type": "integer",
                "description": "X-axis shift"
            },
            "dy": {
                "type": "integer",
                "description": "Y-axis shift"
            },
            "dz": {
                "type": "integer",
                "description": "Z-axis shift"
            }
        },
        "required": ["build_id", "dx", "dy", "dz"]
    }
)

TOOL_DELETE_BUILD_TASK = Tool(
    name="delete_build_task",
    description="Delete a task from a build queue. Remaining tasks are automatically reordered.",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "task_id": {
                "type": "string",
                "description": "Task UUID to delete"
            }
        },
        "required": ["build_id", "task_id"]
    }
)

TOOL_UPDATE_BUILD_TASK = Tool(
    name="update_build_task",
    description="Update a task's data and/or description. Task data is merged with existing data (partial update).",
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {
                "type": "string",
                "description": "Build UUID"
            },
            "task_id": {
                "type": "string",
                "description": "Task UUID to update"
            },
            "task_data": {
                "type": "object",
                "description": "Partial task data to merge with existing. Only specified fields are updated.",
                "additionalProperties": True
            },
            "description": {
                "type": "string",
                "description": "New description for the task (replaces existing)"
            }
        },
        "required": ["build_id", "task_id"]
    }
)

TOOL_PREVIEW_BUILD = Tool(
    name="preview_build",
    description=(
        "Render a flat-shaded isometric PNG preview of a build without placing "
        "any blocks in the world (dry-run). Textures are not rendered; each "
        "block is a single approximate color. Use to verify structural layout, "
        "alignment, and terrain collisions before executing the build."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "build_id": {"type": "string", "description": "Build UUID"},
            "iso_scale": {
                "type": "integer",
                "description": "Pixels per voxel edge unit (1-32). Default 6.",
                "minimum": 1,
                "maximum": 32,
            },
            "terrain_margin": {
                "type": "integer",
                "description": "Optional local terrain buffer around the dry-run build footprint (0-8). Use 3 to show nearby ground without expanding to the full corridor.",
                "minimum": 0,
                "maximum": 8,
            },
            "view_direction": {
                "type": "string",
                "description": "Optional preview direction. `south` preserves the legacy default view.",
                "enum": ["south", "west", "north", "east"],
            },
        },
        "required": ["build_id"],
    },
)

TOOL_RAIN_FIRE = Tool(
    name="rain_fire",
    description=(
        "Scatter random fires on the WORLD_SURFACE across a circular area. "
        "Great for clearing trees from a construction site — fire spreads to "
        "adjacent leaves and logs and burns them away. Columns over water, lava, "
        "air, or existing fire are skipped."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "x": {
                "type": "integer",
                "description": "Center X coordinate of the circle (east positive, west negative)"
            },
            "z": {
                "type": "integer",
                "description": "Center Z coordinate of the circle (south positive, north negative)"
            },
            "radius": {
                "type": "integer",
                "description": "Circle radius in blocks",
                "minimum": 1,
                "maximum": 56
            },
            "density": {
                "type": "number",
                "description": "Probability that each column within the circle receives a fire",
                "minimum": 0.0,
                "maximum": 1.0
            },
            "seed": {
                "type": "integer",
                "description": "Optional random seed for reproducible fire patterns"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            }
        },
        "required": ["x", "z", "radius", "density"]
    }
)

# Schematic Library Tools
TOOL_GET_SCHEMATIC_TAGS = Tool(
    name="get_schematic_tags",
    description="List top available tags and filters from the optional local schematic library",
    inputSchema={
        "type": "object",
        "properties": {
            "limit": {
                "type": "integer",
                "description": "Maximum number of tags and facet values to return",
                "minimum": 1,
                "maximum": 100,
                "default": 20
            }
        },
        "required": []
    }
)

TOOL_SEARCH_SCHEMATICS = Tool(
    name="search_schematics",
    description="Search the optional local schematic library for converted, placeable NBT prefabs",
    inputSchema={
        "type": "object",
        "properties": {
            "query": {
                "type": "string",
                "description": "Search text such as castle, tower, rustic cottage, bridge, or material names"
            },
            "limit": {
                "type": "integer",
                "description": "Maximum number of results",
                "minimum": 1,
                "maximum": 50,
                "default": 10
            },
            "structure_type": {
                "type": "string",
                "description": "Optional exact structure type filter, such as tower, building, castle, or bridge"
            },
            "style": {
                "type": "string",
                "description": "Optional exact style filter, such as medieval or rustic"
            },
            "size_category": {
                "type": "string",
                "description": "Optional exact size category filter, such as small, medium, or large"
            },
            "has_interior": {
                "type": "boolean",
                "description": "Optional filter for schematics that have an interior"
            },
            "include_thumbnails": {
                "type": "boolean",
                "description": "Attach a small iso thumbnail (~50 tokens each) for the first 5 results to choose visually",
                "default": False
            }
        },
        "required": ["query"]
    }
)

TOOL_GET_SCHEMATIC = Tool(
    name="get_schematic",
    description="Get metadata for one schematic from the optional local schematic library",
    inputSchema={
        "type": "object",
        "properties": {
            "schematic_id": {
                "type": "string",
                "description": "Numeric schematic ID"
            }
        },
        "required": ["schematic_id"]
    }
)

TOOL_GET_SCHEMATIC_IMAGE = Tool(
    name="get_schematic_image",
    description=(
        "Show pre-rendered previews of a library schematic. The default 'sheet' is one labelled image "
        "(about 600 tokens) with the iso render, top-down plan, and the north/south/east/west elevations; "
        "use it to judge the look and find which side the entrance is on before choosing a rotation. "
        "A single view at max_px=768 costs about 800 tokens."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "schematic_id": {"type": "string", "description": "Numeric schematic ID"},
            "view": {
                "type": "string",
                "enum": ["sheet", "iso", "top", "north", "south", "east", "west"],
                "default": "sheet",
                "description": "sheet = all views in one image; top has north up; side views are seen from that side"
            },
            "max_px": {
                "type": "integer",
                "minimum": 64,
                "maximum": 1024,
                "description": "Longest edge for a single view (default 768), or tile size for the sheet (default 256)"
            }
        },
        "required": ["schematic_id"]
    }
)

TOOL_PLACE_SCHEMATIC = Tool(
    name="place_schematic",
    description=(
        "Place a converted NBT schematic from the optional local schematic library. "
        "The schematic's ground_level is applied automatically so its detected terrain-fill "
        "foundation lands below your y"
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "schematic_id": {
                "type": "string",
                "description": "Numeric schematic ID to place"
            },
            "x": {
                "type": "integer",
                "description": "X coordinate to place structure (east positive, west negative)"
            },
            "y": {
                "type": "integer",
                "description": "Y coordinate to place structure (elevation: -64 to 320, sea level at 63)"
            },
            "z": {
                "type": "integer",
                "description": "Z coordinate to place structure (south positive, north negative)"
            },
            "world": {
                "type": "string",
                "description": "World name (optional, defaults to minecraft:overworld)",
                "default": "minecraft:overworld"
            },
            "rotation": {
                "type": "string",
                "description": "Structure rotation",
                "enum": ["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"],
                "default": "NONE"
            },
            "anchor": {"type": "string", "enum": ["origin", "corner"], "default": "origin",
                       "description": ANCHOR_DESCRIPTION},
            "include_entities": {
                "type": "boolean",
                "description": "Whether to include entities from the NBT structure",
                "default": True
            },
            "replace_blocks": {
                "type": "boolean",
                "description": "Whether to replace existing blocks",
                "default": True
            },
            "apply_ground_offset": {
                "type": "boolean",
                "description": "Apply the schematic's detected ground_level so its foundation lands below y",
                "default": True
            },
            "dry_run": {
                "type": "boolean",
                "description": "Only report what the placement would overwrite (by category, carved-to-air count, overlapping reservations/builds); the world is not changed",
                "default": False
            }
        },
        "required": ["schematic_id", "x", "y", "z"]
    }
)

TOOL_PLACE_MANY = Tool(
    name="place_many",
    description=(
        "Place several structures (compiled Starlark artifacts and/or catalog schematics) as one checked batch, "
        "e.g. the houses of a village on plots from find_plot. Each entry takes the same x/y/z/rotation as "
        "place_starlark_structure / place_schematic (offsets applied the same way). First every structure is "
        "loaded and dry-run: lock check, loaded chunks, what it overwrites, and whether placements in the batch "
        "overlap each other. If any entry has a problem NOTHING is placed and the report lists every problem at "
        "once. Otherwise they are placed in order, stopping at the first that fails. Each placement is its own "
        "undoable build; the result lists the build ids last-first for undo_build. Pass one lock_id covering the "
        "whole batch. Use dry_run=true to check the batch without placing it."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "placements": {
                "type": "array", "minItems": 1, "maxItems": 32,
                "description": "Structures to place, in order",
                "items": {
                    "type": "object",
                    "properties": {
                        "artifact_id": {"type": "string", "description": "Compiled Starlark artifact (slk_...)"},
                        "schematic_id": {"type": "string", "description": "Catalog schematic"},
                        **{key: dict(_INT32, description="Placement position, as for the single place tool")
                           for key in ("x", "y", "z")},
                        "rotation": {"type": "string", "enum": ["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"],
                                     "default": "NONE"},
                        "anchor": {"type": "string", "enum": ["origin", "corner"], "default": "origin",
                                   "description": ANCHOR_DESCRIPTION},
                        "apply_offset": {"type": "boolean", "default": True,
                                         "description": ("Apply the artifact's y_offset / the schematic's ground offset, "
                                                         "like apply_y_offset / apply_ground_offset")},
                        "label": {"type": "string", "maxLength": 80,
                                  "description": "Short name shown in the report and recorded as the build's name, e.g. 'bakery'"},
                    },
                    "required": ["x", "y", "z"],
                    "additionalProperties": False,
                },
            },
            "world": {"type": "string", "default": "minecraft:overworld"},
            "dry_run": {"type": "boolean", "default": False,
                        "description": "Only check the batch and report; the world is not changed"},
            "allow_overlap": {"type": "boolean", "default": False,
                              "description": "Allow placements in the batch to overlap (later ones overwrite earlier ones)"},
            "include_entities": {"type": "boolean", "default": True},
        },
        "required": ["placements"],
        "additionalProperties": False,
    },
)

# Starlark Build Service Tools
TOOL_BUILD_STARLARK_STRUCTURE = Tool(
    name="build_starlark_structure",
    description=(
        "Compile a custom Starlark structure. Optionally supply placement to also place it in "
        "the world after compilation succeeds (replaces blocks; may spawn entities). Without "
        "placement, returns an artifact_id for place_starlark_structure. Read get_starlark_docs "
        "once for the short quickstart; look up individual components as needed. For builds that follow the "
        "terrain (paths, stilts, terraces), pass ground to get the site's heights as a prop. Failures return "
        "compact diagnostics. Pass library instead of source to build a saved script (search_starlark_library) "
        "with your props, without copying its source. Never blindly retry an unknown placement outcome."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True, idempotentHint=False),
    outputSchema=StarlarkResult.model_json_schema(),
    inputSchema={
        "type": "object",
        "properties": {
            "source": {
                "type": "string",
                "description": (
                    "Full Starlark script source. Must define an entry function (default 'build') "
                    "returning a component tree. Load the shared component library with "
                    "load(\"../lib/structural.star\", ...) etc. Omit when passing library."
                )
            },
            "library": {
                "type": "string",
                "description": (
                    "Build a saved library script instead of source: its name (latest version) or name@version. "
                    "Entry, props and root_size default to the ones it was saved with; props given here override "
                    "them (see the entry params in search_starlark_library / get_starlark_script)."
                )
            },
            "entry": {
                "type": "string",
                "description": "Entry function name to call (default 'build', or the library script's saved entry)"
            },
            "props": {
                "type": "object",
                "description": "Keyword arguments passed to the entry function (e.g. width, height, length)"
            },
            "root_size": {
                "type": "array",
                "items": {"type": "integer"},
                "minItems": 3,
                "maxItems": 3,
                "description": (
                    "Optional [width, height, length] root bounds. Not needed when the root "
                    "component declares min_size or width/height/length are all in props"
                )
            },
            "include_preview": {
                "type": "boolean",
                "default": False,
                "description": (
                    "Attach a small iso render of the compiled structure (about 200 tokens) to check "
                    "its look before placing"
                )
            }
        },
        "required": []
    }
)

TOOL_BUILD_STARLARK_STRUCTURE.inputSchema["properties"]["placement"] = {
    **Placement.model_json_schema(),
    "description": "Optional world placement after successful compilation. Omit to compile only.",
}
TOOL_BUILD_STARLARK_STRUCTURE.inputSchema["properties"]["ground"] = {
    **GroundSpec.model_json_schema(),
    "description": (
        "Follow the terrain: survey the footprint and pass the heights to the entry function as a prop "
        "(default 'ground'). ground[x][z] (local x/z, before rotation) is the terrain walking-plane Y minus the "
        "reference y (placement.y by default), or None where unresolved. With the root's ground_level G, that "
        "column's walking surface is local y G + ground[x][z]; its top ground block is one lower. Give the entry "
        "a default (ground=None) so it also builds flat. {} uses the placement's position, world and rotation."
    ),
}

TOOL_PLACE_STARLARK_STRUCTURE = Tool(
    name="place_starlark_structure",
    description=(
        "Place a compiled artifact into the world, replacing blocks and optionally spawning entities. "
        "The ground offset is applied automatically. Artifacts built with stage= (e.g. redstone that "
        "misfires when pasted at once) are installed stage by stage, a few ticks apart, in one call. "
        "Inspect the world before retrying an unknown outcome."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=True, idempotentHint=False),
    outputSchema=StarlarkResult.model_json_schema(),
    inputSchema={
        **Placement.model_json_schema(),
        "properties": {
            "artifact_id": {"type": "string", "description": "Artifact ID returned by build_starlark_structure"},
            **Placement.model_json_schema()["properties"],
        },
        "required": ["artifact_id", "x", "y", "z"],
    },
)

TOOL_GET_STARLARK_PREVIEW = Tool(
    name="get_starlark_preview",
    description=(
        "Render a compiled Starlark artifact without placing it. The default 'sheet' is one labelled image "
        "(about 600 tokens) with the iso render, top-down plan, and the north/south/east/west elevations; "
        "use it to catch clipping, misplaced parts, or a front facing the wrong way before placement. "
        "Exterior views cannot show interiors: use view='floors' for a plan of every detected storey, or "
        "cut_y (or cut_x/cut_z) to slice the build open and check floors, furniture, doors and lighting. "
        "With a cut, 'sheet' shows a cutaway iso and the section side by side, 'iso' the cutaway only, "
        "'section' the flat cross-section only. Colors are flat per block type (no textures); single "
        "top/side/section views add a local-coordinate grid, and the top view spot heights and height shading. "
        "A single view at max_px=768 costs about 800 tokens. To see it on its site before placing, use "
        "render_region with proposed={artifact_id, x, y, z, rotation}."
    ),
    annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False),
    inputSchema={
        "type": "object",
        "properties": {
            "artifact_id": {"type": "string", "description": "Artifact ID returned by build_starlark_structure"},
            "view": {
                "type": "string",
                "enum": ["sheet", "iso", "top", "north", "south", "east", "west", "section", "floors"],
                "default": "sheet",
                "description": (
                    "sheet = all views in one image (or cutaway + section with a cut); top has north up; side "
                    "views are seen from that side; section needs a cut; floors = plan of each storey"
                )
            },
            "cut_y": {
                "type": "integer", "minimum": 0,
                "description": ("Slice horizontally at this local y (0 = the artifact's bottom layer) and remove "
                                "everything above; floor + 2 cuts through doors, windows and furniture")
            },
            "cut_x": {"type": "integer", "minimum": 0,
                      "description": "Slice at this local x and remove everything east of it (the section is seen from the east)"},
            "cut_z": {"type": "integer", "minimum": 0,
                      "description": "Slice at this local z and remove everything south of it (the section is seen from the south)"},
            "max_px": {
                "type": "integer",
                "minimum": 64,
                "maximum": 1024,
                "description": ("Longest edge for a single view (default 768), or tile size for a sheet "
                                "(default 256; 384 for a cut sheet)")
            },
            "annotate": {"type": "boolean", "default": True,
                         "description": ("Frame single top/side/section views like a map: coordinate grid, scale "
                                         "bar and (top view) spot heights. false = bare image")},
        },
        "required": ["artifact_id"]
    }
)

TOOL_GET_STARLARK_DOCS = Tool(
    name="get_starlark_docs",
    description=(
        "Get a short runnable quickstart by default. Topics include index (component index), math, dsl, "
        "composition, errors, library (saving/reusing scripts), a lib module, or full (complete reference). Select an exact component name "
        "for its import, signature, size, and constraints; component takes precedence over topic."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "topic": {"type": "string", "default": "quickstart"},
            "component": {"type": "string", "description": "Exact name, e.g. GableRoof"},
        },
        "required": []
    }
)

TOOL_LIST_STARLARK_EXAMPLES = Tool(
    name="list_starlark_examples",
    description="List available example Starlark build scripts (cottage, church, castle, ...)",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": []
    }
)

TOOL_GET_STARLARK_EXAMPLE = Tool(
    name="get_starlark_example",
    description="Get the full source of one example Starlark build script to learn from or adapt",
    inputSchema={
        "type": "object",
        "properties": {
            "name": {
                "type": "string",
                "description": "Example name from list_starlark_examples, such as cottage"
            }
        },
        "required": ["name"]
    }
)

TOOL_SAVE_STARLARK_SCRIPT = Tool(
    name="save_starlark_script",
    description=(
        "Save a working Starlark script to the shared library so later builds and other agents can "
        "fork it or load() its components. Pass the artifact_id from build_starlark_structure (reuses "
        "its source, entry, and props) or the source itself; the script is rebuilt and only saved if it "
        "builds. Saving under an existing name adds a new immutable version. Write reusable parts as "
        "public UpperCamel component functions so others can load them. See get_starlark_docs(topic=\"library\")."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "name": {"type": "string", "description": "Library name, lowercase snake_case, e.g. arcanum_spire"},
            "artifact_id": {"type": "string", "description": "Artifact ID from build_starlark_structure (preferred)"},
            "source": {"type": "string", "description": "Full script source, if not saving by artifact_id"},
            "title": {"type": "string", "description": "Short human title; required for a new name"},
            "description": {
                "type": "string",
                "description": "What it is, style, notable features, and how to use it; required for a new name",
            },
            "tags": {"type": "array", "items": {"type": "string"},
                     "description": "Search tags, e.g. tower, medieval, magic, tree (replaces existing tags)"},
            "author": {"type": "string", "description": "Who saved it (agent or player name)"},
            "notes": {"type": "string", "description": "What changed in this version"},
            "parent": {"type": "string", "description": "Library entry this was forked from, as name@version"},
            "entry": {"type": "string", "description": "Entry function (defaults to the artifact's, or build)"},
            "props": {"type": "object", "description": "Entry props (defaults to the artifact's)"},
            "root_size": {"type": "array", "items": {"type": "integer"}, "minItems": 3, "maxItems": 3,
                          "description": "Root bounds, only if the build needed them"},
        },
        "required": ["name"]
    }
)

TOOL_SEARCH_STARLARK_LIBRARY = Tool(
    name="search_starlark_library",
    description=(
        "Search saved Starlark scripts (structures and reusable components built by earlier agents) by "
        "keywords over names, titles, descriptions, tags, exported components, loaded lib components, "
        "and blocks used. Check here before writing a structure from scratch. Empty query lists the newest."
    ),
    annotations=ToolAnnotations(readOnlyHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "query": {"type": "string", "description": "Keywords, e.g. 'gothic window' or 'cherry tree'"},
            "tag": {"type": "string", "description": "Only entries with this tag"},
            "author": {"type": "string", "description": "Only entries with a version by this author"},
            "max_size": {
                "type": "array", "items": {"type": ["integer", "null"]}, "minItems": 3, "maxItems": 3,
                "description": "Maximum [x, y, z] size of the latest version; null for no limit on an axis",
            },
            "limit": {"type": "integer", "default": 10, "minimum": 1, "maximum": 50},
            "include_deprecated": {"type": "boolean", "default": False,
                                   "description": "Also list deprecated scripts (marked [DEPRECATED])"},
        },
        "required": []
    }
)

TOOL_GET_STARLARK_SCRIPT = Tool(
    name="get_starlark_script",
    description=(
        "Get a saved library script's source and details: size, entry params, exported components with "
        "the exact load() line to reuse them, tags, and lineage. Fork it by editing the source, or load its components."
    ),
    annotations=ToolAnnotations(readOnlyHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "name": {"type": "string", "description": "Library name from search_starlark_library"},
            "version": {"type": "integer", "description": "Version number; defaults to the latest"},
        },
        "required": ["name"]
    }
)

TOOL_DEPRECATE_STARLARK_SCRIPT = Tool(
    name="deprecate_starlark_script",
    description=(
        "Mark a saved library script as deprecated (superseded, broken, or not worth reusing), with a reason and "
        "optionally its replacement. Deprecated scripts are hidden from search_starlark_library by default and "
        "building them shows a warning; nothing is deleted, so scripts that load them and placed builds keep "
        "working. undo=true clears the mark."
    ),
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=True),
    inputSchema={
        "type": "object",
        "properties": {
            "name": {"type": "string", "description": "Library name"},
            "reason": {"type": "string", "description": "Why it should not be used (required unless undo)"},
            "replaced_by": {"type": "string",
                            "description": "The script to use instead: another name, or name@version (may be a newer version of this one)"},
            "undo": {"type": "boolean", "default": False, "description": "Clear the deprecation instead"},
        },
        "required": ["name"]
    }
)

#    "handle_coordinate_conventions"
TOOL_HANDLE_COORDINATE_CONVENTIONS = Tool(
    name = "get_coordinate_conventions",
    description="Get information about the Minecraft coordinate system",
    inputSchema={
        "type": "object",
        "properties": {},
        "required": [],
        "additionalProperties": False,
    },
)



# Export all tool schemas as a list
TOOL_SCHEMAS = [
    # World tools
    TOOL_GET_PLAYERS,
    TOOL_GET_ENTITIES,
    TOOL_SPAWN_ENTITY,
    # Block tools
    TOOL_SET_BLOCKS,
    TOOL_GET_BLOCKS_CHUNK,
    TOOL_FILL_BOX,
    TOOL_GET_HEIGHTMAP,
    TOOL_SURVEY_SITE,
    TOOL_FIND_PLOT,
    TOOL_CHECK_ACCESS,
    TOOL_RENDER_REGION,
    TOOL_SUMMARIZE_HEIGHTMAP,
    TOOL_MAP_TERRAIN,
    TOOL_SMOOTH_TERRAIN,
    # Message tools
    TOOL_BROADCAST_MESSAGE,
    TOOL_SEND_MESSAGE_TO_PLAYER,
    # Prefab tools
    TOOL_PLACE_NBT_STRUCTURE,
    TOOL_PLACE_DOOR_LINE,
    TOOL_PLACE_STAIRS,
    TOOL_PLACE_WINDOW_PANE_WALL,
    TOOL_PLACE_TORCH,
    TOOL_PLACE_SIGN,
    TOOL_PLACE_LADDER,
    # System tools
    TOOL_TELEPORT_PLAYER,
    TOOL_TEST_SERVER_CONNECTION,
    TOOL_HANDLE_COORDINATE_CONVENTIONS,
    # Build management tools
    TOOL_CREATE_BUILD,
    TOOL_ADD_BUILD_TASK,
    TOOL_ADD_BUILD_TASK_SINGLE_BLOCK_SET,
    TOOL_ADD_BUILD_TASK_BLOCK_SET,
    TOOL_ADD_BUILD_TASK_BLOCK_FILL,
    TOOL_ADD_BUILD_TASK_PREFAB_DOOR,
    TOOL_ADD_BUILD_TASK_PREFAB_STAIRS,
    TOOL_ADD_BUILD_TASK_PREFAB_WINDOW,
    TOOL_ADD_BUILD_TASK_PREFAB_TORCH,
    TOOL_ADD_BUILD_TASK_PREFAB_SIGN,
    TOOL_ADD_BUILD_TASK_PREFAB_LADDER,
    TOOL_EXECUTE_BUILD,
    TOOL_REPLAY_BUILD,
    TOOL_UNDO_BUILD,
    TOOL_REDO_BUILD,
    TOOL_GET_BUILD_SOURCE,
    TOOL_VERIFY_BUILD,
    TOOL_REVISE_BUILD,
    TOOL_CLONE_BUILD,
    TOOL_QUERY_BUILDS_BY_LOCATION,
    TOOL_GET_BUILD_STATUS,
    TOOL_AUDIT_BUILD,
    TOOL_TRANSLATE_BUILD,
    TOOL_DELETE_BUILD_TASK,
    TOOL_UPDATE_BUILD_TASK,
    TOOL_PREVIEW_BUILD,
    # Effect tools
    TOOL_RAIN_FIRE,
    # Schematic library tools
    TOOL_GET_SCHEMATIC_TAGS,
    TOOL_SEARCH_SCHEMATICS,
    TOOL_GET_SCHEMATIC,
    TOOL_GET_SCHEMATIC_IMAGE,
    TOOL_PLACE_SCHEMATIC,
    TOOL_PLACE_MANY,
    # Starlark build service tools
    TOOL_BUILD_STARLARK_STRUCTURE,
    TOOL_PLACE_STARLARK_STRUCTURE,
    TOOL_GET_STARLARK_DOCS,
    TOOL_LIST_STARLARK_EXAMPLES,
    TOOL_GET_STARLARK_EXAMPLE,
    TOOL_SAVE_STARLARK_SCRIPT,
    TOOL_SEARCH_STARLARK_LIBRARY,
    TOOL_GET_STARLARK_SCRIPT,
    TOOL_DEPRECATE_STARLARK_SCRIPT,
    TOOL_GET_STARLARK_PREVIEW,
]

# Apply the same optional token contract to every world-write tool.
for tool in TOOL_SCHEMAS:
    if tool.name in LOCK_WRITE_TOOLS:
        tool.inputSchema["properties"]["lock_id"] = dict(LOCK_ID_SCHEMA)
TOOL_SCHEMAS.extend(AREA_LOCK_TOOLS)

TOOL_SCHEMAS.extend(MARKER_TOOLS)

TOOL_SCHEMAS.append(Tool(
    name="get_operation",
    description="Poll a world edit operation. Unknown or expired IDs have unknown outcomes; do not automatically resubmit.",
    inputSchema={"type": "object", "properties": {"operation_id": {"type": "string"}}, "required": ["operation_id"]},
))

TOOL_SEND_FEEDBACK = Tool(
    name="send_feedback",
    description=(
        "Send the server operator a note about these tools: a bug, something that worked but was hard "
        "(friction), a missing capability, wrong or unclear docs, or something that worked well. Use it after "
        "you had to work around a tool, when an error didn't tell you what to do, or when you needed a feature "
        "that doesn't exist. Don't send one for ordinary failures you fixed by correcting your own request "
        "(a Starlark build error, a lock conflict, a bad coordinate). Notes are write-only: nobody replies, "
        "other agents never see them, so carry on with your task afterwards. Don't include lock_id tokens."
    ),
    inputSchema={
        "type": "object",
        "properties": {
            "kind": {"type": "string", "enum": list(KINDS),
                     "description": "bug: a tool misbehaved. friction: it worked but was hard or confusing. "
                                    "missing_feature: you needed something no tool does. docs: a description or "
                                    "doc was wrong or unclear. praise: something worked notably well."},
            "summary": {"type": "string", "maxLength": MAX_SUMMARY_CHARS,
                        "description": "One line: what the note is about."},
            "details": {"type": "string", "maxLength": MAX_DETAILS_CHARS,
                        "description": "What you were doing, what happened, what you expected, and the "
                                       "workaround if you found one. Quote the error text if there was one."},
            "tools": {"type": "array", "items": {"type": "string"}, "maxItems": MAX_TOOLS,
                      "description": "Names of the tools the note is about."},
            "severity": {"type": "string", "enum": list(SEVERITIES),
                         "description": "blocker: you couldn't finish. annoying: it cost real time. minor."},
            "refs": {"type": "object", "additionalProperties": False,
                     "properties": {key: {"type": ["string", "integer"]} for key in REF_KEYS},
                     "description": "IDs that help reproduce the problem."},
        },
        "required": ["kind", "summary"],
    },
    annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=False,
                                openWorldHint=False),
)
TOOL_SCHEMAS.append(TOOL_SEND_FEEDBACK)

# Placement may remain active beyond the client's polling deadline.
PENDING_OPERATION_SCHEMA = {
    "type": "object",
    "properties": {"status": {"const": "pending"}, "operation_id": {"type": "string"},
                   "status_url": {"type": "string"}, "instructions": {"type": "string"}},
    "required": ["status", "operation_id", "status_url", "instructions"],
}
for tool in TOOL_SCHEMAS:
    if tool.name in {"build_starlark_structure", "place_starlark_structure"}:
        completed_schema = dict(tool.outputSchema)
        definitions = completed_schema.pop("$defs", {})
        tool.outputSchema = {"type": "object", "$defs": definitions,
                             "anyOf": [completed_schema, PENDING_OPERATION_SCHEMA]}

for _tool in (TOOL_PLACE_NBT_STRUCTURE, TOOL_PLACE_SCHEMATIC):
    _tool.inputSchema["properties"]["name"] = BUILD_NAME_SCHEMA
