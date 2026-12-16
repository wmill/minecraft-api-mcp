# Repository Guidelines

- Run Python commands from the relevant Python project with `uv run` so the correct environment is used.
- This repository combines a Minecraft 1.21.7 Fabric mod, a Javalin REST API on port 7070, PostgreSQL-backed build task persistence, a Python MCP server, a Starlark build service, and an optional schematic service.
- Python projects have independent `pyproject.toml`/`uv.lock` files. Run `uv sync` and `uv run ...` from the project being changed rather than from the repository root.
- MCP and schematic services require Python 3.12+; the Starlark service requires Python 3.13+. Java targets version 21.

## Project Structure & Module Organization
- `src/main/java/ca/waltermiller/mcpapi`: Core Fabric mod, `APIServer`, endpoint classes, database layer, and build-task domain.
- `src/main/java/ca/waltermiller/mcpapi/endpoints`: REST API endpoints. Keep route registration thin and put reusable logic into core/helper classes where practical.
- `src/main/java/ca/waltermiller/mcpapi/buildtask`: Build orchestration models, repositories, and services, including location queries.
- `src/main/java/ca/waltermiller/mcpapi/database`: HikariCP/PostgreSQL configuration, schema creation, and connection management.
- `src/main/java/ca/waltermiller/mcpapi/preview`: Isometric preview grids, palettes, terrain adapters, and rendering logic.
- `src/main/java/ca/waltermiller/mcpapi/arealock`: Area reservations and write authorization; `survey/`: site suitability and occupancy queries; `snapshot/`: NBT snapshots and undo/redo restoration.
- `src/main/java/ca/waltermiller/mcpapi/operation`: Process-local mutation tracking, idempotency, polling, and shutdown coordination.
- `src/main/java/ca/waltermiller/mcpapi/terrain`: Terrain sampling, smoothing plans, guarded application, and map rendering; `marker/`: temporary particle outlines and packet-only labels.
- `src/main/java/ca/waltermiller/mcpapi/access`: Player movement search, vanilla villager path probes, and reachability maps; `survey/PlotFinder`: ranked building-site search.
- `src/main/java/ca/waltermiller/mcpapi/endpoints/RegionCaptureEndpoint.java` and `snapshot/StructureComposite.java`: Read-only live-world NBT capture and proposed-placement overlays, consumed by MCP `render_region`.
- `src/client/java/ca/waltermiller/mcpapi`: Optional client entrypoint hooks and client mixins.
- `src/main/resources`: `fabric.mod.json`, mod assets, and resource metadata.
- `src/test/java/ca/waltermiller/mcpapi`: JUnit 5 tests for endpoint cores, build-task logic, database config/manager, and utilities.
- `mcp/`: Python MCP server package (`minecraft_mcp`) that wraps the REST API and optional services as MCP tools; supports stdio, SSE, and streamable HTTP transports.
- `mcp/minecraft_mcp/handlers/structures.py`: Shared artifact/schematic loading and placement-offset logic for `render_region(proposed=...)` and `place_many`; `revisions.py`: build source, verification, and in-place revision orchestration; `utils/ground.py`: terrain grids for Starlark builds.
- `mcp/minecraft_mcp/spy.py` and `spy_viewer/`: Optional sanitized tool-call spool and separate read-only viewer on port 7095; see `docs/spy-mode.md`.
- `schematic-service/`: Optional FastAPI schematic catalog/search service on port 7080. Its local catalog, converted NBT, and image metadata live in the git-ignored `schematic-service-data/` directory.
- `starlark-service/`: Default-stack FastAPI build/cache, saved script library, and artifact preview service on port 7090. Compiler `starlark-to-nbt/` and renderer `nbt-image-gen/` are git submodules installed as editable dependencies. Follow the compiler's nested `AGENTS.md` for compiler or component-library changes. Cached artifacts live in git-ignored `starlark-service-data/`.
- `starlark-service/starlark-to-nbt/crates/`: Rust compiler core, PyO3 binding, and native CLI. The Python package is a maturin-built API over Rust; compiler behavior changes usually belong in the Rust pipeline rather than the Python wrapper.
- `starlark-service/starlark_service/render.py`, `previews.py`, and `preview_worker.py`: Block-state-aware isometric and orthographic rendering, lazy preview caching, and subprocess workers. These are separate from the Java live-world preview renderer.
- `starlark-library/`: Git-tracked saved scripts, with `<name>/meta.json` and immutable `v<N>.star` versions. Never edit or delete published versions; save a new version because imports and cached artifacts depend on their contents.
- `docs/`: OpenAPI specifications and guides for area locks, markers, site surveys/plot search, access checks, live-world renders, spy mode, terrain smoothing, operations/queues, and undo/redo/revisions. Keep affected API documentation synchronized with behavior changes.
- `scripts/`: PostgreSQL snapshot helpers, the disposable-server undo/redo regression harness, and Linux Starlark resource-limit smoke checks.
- `skills/minecraft-http-gateway`: Local Codex skill and helper scripts for using the Minecraft HTTP API.
- `nbt-gen/`: Generated `.nbt` structures and generation helpers; avoid committing large generated binaries unless required.
- `bruno/`: Saved HTTP requests for manually exercising the Minecraft, schematic, and Starlark APIs.
- Root Docker files and `docker-compose.yml`: Minecraft server image, MCP image, PostgreSQL, and the Caddy HTTPS gateway (`Caddyfile`). `scripts/deploy.sh` deploys the demo server.

