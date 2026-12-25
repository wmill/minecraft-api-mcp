"""HTTP API for building Starlark scripts into placeable structure NBT."""

from __future__ import annotations

import asyncio
import re
import shutil
import time
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, PlainTextResponse, Response
from pydantic import BaseModel, Field

from . import cache, library, previews, regions, support
from .config import ServiceConfig, load_config
from .docs import UnknownDocs, catalog_view
from .sandbox import BuildQueueFull, Sandbox

EXAMPLE_NAME = re.compile(r"^[a-z0-9_-]+$")


class BuildRequest(BaseModel):
    source: str
    entry: str = "build"
    props: dict[str, Any] = Field(default_factory=dict)
    root_size: list[int] | None = None


class LibrarySaveRequest(BaseModel):
    name: str
    source: str | None = None
    artifact_id: str | None = None
    entry: str | None = None
    props: dict[str, Any] | None = None
    root_size: list[int] | None = None
    title: str | None = None
    description: str | None = None
    tags: list[str] | None = None
    author: str | None = None
    notes: str | None = None
    parent: str | None = None


class LibraryDeprecateRequest(BaseModel):
    reason: str | None = None
    replaced_by: str | None = None
    undo: bool = False


def create_app(config: ServiceConfig | None = None) -> FastAPI:
    cfg = config or load_config()
    app = FastAPI(title="Minecraft Starlark Build Service")
    sandbox = Sandbox(cfg)
    renderer = previews.Renderer(cfg.cache_dir, cfg.preview_timeout_s, cfg.max_concurrent_builds)
    fingerprint = cache.lib_fingerprint(cfg.tool_dir)
    library_lock = asyncio.Lock()

    @app.get("/health")
    async def health() -> dict[str, Any]:
        lib_dir_exists = cfg.lib_dir.is_dir()
        cfg.cache_dir.mkdir(parents=True, exist_ok=True)
        return {
            "ok": lib_dir_exists,
            "lib_dir_exists": lib_dir_exists,
            "lib_fingerprint": fingerprint,
            "cache": cache.stats(cfg.cache_dir),
            "library_entries": len(library.list_meta(cfg.library_dir)),
        }

    def with_support(identifier: str, metadata: dict[str, Any]) -> dict[str, Any]:
        """Re-lint a cached artifact from its NBT when it predates the current support rules."""
        if (metadata.get("support") or {}).get("version") == support.VERSION:
            return metadata
        try:
            report = support.lint_nbt(cache.nbt_path(cfg.cache_dir, identifier), metadata.get("ground_level"))
            metadata = {**metadata, "support": report}
        except Exception:  # missing or unreadable NBT: leave the artifact as it was
            return metadata
        cache.store_metadata(cfg.cache_dir, identifier, metadata)
        return metadata

    async def run_build(request: BuildRequest) -> dict[str, Any]:
        if len(request.source.encode("utf-8")) > cfg.max_source_bytes:
            raise HTTPException(status_code=400,
                                detail=f"source exceeds {cfg.max_source_bytes} bytes")
        if request.root_size is not None and len(request.root_size) != 3:
            raise HTTPException(status_code=400, detail="root_size must be three integers")

        identifier = cache.artifact_id(request.source, request.entry, request.props,
                                       request.root_size, fingerprint)
        cached = cache.load_metadata(cfg.cache_dir, identifier)
        if cached is not None:
            cache.touch(cfg.cache_dir, identifier)
            return {**await asyncio.to_thread(with_support, identifier, cached), "cached": True}

        final_path = cache.nbt_path(cfg.cache_dir, identifier)
        final_path.parent.mkdir(parents=True, exist_ok=True)
        tmp_path = final_path.with_name(f".{uuid.uuid4().hex}.nbt.tmp")
        started = time.monotonic()
        try:
            result = await sandbox.build(request.source, request.entry, request.props,
                                         request.root_size, tmp_path)
        except BuildQueueFull as exc:
            raise HTTPException(status_code=429, detail=str(exc)) from exc

        tmp_stages = Path(f"{tmp_path}.stages")
        if not result["ok"]:
            tmp_path.unlink(missing_ok=True)
            shutil.rmtree(tmp_stages, ignore_errors=True)
            return result

        final_stages = cache.stages_dir(final_path)
        shutil.rmtree(final_stages, ignore_errors=True)
        if tmp_stages.is_dir():
            tmp_stages.replace(final_stages)
        tmp_path.replace(final_path)
        metadata = {
            "ok": True,
            "artifact_id": identifier,
            "build_ms": int((time.monotonic() - started) * 1000),
            "entry": request.entry,
            "props": request.props,
            "root_size": request.root_size,
            "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            **{key: result[key] for key in
               ("size", "block_count", "entity_count", "ground_level", "y_offset",
                "nbt_bytes", "palette")},
            # Staged builds only: install stages in order and the ticks between them.
            **{key: result[key] for key in ("stages", "stage_delay_ticks") if key in result},
            **({"support": result["support"]} if result.get("support") is not None else {}),
            **({"root_component": result["root_component"]} if result.get("root_component") else {}),
        }
        cache.store_source(cfg.cache_dir, identifier, request.source)
        cache.store_metadata(cfg.cache_dir, identifier, metadata)
        cache.evict(cfg.cache_dir, cfg.cache_max_bytes)
        return {**metadata, "cached": False}

    @app.post("/build")
    async def build(request: BuildRequest) -> dict[str, Any]:
        return await run_build(request)

    @app.post("/library")
    async def save_library(request: LibrarySaveRequest) -> dict[str, Any]:
        with library_errors():
            library.validate_name(request.name)
        if (request.source is None) == (request.artifact_id is None):
            raise HTTPException(status_code=400, detail="provide exactly one of source or artifact_id")
        source, entry, props = request.source, request.entry, request.props
        if request.artifact_id is not None:
            # Saving by artifact id reuses the source, entry, and props it was built with.
            identifier = valid_artifact_id(request.artifact_id)
            path = cache.source_path(cfg.cache_dir, identifier)
            built = cache.load_metadata(cfg.cache_dir, identifier)
            if not path.exists() or built is None:
                raise HTTPException(status_code=404, detail="artifact not found (evicted or never built); save by source instead")
            source = path.read_text(encoding="utf-8")
            entry = entry or built["entry"]
            props = built["props"] if props is None else props
        # Site-specific grids (e.g. a `ground` heightmap) never go into the library: the saved version
        # is built and recorded without them, so the entry must default them (ground=None).
        props, dropped = library.strip_grid_props(props)

        # Only scripts that build are saved, so every library version is placeable and loadable.
        result = await run_build(BuildRequest(source=source, entry=entry or "build",
                                              props=props, root_size=request.root_size))
        if not result["ok"]:
            if dropped:
                note = (f"Saved scripts are built without grid props ({', '.join(dropped)}); if the build "
                        f"needs them, give the entry a default, e.g. {dropped[0]}=None, so it builds flat.")
                result = {**result, "dropped_props": dropped,
                          "hint": f"{result['hint']} {note}" if result.get("hint") else note}
            return result
        async with library_lock:
            with library_errors():
                meta, record, created = library.save_version(
                    cfg.library_dir, request.name, source, result,
                    title=request.title, description=request.description, tags=request.tags,
                    author=request.author, notes=request.notes, parent=request.parent,
                    root_size=request.root_size,
                )
        return {
            "ok": True,
            "created": created,
            "name": meta["name"],
            "version": record["version"],
            "load_path": library.load_path(meta["name"], record["version"]),
            "artifact_id": record["artifact_id"],
            "exports": record["exports"],
            "signatures": record.get("signatures", {}),
            "params": record["params"],
            "size": record["size"],
            **({"dropped_props": dropped} if dropped else {}),
            **({"deprecated": meta["deprecated"]} if meta.get("deprecated") else {}),
            **({"support": result["support"]} if result.get("support") else {}),
        }

    @app.get("/library/search")
    async def search_library(q: str = "", tag: str | None = None, author: str | None = None,
                             max_x: int | None = None, max_y: int | None = None, max_z: int | None = None,
                             limit: int = 10, include_deprecated: bool = False) -> dict[str, Any]:
        results = library.search(library.list_meta(cfg.library_dir), q, tag=tag, author=author,
                                 max_size=(max_x, max_y, max_z), limit=limit,
                                 include_deprecated=include_deprecated)
        return {"results": results, "count": len(results)}

    @app.get("/library/{name}")
    async def get_library_entry(name: str) -> dict[str, Any]:
        with library_errors():
            meta = library.load_meta(cfg.library_dir, name)
        return {**meta, "load_path": library.load_path(meta["name"], meta["latest"]),
                "used_by": library.used_by(library.list_meta(cfg.library_dir), meta["name"])}

    @app.post("/library/{name}/deprecate")
    async def deprecate_library_entry(name: str, request: LibraryDeprecateRequest) -> dict[str, Any]:
        async with library_lock:
            with library_errors():
                meta = library.set_deprecated(cfg.library_dir, name, reason=request.reason,
                                              replaced_by=request.replaced_by, undo=request.undo)
        return {"ok": True, "name": meta["name"], "latest": meta["latest"],
                "deprecated": meta.get("deprecated")}

    @app.get("/library/{name}/source")
    async def get_library_source(name: str, version: int | None = None) -> PlainTextResponse:
        with library_errors():
            resolved, source = library.read_source(cfg.library_dir, name, version)
        return PlainTextResponse(source, media_type="text/plain",
                                 headers={"X-Library-Version": str(resolved)})

    @app.post("/renders")
    async def upload_render(request: Request) -> dict[str, Any]:
        """Store an uploaded structure NBT (a captured world region) so the artifact image routes can render it."""
        declared = request.headers.get("content-length")
        if declared is not None and declared.isdigit() and int(declared) > cfg.max_nbt_bytes:
            raise HTTPException(status_code=413, detail=f"the NBT is larger than {cfg.max_nbt_bytes} bytes")
        data = bytearray()
        async for chunk in request.stream():
            data.extend(chunk)
            if len(data) > cfg.max_nbt_bytes:
                raise HTTPException(status_code=413, detail=f"the NBT is larger than {cfg.max_nbt_bytes} bytes")
        data = bytes(data)
        try:
            origin = regions.parse_origin(request.headers.get("x-region-origin"))
            world = regions.parse_world(request.headers.get("x-region-world"))
            size = await asyncio.to_thread(regions.inspect, data, cfg.max_root_volume)
            data = await asyncio.to_thread(regions.normalize, data)
        except regions.InvalidRegion as exc:
            raise HTTPException(status_code=400, detail=f"invalid_nbt: {exc}") from None
        identifier = regions.region_id(data, origin, world)
        if cache.load_metadata(cfg.cache_dir, identifier) is not None:
            cache.touch(cfg.cache_dir, identifier)
            return {"artifact_id": identifier, "size": size, "cached": True}
        path = cache.nbt_path(cfg.cache_dir, identifier)
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_name(f".{uuid.uuid4().hex}.nbt.tmp")
        tmp.write_bytes(data)
        tmp.replace(path)
        metadata: dict[str, Any] = {"artifact_id": identifier, "kind": regions.KIND, "size": size,
                                    "nbt_bytes": len(data)}
        if origin is not None:
            metadata["origin"] = origin
        if world is not None:
            metadata["world"] = world
        cache.store_metadata(cfg.cache_dir, identifier, metadata)
        cache.evict(cfg.cache_dir, cfg.cache_max_bytes)
        return {"artifact_id": identifier, "size": size, "cached": False}

    @app.get("/artifacts/{artifact_id}")
    async def get_artifact(artifact_id: str) -> dict[str, Any]:
        metadata = cache.load_metadata(cfg.cache_dir, valid_artifact_id(artifact_id))
        if metadata is None:
            raise HTTPException(status_code=404, detail="artifact not found (evicted or never built); rebuilding the same source yields the same id")
        return metadata

    @app.get("/artifacts/{artifact_id}/source")
    async def get_artifact_source(artifact_id: str) -> PlainTextResponse:
        """The script an artifact was compiled from, so placements can record and revise it."""
        identifier = valid_artifact_id(artifact_id)
        path = cache.source_path(cfg.cache_dir, identifier)
        if cache.load_metadata(cfg.cache_dir, identifier) is None or not path.exists():
            raise HTTPException(status_code=404, detail="artifact source not found (evicted or never built); rebuilding the same source yields the same id")
        return PlainTextResponse(path.read_text(encoding="utf-8"), media_type="text/plain")

    @app.get("/artifacts/{artifact_id}/nbt")
    async def get_artifact_nbt(artifact_id: str, stage: int | None = None) -> FileResponse:
        identifier = valid_artifact_id(artifact_id)
        path = cache.nbt_path(cfg.cache_dir, identifier)
        if not path.exists():
            raise HTTPException(status_code=404, detail="artifact not found (evicted or never built); rebuilding the same source yields the same id")
        if stage is not None:
            path = cache.stage_nbt_path(cfg.cache_dir, identifier, stage)
            if stage < 0 or not path.exists():
                raise HTTPException(status_code=404, detail=f"artifact has no install stage {stage}; see its 'stages'")
        cache.touch(cfg.cache_dir, identifier)
        filename = path.name if stage is None else f"{identifier}.stage{stage}.nbt"
        return FileResponse(path, media_type="application/octet-stream", filename=filename)

    @app.get("/artifacts/{artifact_id}/images/{view}")
    async def get_artifact_image(artifact_id: str, view: str, max_px: int | None = None,
                                 cut_x: int | None = None, cut_y: int | None = None,
                                 cut_z: int | None = None, annotate: bool = True) -> Response:
        identifier = valid_artifact_id(artifact_id)
        all_views = (previews.SHEET,) + previews.VIEWS + (previews.SECTION, previews.FLOORS)
        if view not in all_views:
            raise HTTPException(status_code=400, detail=f"view must be one of {', '.join(all_views)}")
        cuts = [(axis, at) for axis, at in zip(previews.AXES, (cut_x, cut_y, cut_z)) if at is not None]
        if len(cuts) > 1:
            raise HTTPException(status_code=400, detail="give at most one of cut_x, cut_y, cut_z")
        if cuts and view not in previews.CUT_VIEWS:
            raise HTTPException(status_code=400,
                                detail=f"with a cut, view must be one of {', '.join(previews.CUT_VIEWS)}")
        if view == previews.SECTION and not cuts:
            raise HTTPException(status_code=400, detail="view=section needs cut_x, cut_y or cut_z")
        if not cache.nbt_path(cfg.cache_dir, identifier).exists():
            raise HTTPException(status_code=404, detail="artifact not found (evicted or never built); rebuilding the same source yields the same id")
        cache.touch(cfg.cache_dir, identifier)
        try:
            directory = await renderer.ensure(identifier)
            size = previews.artifact_size(directory)
            headers = {"X-Artifact-Size": "x".join(map(str, size))}
            if cuts:
                axis, at = cuts[0]
                limit = size[previews.AXES.index(axis)]
                if not 0 <= at < limit:
                    raise HTTPException(status_code=400,
                                        detail=f"cut_{axis}={at} is outside the artifact ({axis} 0..{limit - 1})")
                files = {}
                for kind in ("iso", previews.SECTION):
                    if view in (kind, previews.SHEET):
                        files[kind] = await renderer.ensure_variant(identifier, f"{kind}:{axis}:{at}",
                                                                    f"{kind}_{axis}{at}.png")
            elif view == previews.FLOORS:
                await renderer.ensure_variant(identifier, previews.FLOORS, "floors.json")
                floors = previews.read_floors(directory)
                headers["X-Preview-Floors"] = ",".join(f"{f['floor']}:{f['cut']}" for f in floors)
        except previews.PreviewFailed as exc:
            raise HTTPException(status_code=503, detail=f"preview unavailable: {exc}") from exc
        bg = previews.background(directory)
        origin = (cache.load_metadata(cfg.cache_dir, identifier) or {}).get("origin")
        origin = tuple(origin) if origin else None

        def frame(name: str, title: str | None = None, heights: bool = False) -> previews.Frame | None:
            if not annotate:
                return None
            return previews.Frame(name, size, origin, directory / previews.TOP_HEIGHTS if heights else None, title)

        if cuts:
            if view == previews.SHEET:
                tiles = tuple((previews.cut_label(kind, axis, at), path) for kind, path in files.items())
                data = previews.render_tiles(tiles, previews.clamp_px(max_px, previews.DEFAULT_CUT_TILE_PX), bg)
            else:
                shown_at = at + origin[previews.AXES.index(axis)] if origin else at
                spec = (frame(f"section_{axis}", previews.cut_label(view, axis, shown_at))
                        if view == previews.SECTION else None)
                data = previews.render_view(files[view], previews.clamp_px(max_px, previews.DEFAULT_VIEW_PX), bg, spec)
        elif view == previews.FLOORS:
            if not floors:
                raise HTTPException(status_code=400, detail="the artifact is empty; there are no floors to show")
            tiles = tuple((f"FLOOR y={f['floor']} (cut y={f['cut']})", directory / f"section_y{f['cut']}.png")
                          for f in floors)
            data = previews.render_tiles(tiles, previews.clamp_px(max_px, previews.DEFAULT_TILE_PX), bg)
        elif view == previews.SHEET:
            data = previews.render_sheet(directory, previews.clamp_px(max_px, previews.DEFAULT_TILE_PX))
        else:
            spec = None if view == "iso" else frame(view, heights=view == "top")
            data = previews.render_view(directory / f"{view}.png",
                                        previews.clamp_px(max_px, previews.DEFAULT_VIEW_PX), bg, spec)
        return Response(content=data, media_type="image/png", headers=headers)

    @app.get("/docs/catalog")
    async def get_catalog(topic: str = "quickstart", component: str | None = None) -> PlainTextResponse:
        try:
            content = catalog_view(cfg.tool_dir, topic, component)
        except UnknownDocs as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except (OSError, SyntaxError, KeyError) as exc:
            raise HTTPException(status_code=503, detail="component catalog unavailable") from exc
        return PlainTextResponse(content, media_type="text/markdown")

    @app.get("/examples")
    async def list_examples() -> dict[str, Any]:
        if not cfg.examples_dir.is_dir():
            raise HTTPException(status_code=503, detail="examples unavailable")
        examples = [
            {"name": path.stem, "summary": _summary(path)}
            for path in sorted(cfg.examples_dir.glob("*.star"))
        ]
        return {"examples": examples, "count": len(examples)}

    @app.get("/examples/{name}")
    async def get_example(name: str) -> PlainTextResponse:
        if not EXAMPLE_NAME.fullmatch(name):
            raise HTTPException(status_code=400, detail="invalid example name")
        path = cfg.examples_dir / f"{name}.star"
        if not path.exists():
            raise HTTPException(status_code=404, detail="example not found")
        return PlainTextResponse(path.read_text(encoding="utf-8"), media_type="text/plain")

    return app


@contextmanager
def library_errors() -> Iterator[None]:
    try:
        yield
    except library.LibraryError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except library.LibraryNotFound as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc


def valid_artifact_id(artifact_id: str) -> str:
    if not cache.ARTIFACT_ID_PATTERN.fullmatch(artifact_id):
        raise HTTPException(status_code=400, detail="invalid artifact_id")
    return artifact_id


def _summary(path: Path) -> str:
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("#"):
            return stripped.lstrip("# ").strip()
        if stripped:
            break
    return ""


app = create_app()
