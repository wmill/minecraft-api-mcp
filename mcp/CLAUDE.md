# Python MCP server

Loaded when working under `mcp/`. Repo-wide rules live in the root `CLAUDE.md`; the services the MCP tools call are described in `schematic-service/CLAUDE.md` and `starlark-service/CLAUDE.md`.

### Python MCP Server
```bash
cd mcp
uv sync                   # Install dependencies

# Run with stdio transport (Claude Desktop default)
uv run minecraft_mcp.py

# Run with SSE transport (web clients, Claude API)
uv run minecraft_mcp.py --transport sse --host 0.0.0.0 --port 3000

# Spy mode viewer for demos (needs SPY_DIR in mcp/.env)
uv run minecraft-spy      # http://127.0.0.1:7095

# Agent feedback log (send_feedback notes)
uv run minecraft-feedback export --since 2026-12-01
```

### Python MCP Server Architecture

**Location**: `/mcp/minecraft_mcp/`

#### Server Core
- **`server.py`**: `MinecraftMCPServer` class orchestrates tool registration and routing
- **`__main__.py`**: Entry point supporting stdio, SSE and streamable HTTP transports
- **`config.py`**: Loads configuration from `mcp/.env` or the environment: `BASE_URL` (default `http://localhost:7070`), `SCHEMATIC_SERVICE_URL` (default `http://localhost:7080`), `STARLARK_SERVICE_URL` (default `http://localhost:7090`), `DEBUG`, `SPY_DIR` (spy mode, off when unset), `FEEDBACK_DIR` (agent feedback log, default `<repo>/feedback-data`, off when empty)