## Build, Test, and Development Commands
- `./download-fabric-server.sh` or `./download-fabric-api-alternative.sh`: Fetch the Fabric server launcher and Fabric API jars when needed.
- `./gradlew build`: Compile, run tests, Loom processing, and produce mod jars under `build/libs`.
- `./gradlew compileJava`: Fast Java compile check.
- `./gradlew test`: Run the JUnit 5 test suite. Use `./gradlew test --rerun-tasks` when validating from a clean test run.
- `./gradlew remapJar`: Build the fat jar and remap it for distribution; this task already depends on `shadowJar`.
- `./gradlew runServer`: Start the dev Minecraft server with the mod loaded. `./gradlew runClient` starts a client.
- `docker compose up -d postgres`: Start the local PostgreSQL dependency used by build-task persistence.
- `docker compose up -d`: Start the composed services. The compose stack includes PostgreSQL, Minecraft, MCP, and Starlark; Caddy, the spy viewer, and schematic search are behind the `gateway`, `spy`, and `schematics` profiles.
- After Java changes, use `./gradlew dockerCompose` to stage the current remapped jar, rebuild local images, and start services. If invoking Compose builds directly, run `./gradlew prepareDocker` first; the Minecraft image consumes `build/docker/mcpapi.jar`.
- `docker compose --profile schematics up -d elasticsearch schematic-service`: Start schematic search and its Elasticsearch dependency.
- `docker compose up -d starlark-service`: Start the Starlark build service.
- Gradle Docker tasks: `./gradlew prepareDocker` stages the remapped jar; `dockerBuild`, `dockerRun`, `dockerLogs`, `dockerStop`, and `dockerCompose` support local containers. `dockerBake` builds the Bake targets and `dockerPush` publishes them; only publish when requested.
- MCP server: from `mcp/`, run `uv sync`, then `uv run minecraft-mcp` for stdio. For the container's transport locally, use `uv run minecraft-mcp --transport streamable-http --stateless --host 127.0.0.1 --port 3737` (endpoint `/mcp`). SSE remains available with `--transport sse --port 3000`.
- Spy viewer: from `mcp/`, run `uv run minecraft-spy` and open `http://127.0.0.1:7095`; set `SPY_DIR` for the MCP server and viewer to the same spool directory to enable recording.
- Schematic service: from `schematic-service/`, run `uv sync`, then `uv run schematic-service` or `uv run uvicorn schematic_service.app:app --host 0.0.0.0 --port 7080`.
- Starlark service: initialize both submodules from the repository root with `git submodule update --init --recursive`, then from `starlark-service/` run `uv sync`, `uv run starlark-service`, and `uv run pytest`.
- The service's default pytest paths omit `test_annotate.py` and `test_regions.py`; also run `uv run pytest test_annotate.py test_regions.py` when validating the complete service suite.
- Linux Starlark smoke checks: build an image with `docker build -t minecraft-starlark-smoke starlark-service`, then run `docker run --rm -i --memory=3g --ulimit core=0 minecraft-starlark-smoke python - < scripts/verify_starlark_limits.py` from the repository root. This checks normal builds, early rejection, timeout cleanup, and memory enforcement using a temporary cache.
- Starlark compiler/library: from `starlark-service/starlark-to-nbt/`, run `uv sync --dev` and `uv run pytest`; use `./scripts/rebuild_examples.sh` only when example artifacts need regeneration.
- Rust compiler changes: from the compiler submodule, run `cargo test --workspace` and `cargo clippy --workspace --all-targets` as well as the relevant Python tests. `uv sync`/`uv run` rebuild the extension after Rust source changes; follow the submodule's pinned toolchain. `uv run pytest -m "not parity"` skips the native-binary golden gate when iterating; the full suite includes it.
- Root integration smoke test: with the API running at `localhost:7070`, run `uv run ../test_api.py` from `mcp/` to use its dependencies. This script can spawn entities near online players; use a test world.
- Python MCP tests live in `mcp/`; run `uv run pytest` from that directory or target a focused file such as `uv run pytest test_starlark_tools.py`.
- Schematic tests: from `schematic-service/`, run `uv sync` and `uv run --with pytest pytest`; pytest is not declared in that project's dependencies.
- PostgreSQL backups: run `./scripts/pg_dump_snapshot.sh` from the root. `scripts/pg_restore_snapshot.sh` restores a dump; inspect its options before replacing database state. Dumps default to git-ignored `snapshots/postgres/`.

