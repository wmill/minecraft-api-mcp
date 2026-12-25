# Java mod architecture

Loaded when working under `src/`. Repo-wide rules (Key Patterns) live in the root `CLAUDE.md`. Testing practices: `TESTING.md`.

### Core Java Components

#### Mod Initialization
- **McpApiMod** (`src/main/java/ca/waltermiller/mcpapi/McpApiMod.java`): Main mod entrypoint that calls `APIServer.start` on `SERVER_STARTED` and `APIServer.stop` on `SERVER_STOPPING` (database initialization is owned by the build task system inside `APIServer`)
- **APIServer** (`src/main/java/ca/waltermiller/mcpapi/APIServer.java`): Javalin-based web server on port 7070 (override with `-Dapi.port`), orchestrates endpoint registration and initializes build system. On startup it marks builds left `IN_PROGRESS` and tasks left `EXECUTING` as `FAILED` (`InterruptedExecutions`), since execution state doesn't survive the process. `stop()` closes operation admission, then a cleanup thread (never the server thread) waits at most 10s for workers before closing PostgreSQL; `start()` refuses to run until that cleanup finishes (`stopped()`)

#### Endpoint System
**Location**: `src/main/java/ca/waltermiller/mcpapi/endpoints/`

Most endpoints extend the `APIEndpoint` base class; the area lock, area marker, survey, plot search, access check, region capture and terrain smoothing endpoints are standalone classes. The base class provides:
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
- `NBTStructureEndpoint` - Place NBT data structures; snapshots the target cuboid before writing (undo) and supports `dry_run` overwrite reports. Optional `provenance` JSON (Starlark script/props or schematic id, `BuildSource`) is stored with the recorded build and the placed template is saved for verify. Optional `name` labels the recorded build; otherwise `buildtask/service/BuildNames` derives it (a revision keeps a chosen parent name, else "Starlark: <library ref | root component>", "Schematic: <title>" from the provenance, else "NBT: <filename>"), and the response returns it as `build_name`. `replaces_build_id` revises a COMPLETED placement in place (clear to its saved terrain, place, parent becomes `SUPERSEDED`; 409 `revision_conflict` unless `force`). Staged placement: repeated `stage_nbt_file` parts are placed instead of `nbt_file` (which still drives bounds and dry runs) — stage 0 under the snapshot and build record, later stages `stage_delay_ticks` apart via `StagedPlacement` (an `END_SERVER_TICK` scheduler, cancelled on `SERVER_STOPPING`), each re-checking the lock and writing with `UPDATE_ALL`
- `RainFireEndpoint` - Rain fire effect over a radius
- `AreaLockEndpoint` - Acquire/renew/resize/release/list area reservations (`/api/area-locks`)
- `TerrainSmoothEndpoint` - Ground smoothing (`POST /api/world/terrain/smooth`, MCP `smooth_terrain`): gaussian/median/bilateral filters or a flat pad, vegetation cleared, built/fluid columns masked; `dry_run` returns before/after relief and change maps; writes are lock-checked, snapshotted and recorded as an undoable `TERRAIN_SMOOTH` build (logic in `terrain/`)
- `SiteSurveyEndpoint` - Read-only footprint assessment (`POST /api/world/blocks/survey`): walking-plane heights, slope, water/lava/vegetation coverage, cut/fill grading suggestion, overlapping reservations and builds; an optional `lock_id` leaves the caller's own reservation out of the overlaps and reports it as `own_reservation` (with `covers_footprint`) without renewing it; `include_grid` adds `ground_grid` (walking Y per column) (logic in `survey/`)
- `PlotSearchEndpoint` - Read-only plot search (`POST /api/world/blocks/plots`, MCP `find_plot`): samples a search area of up to 65,536 columns (loaded chunks only, unloaded skipped and counted), avoids recorded builds' task boxes and reservations (plus `clearance`; own `lock_id` is free), and returns non-overlapping plots ranked by earthwork per column with walking Y and placement x/y/z/rotation (logic in `survey/PlotFinder`)
- `AccessCheckEndpoint` - Read-only path check (`POST /api/world/access/check`, MCP `check_access`): start → named targets (optional `via` doorway) and an optional reachability map (`build_id` or cuboid) with per-level reachable counts and unreached indoor/outdoor groups; `player` profile is our own movement search, `villager` runs vanilla `PathFinder` with an unspawned villager (no ladders). `build_id` bounds come from a `BuildLookup` set in `APIServer.initializeBuildTaskSystem` (logic in `access/`)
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

Isometric PNG preview of builds (`preview_build`): `BlockSink` abstraction (`WorldBlockSink` writes to the world, `RecordingBlockSink` records for dry runs), `BlockGrid` sparse voxel container, `IsoRenderer` (scale bounds `MIN_SCALE`/`MAX_SCALE`), `Palette`, `LightFixture` (torches and lanterns drawn as small glowing boxes; geometry and colours kept in step with the Starlark service's `render.light_fixtures`).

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