#### API Client
- **`client/minecraft_api.py`**: `MinecraftAPIClient` - Async HTTP client using httpx for all Minecraft REST endpoints
- **`client/schematic_service.py`**: `SchematicServiceClient` - Async HTTP client for the optional schematic catalog service
- **`client/starlark_service.py`**: Async HTTP client for the optional Starlark build service
- **`client/operations.py`**: `OperationClient` wraps every `httpx.AsyncClient` from `MinecraftAPIClient._http_client()`. For tracked edit paths (`tracked_path()`, kept in step with Java `OperationHttp.mutation()`) it adds an `Idempotency-Key`, retries once with the same key after a transport error, and on 202 polls `/api/operations/{id}` (sending the key, so reservation tokens aren't redacted) once per second for up to 120s. After that it raises `PendingOperation`; handlers return `pending_result()` and must never claim success. Keys of pending operations are remembered (bounded, in process) so `get_operation` can still recover a lock token. A 404 means the outcome is unknown: never resubmit automatically
- `MinecraftAPIClient.with_area_lock(lock_id)` returns a client that sends `X-Area-Lock-Id` on writes

#### Spy Mode (demo viewer)
- **`spy.py`**: when `SPY_DIR` is set, `call_tool` writes a start event (sanitized args: `lock_id`/tokens redacted, Starlark `source` kept whole, `blocks` arrays reduced to a shape note) and an end event (status, duration, text excerpt, images as files) per call into the spool directory; atomic writes, keeps the newest 200 calls, never raises into dispatch. Lock-tool and `get_operation` result text is redacted; an applied `smooth_terrain` reuses the images of a matching recent dry run (`images_from`)
- **`spy_viewer/`**: separate read-only Starlette viewer (`uv run minecraft-spy`, port 7095) that polls the spool and streams events to one page over SSE (highlight.js from cdnjs). See `docs/spy-mode.md`

#### Agent Feedback
- **`feedback.py`**: write-only log for `send_feedback` notes (one JSON file per note in `FEEDBACK_DIR`, newest 5,000 kept, 60 notes/hour per process; `refs` limited to build/artifact/operation/schematic/library ids). No tool reads notes back, so they never reach another agent; the operator reads them with `uv run minecraft-feedback list|show|export` (Docker: `docker compose exec mcp ...`, volume `feedback_data`). A feedback nudge (`NUDGE`) is appended only to unexpected errors: non-4xx exceptions escaping a handler in `call_tool` and 5xx responses in `format_error_response`. With `FEEDBACK_DIR` empty the tool is unlisted and no nudges are added. See `docs/feedback.md`

#### Tool System
- **`handlers/`**: Tool handler functions organized by domain:
  - `world.py` - Player/entity tools
  - `blocks.py` - Block manipulation tools
  - `messages.py` - Messaging tools
  - `prefabs.py` - Prefab placement tools
  - `builds.py` - Recorded builds: `undo_build`/`redo_build`, `query_builds_by_location`, `get_build_status`. The task queue tools were removed in favour of Starlark (git tag `last-build-queue`)
  - `system.py` - System tools (connection test, teleport, coordinate conventions)
  - `effects.py` - One-shot area effects (`rain_fire`)
  - `area_locks.py` - `acquire_area_lock`, `update_area_lock`, `release_area_lock`, `list_area_locks`
  - `operations.py` - `get_operation` (poll an edit that came back `pending`)
  - `feedback.py` - `send_feedback` (agent notes to the operator; receipt only)
  - `revisions.py` - `get_build_source`, `verify_build`, `revise_build` (recompile the recorded Starlark script with changes, or swap the schematic, and replace in place; `anchor="corner"` makes x/z the revised footprint's north-west corner, defaulting to the current one, so a rotation or resize keeps that corner)
  - `survey.py` - `survey_site`, `find_plot`
  - `access.py` - `check_access` (text summary of targets, floors and unreached indoor areas)
  - `render.py` - `render_region` (capture a world region or build in context from the mod, upload it to the starlark service's `/renders`, return the preview image; cuts in world coordinates; `proposed` previews an artifact/schematic placement on its site via the mod's composite route before placing)
  - `terrain.py` - `smooth_terrain` (dry-run before/after/change images plus summary)
  - `schematics.py` - Optional schematic search, tags, metadata lookup, preview images, and NBT placement orchestration
  - `structures.py` - shared loader for a Starlark artifact or catalog schematic (validate spec, fetch NBT/metadata, placement Y with offsets), used by `render_region(proposed=...)` and `place_many`
  - `place_many.py` - `place_many`: dry-run every entry (lock check, loaded chunks, overwrite) and refuse overlaps within the batch before writing anything, then place in order through the normal NBT route under one `lock_id`, stopping at the first failure; each entry is its own undoable build (`undo_order` last first), ready for `undo_build(build_ids=...)`
  - `restore_group.py` - `undo_build`/`redo_build` with `build_ids`: check every build's undo/redo availability first (nothing restored if any fails), then restore in the given order, stopping at the first failure; no rollback, the result gives `reverse_order` for the opposite tool
  - `starlark.py` - Optional Starlark build/preview/place, docs, examples, and script library tools

- **`tools/`**: Tool definitions and registry:
  - `registry.py` - Maps tool names to handler functions
  - `schemas.py` - Defines tool schemas for MCP discovery
  - `catalog.py` - README tool list: sections in `SECTIONS`, each line the first sentence of the schema description; regenerate `mcp/README.md` with `uv run python -m minecraft_mcp.tools.catalog --write` after adding or re-describing a tool
  - `area_locks.py` - Lock tool schemas, `LOCK_WRITE_TOOLS` (tools that accept a top-level `lock_id`) and the shared `lock_id` schema

- **`utils/`**: Shared utilities:
  - `formatting.py` - Response formatting helpers
  - `helpers.py` - General helper utilities
  - `starlark_diagnostics.py`, `starlark_models.py` - Starlark diagnostic formatting and structured result/placement/ground models
  - `ground.py` - local↔world column mapping for rotated placements (same pivot as the mod's `PlacementBounds.structure`), `anchor="corner"` resolution (north-west footprint corner → placement origin) and survey-grid re-indexing for the Starlark `ground` prop
  - `nbt_size.py` - reads a structure NBT's `size` (gzipped or raw) without loading its blocks, for the corner anchor
  - `survey_models.py` - Structured output model for `survey_site`
  - `access_models.py` - Structured output model for `check_access`