## Coding Style & Naming Conventions
- Java 21; 4-space indentation; keep files ASCII unless the file already requires otherwise.
- Java packages stay under `ca.waltermiller.mcpapi...`; classes use PascalCase, methods/fields camelCase, constants UPPER_SNAKE.
- Favor Fabric logging through `McpApiMod.LOGGER` or the logger passed into the local service.
- All Minecraft world reads/writes that must run on the server thread should use `server.execute()` or the established local endpoint pattern.
- Keep endpoint handlers small. Prefer service/core classes for validation, coordinate math, build orchestration, and other testable behavior.
- JSON payloads should follow snake_case in both the HTTP API and the MCP server.
- Use Java records/DTOs for structured request and response payloads when that matches existing endpoint style.
- Database access should stay behind repository/service classes and use `DatabaseManager` rather than ad hoc connections.
- Database startup must run the idempotent schema creation/migrations even when tables already exist. Do not gate migrations on `isSchemaInitialized()`; preserve upgrades of existing databases.
- Keep optional-service HTTP access behind the client modules in `mcp/minecraft_mcp/client`; keep MCP tool schemas, registry entries, and handlers synchronized.
- MCP dispatch copies human-readable summaries into a leading `structuredContent.text` via `formatting.with_text_summary` so clients that expose only structured results retain hints and warnings. Keep this dispatch behavior, avoid a handler-owned top-level `text` field, and preserve the JSON-dump exclusion.
- Mutations must use the established operation dispatch and MCP polling/retry helpers. Preserve `X-Operation-Id`, pollable HTTP 202 responses, and the same `Idempotency-Key` across retries. A 202 or MCP `pending` result is not completion; a 404 for an expired/unknown operation must not trigger automatic resubmission. See `docs/operations-and-queues.md`.
- Operation results must redact reservation tokens unless the caller supplies the matching idempotency key. Keep operation retention and restart limitations explicit; operation tracking is process-local, unlike persisted build tasks.
- Queue edits and execution/replay claims must lock the build row in a JDBC transaction. Queue edits normalize zero-based orders and preserve task identity/data; world execution must not hold a database transaction. Persist task execution status around actual completion, not HTTP deadlines. Preserve startup recovery of interrupted builds/tasks.
- Validate bounds and overflow before allocation, dispatch, or world access. Preserve the 100,000-block fill cap, 10,000-point heightmap cap, and 64-block per-dimension chunk cap; see `docs/operations-and-queues.md`.
- Preserve area-lock authorization in world mutation paths. Follow `GuardedPlacement` and existing endpoint patterns; `force` on undo/redo must not bypass reservations. See `docs/area-locks.md`.
- `survey_site(lock_id=...)` excludes the caller's reservation from overlaps and reports it as `own_reservation`, including whether it covers the footprint in X/Z. Surveys never renew leases or echo tokens. `find_plot` also treats the caller's reservation as free land; it samples loaded chunks only, counts skipped unloaded columns, avoids recorded build task boxes and other reservations with clearance, and returns ranked non-overlapping plots without reserving them. Preserve its 65,536-column search cap and NBT rotation/pivot placement coordinates; see `docs/site-survey.md`.
- HTTP heightmaps remain `heights[x_offset][z_offset]`; MCP `get_heightmap` formats one line per world Z, north first, with X west to east in groups of 10. Values are first-air Y for the selected surface, which can include treetops or water; use surveys for walking ground.
- `check_access` uses the custom player search or an unspawned vanilla villager probe. Preserve profile-specific movement and shared recorded-build bounds lookup; see `docs/access-check.md`.
- Live-world capture and proposed-placement composites must remain read-only: loaded chunks only, no reservations, snapshots, build records, or mutation tracking. Composite rotation, pivot, block states, explicit air and structure voids must match actual placement. Preserve artifact/schematic Y offsets and conversion between world cuts and local render coordinates; see `docs/world-render.md`.
- `place_many` checks every entry and batch overlap before writing, then places in order through normal guarded NBT placement under one optional `lock_id`. Preserve its 32-entry cap, shared structure loader, staged artifacts, offsets and provenance. Stop on failure, pending, or unknown outcomes; the batch is not atomic and each completed entry has its own undoable build. Return undo order last first; see `docs/undo-and-dry-run.md`.
- NBT dry runs must remain read-only: no chunk loading/generation or lock renewal. Snapshot capture, restoration, and build-status persistence must retain their server-thread and locking guarantees. Preserve undo/redo snapshots and pending recovery markers; see `docs/undo-and-dry-run.md`.
- Staged Starlark placement must carry ordered stage NBTs and `stage_delay_ticks` through the service, MCP client, and Java endpoint. Dry runs use the final structure only. Preserve shared stage dimensions, the 64-stage limit, and the 1..100-tick delay range (default 2). Later stages run on server ticks; complete the operation only after they finish, and retain partial-failure reporting and undo recovery if interrupted.
- Terrain-aware Starlark builds pass `ground[x][z]` in local, pre-rotation coordinates: walking Y relative to placement Y (or the median reference Y). Preserve survey rotation, footprint inference, and recorded ground props so revisions recompile against the original terrain; reusable helpers live in the compiler's `lib/terrain.star`.
- Build revisions must retain recorded source/props, replacement provenance, undo snapshots, and later-build conflict checks. Preserve area-lock checks even with `force`; see `docs/undo-and-dry-run.md` and MCP `handlers/revisions.py`.
- Terrain smoothing must sample loaded chunks, plan outside the server thread, then revalidate and snapshot inside the guarded write. Preserve built/fluid masks, undo/redo recording, and rejection of execute/replay/clone for `TERRAIN_SMOOTH` builds. Heights are standing Y (first air above ground); see `docs/terrain-smoothing.md`.
- Markers use inclusive cuboids and must remain temporary: no block edits, chunk loading, reservation acquisition/renewal, or saved entities. Clean up packet labels on expiry, removal, viewer changes, and shutdown; see `docs/area-markers.md`.
- In Starlark geometry, coordinates use `+X` east, `+Y` up, and `+Z` south, and region maxima are exclusive. Components should draw within `min_size`; preserve the compiler's structure/carve/fixture phase ordering.
- Starlark artifact cache keys include the component library, Python compiler sources, and the installed Rust core fingerprint. Preserve compiler cache invalidation, stage artifact cleanup/accounting, and immutable saved-library versions when changing build output.
- Pass the service's root-volume limit into the compiler before layout/lowering; validate fill/carve bounds before expansion. Python root dimensions must fit signed 32-bit integers and nested props integers signed 64-bit integers. Preserve structured `invalid_root_size`/`invalid_props` build errors, `resource_limit` mapping, and actual worker failures as `crash`. Use Rust `BuildResult.summary()` for response counts/palettes without materializing Python voxels/entities. Do not add a cumulative write cap; timeout and memory guards bound expensive valid builds.
- Starlark previews read NBT block states to render stair facing/shape/half, slab heights, and door/trapdoor panels. Preserve those shapes across isometric, orthographic, cutaway, and floor views. Bump `PREVIEW_VERSION` in `previews.py` when rendering changes require cached previews to regenerate; keep rendering in the bounded subprocess workflow.

