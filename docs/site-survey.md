# Site survey

`survey_site` assesses a chosen rectangular footprint without changing blocks,
loading/generating chunks, or acquiring/renewing reservations.

```json
{"x1": 100, "z1": 200, "x2": 139, "z2": 239, "world": "minecraft:overworld"}
```

The equivalent HTTP request is `POST /api/world/blocks/survey`. Corners are
inclusive and may be reversed; this example surveys 40 by 40 columns. The maximum
is 10,000 columns. All intersecting chunks must already be loaded and ready.
Ceiling dimensions, including the Nether, are not supported by this surface survey.

## Measurements

The server scans at most 64 blocks downward from each column's `WORLD_SURFACE`,
skipping air, logs, leaves, and non-colliding vegetation. The first remaining
collision surface must have a full supporting top face. Its block Y plus one is
the integer walking-plane Y. Unsupported surfaces, void columns, and scans that
reach their depth limit remain unresolved, with reason counts in `ground`.

- `ground`: resolved/unresolved counts; minimum, maximum, lower median, and range
  of resolved walking-plane heights.
- `slope`: mean and maximum absolute height difference between orthogonally
  adjacent resolved columns, in blocks per horizontal block. Each edge is counted
  once; a single column has zero adjacent pairs and zero slope.
- `water`, `lava`, `vegetation`: number and fraction of footprint columns where
  each was observed in the sampled interval. These flags may overlap; waterlogged
  vegetation contributes to both water and vegetation coverage.
- `grading`: lower median of dry ground as `suggested_walking_y`, with sums of
  positive ground-minus-target and target-minus-ground differences as `cut_blocks`
  and `fill_blocks`. Submerged resolved ground contributes to those volumes.
  Any unresolved ground, any lava, or no dry ground suppresses the suggestion and
  volumes, returning null values and an `unavailable_reason`.

The suggested Y is a **target after site preparation**, not a claim that the
current site is safe to walk on or ready for placement. Cut/fill is a height-based
estimate, excluding vegetation removal, drainage, cavities, and material suitability.
Tree roots below the first ground surface and other buried obstructions are not inspected.
Logs/leaves can be player construction; roofs can count as ground.

## Occupancy

Reservations and recorded builds are queried over the footprint and the world's
full vertical range. This can include underground builds and elevated reservations.
Each group returns `status`, `total`, `truncated`, and up to five `entries`.
Labels/names are capped at 80 characters. Reservation entries never include tokens.
Build entries include ID, name, and status, including unfinished/failed records.

`include_grid: true` (HTTP only) adds `ground_grid`, the walking-plane Y of
every column, indexed `[x - min_x][z - min_z]`, null where unresolved.
`build_starlark_structure(ground=...)` uses it to pass a build's terrain to its
script.

Pass your own reservation's token as `lock_id` to keep it out of
`reservations`. It is reported as `own_reservation` instead: `status: active`
with its label, bounds, expiry and `covers_footprint` (same world and every
surveyed column inside its X/Z range), or `status: unknown_or_expired` when the
token matches nothing. The token is never echoed back, and surveying never
renews the reservation.

If the build database was not initialized or a query fails, `builds.status` is
`unavailable`, `total` is null, and `entries` is empty. This is not zero occupancy.
Records do not prove blocks are still present, and unrecorded player construction
is not covered. The survey never declares a footprint "free".

`surveyed_at` records terrain-sampling completion. Terrain, lock, and database
observations are not one atomic snapshot. Reserve explicitly before placement;
the survey does not stop another agent from claiming or editing the footprint.

## Errors and compact output

Invalid coordinates, oversized footprints, unknown worlds, unsupported ceiling
dimensions, and missing chunks return HTTP 400. `unloaded_chunks` includes
`missing_chunks` as chunk-coordinate `{x, z}` objects. A server-thread wait timeout
returns HTTP 504 with `survey_timeout`. MCP preserves these errors in structured
content and sets `isError`.

Successful responses contain statistics and capped overlap summaries, never a raw
grid. Use `get_heightmap` when individual heights are needed: bounds are inclusive,
`heights[x_offset][z_offset]` starts at minimum X/Z, and values are first-air Y above
the surface selected by the heightmap type. Water and treetops are not necessarily
usable walking ground.

Existing heightmap, placement, and lock APIs keep their behavior. Deploy the updated
mod and MCP together to expose the new tool; no database migration is needed.

## Finding a plot

`find_plot` (HTTP `POST /api/world/blocks/plots`) answers "where should this go?" for a
width x length footprint inside a search area of up to 65,536 columns (e.g. 256x256):

```json
{"x1": 3400, "z1": -150, "x2": 3600, "z2": 50, "width": 14, "length": 17, "max_relief": 6}
```

1. Every column of the area is sampled exactly as above, on the server thread, from loaded chunks
   only. Unloaded columns are skipped and counted (`search.unloaded_columns`); only an area with no
   loaded chunk at all is an error (`unloaded_chunks`).
2. Obstacles: recorded builds still in the world (their task boxes, so an L-shaped town blocks only
   what it covers) and reservations, each widened by `clearance` (default 2). Your own `lock_id`'s
   reservation counts as free land and is not renewed.
3. Candidate positions are tried every `step` columns (chosen automatically so grading stays under
   about 25 million column visits, always including the area's far edge), in the given orientation
   and turned 90 degrees unless `allow_rotation: false`. Cheap prefix-sum checks reject them in
   order: `unloaded`, `unresolved_ground`, `lava`, `water` (more than `max_water`, default 0),
   `occupied`. Survivors are graded like a survey (walking Y = lower median of dry ground, cut/fill
   to it) and rejected for `relief` (`max_relief`) or `slope` (`max_step`). Each rejected position is
   counted once, under its first failure, in `search.rejected`.
4. Ranking: earthwork (cut + fill) per column, then vegetation share, max step and distance from the
   area's centre. Plots are picked greedily so none overlaps another, which makes the list usable
   as sites for several buildings.

Each plot has its bounds, `walking_y`, ground range, `max_step`, cut/fill, vegetation and water
fractions, and a `placement`: `{x: min_x, z: min_z, rotation: NONE}`, or for a rotated plot
`{x: max_x, z: min_z, rotation: CLOCKWISE_90}` (the NBT placement pivot), with `y` the walking Y.
Those are the arguments for `place_starlark_structure`/`place_schematic`,
`render_region(proposed=...)` and the entries of `place_many`.

### Corner anchor

Those tools (and `build_starlark_structure`'s `placement`) also take `anchor: "corner"`. Then x/z
name the north-west (min x, min z) corner of the footprint after rotation, the way plot and survey
bounds are given, instead of the pivot. The MCP server reads the structure's size from its NBT and
converts the corner to the origin (`utils/ground.py` `anchored_origin`); the mod is unchanged and
the recorded provenance target is the origin, so `revise_build` keeps the position. Results add an
`anchor` object with the corner, origin and footprint. With `ground`, the footprint is surveyed from
the corner and `ground.x/z` must be omitted. A find_plot `placement` is already an origin: use it
with the default `anchor: "origin"`, or pass the plot's `min_x`/`min_z` with `anchor: "corner"`.

The same limitations as the survey apply: logs and leaves are vegetation, not ground; roofs can count
as ground; unrecorded construction is not detected; nothing is reserved. Sampling a full 256x256 area
reads a few hundred thousand blocks on the server thread in one go.
