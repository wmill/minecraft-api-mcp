# Undo, redo and dry-run for NBT placements

Applies to every NBT placement: `place_nbt_structure`, `place_schematic`,
`place_starlark_structure` / `build_starlark_structure` with `placement`, and each
entry of `place_many`. All of them go through `POST /api/world/structure/place`.

## Batches (`place_many`)

`place_many` (MCP only, no mod route of its own) places up to 32 artifacts and/or
schematics in order. It loads every structure and dry-runs each one first, and
also checks whether the entries' bounds overlap each other (refused unless
`allow_overlap`). If any entry has a problem (missing structure, unloaded chunks,
a failed lock check, an overlap), nothing is placed and every problem is reported
together. Otherwise the entries are placed one request at a time, all with the
same `lock_id`, stopping at the first that is rejected, has an unknown outcome or
is still pending. Each placement is a separate build with its own snapshot and
provenance; the result's `undo_order` lists the build ids last first, ready for
`undo_build(build_ids=...)` (see [Groups](#groups-build_ids)). `dry_run=true` runs only
the checks.

Mutating placement and restore requests use [pollable operations](operations-and-queues.md).
An HTTP wait expiring returns 202 with an operation ID, without failing or cancelling
the edit. Poll through snapshot persistence and the restore status commit before
interpreting the outcome. Missing records after restart have an unknown outcome;
do not automatically resubmit. Dry runs retain their read-only timeout behavior.

## Dry run

Pass `dry_run=true` (MCP) or the `dry_run=true` form field (HTTP). Nothing is written,
no chunks are loaded or generated, and the area lock is not renewed.

```json
{"success": true, "dry_run": true, "bounds": {...},
 "overwrite": {"template_blocks": 2400, "replaced": 310, "unchanged": 40, "air_carved": 120,
               "placed_into_air": 2050,
               "replaced_by_category": {"terrain": 250, "logs_leaves": 48, "vegetation": 12,
                                        "fluids": 0, "block_entities": 0, "other": 0},
               "top_replaced": [{"block": "minecraft:dirt", "count": 180}, ...]},
 "lock_check": {"ok": true}, "reservations": {...}, "builds": {...}, "undo_snapshot": true}
```

- Template cells are compared with the world by block id; block states are ignored.
  Only the first palette is used, and processors are not applied.
- `air_carved` counts existing blocks the template would replace with air. NBT
  placement writes air cells, so this is how a structure wipes out terrain or a
  neighbouring build.
- `lock_check` runs the same lock authorization as a real placement. It reports
  `ok: false` with the error code instead of failing the request.
- `reservations` and `builds` have the same shape as in `survey_site`; each lists at
  most 20 entries, `total` counts all of them and `truncated` says when some were left
  out. Reverted and superseded builds are excluded. With a `lock_id`, your own
  reservation is left out of `reservations` and reported as `own_reservation` (bounds,
  `covers_footprint`), as in `survey_site`.
- Builds whose overlapping tasks are all terrain smoothing are not counted in `builds`;
  they are listed under `builds.terrain`, since a placement on graded ground overlaps
  that grading by design. Overlaps are task bounding boxes, so a listed build may share
  no blocks with the placement.
- Unloaded chunks return 400 `unloaded_chunks` with `missing_chunks`.

## Undo and redo

Each placement saves a snapshot of its cuboid: blocks, air, and block entities. The
capture happens immediately before the write and inside the same lock critical section.
The placement response includes:

- `undo_available: true`, or
- `undo_available: false` with `undo_unavailable_reason`, one of `snapshots_disabled`,
  `snapshot_too_large`, `build_not_recorded` (the build database is unavailable), or
  `snapshot_write_failed`.

`undo_build(build_id)` (HTTP `POST /api/builds/{id}/undo`) restores the snapshot under
the caller's optional area lock:

- **Repeatable.** Undo saves the current region for redo, then restores the undo
  snapshot and sets the build to `REVERTED`. `redo_build(build_id)` (HTTP
  `POST /api/builds/{id}/redo`) restores the region exactly as it was before undo,
  including edits made before undo, and sets the same build to `COMPLETED`.
  Redo saves the current region for another undo. A duplicate undo or redo returns
  409. Responses include `undo_available` and `redo_available` for the next action.
- **Conflicts.** Later, unreverted recorded builds whose task boxes overlap the cuboid
  are checked block by block (`RestoreConflicts`): a build conflicts only if the restore
  would erase blocks of it that are still standing, i.e. cells where its saved template
  has a non-air block, the world still shows that block id, and the snapshot being
  restored has a different one. Builds without a saved template (task-queue builds,
  terrain smoothing, placements from before templates were saved) are judged by
  bounding box and listed with `basis: "bounding_box"`; so are all of them when a chunk
  in the cuboid is unloaded. Undo/redo returns 409 `undo_conflict` / `redo_conflict`
  with `total`, `builds` (up to 20, each with `basis`, `erased_blocks` and up to 10
  `samples` of `{x, y, z, block, restored}`), `erased_blocks`, and `unaffected` /
  `unaffected_total` for overlapping builds that lose nothing. `force: true` restores
  anyway; the response reports `overwrote_later_builds` and `erased_later_blocks`.
- **Locks.** Both tools accept `lock_id`; HTTP uses `X-Area-Lock-Id`. Force does
  not bypass reservations. Capture, restore and status persistence run serially
  on the server thread under the area lock.
- **Entities.** Mobs, item frames and other entities are neither removed nor
  respawned. Replaced blocks do not drop items.
- **Older builds.** Builds placed before this feature, or not recorded at all, cannot
  be undone (400).

Blocks come back exactly as saved: floating signs and torches stay, and fence or pane
connections and waterlogging are not recomputed. Blocks just outside the restored cells do
react, so a neighbouring fence reconnects and a torch drops if its wall is taken away.

### Groups (`build_ids`)

`undo_build` and `redo_build` also take `build_ids` (up to 32) instead of `build_id`.
This is MCP only; the mod still restores one build per request. The tool first reads
`GET /api/builds/{id}/source` for every build and checks `undo_available` /
`redo_available`. If any build is missing or can't be restored (already undone,
superseded, no snapshot), nothing is restored and every problem is reported together.
Otherwise the builds are restored in the order given, with the same `force` and
`lock_id`, stopping at the first rejected (409 conflict, lock failure), unknown (5xx,
transport error) or pending request.

There is no rollback. A failure part-way leaves the earlier builds restored, and the
result lists them in `reverse_order`, ready to pass to the opposite tool to put them
back. Undo a `place_many` batch in its `undo_order` (last placed first), so entries
that overlap each other are undone newest first and never conflict with one another;
redo with the `reverse_order` the undo returns. Conflicts with builds outside the
group, and lock failures, are only found by the restore itself.

Already-undone
builds whose snapshots were deleted by the old implementation cannot be recovered
automatically. Existing unconsumed undo snapshots remain compatible.

### Block edits (`set_blocks` and prefabs)

`POST /api/world/blocks/set` takes at most 4,096 cells (the array's enclosing box, nulls
included; 400 above that) and records each call that changes something as a `BLOCK_EDIT`
build, returning `build_id` and `undo_available`. Unlike a placement, its snapshots hold only the cells
it wrote, so undo and redo leave everything between them alone. Neighbours that reacted to
the edit, such as a torch that dropped when its wall was removed, are not restored. Cells that
were already the requested block do not count as written.

The prefab routes (`/api/world/prefabs/*`: doors, stairs, windows, torches, signs, ladders)
are recorded the same way, under the block they placed. Their snapshots hold every cell in the
prefab's bounds that changed, so the space cleared above a staircase, its supports and a sign's
previous text all come back, as does a torch inside the bounds that dropped. Prefabs have no size cap: one whose bounds exceed
`BUILD_SNAPSHOT_MAX_VOLUME` is placed without undo (`undo_unavailable_reason: snapshot_too_large`).

An edit counts as a later build in conflict checks: undoing or revising a building that was
fixed with `set_blocks` or a prefab returns a conflict naming the edit if its blocks would be lost.
Undo the edit first, or pass `force`. Surveys and dry runs list edits under `builds.edits`,
outside `total`. `verify_build` and `revise_build` do not apply to them.

Unrecorded edits that happen after the placement, such as those by players,
are overwritten by undo/redo without warning, but saved in the reverse snapshot.

### Staged NBT placements

A staged placement (repeated `stage_nbt_file` parts, used for Starlark builds with `stage=`)
is one build with one snapshot: the full cuboid is captured inside the lock check right before
stage 0, and the later stages land on later ticks without further snapshots. Undo therefore
restores the area as it was before stage 0. If a later stage fails or the server stops
part-way, the error response names the build id, and its snapshot is still persisted, so
`undo_build` can clear the partial door. A dry run scans the finished structure (`nbt_file`),
not the individual stages.

Later stages send normal block updates for each write and skip the template's extra shape
update pass. This lets a stage install an observer without pulsing it during placement.

## Storage

Snapshots are gzipped structure NBT files, `{build_id}.nbt` (undo),
`{build_id}.redo.nbt` (redo), `{build_id}.template.nbt` (the structure as placed, for
`verify_build`) and, for revisions, `{build_id}.base.nbt` (see below), stored in
`BUILD_SNAPSHOT_DIR`. The default is `<server run dir>/build-snapshots`, which in
Docker is on the `minecraft_data` volume. `BUILD_SNAPSHOT_MAX_VOLUME` (default
2,000,000 voxels) caps the snapshotted cuboid. Larger placements still succeed but
cannot be undone. Keep both files to preserve repeatable undo/redo.

Before restoration, the reverse snapshot is written atomically and a
`{build_id}.pending` marker records the action. The marker is removed only after
world restoration and database status persistence succeed. An expired HTTP wait
returns a pollable operation; wait for its terminal outcome before retrying. A lost
record after restart has an unknown outcome: inspect build status and the world.
An unresolved marker
blocks both operations, including after restart, and preserves both snapshots.

Recovery is an administrator operation: stop the server, back up the two snapshots
and marker, inspect the recorded action and actual region state, and reconcile the
world and database status (`REVERTED` after undo, `COMPLETED` after redo). Remove
the marker only when they agree. Do not simply retry or remove it without inspecting
the world: a failed restore may have written part of the region.

## Provenance, verification and revision

Placement tools send a `provenance` field that is stored in the `build_sources` table
(one row per build): for Starlark the script, entry, props, root_size, artifact id,
library versions it loads, the requested walking-plane position and the ground offset
applied; for schematics the schematic id. Raw `place_nbt_structure` uploads record
none. Unlike the Starlark artifact cache this is never evicted.

- `get_build_source(build_id)` (`GET /api/builds/{id}/source`): provenance, origin,
  rotation, bounds, revision lineage, stored snapshots, and whether undo, redo,
  verify and revise apply.
- `verify_build(build_id)` (`GET /api/builds/{id}/verify`): compares the saved
  template with the world by block id and reports match %, missing/extra/changed
  counts, top differences and sample coordinates. Read-only; chunks must be loaded.
  Builds placed before this feature have no template.
- `revise_build(build_id, ...)`: recompiles the recorded script with a new `source`,
  `props` (merged over the recorded ones), `entry` or `root_size` (or swaps
  `schematic_id`), then places it with `replaces_build_id` at the same requested
  position and rotation unless `x`/`y`/`z`/`rotation` override them. `dry_run` previews it.

A revision is one locked server-thread step over the union of the old cuboid and the
new structure:

1. Capture the union. This becomes the new build's undo snapshot and holds the old build.
2. Restore the old cuboid to its terrain: the old build's undo snapshot, or its
   `base` snapshot if it is itself a revision. Its undo snapshot would bring back
   the build it replaced.
3. Capture the union again as the new build's `base`.
4. Place the new structure. If that fails, put step 1's capture back.

The new build records `parent_build_id` and `restore_bounds` (the union), and the old
build becomes `SUPERSEDED` in the same transaction. Undoing the revision restores
the union to step 1 and returns the parent to `COMPLETED`. Redoing it supersedes the
parent again. A superseded build cannot be undone, redone or revised; act on its
active revision. Clearing the old build is checked the same way as undo: later
builds that would lose blocks when the old cuboid goes back to its saved terrain give
409 `revision_conflict` (same fields as `undo_conflict`) unless `force`, and the dry
run lists them under `revision.conflicts`. The old build needs its terrain snapshot, and
the union must fit `BUILD_SNAPSHOT_MAX_VOLUME`. Edits made after placement are
overwritten, so use `verify_build` first.

## Live regression

`scripts/verify_undo_redo.py` checks the complete HTTP path in a disposable server
on API port 7071 (`-Dapi.port=7071`), with its own world and database. It requires
`motd=Disposable undo redo verification` in that server's properties. From
`starlark-service/`, run:

```sh
uv run python ../scripts/verify_undo_redo.py --snapshot-dir ../build/redo-smoke/build-snapshots
# Fully stop and restart the disposable JVM, then:
uv run python ../scripts/verify_undo_redo.py --snapshot-dir ../build/redo-smoke/build-snapshots --resume
```

The test uses a rotated 2x2x2 structure at (10,80,10), checks exact blocks and chest
inventory, edits before undo, repeated and concurrent calls, locks, forced overlap
restores, and restart persistence. It leaves its result in
`verification.json` alongside the disposable world's snapshot directory. It does
not connect to the main server on port 7070.

### NBT placement reveal

Successful uploads to `/api/world/structure/place` retain the placement sound and smoke
and now show a cosmetic construction reveal to players within 96 blocks of the
placement center. Light blue stained glass placeholders cover non-air blocks in
the placed region, then reveal the current world blocks from bottom to top over
40 server ticks (about two seconds). The overlay starts after a short packet
settling delay; clients may briefly see the finished placement first.

Placeholders are client-only block updates. The real structure, collisions,
entities, response, and undo snapshot are complete immediately. Dry runs never
start the effect. Block entity update packets are resent as blocks are revealed.
Any intervening world edits are read at reveal time rather than overwritten.
An additional placement in the same dimension finishes its previous reveal first.

To bound scanning and network traffic, regions over 131,072 blocks or containing
more than 8,192 non-air blocks use only the existing sound and smoke effect.
The overlay includes existing non-air blocks inside the placement bounds. Players
arriving later see the completed structure. Terrain operations and undo/redo retain
their existing sound and smoke without starting a reveal.