## Testing Guidelines
- Add focused JUnit tests under `src/test/java/ca/waltermiller/mcpapi`, mirroring the production package, and name tests `*Test`.
- Prefer testing pure logic: coordinate calculations, validation, payload transformations, repository/service behavior, and endpoint core classes.
- Avoid mocking heavy Minecraft runtime classes such as `MinecraftServer` and `ServerWorld` unless an existing test pattern already handles it.
- Use AssertJ/JUnit 5 patterns already present in the test suite.
- Database-related tests may require local PostgreSQL; `docker compose up -d postgres` starts the expected service.
- For manual API checks, document the server state, world seed or relevant coordinates, and sample requests/responses.
- When touching the MCP server, validate affected tools with `uv run` from `mcp/` and keep handler schemas in sync with Java endpoint payloads.
- MCP coverage includes `test_get_heightmap.py`, `test_find_plot.py`, `test_place_many.py`, `test_build_revisions.py`, `test_render_region.py`, `test_spy.py`, and `test_text_summary.py`. Ground-grid behavior is covered in `test_starlark_ground.py`; preserve rotation, reference Y and recorded props.
- When touching schematic search/catalog behavior, run the focused `schematic-service/test_*.py` tests and avoid tests that depend on the large local data directory when pure fixtures are sufficient.
- When touching the Starlark service, run its service tests. When changing the compiler submodule or `lib/*.star`, also follow its nested `AGENTS.md` and run the relevant compiler tests, including rotation/library coverage for reusable components.
- Staged builds span `starlark-service/test_app.py`, `test_cache.py`, `mcp/test_starlark_tools.py`, and Java `StagedPlacementTest`/`PrefabEndpointCoreTest`. Cover stage ordering, dry runs, delayed completion, interruption, and snapshot recovery in the affected layer.
- Starlark preview changes belong in `starlark-service/test_previews.py`; preserve coverage of all stair facing/shape/half combinations, slab heights, view orientation, cutaways, stale-cache regeneration, and worker failure/timeout handling.
- Isometric preview changes should add focused tests under `src/test/java/ca/waltermiller/mcpapi/preview`; prefer small deterministic grids over live-world tests.
- Cover reservation, survey, and snapshot logic in their matching Java test packages and affected MCP tests (`test_area_locks.py`, `test_survey_site.py`, `test_undo_dry_run.py`).
- Plot search has `PlotFinderTest`/`PlotSearchEndpointTest`; access checks have `PlayerAccessSearchTest`/`AccessCheckEndpointTest`; capture/composite behavior has `RegionCaptureRequestTest`, `RegionCaptureEndpointTest`, and `StructureCompositeTest`. Keep loaded-chunk, read-only, rotation/offset, occupancy, and bounds-limit coverage intact.
- Cover operation/retry behavior and queue transactions in the Java `operation`, `buildtask`, and endpoint test packages and `mcp/test_operations.py`. Keep delayed completion, idempotent retry, redaction, and shutdown coverage intact.
- Terrain and marker changes have matching Java `terrain`/`marker` tests and MCP tests (`test_smooth_terrain.py`, `test_terrain_map.py`, `test_markers.py`). Use deterministic grids/geometry for logic tests; document live-client visual checks separately.
- `scripts/verify_undo_redo.py` is a live regression harness for a separately configured disposable server on port 7071. Run it from `starlark-service/` with `uv run ../scripts/verify_undo_redo.py --snapshot-dir ../build/redo-smoke/build-snapshots`; its server-properties guard must pass. Restart that disposable server and rerun with `--resume` for persistence coverage.

