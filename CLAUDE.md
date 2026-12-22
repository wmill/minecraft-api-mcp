# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is a Minecraft 1.21.7 Fabric mod combined with a Python Model Context Protocol (MCP) server that enables AI models to interact with Minecraft servers. The mod exposes REST endpoints on port 7070, and the MCP server wraps these as tools for Claude Desktop and other LLM clients.

**Key Components:**
- Java Fabric mod with Javalin REST API server
- Python MCP server with stdio and SSE transport support
- PostgreSQL database for persistent build task management
- In-memory area locks (reservations) so several MCP conversations can build on one server
- Optional Python schematic catalog service on port 7080
- Optional Elasticsearch-backed schematic search index
- Optional Python Starlark build service on port 7090 (starlark-to-nbt and nbt-image-gen vendored as git submodules at `starlark-service/starlark-to-nbt` and `starlark-service/nbt-image-gen`; run `git submodule update --init` after cloning)
- Docker containerization for deployment

## Build and Development Commands

### Building the mod
```bash
./gradlew build          # Build the complete mod jar with tests
./gradlew clean build    # Clean build from scratch
./gradlew jar            # Build just the jar without tests
./gradlew shadowJar      # Build fat jar with dependencies
./gradlew remapJar       # Remap fat jar for distribution
```

### Running the mod
```bash
./gradlew runClient     # Launch Minecraft client with mod loaded
./gradlew runServer     # Launch Minecraft server with mod loaded
```

### Testing
```bash
./gradlew test                    # Run all tests
./gradlew test --rerun-tasks      # Force rerun all tests
open build/reports/tests/test/index.html  # View test report
```

### Development tasks
```bash
./gradlew classes       # Compile main classes only
./gradlew genSources    # Decompile Minecraft source code for reference
./gradlew migrateMappings # Update to newer mappings when needed
```

### IDE Integration
```bash
./gradlew genEclipseRuns # Generate Eclipse run configurations
./gradlew vscode         # Generate VSCode launch configurations
```

### Docker Operations
```bash
./gradlew dockerBuild     # Build Docker image
./gradlew dockerRun       # Build and run container
./gradlew dockerStop      # Stop running container
./gradlew dockerLogs      # View container logs
./gradlew dockerCompose   # Start with docker-compose (includes PostgreSQL)

# Direct docker-compose commands
docker-compose up -d      # Start all services
docker-compose logs -f minecraft  # Follow logs
docker-compose down       # Stop all services

# Optional schematic catalog/search stack
docker compose --profile schematics up -d elasticsearch schematic-service
curl -X POST http://localhost:7080/index/rebuild

# Optional Starlark build service
docker compose --profile starlark up -d starlark-service
curl http://localhost:7090/health
```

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

### Python Schematic Service
```bash
cd schematic-service

# Run the optional schematic catalog API locally
uv run schematic-service                                      # uses main.py entrypoint (port 7080)
uv run uvicorn schematic_service.app:app --host 0.0.0.0 --port 7080  # equivalent direct form

# Smoke-check local catalog loading
uv run python -c "from schematic_service.config import load_config; from schematic_service.catalog import load_catalog; c=load_config(); docs=load_catalog(c.catalog_path,c.nbt_dir,c.images_dir); print(len(docs), sum(1 for d in docs if d['placeable']))"
```

### Python Starlark Build Service
```bash
cd starlark-service
git submodule update --init   # once, after cloning: vendors starlark-to-nbt and nbt-image-gen
uv sync

uv run starlark-service                                                # main.py entrypoint (port 7090)
uv run uvicorn starlark_service.app:app --host 0.0.0.0 --port 7090     # equivalent direct form
uv run pytest                                                          # service tests
```

## Architecture

### Core Java Components

#### Mod Initialization
- **McpApiMod** (`src/main/java/ca/waltermiller/mcpapi/McpApiMod.java`): Main mod entrypoint that calls `APIServer.start` on `SERVER_STARTED` and `APIServer.stop` on `SERVER_STOPPING` (database initialization is owned by the build task system inside `APIServer`)
- **APIServer** (`src/main/java/ca/waltermiller/mcpapi/APIServer.java`): Javalin-based web server on port 7070 (override with `-Dapi.port`), orchestrates endpoint registration and initializes build system. On startup it marks builds left `IN_PROGRESS` and tasks left `EXECUTING` as `FAILED` (`InterruptedExecutions`), since execution state doesn't survive the process. `stop()` closes operation admission, then a cleanup thread (never the server thread) waits at most 10s for workers before closing PostgreSQL; `start()` refuses to run until that cleanup finishes (`stopped()`)

#### Endpoint System
**Location**: `src/main/java/ca/waltermiller/mcpapi/endpoints/`

All endpoints extend the `APIEndpoint` base class, which provides:
- Javalin app instance, MinecraftServer reference, and logger via constructor
- `respond(ctx, future, timeout, ...)` — shared async responder that waits on a `CompletableFuture`. For tracked edits it delegates to `OperationHttp.respond` and uses the result's `OperationResult.failureStatus()` (result records carry an explicit 400 for validation failures); otherwise it maps validation failures to 400 via the `isClientError` message-prefix heuristic and everything else to 500
- Route registration happens in each endpoint's private `init()` method

**Shared helpers:**
- `WorldResolver.resolveWorldKey(String)` - single place that maps world identifier strings to registry keys (null/blank → overworld, malformed → null; callers treat null as "unknown world" and return 400)
- `OperationResult` - common `success()`/`error()`/`failureStatus()` interface implemented by all core result records, used by `TaskExecutor`'s generic dispatch helpers
- `CheckedDimensions` - overflow-safe span/volume/end checks run before world access or allocation (fill cap 100,000 blocks, heightmap 10,000 points, chunk 64 per dimension)
- `PlacementBounds` - conservative bounds of a direct write (including stair clearance and rotated NBT) used for area-lock checks
- `GuardedPlacement` - submits a placement to the server thread through `AreaLockService.execute()` so the lock check and the write happen together
- `StructurePlacementEffect` - small smoke-particle burst emitted after NBT placement/restore

