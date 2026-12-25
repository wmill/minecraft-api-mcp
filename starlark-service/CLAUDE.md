# Optional Starlark build service

Loaded when working under `starlark-service/`. Routes: `docs/openapi-starlark.yaml`. After bumping either submodule, run `uv lock` here (CI uses `--locked`). Do not lower `STARLARK_BUILD_MEMORY_MB` below ~1024 (see Design).

### Python Starlark Build Service
```bash
cd starlark-service
git submodule update --init   # once, after cloning: vendors starlark-to-nbt and nbt-image-gen
uv sync

uv run starlark-service                                                # main.py entrypoint (port 7090)
uv run uvicorn starlark_service.app:app --host 0.0.0.0 --port 7090     # equivalent direct form
uv run pytest                                                          # service tests
```

### Optional Starlark Build Service Architecture

**Location**: `/starlark-service/`

Compiles Starlark build scripts submitted by MCP users into placeable structure NBT using [starlark-to-nbt](https://github.com/wmill/starlark-to-nbt), which is vendored as a **git submodule** at `starlark-service/starlark-to-nbt` (run `git submodule update --init` after cloning). Like the schematic service, it is intentionally separate from the Minecraft mod and must fail gracefully when unavailable.

**Design:**
- **Stateless with a content-addressed cache**: every `POST /build` carries the full script source; successful builds are cached on disk keyed by `artifact_id = "slk_" + sha256(source, entry, props, root_size, lib_fingerprint)[:16]`, where `lib_fingerprint` hashes the submodule's `lib/*.star` and Python wrapper source (`src/starlark_to_nbt/**/*.py`) plus the Rust core's own `build_fingerprint()`, so a submodule bump invalidates cached artifacts. Output is deterministic, so identical sources always yield the same artifact id — an evicted artifact is recovered by rebuilding the same source.
- **Sandboxed builds**: the tool has no evaluation budget of its own, so each build runs in a killable subprocess (`starlark_service/runner.py`) under a wall-clock timeout (SIGKILL), an `RLIMIT_DATA` memory cap, and root-volume/NBT-byte caps. Do not lower `STARLARK_BUILD_MEMORY_MB` below ~1024: the Rust core's starlark runtime reserves ~1GB of data mappings up front and SIGABRTs under smaller caps.
- **Confined `load()`**: submitted scripts can only load from the vendored `lib/` component library and saved `library/` versions (upstream `loader_root` confinement; uniform "module not found" errors prevent filesystem probing). Scripts use `load("../lib/structural.star", ...)`, the same convention as the upstream `examples/`.
- **Script library** (`starlark-library/`, repo root, git-tracked): agents save working scripts via `POST /library` so later builds can fork them or `load()` their components. Layout is `<name>/meta.json` + append-only `v<N>.star`; versions are **immutable** (never edit/delete a published `v<N>.star` — scripts load them by pinned path and the artifact cache keys on source text only, so the lib fingerprint doesn't need to cover the library). Saves are rebuilt first and rejected (200 `{ok:false, diagnostics}`) if they fail; identical re-saves are no-ops. Grid props (2-D lists, e.g. a `ground` heightmap) are site-specific and never stored: they are stripped before the rebuild, so the saved version and its stats are the build without them, and the response lists them in `dropped_props`. Scripts load saved versions as `load("../library/<name>/v<N>.star", ...)` through the submodule loader's `mounts` option (`runner.py` mounts `library` → `STARLARK_LIBRARY_DIR`); library modules use the same load paths as top-level scripts. `meta.json` records title/description/tags/author, an optional `deprecated` mark (reason, replaced_by; hidden from search, warned on build, nothing deleted), and per version: lineage (`parent` as `name@N`, notes), entry params and UpperCamel component exports with signatures (parsed with Python `ast`, regex fallback), loads, and build stats (size, block_count, palette_top, artifact_id).
- **Artifact previews**: `GET /artifacts/{id}/images/{view}` renders the artifact with [nbt-image-gen](https://github.com/wmill/nbt-image-gen) (submodule at `starlark-service/nbt-image-gen`) on first request, in a subprocess under `STARLARK_PREVIEW_TIMEOUT_S`, into `<artifact_id>.previews/` beside the NBT (evicted with it, counted in cache bytes). Views match the schematic previews (`iso` from the south-east, `top` north up, side elevations, labelled 3x2 `sheet`), but are flattened onto a per-artifact background (slate by default; charcoal, sand or, as a last resort, magenta when the build's silhouette colours would blend in) and the iso view has material-edge outlines. Stairs, slabs, doors and trapdoors are drawn with their real shape (stair `facing`/`half`/`shape`, slab `type`, door `facing`/`open`/`hinge` and trapdoor `facing`/`open`/`half` read from the NBT palette, since nbt-image-gen's loader drops block states; door and trapdoor panels are drawn half a block thick on the face they hug, so flush vs. recessed doors show): builds containing them render at half-block resolution in the iso, top/side views and sections, with the far half of a stair or slab cell darkened in ortho views and sections. Torches and lanterns are drawn in the iso as small oversized boxes in glowing colours (`light_fixtures`; soul, redstone and copper variants have their own colour, and the mod's `preview/LightFixture` uses the same geometry), and as a full cell of that colour in the other views. Ortho views are shaded so shape reads without perspective: the top view is lighter where higher, NW-hillshaded (same formula as the mod's `TerrainMapRenderer.hillshade`) and outlined along height steps (dark at 2+ blocks) and material changes; side views darken with depth and outline depth steps. Single `top`/side/`section` views are framed at serve time (`annotate.py`, `annotate=false` to skip): coordinate grid (world coordinates for `rgn_` regions with an origin), scale bar, orientation note and, on the top view, spot heights from `top_heights.npy`. Because exterior views hide interiors, the same route also serves on-demand **cutaways and sections** (`cut_x`/`cut_y`/`cut_z` in local coordinates: the cutaway iso removes the side facing the camera, the section looks at the cut plane with depth fading) and a **`floors`** sheet of section plans for each auto-detected storey; these variants are rendered in the same subprocess and cached in the preview directory. Bump `previews.PREVIEW_VERSION` when base renders change so stale preview directories re-render.
- **Staged builds**: scripts that misfire when pasted in one go (observers, piston doors) give writes `stage=N` (0..63) and optionally root `metadata={"stage_delay_ticks": n}`. The compiler orders execution by stage and lets a later stage replace an earlier stage's placeholder; the runner then writes one NBT per stage into `<artifact_id>.stages/stage<N>.nbt` beside the artifact (served by `GET /artifacts/{id}/nbt?stage=N`, evicted with it), and the artifact metadata gains `stages` and `stage_delay_ticks`. `place_starlark_structure` sends all stages in one placement request; unstaged builds are unchanged.
- **Support lint**: structure placement post-processes every block (`Block.updateFromNeighbourShapes`), so blocks whose support is missing or the wrong shape vanish on paste (a lantern on a chest, a wall torch on a pane, a flower on stone, a door on a slab; sand and gravel fall). `support.py` checks the compiled volume against block survival rules (`canSurvive`) written from 1.21.7 (face capabilities "full"/"center"/"rigid" approximated from vanilla sides shapes, unknown blocks treated as full cubes, cascades followed) and the build result gains `support` (`count`, `by_block`, first 20 issues in local coordinates with the component path). An unwritten cell inside the build at or above its ground level counts as air (as in the compiler's own `unsupported_block` check, which already fails builds for unsupported redstone parts, torches, levers, buttons and pressure plates); below ground level or outside the build it is unknown terrain and not checked. Cached artifacts from an older `support.VERSION` are re-linted from their NBT on a cache hit (no component paths). MCP shows it as a "Support warning" on build, place, revise and save; it never fails a build.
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
- `render.py` - outlined iso renderer, shaded top/side views (`render_ortho`: `hillshade`, `edge_shade`, `top_heights`), cutaways, sections, floor detection, background choice (on top of nbt-image-gen's loader and palette); reads block states from the NBT (`load_block_states`) and draws stairs/slabs/doors/trapdoors as half-block octant shapes (`stair_octants`, `slab_octants`, `door_octants`, `trapdoor_octants`, `refine`) and torches/lanterns as boxes (`light_fixtures`)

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

**MCP tools using this service:**
- `build_starlark_structure` — compile source; failure text lists numbered diagnostics for the edit loop; `include_preview` attaches a small iso render (best-effort); an optional `placement` object compiles and places in one call; an optional `ground` object surveys the footprint (`survey_site` grid, rotated with the placement via `utils/ground.py`) and passes `ground[x][z]` = walking Y minus the placement y (else the median) as an entry prop. The grid is recorded with the placement's props, so `revise_build` recompiles against the original terrain; footprint size comes from `ground.width/length`, `root_size`, props `width`/`length`, or a first build without the grid. Library helpers that consume it live in the submodule's `lib/terrain.star`
- `render_region` — render a live world region or placed build in context through `/renders`, or with `proposed` an artifact/schematic composited onto its site before placement (see `docs/world-render.md`)
- `get_starlark_preview` — preview sheet or single view of a compiled artifact as MCP image content; `cut_x`/`cut_y`/`cut_z` and `view="floors"` show interiors
- `place_starlark_structure` — fetch artifact NBT, apply its `y_offset`, place via the mod's NBT placement endpoint. The place tools (and `build_starlark_structure.placement`, `revise_build`, `place_many` labels) take an optional build `name`; without one the mod names the build from the provenance, using the build result's `root_component` (the entry's returned component name) for Starlark scripts
- `get_starlark_docs`
- `list_starlark_examples` / `get_starlark_example`
- `save_starlark_script` / `search_starlark_library` / `get_starlark_script` / `deprecate_starlark_script` — shared script library. `build_starlark_structure(library="name[@N]")` builds a saved script without resending its source (entry/props/root_size default to the saved ones, given props override; the ref is recorded in provenance `details.library`), and `revise_build(library=...)` swaps a placed build to a library script (keeps the recorded ground grid, and for another version of the same script the props changed from that version's saved ones)

As with schematics, placement orchestration stays in MCP: `place_starlark_structure` fetches NBT bytes from the starlark service and posts them to the Minecraft `/api/world/structure/place` endpoint.