## Configuration Notes
- The REST API defaults to `http://localhost:7070`; the JVM property `-Dapi.port=<port>` overrides the port. Compose does not publish 7070 to the host; local smoke tests require a reachable API or a deliberate port mapping.
- Database environment variables: `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, and `DB_PASSWORD`.
- The MCP server reads `BASE_URL` from `mcp/.env`; it defaults to `http://localhost:7070`.
- Optional MCP service URLs are `SCHEMATIC_SERVICE_URL` (default `http://localhost:7080`) and `STARLARK_SERVICE_URL` (default `http://localhost:7090`).
- `SPY_DIR` enables optional tool-call recording; it is off when unset. Keep reservation tokens redacted and spy failures isolated from tool dispatch.
- `REGION_RENDER_MAX_VOLUME` defaults to 1,000,000 blocks for mod-side captures/composites; uploaded renders also obey the Starlark service's NBT-byte and root-volume limits.
- The schematic service uses `SCHEMATIC_DATA_DIR` and `ELASTICSEARCH_URL`; the Starlark service uses `STARLARK_TOOL_DIR`, `STARLARK_CACHE_DIR`, and `STARLARK_LIBRARY_DIR`, with resource-limit settings prefixed `STARLARK_`.
- Starlark build memory defaults to 2048 MB. Keep `STARLARK_BUILD_MEMORY_MB` at least 1024: the Rust runtime reserves about 1 GB up front. See `starlark-service/starlark_service/config.py` for timeout, volume, concurrency, cache, and preview limits.
- `AREA_LOCK_IDLE_SECONDS` defaults to 900. `BUILD_SNAPSHOT_DIR` defaults to `build-snapshots` under the server run directory; `BUILD_SNAPSHOT_MAX_VOLUME` defaults to 2,000,000 voxels.
- Compose mounts `starlark-library/` read/write separately from the artifact cache. Its schematic profile mounts the self-contained `schematic-service-data/` directory, including copied images and metadata in `schematic-images/` for IDs with matching NBT files.
- Accept the Minecraft EULA before running a server (`cp eula.txt.example eula.txt`, then set `eula=true`).
- Use `server.properties.example` as a baseline for local server configuration.

