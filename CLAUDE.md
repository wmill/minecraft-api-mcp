# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

A Minecraft 26.4.1 Fabric mod plus a Python Model Context Protocol (MCP) server that lets AI models act on a Minecraft server. The mod exposes REST endpoints on port 7070 (override with `-Dapi.port`); the MCP server wraps them as tools.

- Java Fabric mod (Javalin REST API) — architecture in `src/CLAUDE.md`
- Python MCP server (stdio and SSE/streamable HTTP) — `mcp/CLAUDE.md`
- PostgreSQL for recorded builds (undo/redo, revisions, location queries); in-memory area locks so several MCP conversations can build on one server
- Optional schematic catalog service on port 7080 with Elasticsearch search — `schematic-service/CLAUDE.md`
- Optional Starlark build service on port 7090 — `starlark-service/CLAUDE.md`. starlark-to-nbt and nbt-image-gen are git submodules: run `git submodule update --init` after cloning
- Design docs and OpenAPI contracts in `docs/`; update the matching `openapi-{minecraft,schematics,starlark}.yaml` when changing routes

## Commands

```bash
./gradlew build                   # mod jar + tests
./gradlew test                    # Java tests; report at build/reports/tests/test/index.html
./gradlew runServer               # server with the mod loaded
docker compose up -d              # full stack (postgres, minecraft, mcp, starlark-service)
docker compose --profile schematics up -d elasticsearch schematic-service
curl -X POST http://localhost:7080/index/rebuild   # rebuild schematic search index
```

Python projects (`mcp/`, `schematic-service/`, `starlark-service/`): run everything from the project directory with `uv run` (e.g. `uv run pytest`; `schematic-service` does not declare pytest, so there use `uv run --with pytest python -m pytest`).

Database integration tests (`DatabaseIntegrationTest`, `BuildDatabaseIntegrationTest`, `ProvenanceIntegrationTest`) only run with the `DB_TEST` env var set, and the latter two require a `DB_NAME` containing `test`. Testing practices: `TESTING.md` (extract pure logic from endpoints; avoid mocking heavy Minecraft classes such as `ServerLevel`/`MinecraftServer`).

## Key Patterns

1. **Endpoint Pattern**: Extend `APIEndpoint`, register routes in a private `init()` called from the constructor, and send Minecraft work to the server thread with `OperationHttp.dispatch(server::execute, work, future)`
2. **Thread Safety**: World modifications must run on the server thread. Use `OperationHttp.dispatch` rather than calling `server.execute()` directly, so shutdown can cancel callbacks that haven't started. A new write route must also be added to `OperationHttp.mutation()` and the MCP `tracked_path()`, and must respond through `respond()`/`OperationHttp.respond` so a slow edit returns 202 instead of timing out
3. **JSON Serialization**: Use Java Records for automatic Jackson serialization of DTOs; the build task system shares one `ObjectMapper` via `buildtask.Json.MAPPER`
4. **Database Access**: Use repository pattern with connection pooling via HikariCP; shared JDBC helpers live in `repository/JdbcSupport`; multi-statement writes use `*WithConnection` variants so they run in one transaction
5. **Async Operations**: Use `CompletableFuture` for work on the server thread; endpoints wait on futures via `APIEndpoint.respond()` with an explicit timeout
6. **Error Handling**: Validation/bad-input errors return 400, server-side failures 500, as JSON `{"error": ...}` objects; `BuildTaskEndpoint.handle()` maps `IllegalArgumentException`→400, `IllegalStateException`→409, `SQLException`→500
7. **World Resolution**: Never inline `ResourceKey.create(Registries.DIMENSION, ...)` — use `WorldResolver.resolveWorldKey()`
8. **MCP Tool Design**: Each tool handler returns `CallToolResult` with formatted text content. Some clients (Claude Code) show the model only `structuredContent` when a result has it, so dispatch (`server.call_tool`) copies the text summary into it as a leading `text` key (`formatting.with_text_summary`; skipped when the text is a JSON dump). Put hints and warnings in the text, and don't use a top-level `text` key in structured payloads
9. **Optional Services**: Schematic service, Elasticsearch, and the Starlark build service must fail gracefully from MCP and must not affect Minecraft startup
10. **Structure NBT**: `StructureTemplate.load` does not data-fix. Pass structure NBT from outside the running server (uploads, files) through `StructureNbt.upgrade` first, or structures from before 26.x load as all air. Palette entries are `id`/`properties` in the mod; the Starlark service still writes and reads `Name`/`Properties` (DataVersion 4438), which the mod upgrades on upload and `regions.normalize` converts back for captured regions
11. **Area Locks**: New write paths must compute conservative bounds (`PlacementBounds`) and go through `AreaLockService` (e.g. `GuardedPlacement`) on the server thread; new MCP write tools must be added to `LOCK_WRITE_TOOLS`
12. **Starlark Build Loop**: `build_starlark_structure` failures return HTTP 200 with structured diagnostics (not exceptions) so the MCP user can edit and resubmit; untrusted script execution stays in the service's sandboxed subprocess


## Development Notes

- Optional services (schematic service, Elasticsearch, Starlark service) must fail gracefully from MCP and must never affect Minecraft startup
- `starlark-service-data/` (artifact cache) is git-ignored and safe to delete; `starlark-library/` is durable and meant to be committed — never edit or delete a published `v<N>.star`
- Keep `schematic-service-data/` local-only; do not commit converted NBT files, source schematics, rendered images, or generated catalog data
- Mod-side environment variables beyond the DB settings (`DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`): `AREA_LOCK_IDLE_SECONDS`, `BUILD_SNAPSHOT_DIR`, `BUILD_SNAPSHOT_MAX_VOLUME`, `REGION_RENDER_MAX_VOLUME`
- After adding or re-describing an MCP tool, regenerate `mcp/README.md` with `uv run python -m minecraft_mcp.tools.catalog --write` (from `mcp/`)

## Docker Deployment

1. `cp eula.txt.example eula.txt` and set `eula=true`
2. `./download-fabric-server.sh`
3. `./gradlew dockerCompose` (the Starlark image needs the submodules)

`dockerCompose` stages the current fat jar as `build/docker/mcpapi.jar` (`prepareDocker`), then runs `docker compose up -d --build`. `./gradlew build` does not refresh that jar, so before running `docker compose` or `docker build` yourself, run `./gradlew prepareDocker` or the image gets an old mod.

Optional profiles: `schematics` (elasticsearch, schematic-service), `gateway` (caddy HTTPS: MCP behind the secret path `/<MCP_TOKEN>/mcp`, basic auth for the REST API and spy viewer), `spy` (spy viewer). The `mcp` service is published on localhost:3737 only and writes agent feedback to the `feedback_data` volume.

**Demo server:** `scripts/deploy.sh` builds the mod locally, rsyncs the sources and builds the images on the server (see "Demo server" in README.md).

**Database access:** `docker compose exec postgres psql -U minecraft -d minecraft_builds`
