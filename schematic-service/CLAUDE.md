# Optional schematic service

Loaded when working under `schematic-service/`. Routes: `docs/openapi-schematics.yaml`. Tests run with `uv run --with pytest python -m pytest` (pytest is not a project dependency).

### Python Schematic Service
```bash
cd schematic-service

# Run the optional schematic catalog API locally
uv run schematic-service                                      # uses main.py entrypoint (port 7080)
uv run uvicorn schematic_service.app:app --host 0.0.0.0 --port 7080  # equivalent direct form

# Smoke-check local catalog loading
uv run python -c "from schematic_service.config import load_config; from schematic_service.catalog import load_catalog; c=load_config(); docs=load_catalog(c.catalog_path,c.nbt_dir,c.images_dir); print(len(docs), sum(1 for d in docs if d['placeable']))"
```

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

**MCP tools using this service:**
- `get_schematic_tags`
- `search_schematics`
- `get_schematic`
- `get_schematic_image` - preview sheet or single view as MCP image content (`search_schematics` can also attach small iso thumbnails via `include_thumbnails`)
- `place_schematic`

`place_schematic` fetches NBT bytes from the schematic service, then calls the Minecraft NBT placement endpoint via multipart upload. Keep this orchestration in MCP unless there is a strong reason to couple the Minecraft mod directly to the schematic service.
