---
name: minecraft-http-gateway
description: Use this skill when an LLM client needs to inspect or modify this Minecraft server through the repo's HTTP API and bundled helper scripts, without relying on MCP tools. Covers world reads, site surveys, terrain maps and smoothing, area locks and markers, NBT placement with dry runs, undo/redo of recorded builds, Starlark build scripts, and the schematic catalog.
---

# Minecraft HTTP Gateway

Use this skill when the client can read files and run commands and should work through the Fabric mod HTTP API directly.

The server interface is `http://localhost:7070` by default. Two optional services sit beside it: the Starlark build service on `http://localhost:7090` and the schematic catalog on `http://localhost:7080`. Prefer the bundled scripts in `scripts/` over ad hoc HTTP calls when they cover the task.

## Workflow

1. Inspect the current world or build state first (`world_query.py survey`, `build_flow.py query-location`).
2. Reserve the area with `area_lock.py acquire` when building somewhere non-trivial, and pass the token to every write.
3. Write anything larger than a small fix as a Starlark structure (`starlark.py`) or place a schematic; both can be undone.
4. Preview and dry-run before placing.
5. Place it.
6. Verify with a read call after writes, then release the lock.

Direct world writes are acceptable for small, simple actions after inspection.

## Commands

Run helpers from the repository root using the MCP project environment (run `uv sync` from `mcp/` first if needed):

```bash
uv run --project mcp python skills/minecraft-http-gateway/scripts/<script>.py ...
```

For subcommand helpers, put global options before the subcommand: `world_query.py --base-url http://localhost:7071 players`. Use `--base-url` or `MINECRAFT_API_BASE_URL` when the API is not on `http://localhost:7070`. The service scripts read `STARLARK_SERVICE_URL` and `SCHEMATIC_SERVICE_URL`. Write commands read an area lock token from `--lock-id` or `MINECRAFT_AREA_LOCK_ID`.

## Scripts

- `scripts/world_query.py`
  Use for read-only inspection: API health, players, entities, blocks, heightmaps, heightmap PNG previews, block chunks, and `survey` (ground level, slope, water, cut/fill and existing builds/locks for a footprint).
- `scripts/terrain.py`
  Use for top-down relief/surface `map` PNGs of a site (read-only) and `smooth` (ground smoothing or a blended build pad, dry-run first).
- `scripts/area_lock.py`
  Use to reserve a cuboid before building: `acquire`, `list`, `renew` (optionally resize), `release`.
- `scripts/build_flow.py`
  Use for recorded builds: `status`, `undo`, `redo`, and `query-location`.
- `scripts/world_ops.py`
  Use for small direct operations: setting a few blocks, prefab placement, entity spawn, messages, teleport, rain-fire, temporary area markers (`mark-area`, `remove-marker`), and NBT structure placement (with `--dry-run`).
- `scripts/starlark.py`
  Use to write builds as Starlark scripts: docs, examples, build (compile to NBT), preview images (including cutaways, sections and floor plans), the shared script library (search/get/source/save), and place.
- `scripts/schematics.py`
  Use to find and place pre-made schematics: search, tags, get, preview images, NBT download, and place.
- `scripts/call_api.py`
  Use as the raw fallback for unsupported endpoints.

## Safety Defaults

- Read before writing when coordinates or world state matter. Run `build_flow.py query-location` or `world_query.py survey` before grading or clearing land; another agent's build may be there.
- Acquire an area lock for multi-step builds. On a lock conflict (HTTP 409) do not relocate or retry without the token; report it.
- Use Starlark for solid volumes and clears (`carve_region` writes air), and `terrain.py smooth` to level ground. Block sets are capped at 4,096 cells and undoable; prefabs (doors, stairs, torches...) are not.
- Dry-run NBT placements (`--dry-run` on `place-nbt`, `starlark.py place`, `schematics.py place`) and check `overwrite.air_carved` / `replaced`: NBT placement writes air cells too.
- NBT placements are recorded as builds and can be reverted with `build_flow.py undo` (and re-applied with `redo`).
- Use preview output (`terrain.py map`, `starlark.py image`, `schematics.py image`) when spatial layout matters.
- Dry-run `terrain.py smooth` and look at the change map before applying it; smoothing also clears vegetation.
- Verify direct writes with `world_query.py chunk` or another relevant read call.

## References

- For endpoint conventions, defaults, locks and error codes, read `references/core.md`.
- For inspection, survey and direct write flows, read `references/world-and-blocks.md`.
- For terrain smoothing and blended build pads, read `references/terrain.md`.
- For recorded builds and undo/redo, read `references/builds.md`.
- For Starlark scripts and schematics, read `references/structures.md`.
- For raw fallback payload examples, read `references/payload-patterns.md`.
- Full contracts: `docs/openapi-minecraft.yaml`, `docs/openapi-starlark.yaml`, `docs/openapi-schematics.yaml`; feature notes in `docs/area-locks.md`, `docs/site-survey.md`, `docs/terrain-smoothing.md`, `docs/undo-and-dry-run.md`.

## Notes

- Payloads are snake_case.
- World defaults to `minecraft:overworld` when omitted by the API.
- MCP tool schemas may be useful implementation reference, but this skill should operate through HTTP scripts and raw REST calls only.
