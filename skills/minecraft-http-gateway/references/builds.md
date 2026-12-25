# Recorded Builds

Every NBT placement, terrain smoothing and block set is recorded as a build. Use `build_flow.py` to inspect, undo and redo them; `status --build-id <uuid>` shows one build with its tasks and bounding box. Builds made with the old task queue stay readable but cannot be run again.

Before building, check what is already recorded in the area:

```bash
uv run --project mcp python skills/minecraft-http-gateway/scripts/build_flow.py query-location \
  --min-x 100 --min-y 0 --min-z 200 --max-x 140 --max-y 320 --max-z 240
```

## Undo And Redo

NBT placements (`world_ops.py place-nbt`, `starlark.py place`, `schematics.py place`) snapshot their cuboid first. Terrain smoothing also records undoable `TERRAIN_SMOOTH` builds when snapshots are available (see `terrain.md`). If the placement response says `undo_available: true`:

```bash
uv run --project mcp python skills/minecraft-http-gateway/scripts/build_flow.py undo --build-id <uuid> --lock-id <token>
uv run --project mcp python skills/minecraft-http-gateway/scripts/build_flow.py redo --build-id <uuid> --lock-id <token>
```

- Undo restores the region and marks the build `REVERTED`; redo restores the placed state and marks it `COMPLETED`. Both are repeatable in alternation; a duplicate returns 409.
- If later recorded builds overlap, undo/redo returns 409 `undo_conflict` / `redo_conflict` listing them. `--force` restores over their world edits; their build records remain. Force does not bypass area locks.
- Entities are not removed or respawned. Old task-queue builds cannot be undone.
- A timeout (504) is an unknown outcome: inspect the build status and the world before retrying. See `docs/undo-and-dry-run.md`.