**Key Endpoints:**
- `PlayersEndpoint` - Query online players with positions/rotations
- `BlocksEndpoint` - Read/write block data, handle chunks, heightmap queries and top-down terrain maps (core logic in `BlocksEndpointCore`)
- `EntitiesEndpoint` - List entity types, spawn entities; spawn accepts `count`/`spread` and typed `options` (name, glow, no_ai, gear, effects, variant/color, profession, size, charged creeper, tamed_by, nested passengers) applied via the `EntityType.create` afterConsumer (`EntityCustomizer`, validation in `EntitySpawnSpec`); inapplicable options come back as `ignored`. Creeper `charged` needs the access widener `src/main/resources/mcpapi.accesswidener`
- `MessageEndpoint` - Send messages to players (broadcast or targeted)
- `PlayerTeleportEndpoint` - Teleport players to coordinates
- `PrefabEndpoint` - Place prefab structures: doors, stairs, windows, torches, signs, ladders (core logic in `PrefabEndpointCore`)
- `NBTStructureEndpoint` - Place NBT data structures; snapshots the target cuboid before writing (undo) and supports `dry_run` overwrite reports. Optional `provenance` JSON (Starlark script/props or schematic id, `BuildSource`) is stored with the recorded build and the placed template is saved for verify. Optional `name` labels the recorded build; otherwise `buildtask/service/BuildNames` derives it (a revision keeps a chosen parent name, else "Starlark: <library ref | root component>", "Schematic: <title>" from the provenance, else "NBT: <filename>"), and the response returns it as `build_name`. `replaces_build_id` revises a COMPLETED placement in place (clear to its saved terrain, place, parent becomes `SUPERSEDED`; 409 `revision_conflict` unless `force`). Staged placement: repeated `stage_nbt_file` parts are placed instead of `nbt_file` (which still drives bounds and dry runs) — stage 0 under the snapshot and build record, later stages `stage_delay_ticks` apart via `StagedPlacement` (an `END_SERVER_TICK` scheduler, cancelled on `SERVER_STOPPING`), each re-checking the lock and writing with `NOTIFY_ALL`
- `RainFireEndpoint` - Rain fire effect over a radius
- `AreaLockEndpoint` - Acquire/renew/resize/release/list area reservations (`/api/area-locks`)
- `TerrainSmoothEndpoint` - Ground smoothing (`POST /api/world/terrain/smooth`, MCP `smooth_terrain`): gaussian/median/bilateral filters or a flat pad, vegetation cleared, built/fluid columns masked; `dry_run` returns before/after relief and change maps; writes are lock-checked, snapshotted and recorded as an undoable `TERRAIN_SMOOTH` build (logic in `terrain/`)
- `SiteSurveyEndpoint` - Read-only footprint assessment (`POST /api/world/blocks/survey`): walking-plane heights, slope, water/lava/vegetation coverage, cut/fill grading suggestion, overlapping reservations and builds; an optional `lock_id` leaves the caller's own reservation out of the overlaps and reports it as `own_reservation` (with `covers_footprint`) without renewing it; `include_grid` adds `ground_grid` (walking Y per column) (logic in `survey/`)
- `PlotSearchEndpoint` - Read-only plot search (`POST /api/world/blocks/plots`, MCP `find_plot`): samples a search area of up to 65,536 columns (loaded chunks only, unloaded skipped and counted), avoids recorded builds' task boxes and reservations (plus `clearance`; own `lock_id` is free), and returns non-overlapping plots ranked by earthwork per column with walking Y and placement x/y/z/rotation (logic in `survey/PlotFinder`)
- `AccessCheckEndpoint` - Read-only path check (`POST /api/world/access/check`, MCP `check_access`): start → named targets (optional `via` doorway) and an optional reachability map (`build_id` or cuboid) with per-level reachable counts and unreached indoor/outdoor groups; `player` profile is our own movement search, `villager` runs vanilla `PathNodeNavigator` with an unspawned villager (no ladders). `build_id` bounds come from a `BuildLookup` set in `APIServer.initializeBuildTaskSystem` (logic in `access/`)
- `RegionCaptureEndpoint` - Read-only capture of a world cuboid or a recorded build plus margin as gzipped structure NBT (`GET /api/world/region/nbt`, untracked, never lock-checked); loaded chunks only (409 `chunks_not_loaded`), capped at `REGION_RENDER_MAX_VOLUME` (default 1,000,000). Parsing/bounds in pure `RegionCaptureRequest`; build bounds come from the same `BuildLookup` as `AccessCheckEndpoint`. `POST /api/world/region/composite` (multipart `nbt_file` + placement x/y/z/rotation) returns the site of a proposed NBT placement with the structure overlaid as placement would write it (`snapshot/StructureComposite`), headers add `X-Proposed-Bounds`; also read-only and outside `OperationHttp.mutation()`. Without an explicit `above`, both build_id and composite regions raise their top to the highest block in their columns (up to 32 more, within the volume cap) so neighbouring roofs aren't clipped. Used by MCP `render_region` (see `docs/world-render.md`)
- `BuildTaskEndpoint` - Build task management REST routes (one `registerX()` method per route) with database persistence; includes audit, replay, undo/redo, clone, translate, preview, and location query routes
- `TaskExecutor` - Executes queued build tasks on the Minecraft server thread; generic `executeAsync`/`dispatch` helpers parse task data and route it to the endpoint cores

#### Edit Operations
**Location**: `src/main/java/ca/waltermiller/mcpapi/operation/`

Every world edit (blocks set/fill, prefabs, NBT placement, terrain smoothing, entity spawn, rain fire, teleport, messages, markers, area locks, undo/redo) is registered as an operation before dispatch, so the edit's lifetime is independent of the HTTP wait. Dry runs and reads are not tracked.
- `OperationRegistry` - process-local records (`queued`/`running`/`succeeded`/`failed`/`cancelled`), max 10,000, terminal records kept 1 hour; `Idempotency-Key` digests map retries to the same operation (a different payload gives 409); `closeAdmission()` cancels callbacks that haven't started; 4 `workers` threads for background phases and persistence
- `OperationHttp` - Javalin `beforeMatched`/`after` hooks that decide what is a mutation (`mutation()`), fingerprint the canonical JSON or multipart payload plus `X-Area-Lock-Id`, and set `X-Operation-Id`; `respond()` returns the usual status if the edit finishes in the endpoint's wait window, otherwise 202 with `Location: /api/operations/{id}`; `GET /api/operations/{id}` redacts `lock_id`/tokens unless the poller sends the operation's `Idempotency-Key`; `dispatch()` replaces `server.execute()` so shutdown can cancel unstarted callbacks; `background()` runs multi-phase edits (terrain smoothing) off the HTTP thread
See `docs/operations-and-queues.md`.

#### Preview Rendering
**Location**: `src/main/java/ca/waltermiller/mcpapi/preview/`

Isometric PNG preview of builds (`preview_build`): `BlockSink` abstraction (`WorldBlockSink` writes to the world, `RecordingBlockSink` records for dry runs), `BlockGrid` sparse voxel container, `IsoRenderer` (scale bounds `MIN_SCALE`/`MAX_SCALE`), `Palette`.