## Commit & Pull Request Guidelines
- Commits in history are short and imperative, often lowercase (for example `fix bug` or `change block set endpoint payload`); keep summaries clear and scoped.
- PRs should include behavior changes, commands run, affected endpoints/tools, database impacts, and sample JSON or screenshots when useful.
- Call out API-breaking changes, schema changes, new ports, or Docker/deployment changes.
- Keep diffs focused. Do not mix large generated `.nbt` or world data changes into unrelated code PRs.
- Treat both Starlark service submodules as separate repositories: commit changes inside the affected submodule first, then update the parent repository's gitlink intentionally.

## Security & Deployment Tips
- Keep API port 7070 and PostgreSQL restricted on public hosts. Compose binds PostgreSQL to localhost by default.
- Do not commit secrets, `.env` credentials, world data, logs, or private server state.
- Do not commit schematic source data or Starlark cache artifacts from `schematic-service-data/` or `starlark-service-data/`.
- Keep PostgreSQL dumps and world undo/redo snapshots out of commits. Preserve both snapshot directions and pending markers when backing up or recovering builds.
- The Docker stack persists Minecraft and PostgreSQL data in named volumes; `docker compose down -v` deletes that data.
- Caddy reads `MCP_TOKEN`, `BASIC_AUTH_USER`, and `BASIC_AUTH_HASH` from `.env`; keep those values out of the repository.