Top-down terrain maps for LLM site reading (`POST /api/world/blocks/heightmap/map`, MCP `map_terrain`): `TerrainMapRenderer` draws a greyscale relief map (lighter = higher, half-strength NW hillshade, labelled contours with auto interval, spot heights at grid-cell centres, water tinted) and a surface-material map, both north up with world-coordinate grid labels; `SurfaceCategory` buckets top-block ids into ~10 fixed colours (anything not recognisably natural is `BUILT`; the renderer's `splitBuilt` relabels built columns within 1 block of the median nearby natural ground as `PAVING`, so plazas and roads read apart from buildings). Heights are read from text labels rather than brightness because vision models can't judge absolute grey levels. Text needs fonts in the JVM (the Docker image installs `fontconfig fonts-dejavu-core`); without them the maps render unlabelled and the response sets `labels: false`.

#### Terrain Smoothing
**Location**: `src/main/java/ca/waltermiller/mcpapi/terrain/`

`HeightFilter` (sealed: `Gaussian`, `Median`, `Bilateral`; masked cells excluded from neighbourhoods), `TerrainSmoother` (pure planner: margin context, edge feather, strength, `max_change` clamp, pad target, mask/anchor protection), `TerrainRewriter` (column cut/fill and write bounds over a `TerrainAccess`), `WorldTerrainAccess` (server-thread ground sampling below vegetation, block writes, snapshot capture), `GroundColumn` (`GROUND`/`FLUID`/`BUILT`/`UNLOADED`). `TerrainMapRenderer.renderDelta` draws the cut/fill change map; `Options.rangeMinY/rangeMaxY` keep before/after maps on one grey ramp. See `docs/terrain-smoothing.md`.

#### Placement Snapshots (Undo / Dry Run)
**Location**: `src/main/java/ca/waltermiller/mcpapi/snapshot/`

- `StructureComposite` - pure overlay of a structure template on a captured region (NBT placement semantics, injected state rotation) for pre-placement previews
- `SnapshotStore` - gzipped structure NBT per build id in `BUILD_SNAPSHOT_DIR` (default `<run dir>/build-snapshots`), capped by `BUILD_SNAPSHOT_MAX_VOLUME` voxels (default 2,000,000)
- `RegionSnapshot` - server-thread capture/restore, the dry-run template-vs-world scan (optionally over a snapshot overlay for revision previews) and `verify` drift scan
- `TemplateDrift` - pure tally for `verify_build` (match %, missing/extra/changed, top differences, samples)
- `SnapshotRestorer` - reversible restore: persists the current region as the opposite snapshot and a pending marker before writing, so an interrupted restore blocks further undo/redo until inspected; runs on the server thread inside the area lock
- `OverwriteTally` - pure counting/categorization for dry-run reports
- `RestoreConflicts` - pure per-block check of which later builds' standing template blocks an undo/redo/revision clear would erase (bounding-box fallback for builds without a saved template); gathered on the server thread by `endpoints/RestoreConflictCheck`

`SnapshotStore` also keeps `{id}.template.nbt` (placed structure) and, for revisions, `{id}.base.nbt` (terrain after clearing the replaced build, so revising a revision does not restore its parent). `GET /api/builds/{id}/source` returns provenance, lineage and stored snapshots; `GET /api/builds/{id}/verify` compares the template with the world.

`POST /api/builds/{id}/undo` restores the pre-placement snapshot (build becomes `REVERTED`) and saves the current region so `POST /api/builds/{id}/redo` can put it back (build becomes `COMPLETED` again). Undo and redo alternate; a duplicate returns 409, and later unreverted builds that would lose standing blocks (checked per block against their saved templates) return 409 `undo_conflict`/`redo_conflict` unless `force`. `replay_build` is not redo. See `docs/undo-and-dry-run.md`.

#### Area Locks
**Location**: `src/main/java/ca/waltermiller/mcpapi/arealock/`

`AreaLockService` holds reservations in server memory (no PostgreSQL; lost on server restart) with an idle timeout of `AREA_LOCK_IDLE_SECONDS` (default 900), renewed by successful placements and explicit `PATCH`. `AreaBounds` is the inclusive cuboid. Writes overlapping a reservation need its token in the `X-Area-Lock-Id` header (MCP: top-level `lock_id` on the tools in `tools/area_locks.py` `LOCK_WRITE_TOOLS`), and a token-bearing write must fit inside its cuboid. Queued build tasks are checked when each task writes; a lock failure stops the build as `FAILED`. 409 error codes: `area_locked`, `outside_area_lock`, `invalid_area_lock`. See `docs/area-locks.md`.

#### Site Survey
**Location**: `src/main/java/ca/waltermiller/mcpapi/survey/`

`SiteSurvey` (pure measurement; `sampleLoaded` for partly loaded areas), `WorldSurveyTerrain` (column scans from `WORLD_SURFACE`, only already-loaded chunks, max 10,000 columns per survey), `SurveyOccupancy` (overlapping reservations and recorded builds, at most `ENTRY_LIMIT` entries each; terrain-smoothing-only builds go under `builds.terrain`, the caller's own reservation is left out; `buildFootprints` gives task boxes of builds still in the world) and `PlotFinder` (pure plot ranking: prefix-sum rejection, exact grading of survivors, automatic candidate step under a work budget, greedy non-overlapping picks). Never modifies blocks or renews locks. See `docs/site-survey.md`.

#### Access Check
**Location**: `src/main/java/ca/waltermiller/mcpapi/access/`

`PlayerAccessSearch` (pure BFS over ground/climb/swim feet positions: 0.6 steps, 1.25 jumps with headroom, stairs, drops ≤3 or into water, ladders, doors per `Doors` policy, hazards avoided; reads only loaded chunks in the search box via per-column caches), `ReachabilityMap` (per-Y counts and unreached groups), `AccessCheck` (orchestration, statuses `reachable`/`unreachable`/`unknown`/`invalid_target`), `AccessRequest` (validation and search box), `WorldAccessTerrain` (server-thread `AccessCell` per block state), `VanillaAccessProbe` (villager profile). See `docs/access-check.md`.

#### Build Task System
**Location**: `src/main/java/ca/waltermiller/mcpapi/buildtask/`

A comprehensive system for queuing, persisting, and executing complex build operations:

**Architecture Pattern**: Repository-Service-Executor
- **Repositories** (`repository/`): PostgreSQL data access with implementations for Build, Task, and BuildSource entities. `BuildTransaction` locks the build row (`SELECT ... FOR UPDATE`) and hands both repositories one connection, so queue edits (append, insert, delete, reorder, update, translate) and execute/replay claims are atomic. `InterruptedExecutions` is the startup sweep for builds/tasks left mid-execution
- **Services** (`service/`): Business logic for task validation, location queries, and build orchestration
- **Models** (`model/`): Data classes (Build incl. `parentBuildId`, BuildTask, BoundingBox, TaskType, TaskStatus, BuildStatus incl. `REVERTED`/`SUPERSEDED` (`removedFromWorld()`), BuildSource (placement provenance)) plus `TaskDataTranslator`, which shifts task_data coordinates for `translate`

**Task Types:**
- `BLOCK_SET` - Place a 3D array of blocks
- `BLOCK_FILL` - Fill a rectangular region with a single block type
- `PREFAB_DOOR` - Place doors with proper orientation and hinge configuration
- `PREFAB_STAIRS` - Build staircases with optional support filling
- `PREFAB_WINDOW` - Place window panes in walls
- `PREFAB_TORCH` - Place torches (wall or floor) with proper facing
- `PREFAB_SIGN` - Place signs with text content
- `PREFAB_LADDER` - Place vertical ladders with auto-facing
- `NBT_STRUCTURE` / `TERRAIN_SMOOTH` - Auto-recorded direct writes (NBT placement, terrain smoothing); snapshot-restorable via undo/redo, never executed, replayed or cloned

**Database Schema:**
- `builds` table: Build metadata (id, name, description, world, status, timestamps, `parent_build_id` for revisions)
- `build_sources` table: placement provenance, one row per build (kind, artifact_id, schematic_id, source TEXT, entry, props, root_size, y_offset, target, details)
- `build_tasks` table: Individual tasks (id, build_id, task_order, task_type, status, task_data JSONB, description, executed_at)
- Legacy minecart rail data (`RAIL_*` tasks, `rail_planning_jobs`) is deleted on startup by `DatabaseSchema.removeLegacyRailData`; the removed feature is preserved at git tag `last-minecart-railways`

**Queue and execution rules:** `task_order` is zero-based; any queue edit normalizes it to `0..N-1` (legacy 1-based rows are left alone until then), keeping task IDs, payloads, statuses, errors and timestamps. Reorder must list every existing task ID exactly once. Execute/replay claim the build (`IN_PROGRESS`) in one transaction before returning 202, so a second claim returns 409. While a build is `IN_PROGRESS`, `COMPLETED` or `REVERTED`, queue edits are rejected. Tasks run as an async chain (each persisted `EXECUTING` before it's scheduled, and its final status after it actually finishes); the HTTP deadline never fails a running task.

#### Database Layer
**Location**: `src/main/java/ca/waltermiller/mcpapi/database/`

- **DatabaseManager**: Singleton managing HikariCP connection pool
- **DatabaseConfig**: Environment-based configuration (DB_HOST, DB_PORT, DB_NAME, DB_USER, DB_PASSWORD)
- **DatabaseSchema**: Auto-creates tables and indexes on startup

**Configuration via environment variables:**
```bash
DB_HOST=localhost
DB_PORT=5432
DB_NAME=minecraft_builds
DB_USER=minecraft
DB_PASSWORD=your_password
```

### Python MCP Server Architecture

**Location**: `/mcp/minecraft_mcp/`

#### Server Core
- **`server.py`**: `MinecraftMCPServer` class orchestrates tool registration and routing
- **`__main__.py`**: Entry point supporting stdio and SSE transports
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
  - `builds.py` - Build task management tools (create builds, add tasks, execute, replay, audit, undo/redo, clone, translate, preview, query by location, get status)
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

### Optional Schematic Service Architecture

**Location**: `/schematic-service/`

This service is intentionally separate from the Minecraft mod. The Minecraft server must start and run normally when Elasticsearch and the schematic service are unavailable.

**Data inputs** live under `schematic-service-data/`, which is ignored by git:
- `schematic_catalog_gemma3.json` - primary AI-generated searchable catalog
- `Schematics-nbt/{schematic_id}.nbt` - converted vanilla NBT files that can be placed
- `schematic-images/{schematic_id}/meta.json` - conversion/image metadata used for enrichment
- `schematic-images/{schematic_id}/{iso,top,north,south,east,west}.png` - pre-rendered previews copied locally for IDs with matching NBT files; no external symlink or mount is required. Use `scripts/copy_schematic_images.py` from `schematic-service/` to materialize a legacy symlink or copy from `--source`. Images are only served for catalogued, placeable IDs. Orientation (verified against NBT): `top` has north up/east right; side views are elevations seen from that side (`south` = +Z face at rotation NONE); `iso` is viewed from the south-east.

**Service modules:**
- `app.py` - FastAPI routes for health, search, tags, metadata, NBT download, preview images, and index rebuild (factory `create_app(config)`)
- `images.py` - Catalog-gated preview images: downscaled single views and a labelled 3x2 contact sheet (Pillow, LRU-cached)
- `catalog.py` - Catalog normalization and metadata enrichment; restricts which meta.json fields are exposed publicly via `PUBLIC_META_KEYS`
- `search.py` - Elasticsearch indexing/search plus local fallback search
- `config.py` - Environment-driven paths and Elasticsearch URL
- `main.py` - CLI entrypoint invoked by the `schematic-service` script
- `scripts/detect_ground_level.py` - standalone `uv run` script that detects terrain-fill bottom layers in a schematic and patches them into its `meta.json` under `placement`

**Configuration via environment variables (or `.env` in `schematic-service/`):**
```bash
SCHEMATIC_DATA_DIR=../schematic-service-data   # root data directory
SCHEMATIC_CATALOG_PATH=...                     # path to schematic_catalog_gemma3.json
SCHEMATIC_NBT_DIR=...                          # path to Schematics-nbt/
SCHEMATIC_IMAGES_DIR=...                       # path to schematic-images/
ELASTICSEARCH_URL=http://localhost:9200
SCHEMATIC_INDEX=minecraft_schematics
```

**HTTP API:**
- `GET /health`
- `POST /index/rebuild`
- `GET /schematics/search?q=...&limit=...&structure_type=...&style=...&size_category=...&has_interior=...&placeable=true&fallback=true`
- `GET /schematics/tags?limit=20&placeable=true&fallback=true` - most common tags
- `GET /schematics/{schematic_id}`
- `GET /schematics/{schematic_id}/nbt`
- `GET /schematics/{schematic_id}/images/{view}?max_px=...` - `view` is `sheet` or one of `iso/top/north/south/east/west`; PNG downscaled to `max_px` (64-1024; default 768, or 256 per sheet tile); 404 for ids not in the catalog

**MCP tools using this service:**
- `get_schematic_tags`
- `search_schematics`
- `get_schematic`
- `get_schematic_image` - preview sheet or single view as MCP image content (`search_schematics` can also attach small iso thumbnails via `include_thumbnails`)
- `place_schematic`

`place_schematic` fetches NBT bytes from the schematic service, then calls the Minecraft NBT placement endpoint via multipart upload. Keep this orchestration in MCP unless there is a strong reason to couple the Minecraft mod directly to the schematic service.

### Optional Starlark Build Service Architecture

**Location**: `/starlark-service/`

Compiles Starlark build scripts submitted by MCP users into placeable structure NBT using [starlark-to-nbt](https://github.com/wmill/starlark-to-nbt), which is vendored as a **git submodule** at `starlark-service/starlark-to-nbt` (run `git submodule update --init` after cloning). Like the schematic service, it is intentionally separate from the Minecraft mod and must fail gracefully when unavailable.

**Design:**
- **Stateless with a content-addressed cache**: every `POST /build` carries the full script source; successful builds are cached on disk keyed by `artifact_id = "slk_" + sha256(source, entry, props, root_size, lib_fingerprint)[:16]`, where `lib_fingerprint` hashes the submodule's `lib/*.star` and Python wrapper source (`src/starlark_to_nbt/**/*.py`) plus the Rust core's own `build_fingerprint()`, so a submodule bump invalidates cached artifacts. Output is deterministic, so identical sources always yield the same artifact id — an evicted artifact is recovered by rebuilding the same source.
- **Sandboxed builds**: the tool has no evaluation budget of its own, so each build runs in a killable subprocess (`starlark_service/runner.py`) under a wall-clock timeout (SIGKILL), an `RLIMIT_DATA` memory cap, and root-volume/NBT-byte caps. Do not lower `STARLARK_BUILD_MEMORY_MB` below ~1024: the Rust core's starlark runtime reserves ~1GB of data mappings up front and SIGABRTs under smaller caps.
- **Confined `load()`**: submitted scripts can only load from the vendored `lib/` component library and saved `library/` versions (upstream `loader_root` confinement; uniform "module not found" errors prevent filesystem probing). Scripts use `load("../lib/structural.star", ...)`, the same convention as the upstream `examples/`.
- **Script library** (`starlark-library/`, repo root, git-tracked): agents save working scripts via `POST /library` so later builds can fork them or `load()` their components. Layout is `<name>/meta.json` + append-only `v<N>.star`; versions are **immutable** (never edit/delete a published `v<N>.star` — scripts load them by pinned path and the artifact cache keys on source text only, so the lib fingerprint doesn't need to cover the library). Saves are rebuilt first and rejected (200 `{ok:false, diagnostics}`) if they fail; identical re-saves are no-ops. Grid props (2-D lists, e.g. a `ground` heightmap) are site-specific and never stored: they are stripped before the rebuild, so the saved version and its stats are the build without them, and the response lists them in `dropped_props`. Scripts load saved versions as `load("../library/<name>/v<N>.star", ...)` through the submodule loader's `mounts` option (`runner.py` mounts `library` → `STARLARK_LIBRARY_DIR`); library modules use the same load paths as top-level scripts. `meta.json` records title/description/tags/author, an optional `deprecated` mark (reason, replaced_by; hidden from search, warned on build, nothing deleted), and per version: lineage (`parent` as `name@N`, notes), entry params and UpperCamel component exports with signatures (parsed with Python `ast`, regex fallback), loads, and build stats (size, block_count, palette_top, artifact_id).
- **Artifact previews**: `GET /artifacts/{id}/images/{view}` renders the artifact with [nbt-image-gen](https://github.com/wmill/nbt-image-gen) (submodule at `starlark-service/nbt-image-gen`) on first request, in a subprocess under `STARLARK_PREVIEW_TIMEOUT_S`, into `<artifact_id>.previews/` beside the NBT (evicted with it, counted in cache bytes). Views match the schematic previews (`iso` from the south-east, `top` north up, side elevations, labelled 3x2 `sheet`), but are flattened onto a per-artifact background (slate by default; charcoal, sand or, as a last resort, magenta when the build's silhouette colours would blend in) and the iso view has material-edge outlines. Stairs, slabs, doors and trapdoors are drawn with their real shape (stair `facing`/`half`/`shape`, slab `type`, door `facing`/`open`/`hinge` and trapdoor `facing`/`open`/`half` read from the NBT palette, since nbt-image-gen's loader drops block states; door and trapdoor panels are drawn half a block thick on the face they hug, so flush vs. recessed doors show): builds containing them render at half-block resolution in the iso, top/side views and sections, with the far half of a stair or slab cell darkened in ortho views and sections. Ortho views are shaded so shape reads without perspective: the top view is lighter where higher, NW-hillshaded (same formula as the mod's `TerrainMapRenderer.hillshade`) and outlined along height steps (dark at 2+ blocks) and material changes; side views darken with depth and outline depth steps. Single `top`/side/`section` views are framed at serve time (`annotate.py`, `annotate=false` to skip): coordinate grid (world coordinates for `rgn_` regions with an origin), scale bar, orientation note and, on the top view, spot heights from `top_heights.npy`. Because exterior views hide interiors, the same route also serves on-demand **cutaways and sections** (`cut_x`/`cut_y`/`cut_z` in local coordinates: the cutaway iso removes the side facing the camera, the section looks at the cut plane with depth fading) and a **`floors`** sheet of section plans for each auto-detected storey; these variants are rendered in the same subprocess and cached in the preview directory. Bump `previews.PREVIEW_VERSION` when base renders change so stale preview directories re-render.
- **Staged builds**: scripts that misfire when pasted in one go (observers, piston doors) give writes `stage=N` (0..63) and optionally root `metadata={"stage_delay_ticks": n}`. The compiler orders execution by stage and lets a later stage replace an earlier stage's placeholder; the runner then writes one NBT per stage into `<artifact_id>.stages/stage<N>.nbt` beside the artifact (served by `GET /artifacts/{id}/nbt?stage=N`, evicted with it), and the artifact metadata gains `stages` and `stage_delay_ticks`. `place_starlark_structure` sends all stages in one placement request; unstaged builds are unchanged.
- **Support lint**: structure placement post-processes every block (`Block.postProcessState`), so blocks whose support is missing or the wrong shape vanish on paste (a lantern on a chest, a wall torch on a pane, a flower on stone, a door on a slab; sand and gravel fall). `support.py` checks the compiled volume against the 1.21.7 `canPlaceAt` rules (face capabilities "full"/"center"/"rigid" approximated from vanilla sides shapes, unknown blocks treated as full cubes, cascades followed) and the build result gains `support` (`count`, `by_block`, first 20 issues in local coordinates with the component path). An unwritten cell inside the build at or above its ground level counts as air (as in the compiler's own `unsupported_block` check, which already fails builds for unsupported redstone parts, torches, levers, buttons and pressure plates); below ground level or outside the build it is unknown terrain and not checked. Cached artifacts from an older `support.VERSION` are re-linted from their NBT on a cache hit (no component paths). MCP shows it as a "Support warning" on build, place, revise and save; it never fails a build.
- **Build failures are HTTP 200** with `{ok: false, error_kind, diagnostics, hint}` — a build that ran and produced diagnostics is a successful request, keeping the MCP edit→build-error→edit loop exception-free. `error_kind` is one of `starlark_error`, `build_error`, `timeout`, `resource_limit`, `crash`.

**Service modules:**
- `app.py` - FastAPI routes (factory `create_app(config)`)
- `config.py` - env-driven `STARLARK_*` settings
- `sandbox.py` - subprocess orchestration, concurrency cap (429 when full), timeout kill
- `runner.py` - in-subprocess build worker (`build_source` → NBT + result JSON on stdout)
- `cache.py` - artifact hashing, sharded disk layout, LRU eviction, lib fingerprint
- `library.py` - saved-script library: versioned storage, source analysis (params/exports/loads), local search
- `support.py` - support lint: blocks placement would drop (rules per block, face capabilities, cascades), from a compiled volume or a structure NBT
- `regions.py` - uploaded world regions (`POST /renders`): validation (gzip, decompressed cap, structure size/volume) and content-addressed `rgn_` ids
- `docs.py` - focused views of the component catalog plus the `library` usage topic
- `previews.py` - lazy per-artifact preview rendering (bounded concurrency, per-artifact lock), on-demand cut/floor variants, downscaled views (optionally map-framed via `Frame`) and labelled tile sheets
- `annotate.py` - map frame for single ortho views: grid step/ticks, coordinate labels per view orientation, spot heights, scale bar (Pillow's bundled font, ASCII only)
- `preview_worker.py` - in-subprocess render of all six views plus `meta.json` (with the chosen background) and `top_heights.npy`, or one cut/floors variant
- `render.py` - outlined iso renderer, shaded top/side views (`render_ortho`: `hillshade`, `edge_shade`, `top_heights`), cutaways, sections, floor detection, background choice (on top of nbt-image-gen's loader and palette); reads block states from the NBT (`load_block_states`) and draws stairs/slabs/doors/trapdoors as half-block octant shapes (`stair_octants`, `slab_octants`, `door_octants`, `trapdoor_octants`, `refine`)

**Configuration via environment variables (or `.env` in `starlark-service/`):**
```bash
STARLARK_TOOL_DIR=starlark-to-nbt        # submodule root (lib/, docs/, examples/)
STARLARK_CACHE_DIR=../starlark-service-data
STARLARK_BUILD_TIMEOUT_S=15
STARLARK_BUILD_MEMORY_MB=2048            # RLIMIT_DATA in the build subprocess; keep >= 1024
STARLARK_MAX_SOURCE_BYTES=262144
STARLARK_MAX_ROOT_VOLUME=2000000         # voxels
STARLARK_MAX_NBT_BYTES=16777216
STARLARK_MAX_CONCURRENT_BUILDS=2
STARLARK_CACHE_MAX_BYTES=1073741824
STARLARK_LIBRARY_DIR=../starlark-library # saved-script library (git-tracked; /library in Docker)
STARLARK_PREVIEW_TIMEOUT_S=30            # wall-clock cap for rendering one artifact's previews
```

**HTTP API:**
- `GET /health`
- `POST /build` — `{source, entry?, props?, root_size?}`
- `POST /renders` — raw gzipped structure NBT (optional `X-Region-Origin`/`X-Region-World` headers) → `{artifact_id: "rgn_…", size, cached}`; `rgn_` ids work on every `/artifacts/{id}` route (no source or stages)
- `GET /artifacts/{artifact_id}`, `GET /artifacts/{artifact_id}/source` and `GET /artifacts/{artifact_id}/nbt?stage=`
- `GET /artifacts/{artifact_id}/images/{view}?max_px=...&cut_x|cut_y|cut_z=...&annotate=` - `view` is `sheet`, one of `iso/top/north/south/east/west`, `section` (needs a cut), or `floors`; with a cut only `sheet` (cutaway + section), `iso` and `section` are allowed; responses carry `X-Artifact-Size` and, for `floors`, `X-Preview-Floors` (`floor:cut,...`); same sizing as the schematic image route; 400 for bad cuts, 404 for unknown artifacts, 503 if rendering fails or times out
- `GET /docs/catalog` — the script API reference (component catalog markdown)
- `GET /examples` and `GET /examples/{name}`
- `POST /library` — `{name, artifact_id | source, title, description, tags?, author?, notes?, parent?, entry?, props?, root_size?}`; title/description required for a new name
- `GET /library/search?q=&tag=&author=&max_x=&max_y=&max_z=&limit=&include_deprecated=` (deprecated entries hidden by default)
- `POST /library/{name}/deprecate` — `{reason, replaced_by?}` (another name or `name@N`) or `{undo: true}`; only `meta.json` changes, versions stay loadable
- `GET /library/{name}` (meta plus computed `used_by` reverse dependencies) and `GET /library/{name}/source?version=` (version in `X-Library-Version` header)

**MCP tools using this service:**
- `build_starlark_structure` — compile source; failure text lists numbered diagnostics for the edit loop; `include_preview` attaches a small iso render (best-effort); an optional `placement` object compiles and places in one call; an optional `ground` object surveys the footprint (`survey_site` grid, rotated with the placement via `utils/ground.py`) and passes `ground[x][z]` = walking Y minus the placement y (else the median) as an entry prop. The grid is recorded with the placement's props, so `revise_build` recompiles against the original terrain; footprint size comes from `ground.width/length`, `root_size`, props `width`/`length`, or a first build without the grid. Library helpers that consume it live in the submodule's `lib/terrain.star`
- `render_region` — render a live world region or placed build in context through `/renders`, or with `proposed` an artifact/schematic composited onto its site before placement (see `docs/world-render.md`)
- `get_starlark_preview` — preview sheet or single view of a compiled artifact as MCP image content; `cut_x`/`cut_y`/`cut_z` and `view="floors"` show interiors
- `place_starlark_structure` — fetch artifact NBT, apply its `y_offset`, place via the mod's NBT placement endpoint. The place tools (and `build_starlark_structure.placement`, `revise_build`, `place_many` labels) take an optional build `name`; without one the mod names the build from the provenance, using the build result's `root_component` (the entry's returned component name) for Starlark scripts
- `get_starlark_docs`
- `list_starlark_examples` / `get_starlark_example`
- `save_starlark_script` / `search_starlark_library` / `get_starlark_script` / `deprecate_starlark_script` — shared script library. `build_starlark_structure(library="name[@N]")` builds a saved script without resending its source (entry/props/root_size default to the saved ones, given props override; the ref is recorded in provenance `details.library`), and `revise_build(library=...)` swaps a placed build to a library script (keeps the recorded ground grid, and for another version of the same script the props changed from that version's saved ones)

As with schematics, placement orchestration stays in MCP: `place_starlark_structure` fetches NBT bytes from the starlark service and posts them to the Minecraft `/api/world/structure/place` endpoint.

### Key Patterns

1. **Endpoint Pattern**: Extend `APIEndpoint`, register routes in a private `init()` called from the constructor, and send Minecraft work to the server thread with `OperationHttp.dispatch(server::execute, work, future)`
2. **Thread Safety**: World modifications must run on the server thread. Use `OperationHttp.dispatch` rather than calling `server.execute()` directly, so shutdown can cancel callbacks that haven't started. A new write route must also be added to `OperationHttp.mutation()` and the MCP `tracked_path()`, and must respond through `respond()`/`OperationHttp.respond` so a slow edit returns 202 instead of timing out
3. **JSON Serialization**: Use Java Records for automatic Jackson serialization of DTOs; the build task system shares one `ObjectMapper` via `buildtask.Json.MAPPER`
4. **Database Access**: Use repository pattern with connection pooling via HikariCP; shared JDBC helpers live in `repository/JdbcSupport`; multi-statement writes use `*WithConnection` variants so they run in one transaction
5. **Async Operations**: Use `CompletableFuture` for non-blocking build task execution; endpoints wait on futures via `APIEndpoint.respond()` with an explicit timeout
6. **Error Handling**: Validation/bad-input errors return 400, server-side failures 500, as JSON `{"error": ...}` objects; `BuildTaskEndpoint.handle()` maps `IllegalArgumentException`→400, `IllegalStateException`→409, `SQLException`→500
7. **World Resolution**: Never inline `RegistryKey.of(RegistryKeys.WORLD, ...)` — use `WorldResolver.resolveWorldKey()`
8. **MCP Tool Design**: Each tool handler returns `CallToolResult` with formatted text content. Some clients (Claude Code) show the model only `structuredContent` when a result has it, so dispatch (`server.call_tool`) copies the text summary into it as a leading `text` key (`formatting.with_text_summary`; skipped when the text is a JSON dump). Put hints and warnings in the text, and don't use a top-level `text` key in structured payloads
9. **Optional Services**: Schematic service, Elasticsearch, and the Starlark build service must fail gracefully from MCP and must not affect Minecraft startup
10. **Area Locks**: New write paths must compute conservative bounds (`PlacementBounds`) and go through `AreaLockService` (e.g. `GuardedPlacement`) on the server thread; new MCP write tools must be added to `LOCK_WRITE_TOOLS`
11. **Starlark Build Loop**: `build_starlark_structure` failures return HTTP 200 with structured diagnostics (not exceptions) so the MCP user can edit and resubmit; untrusted script execution stays in the service's sandboxed subprocess

### Dependencies

**Java (build.gradle):**
- Javalin 6.7.0 - Web framework for HTTP server
- Jackson 2.18.2 - JSON serialization
- PostgreSQL JDBC 42.7.4 - Database driver
- HikariCP 5.1.0 - Connection pooling
- Fabric API 0.128.1+1.21.7 - Minecraft mod framework
- Minecraft 1.21.7 with Yarn mappings 1.21.7+build.8, Fabric Loader 0.16.14
- JUnit 5, Mockito, AssertJ - Testing libraries

**Python (`mcp/pyproject.toml`):** requires Python >= 3.12
- mcp >= 1.20, < 2 - Model Context Protocol SDK
- httpx >= 0.25.0 - Async HTTP client
- python-dotenv >= 0.9.9 - Environment configuration
- starlette >= 0.27.0 - ASGI framework for SSE
- uvicorn >= 0.23.0 - ASGI server
- debugpy >= 1.8.19 - Debugging support
- requests >= 2.32.5 - Synchronous HTTP (used in some utilities)

**Schematic Service (`schematic-service/pyproject.toml`):** requires Python >= 3.12
- fastapi >= 0.115.0 - HTTP API
- httpx >= 0.27.0 - Elasticsearch HTTP client
- pillow >= 10.1 - Preview image downscaling and contact sheets
- python-dotenv >= 1.0.0 - Environment configuration
- uvicorn >= 0.30.0 - ASGI server

**Starlark Service (`starlark-service/pyproject.toml`):** requires Python >= 3.13 (matches starlark-to-nbt); building the submodule needs a Rust toolchain (pinned by its `rust-toolchain.toml`)
- fastapi >= 0.115.0 - HTTP API
- python-dotenv >= 1.0.0 - Environment configuration
- uvicorn >= 0.30.0 - ASGI server
- starlark-to-nbt - editable path dependency on the vendored submodule: a mixed Rust/Python package built by maturin (Rust core compiled into the `starlark_to_nbt._core` extension, no Python runtime dependencies); uv rebuilds the extension when the submodule's Rust sources change, so submodule bumps apply without reinstalling. The Docker image compiles its wheel in a separate Rust build stage. After bumping the submodule, run `uv lock` in `starlark-service/` (CI uses `--locked`)
- nbt-image-gen - editable path dependency on the second submodule (pulls numpy and pillow) for artifact previews

### Resource Structure

**Mod Metadata**: `src/main/resources/fabric.mod.json`
- Mod ID: "mcpapi"
- Version: 0.0.1
- Entrypoint: Main (`ca.waltermiller.mcpapi.McpApiMod`); no client entrypoint or mixins; one access widener (`mcpapi.accesswidener`)
- Requires: FabricLoader >=0.16.14, Minecraft ~1.21.7, Java >=21

## Testing

**Framework**: JUnit 5 + Mockito + AssertJ
**Location**: `src/test/java/ca/waltermiller/mcpapi/`

**Test Categories:**
- Database layer tests: `DatabaseManagerTest`, `DatabaseConfigTest`, `DatabaseIntegrationTest` (integration gated behind `DB_TEST` env var)
- Operation tests: `OperationRegistryTest`, `OperationHttpTest`, `APIServerLifecycleTest`
- Endpoint tests: `CheckedDimensionsTest`, `EntitySpawnSpecTest`, `BlocksEndpointTest`, `BlocksEndpointCoreTest`, `PrefabEndpointCoreTest`, `EndpointRefactoringTest`, `PlacementBoundsTest`, `GuardedPlacementTest`, `StructurePlacementEffectTest`
- Build system tests: `BuildNamesTest`, `TaskExecutorTest`, `BuildTaskEndpointTest`, `BuildTaskEndpointIntegrationTest`, `BuildServiceTest`, `BuildTaskTest`, `BoundingBoxTest`, `TaskDataValidatorTest`, `TaskDataTranslatorTest`, `LocationQueryServiceTest`, `AtomicQueueIntegrationTest` (queue atomicity, execution claims and the interrupted-execution sweep; gated behind `DB_TEST` and requires a `DB_NAME` containing `test`)
- Area lock tests: `AreaLockServiceTest`, `AreaLockEndpointTest`
- Site survey tests: `SiteSurveyTest`, `SiteSurveyEndpointTest`, `SurveyOccupancyTest`, `PlotFinderTest`, `PlotSearchEndpointTest`
- Region capture tests: `RegionCaptureRequestTest`, `RegionCaptureEndpointTest` (incl. the composite route), `StructureCompositeTest`
- Access check tests: `PlayerAccessSearchTest` (fake `GridTerrain`: jumps, stairs, drops, ladders, trapdoors, door policies, via, limits, map), `AccessCheckEndpointTest`
- Terrain smoothing tests: `TerrainSmootherTest`, `TerrainRewriterTest`, `TerrainSmoothEndpointTest`
- Preview tests: `BlockGridTest`, `IsoRendererTest`, `PaletteTest`, `TerrainMapRendererTest`, `SurfaceCategoryTest`
- Snapshot tests: `RestoreConflictsTest`, `SnapshotStoreTest`, `SnapshotRestorerTest`, `OverwriteTallyTest`, `TemplateDriftTest`, `BuildUndoEndpointTest` (incl. source/verify routes), `NBTStructureEndpointTest` (provenance/revision request validation)
- Provenance tests: `BuildSourceTest`, `ProvenanceIntegrationTest` (gated like `AtomicQueueIntegrationTest`)

**Python Tests** (`mcp/`, run with `uv run pytest`):
- `test_backward_compatibility.py` - Backward compatibility tests
- `test_stdio_transport.py` - Stdio transport tests
- `test_debug_mode.py` - Debug mode tests
- `test_final_verification.py` - Final verification tests
- `test_schematic_tools.py` - Schematic MCP tool registration/config tests
- `test_schematic_images.py` - `get_schematic_image` and search thumbnails
- `test_starlark_tools.py` - Starlark MCP tool registration/config tests, `get_starlark_preview` and build thumbnails, building from a library script, deprecation, support warnings, build names
- `test_starlark_transport.py` - Structured Starlark results through MCP dispatch and real transport framing
- `test_undo_dry_run.py` - `undo_build`/`redo_build` and `dry_run` placement tools
- `test_build_revisions.py` - provenance sent with placements, `get_build_source`, `verify_build`, `revise_build` (Starlark, library script and schematic, corner anchor)
- `test_area_locks.py` - Lock tools, `lock_id` forwarding (incl. multipart), concurrent calls
- `test_survey_site.py` - `survey_site` handler, own-reservation `lock_id`
- `test_find_plot.py` - `find_plot` registration, plot/search summary text, errors, client payload
- `test_get_heightmap.py` - `get_heightmap` compact rows (one line per Z, X in groups of 10)
- `test_starlark_ground.py` - `build_starlark_structure(ground=...)`: footprint vs `PlacementBounds` for every rotation, relative heights, median reference, measured size, validation and survey errors
- `test_check_access.py` - `check_access` registration, summary text and errors
- `test_render_region.py` - `render_region` capture→upload→image orchestration, world→local cuts, error hints, client HTTP contract, `proposed` placement previews (offsets, validation, composite client)
- `test_place_many.py` - `place_many` registration, check-then-place ordering, offsets and provenance, dry run, batch overlaps, all problems reported with nothing placed, stop at first failure, unknown/pending outcomes, staged artifacts
- `test_placement_anchor.py` - `anchor="corner"`: NBT size reader, corner→origin for every rotation, place_starlark_structure/place_schematic/place_many/render_region proposed and `ground` with a corner anchor, recorded origin
- `test_group_undo.py` - `undo_build`/`redo_build` with `build_ids`: check-all-then-restore ordering, refused groups, stop at first failure with `reverse_order`, unknown/pending outcomes, argument validation
- `test_teleport_player.py` - `teleport_player` handler
- `test_spawn_entity.py` - `spawn_entity` options schema, passenger payload conversion, tree summary and 400 messages
- `test_terrain_map.py` - `map_terrain` images, summary text and errors
- `test_smooth_terrain.py` - `smooth_terrain` registration, dry-run images/summary, apply summary, errors
- `test_spy.py` - Spy argument sanitizing, spool events/images/pruning, dispatch unaffected by spy failures, viewer routes
- `test_feedback.py` - `send_feedback` validation, note files/pruning/rate limit, write-only receipts, nudges only on unexpected errors, hidden when off, `minecraft-feedback` CLI
- `test_operations.py` - Idempotency keys, 202 polling, pending results, `get_operation`, delayed lock-token recovery
- `test_text_summary.py` - text summary copied into `structuredContent` (order, JSON dumps skipped, no mutation)
- `test_tool_catalog.py` - every registered tool listed once in `catalog.SECTIONS`, README tool list up to date, doc links resolve

**Schematic Service Tests** (`schematic-service/`):
- `test_app.py` - FastAPI routes via `create_app`
- `test_catalog.py` - Catalog normalization and metadata sanitization
- `test_search.py` - Local fallback search behavior
- `test_images.py` - Preview downscaling, contact sheet, catalog gating, and path validation (run with `uv run --with pytest python -m pytest`)

**Starlark Service Tests** (`starlark-service/`, run with `uv run pytest`):
- `test_app.py` - Build success/failure/diagnostics, cache hits, artifact routes, examples/catalog
- `test_cache.py` - Artifact id hashing, LRU eviction, lib fingerprint
- `test_sandbox.py` - Timeout kill, resource-limit rejections, queue-full 429
- `test_support.py` - Root component name in build results; support lint rules (lantern/torch/ladder/button/door/plant/sign/gravity supports, hanging lanterns, unwritten supports skipped, cascades, report cap), `support` in build results, re-lint of stale cached artifacts
- `test_library.py` - Save/version immutability, failed-build rejection, save by artifact id, grid props dropped on save, loading saved versions, search filters, deprecation
- `test_regions.py` - `POST /renders` content addressing, validation limits, rendering uploaded regions, eviction
- `test_annotate.py` - Map frame helpers (grid step, ticks with negative origins, axis direction, spot spacing), framed views by default, world-coordinate labels for regions
- `test_previews.py` - Preview views/sheet, orientation, top-view height shading and step outlines, side-view depth shading, cutaways/sections/floors, cut validation, background choice, stale preview re-render, render failure/timeout 503, eviction of preview dirs, stair shapes (all facing/shape/half combinations against Minecraft's table), slab heights, and door/trapdoor panel sides

**Testing Best Practices** (see TESTING.md):
- Extract pure logic from endpoints into testable helper methods
- Test coordinate calculations and data transformations
- Avoid mocking heavy Minecraft classes (ServerWorld, MinecraftServer)
- Use `@ParameterizedTest` for testing multiple scenarios
- Focus on testing business logic, not framework code

## Coordinate System

Minecraft uses a right-handed 3D coordinate system:
- **X-axis**: East (positive) / West (negative) - Longitude
- **Z-axis**: South (positive) / North (negative) - Latitude
- **Y-axis**: Vertical elevation from -64 to 320 (sea level at 63)
- Units: 1 = 1 block (1 cubic meter)

## Development Notes

- Mod ID is "mcpapi" (defined in `McpApiMod.MOD_ID`)
- Web API server runs on port 7070, starts automatically with Minecraft server
- Optional schematic service runs on port 7080 when started
- Optional Starlark build service runs on port 7090 when started; its artifact cache in `starlark-service-data/` is git-ignored and safe to delete (artifacts regenerate deterministically); its script library in `starlark-library/` is durable and meant to be committed
- Database schema auto-creates on first server start
- Design docs and OpenAPI contracts live in `docs/` (`access-check.md`, `area-locks.md`, `feedback.md`, `operations-and-queues.md`, `site-survey.md`, `spy-mode.md`, `terrain-smoothing.md`, `undo-and-dry-run.md`, `world-render.md`, `openapi-{minecraft,schematics,starlark}.yaml`); update the matching OpenAPI file when changing routes
- Mod-side environment variables beyond the DB settings: `AREA_LOCK_IDLE_SECONDS`, `BUILD_SNAPSHOT_DIR`, `BUILD_SNAPSHOT_MAX_VOLUME`, `REGION_RENDER_MAX_VOLUME`
- All Minecraft operations modifying game state must run on server thread via `server.execute()`
- Build tasks are executed asynchronously and can be queried by location for spatial awareness
- Run Python commands from the relevant Python project with `uv run`
- Keep `schematic-service-data/` local-only; do not commit converted NBT files, source schematics, rendered images, or generated catalog data
- MCP server uses stdio transport by default (for Claude Desktop) but supports SSE for web clients
- Fat JAR includes all dependencies; remapped JAR is for distribution to other servers
- Container deployment requires setting `eula=true` in eula.txt and downloading Fabric server JAR

## Docker Deployment

The project includes full Docker containerization with PostgreSQL:

1. **Accept EULA**: `cp eula.txt.example eula.txt` and edit to set `eula=true`
2. **Download Fabric**: `./download-fabric-server.sh`
3. **Build mod**: `./gradlew build`
4. **Deploy**: `docker-compose up -d`

**Services:**
- `postgres` - PostgreSQL 16 database on port 5432
- `minecraft` - Fabric server with mod on ports 25565 (game) and 7070 (API)
- `mcp` - MCP server over streamable HTTP, published on localhost:3737 only; writes agent feedback to the `feedback_data` volume
- `caddy` - Optional HTTPS gateway (`Caddyfile`, `gateway` profile): automatic certificates, MCP behind the secret path `/<MCP_TOKEN>/mcp`, basic auth for the REST API and spy viewer
- `spy` - Optional spy viewer for the MCP container's tool calls (`spy` profile)
- `elasticsearch` - Optional schematic search index, enabled by the `schematics` profile
- `schematic-service` - Optional schematic catalog/NBT service on port 7080, enabled by the `schematics` profile
- `starlark-service` - Optional Starlark build service on port 7090, part of the default stack (Docker build requires the submodules: `git submodule update --init`)

**Demo server:** `scripts/deploy.sh` builds the mod locally, rsyncs the sources and builds the images on the server (see "Demo server" in README.md).

**Database access:**
```bash
docker-compose exec postgres psql -U minecraft -d minecraft_builds
```
