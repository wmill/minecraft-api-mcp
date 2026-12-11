"""Handlers for compilation, focused documentation, and optional world placement."""

from __future__ import annotations

from ..client.operations import PendingOperation, pending_result

import base64
import re
from typing import Any

import httpx
from mcp.types import CallToolResult, ImageContent, TextContent
from pydantic import ValidationError

from ..client.minecraft_api import MinecraftAPIClient
from ..client.starlark_service import StarlarkServiceClient
from ..config import STARLARK_SERVICE_URL
from ..utils.formatting import area_lock_error, conflict_lines, format_dry_run, format_success_response, undo_hint
from ..utils.starlark_diagnostics import compact_diagnostics, diagnostic_text
from ..utils import ground as terrain
from ..utils.starlark_models import GroundSpec, Placement, StarlarkResult

THUMBNAIL_PX = 384
ORIENTATION_NOTE = ("Top view has north up and east right; side views are elevations seen from that side "
                    "(south = the +Z face, the default front); iso is viewed from the south-east.")
FRAMED_VIEWS = ("top", "north", "south", "east", "west")
FRAME_NOTE = ("Single top/side/section views are framed like a map: grid lines labelled with coordinates, a "
              "scale bar, and on the top view spot heights (y of the topmost block). Shading: on the top view "
              "lighter = higher and slopes are lit from the north-west, with dark lines at drops of 2+ blocks; "
              "on side views darker = further back.")

BUILD_FIELDS = ("artifact_id", "size", "block_count", "entity_count", "ground_level",
                "y_offset", "cached", "build_ms", "nbt_bytes", "palette", "stages", "stage_delay_ticks", "support")


def _starlark_client() -> StarlarkServiceClient:
    return StarlarkServiceClient(STARLARK_SERVICE_URL)


def _response(payload: dict[str, Any], text: str) -> CallToolResult:
    value = StarlarkResult.model_validate(payload).model_dump(exclude_none=True)
    return CallToolResult(content=[TextContent(type="text", text=text)],
                          structuredContent=value, isError=not value["ok"])


def _failure(kind: str, message: str, hint: str | None = None, **extra) -> CallToolResult:
    return _response({"ok": False, "error_kind": kind, "message": message, "hint": hint, **extra},
                     message + (f"\n{hint}" if hint else ""))


def _detail(exc: httpx.HTTPStatusError) -> str:
    try:
        body = exc.response.json()
        detail = body.get("detail", body.get("error", str(exc)))
        if isinstance(detail, list):
            return "; ".join(".".join(str(p) for p in item.get("loc", [])) + ": " + item.get("msg", str(item))
                             for item in detail)
        return str(detail)
    except (ValueError, AttributeError, TypeError):
        return str(exc)


def _service_error(exc: Exception, **extra) -> CallToolResult:
    if isinstance(exc, httpx.HTTPStatusError):
        status = exc.response.status_code
        if status in (400, 422):
            return _failure("invalid_request", _detail(exc), **extra)
        if status == 429:
            return _failure("busy", _detail(exc), "Retry compilation shortly.", **extra)
        if status == 404:
            return _failure("not_found", _detail(exc), **extra)
    if isinstance(exc, httpx.HTTPError):
        return _failure("unavailable", f"Starlark service unavailable: {exc}",
                        "Start the starlark compose profile or check STARLARK_SERVICE_URL.", **extra)
    return _failure("internal_error", str(exc), **extra)


SUPPORT_SHOWN = 5


def support_text(support: dict[str, Any] | None) -> str:
    """Warning for blocks Minecraft drops on placement (unsupported torches, lanterns, doors ...), or ""."""
    if not support or not support.get("count"):
        return ""
    count = support["count"]
    shown = []
    for issue in support.get("issues", [])[:SUPPORT_SHOWN]:
        x, y, z = issue["pos"]
        where = f" in {issue['component']}" if issue.get("component") else ""
        cascade = " once its own support drops" if issue.get("cascade") else ""
        shown.append(f"{issue['block']} at ({x}, {y}, {z}){where} needs {issue['needs']}, found "
                     f"{issue['found']}{cascade}")
    more = f"; +{count - len(shown)} more" if count > len(shown) else ""
    counts = ", ".join(f"{block} x{n}" for block, n in (support.get("by_block") or {}).items())
    return (f"Support warning: {count} block(s) would drop when placed, because Minecraft removes blocks "
            f"without a valid support ({counts}): " + "; ".join(shown) + more + ". Coordinates are local. "
            "Move them or give them a proper support (a full block, or a chain/fence for a hanging lantern); "
            "unwritten cells above ground level count as air, since the site is normally clear there.")


def _build_summary(result: dict[str, Any]) -> str:
    size = "x".join(str(n) for n in result["size"])
    warning = support_text(result.get("support"))
    return (f"Compiled {result['artifact_id']}{' (cached)' if result.get('cached') else ''}: "
            f"{size}, {result['block_count']} blocks, {result.get('entity_count', 0)} entities, "
            f"ground_level={result.get('ground_level', 0)}, {result.get('build_ms', 0)} ms."
            + (f" {len(result['stages'])} install stages, {result.get('stage_delay_ticks')} ticks apart"
               " (placement installs them in order)." if result.get("stages") else "")
            + (f"\n{warning}" if warning else ""))


LIBRARY_LOAD = re.compile(r"""load\(\s*["']\.\./library/([A-Za-z0-9_.-]+)/v(\d+)\.star["']""")


def library_loads(source: str | None) -> list[str]:
    """Saved library versions a script loads, as name@N."""
    return sorted({f"{name}@{version}" for name, version in LIBRARY_LOAD.findall(source or "")})


LIBRARY_REF = re.compile(r"^([a-z][a-z0-9_]{1,47})(?:@(\d+))?$")


class LibraryFailure(Exception):
    """A library reference that could not be resolved; `result` is the tool error to return."""

    def __init__(self, result: CallToolResult):
        super().__init__("library reference not resolved")
        self.result = result


def deprecation_text(ref: str, deprecated: dict[str, Any]) -> str:
    replaced = f" Use {deprecated['replaced_by']} instead." if deprecated.get("replaced_by") else ""
    return f"Warning: {ref} is deprecated: {deprecated.get('reason')}.{replaced}"


async def resolve_library(client: StarlarkServiceClient, ref: str) -> dict[str, Any]:
    """A saved script by "name" (latest) or "name@N": its source, version record and notes for the agent."""
    match = LIBRARY_REF.fullmatch(ref.strip())
    if not match:
        raise LibraryFailure(_failure("invalid_request", f"library must be a saved script name or name@version, got {ref!r}.",
                                      "Use search_starlark_library to find saved scripts."))
    name, version = match[1], int(match[2]) if match[2] else None
    try:
        meta = await client.get_library_entry(name)
        resolved, source = await client.get_library_source(name, version)
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code in (400, 404):
            raise LibraryFailure(_failure("not_found", _detail(exc), "Use search_starlark_library to find saved scripts.")) from exc
        raise
    record = next(v for v in meta["versions"] if v["version"] == resolved)
    pinned = f"{name}@{resolved}"
    notes = []
    if meta.get("deprecated"):
        notes.append(deprecation_text(name, meta["deprecated"]))
    if resolved != meta["latest"]:
        notes.append(f"Note: {pinned} is not the latest version (v{meta['latest']}).")
    return {"ref": pinned, "source": source, "record": record, "meta": meta, "notes": notes}


def library_props(record: dict[str, Any], props: dict[str, Any] | None) -> dict[str, Any]:
    """The props a library version was saved with, overridden by `props`."""
    return {**(record.get("props") or {}), **(props or {})}


def starlark_provenance(metadata: dict[str, Any], source: str | None, request: dict[str, Any],
                        requested: dict[str, int], applied_offset: int, apply_y_offset: bool) -> dict[str, Any]:
    """What the mod records with the build so revise_build can recompile it later."""
    provenance: dict[str, Any] = {
        "kind": "starlark", "artifact_id": metadata["artifact_id"], "entry": request.get("entry") or "build",
        "props": request.get("props") or {}, "y_offset": applied_offset, "target": requested,
        "details": {"apply_y_offset": apply_y_offset, "library_loads": library_loads(source)},
    }
    if request.get("library"):
        provenance["details"]["library"] = request["library"]
    if metadata.get("root_component"):
        # The mod names the build after it ("Starlark: Windmill") when there is no library ref or chosen name.
        provenance["details"]["root_component"] = metadata["root_component"]
    if request.get("root_size") is not None:
        provenance["root_size"] = request["root_size"]
    if source is not None:
        provenance["source"] = source
    return provenance


def revision_conflict(exc: Exception) -> dict[str, Any] | None:
    """The 409 body of a revision refused because later builds overlap the replaced build."""
    if not isinstance(exc, httpx.HTTPStatusError) or exc.response.status_code != 409:
        return None
    try:
        body = exc.response.json()
    except ValueError:
        return None
    return body if isinstance(body, dict) and body.get("code") == "revision_conflict" else None


def revision_conflict_text(body: dict[str, Any]) -> str:
    return "\n".join([str(body.get("error")), *conflict_lines(body)]) + "\n"


async def _place(api_client: MinecraftAPIClient, client: StarlarkServiceClient,
                 metadata: dict[str, Any], placement: Placement, *, source: str | None = None,
                 request: dict[str, Any] | None = None, replaces_build_id: str | None = None,
                 force: bool = False) -> CallToolResult:
    """Place a compiled artifact. `source`/`request` (entry, props, root_size) are recorded as the
    build's provenance; without `source` it is fetched from the service (best effort)."""
    artifact_id = metadata["artifact_id"]
    requested = {key: getattr(placement, key) for key in ("x", "y", "z")}
    position = {**requested, "y": placement.y + (metadata.get("y_offset", 0) if placement.apply_y_offset else 0)}
    outcome = {"status": "failed", "requested_position": requested, "position": position,
               "world": placement.world, "rotation": placement.rotation}
    retry_tool = "revise_build" if replaces_build_id else "place_starlark_structure"
    # A staged build is placed stage by stage; a dry run only needs the finished structure.
    stage_ids = [] if placement.dry_run else [s["stage"] for s in metadata.get("stages") or []]
    try:
        nbt = await client.get_artifact_nbt(artifact_id)
        stages = [await client.get_artifact_nbt(artifact_id, stage) for stage in stage_ids]
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc, artifact_id=artifact_id, placement=outcome)
    try:
        origin_x, origin_z, anchor = terrain.anchored_origin(placement.x, placement.z, placement.rotation,
                                                             placement.anchor, nbt)
    except ValueError as exc:
        return _failure("invalid_structure", f"Can't read the artifact's size for anchor='corner': {exc}",
                        artifact_id=artifact_id, placement=outcome)
    if anchor:
        # The origin is what the mod places at and what is recorded, so revise_build keeps the position.
        requested = {**requested, "x": origin_x, "z": origin_z}
        position.update(x=origin_x, z=origin_z)
        outcome["anchor"] = anchor
    anchor_note = f" {terrain.anchor_text(anchor)}" if anchor else ""
    provenance = None
    if not placement.dry_run:
        if source is None:
            try:
                fetched = await client.get_artifact_source(artifact_id)
            except Exception:
                fetched = None
            # Without it the build is still recorded by artifact id; the script just cannot be shown or revised.
            source = fetched if isinstance(fetched, str) else None
        provenance = starlark_provenance(
            metadata, source, request if request is not None else metadata, requested,
            position["y"] - requested["y"], placement.apply_y_offset)
    try:
        result = await api_client.place_nbt_structure_bytes(
            nbt, f"{artifact_id}.nbt", position["x"], position["y"], position["z"],
            placement.world, placement.rotation, placement.include_entities, True, placement.dry_run,
            **({"stages": stages, "stage_delay_ticks": metadata.get("stage_delay_ticks")} if stages else {}),
            **({"provenance": provenance} if provenance else {}),
            **({"replaces_build_id": replaces_build_id, "force": force} if replaces_build_id else {}),
            **({"name": placement.name} if placement.name else {}))
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        # A timeout/disconnect or server error may occur after the world write.
        conflict = area_lock_error(exc)
        if conflict is not None:
            return _failure(conflict["code"], conflict["error"],
                            "Keep the original build location. Explicitly renew, resize, or coordinate the reservation before retrying; never omit lock_id to bypass the error.",
                            artifact_id=artifact_id, placement=outcome, lock_error=conflict)
        overlap = revision_conflict(exc)
        if overlap is not None:
            return _failure("revision_conflict", revision_conflict_text(overlap),
                            "Nothing was changed. Check the overlapping builds; pass force=true only if erasing them is intended.",
                            artifact_id=artifact_id, placement=outcome)
        rejected = (isinstance(exc, httpx.HTTPStatusError)
                    and 400 <= exc.response.status_code < 500 and exc.response.status_code != 408)
        outcome["status"] = "failed" if rejected else "unknown"
        message = _detail(exc) if isinstance(exc, httpx.HTTPStatusError) else str(exc)
        hint = (f"Correct the request and retry {retry_tool}." if rejected else
                "Placement outcome is unknown. Inspect the world before retrying; entities could be duplicated.")
        return _failure("placement_failed" if rejected else "placement_unknown", message, hint,
                        artifact_id=artifact_id, placement=outcome)
    if not result.get("success"):
        return _failure("placement_failed", f"Placement failed: {result}",
                        f"Inspect the world before retrying {retry_tool}; partial placement may have occurred.",
                        artifact_id=artifact_id, placement=outcome)
    if placement.dry_run:
        outcome.update(status="dry_run", **{key: result.get(key) for key in
                                            ("overwrite", "lock_check", "reservations", "own_reservation", "builds", "revision")})
        return _response({"ok": True, "artifact_id": artifact_id, "placement": outcome},
                         f"Dry run of {artifact_id} at ({position['x']}, {position['y']}, {position['z']}).{anchor_note}\n"
                         + format_dry_run(result))
    outcome.update(status="placed", build_id=result.get("build_id"), build_name=result.get("build_name"),
                   undo_available=result.get("undo_available"),
                   undo_unavailable_reason=result.get("undo_unavailable_reason"),
                   stages=result.get("stages"), stages_placed=result.get("stages_placed"),
                   revision=result.get("revision"), warning=result.get("warning"))
    staged = (f" Installed in {result['stages_placed']} stages, {result.get('stage_delay_ticks')} ticks apart."
              if result.get("stages_placed") else "")
    return _response({"ok": True, "artifact_id": artifact_id, "placement": outcome},
                     f"Placed {artifact_id} at ({position['x']}, {position['y']}, {position['z']}) "
                     f"in {placement.world}, rotation {placement.rotation}.{anchor_note}{staged}"
                     + (f" Build ID: {result['build_id']}" if result.get("build_id") else "")
                     + (f" ({result['build_name']})." if result.get("build_name") else "")
                     + (f" {revision_text(result)}" if result.get("revision") else
                        f" {undo_hint(result)}" if undo_hint(result) else "")
                     + (f" Warning: {result['warning']}" if result.get("warning") else ""))


def revision_text(result: dict[str, Any]) -> str:
    """How a completed revision relates to the build it replaced."""
    revision = result.get("revision") or {}
    parent, child = revision.get("replaces_build_id"), result.get("build_id")
    text = f"Replaced build {parent}, which is now {revision.get('parent_status', 'SUPERSEDED')}."
    if revision.get("overwrote_later_builds"):
        text += (f" Forced over {revision['overwrote_later_builds']} later build(s)"
                 + (f", erasing {revision['erased_later_blocks']} of their blocks." if revision.get("erased_later_blocks")
                    else "."))
    if child and result.get("undo_available"):
        text += f' undo_build(build_id="{child}") brings the previous version back.'
    elif result.get("undo_unavailable_reason"):
        text += f" Undo is unavailable ({result['undo_unavailable_reason']})."
    return text


def _image(data: bytes) -> ImageContent:
    return ImageContent(type="image", mimeType="image/png", data=base64.b64encode(data).decode("ascii"))


async def _with_thumbnail(result: CallToolResult, client: StarlarkServiceClient, artifact_id: str) -> CallToolResult:
    """Attach a small iso preview; best-effort, so a render failure never fails the build."""
    try:
        data = await client.get_artifact_image(artifact_id, "iso", THUMBNAIL_PX)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        result.content.append(TextContent(type="text", text=f"(Preview unavailable: {exc})"))
        return result
    result.content.append(_image(data))
    result.content.append(TextContent(type="text", text="Iso preview from the south-east; "
                                      "get_starlark_preview(view=\"sheet\") shows all six views."))
    return result


GROUND_MAX_COLUMNS = 10_000


class GroundError(Exception):
    """A ground request that cannot be satisfied; carries the failure result to return."""

    def __init__(self, result: CallToolResult):
        super().__init__(result.content[0].text)
        self.result = result


def _ground_failure(message: str, hint: str | None = None) -> GroundError:
    return GroundError(_failure("ground_unavailable", message, hint, compilation_ok=False))


async def _ground_prop(api_client: MinecraftAPIClient, client: StarlarkServiceClient, spec: GroundSpec,
                       target: Placement | None, source: str, entry: str, props: dict[str, Any],
                       root_size: list[int] | None) -> tuple[list[list[int | None]], dict[str, Any]]:
    """Survey the build's footprint and return (grid, info) for the `spec.prop` entry parameter."""
    if spec.prop in props:
        raise GroundError(_failure("invalid_request", f"props already has '{spec.prop}'; ground would replace it.",
                                   "Drop it from props, or pick another ground.prop."))
    corner = target is not None and target.anchor == "corner"
    if corner and (spec.x is not None or spec.z is not None):
        raise GroundError(_failure("invalid_request", "ground.x/z name the build's local origin, but placement.anchor "
                                   "is 'corner'.", "Omit ground.x and ground.z; they follow the placement."))
    resolved_values = {}
    for name, default in (("x", None), ("z", None), ("y", None), ("world", "minecraft:overworld"), ("rotation", "NONE")):
        given, placed = getattr(spec, name), getattr(target, name) if target is not None else None
        if given is not None and placed is not None and given != placed:
            raise GroundError(_failure("invalid_request", f"ground.{name} ({given}) differs from placement.{name} ({placed}).",
                                       f"Omit ground.{name}; it defaults to the placement's so the terrain lines up."))
        resolved_values[name] = given if given is not None else placed if placed is not None else default
    x0, z0 = resolved_values["x"], resolved_values["z"]
    if x0 is None or z0 is None:
        raise GroundError(_failure("invalid_request", "ground needs the world column of local x=0, z=0.",
                                   "Give ground.x and ground.z, or a placement."))
    width, length = spec.width, spec.length
    for candidate in ((root_size[0], root_size[2]) if root_size else (None, None),
                      (props.get("width"), props.get("length"))):
        width = width if width is not None else candidate[0] if isinstance(candidate[0], int) else None
        length = length if length is not None else candidate[1] if isinstance(candidate[1], int) else None
    measured = False
    if width is None or length is None:
        # Learn the footprint from a build without the grid (the entry must default the prop, e.g. ground=None).
        first = await client.build(source, entry=entry, props=props, root_size=root_size)
        if not first.get("ok"):
            compact = compact_diagnostics(first)
            raise GroundError(_response(compact, "Building without the ground grid (to learn the footprint) failed. "
                                        f"Give the entry a default for '{spec.prop}' (e.g. {spec.prop}=None), or pass "
                                        "ground.width/length.\n" + diagnostic_text(compact)))
        width = width if width is not None else first["size"][0]
        length = length if length is not None else first["size"][2]
        measured = True
    if width * length > GROUND_MAX_COLUMNS:
        raise GroundError(_failure("invalid_request", f"ground footprint {width}x{length} exceeds {GROUND_MAX_COLUMNS} columns.",
                                   "Split the build, or pass ground.width/length for the part that follows the terrain."))
    rotation, world = resolved_values["rotation"], resolved_values["world"]
    if corner:
        x0, z0 = terrain.origin_for_corner(x0, z0, width, length, rotation)
    min_x, min_z, max_x, max_z = terrain.footprint(x0, z0, width, length, rotation)
    try:
        survey = await api_client.survey_site(min_x, min_z, max_x, max_z, world, include_grid=True)
    except httpx.HTTPStatusError as exc:
        try:
            body = exc.response.json()
        except ValueError:
            body = {}
        hint = ("Load those chunks first (e.g. teleport a player nearby), then retry."
                if body.get("code") == "unloaded_chunks" else None)
        raise _ground_failure(f"Ground survey failed: {body.get('error') or exc}", hint) from exc
    except httpx.HTTPError as exc:
        raise _ground_failure(f"Ground survey unavailable: {exc}") from exc
    world_grid = survey.get("ground_grid")
    if not isinstance(world_grid, list):
        raise _ground_failure("The Minecraft API did not return a ground grid; it may predate the ground option.",
                              "Rebuild and restart the mod.")
    reference_y = resolved_values["y"]
    if reference_y is None:
        values = [v for column in world_grid for v in column if v is not None]
        if not values:
            raise _ground_failure("No column in the footprint has resolvable ground.",
                                  "Pass ground.y (or a placement) to choose the reference Y yourself.")
        reference_y = terrain.median(values)
    grid = terrain.local_grid(world_grid, min_x, min_z, x0, z0, width, length, rotation, reference_y)
    values = terrain.resolved(grid)
    info = {"prop": spec.prop, "origin": {"x": x0, "z": z0}, "world": world, "rotation": rotation,
            "size": [width, length], "reference_y": reference_y, "size_measured": measured,
            "min": min(values) if values else None, "max": max(values) if values else None,
            "unresolved_columns": width * length - len(values),
            "water_fraction": (survey.get("water") or {}).get("fraction")}
    return grid, info


def _ground_text(info: dict[str, Any], placed: bool) -> str:
    size = "x".join(str(n) for n in info["size"])
    text = (f"Ground: {size} columns from world ({info['origin']['x']}, {info['origin']['z']}), rotation "
            f"{info['rotation']}, passed as '{info['prop']}' relative to y={info['reference_y']}"
            f" (range {info['min']}..{info['max']}")
    text += f", {info['unresolved_columns']} unresolved columns as None" if info["unresolved_columns"] else ""
    water = info.get("water_fraction")
    text += f", {water:.0%} under water: heights there are the bed below the water" if water else ""
    text += ")."
    if not placed:
        text += (f" Place it at x={info['origin']['x']}, y={info['reference_y']}, z={info['origin']['z']}, rotation "
                 f"{info['rotation']} so the terrain lines up.")
    return text


async def handle_build_starlark_structure(
    api_client: MinecraftAPIClient, source: str | None = None, entry: str | None = None,
    props: dict[str, Any] | None = None, root_size: list[int] | None = None,
    placement: dict[str, Any] | None = None, include_preview: bool = False,
    ground: dict[str, Any] | None = None, library: str | None = None, **arguments,
) -> CallToolResult:
    if (source is None) == (library is None):
        return _failure("invalid_request", "Pass exactly one of source (a full script) or library (a saved script name).")
    try:
        target = Placement.model_validate(placement) if placement is not None else None
        ground_spec = GroundSpec.model_validate(ground) if ground is not None else None
    except ValidationError as exc:
        return _failure("invalid_request", str(exc))
    client = _starlark_client()
    ground_info = None
    saved = None
    try:
        if library is not None:
            saved = await resolve_library(client, library)
            record = saved["record"]
            source = saved["source"]
            entry = entry or record.get("entry")
            props = library_props(record, props)
            root_size = root_size if root_size is not None else record.get("root_size")
        entry = entry or "build"
        if ground_spec is not None:
            grid, ground_info = await _ground_prop(api_client, client, ground_spec, target, source, entry,
                                                   props or {}, root_size)
            props = {**(props or {}), ground_spec.prop: grid}
        result = await client.build(source, entry=entry, props=props, root_size=root_size)
    except (GroundError, LibraryFailure) as failure:
        return failure.result
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc, compilation_ok=False)
    if not result.get("ok"):
        compact = compact_diagnostics(result)
        return _response(compact, diagnostic_text(compact))
    payload = {key: result[key] for key in BUILD_FIELDS if key in result}
    payload.update(ok=True, compilation_ok=True)
    summary = _build_summary(result)
    if saved is not None:
        payload["library"] = saved["ref"]
        shown = {key: value for key, value in (props or {}).items() if not isinstance(value, list) or not value
                 or not isinstance(value[0], list)}
        summary = " ".join([f"Built library script {saved['ref']} (entry {entry}, props {shown}).",
                            *saved["notes"], summary])
    if ground_info is not None:
        payload["ground"] = ground_info
        summary += "\n" + _ground_text(ground_info, placed=target is not None)
        if [result["size"][0], result["size"][2]] != ground_info["size"]:
            summary += (f" Warning: the build is {result['size'][0]}x{result['size'][2]} columns but the ground covers "
                        f"{ground_info['size'][0]}x{ground_info['size'][1]}.")
    if target is not None:
        placed = await _place(api_client, client, result, target, source=source,
                              request={"entry": entry, "props": props or {}, "root_size": root_size,
                                       "library": saved["ref"] if saved else None})
        payload.update(placed.structuredContent)
        response = _response(payload, summary + "\n" + placed.content[0].text)
    else:
        response = _response(payload, summary + "\nNext: check it with get_starlark_preview, then place_starlark_structure "
                             "with this artifact ID and world coordinates; ground offset is automatic."
                             " If the result is worth reusing, save_starlark_script it to the shared library.")
    if include_preview:
        return await _with_thumbnail(response, client, result["artifact_id"])
    return response


async def handle_place_starlark_structure(
    api_client: MinecraftAPIClient, artifact_id: str, x: int, y: int, z: int,
    world: str | None = None, rotation: str = "NONE", include_entities: bool = True,
    apply_y_offset: bool = True, dry_run: bool = False, anchor: str = "origin", name: str | None = None,
    **arguments,
) -> CallToolResult:
    try:
        target = Placement(x=x, y=y, z=z, world=world or "minecraft:overworld", rotation=rotation, anchor=anchor,
                           include_entities=include_entities, apply_y_offset=apply_y_offset, dry_run=dry_run,
                           name=name)
    except ValidationError as exc:
        return _failure("invalid_request", str(exc), artifact_id=artifact_id)
    client = _starlark_client()
    try:
        metadata = await client.get_artifact(artifact_id)
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code == 404:
            return _failure("not_found", f"Artifact {artifact_id} is unavailable (evicted or never built).",
                            "Recompile the original source, entry, props, and root_size, then use the returned ID.", artifact_id=artifact_id)
        return _service_error(exc, artifact_id=artifact_id)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc, artifact_id=artifact_id)
    placed = await _place(api_client, client, {**metadata, "artifact_id": artifact_id}, target)
    warning = support_text(metadata.get("support"))
    if warning and placed.content and placed.content[0].type == "text":
        placed.content[0].text += "\n" + warning
    return placed


CUT_NOTE = ("Cuts use the artifact's local coordinates (0 = its west/bottom/north edge, before placement "
            "rotation and y_offset). The cutaway iso removes everything above y (or east of x / south of z) "
            "so the cut faces the camera; the section looks straight at the cut plane: blocks on the plane are "
            "full colour with black outlines where the material changes, blocks further back fade out.")


def _preview_text(artifact_id: str, view: str, cut: dict[str, int], info: dict[str, str],
                  annotate: bool = True) -> str:
    size = info.get("x-artifact-size")
    sized = f" (size {size}, x by y by z)" if size else ""
    if cut:
        (key, at), = cut.items()
        return f"Artifact {artifact_id}{sized} {view} at {key}={at}. {CUT_NOTE}"
    if view == "floors":
        levels = [entry.split(":") for entry in info.get("x-preview-floors", "").split(",") if entry]
        listed = ", ".join(f"floor y={floor} (cut y={cut_y})" for floor, cut_y in levels) or "none"
        return (f"Artifact {artifact_id}{sized} floor plans: {listed}. Each plan looks down from two blocks above "
                f"the floor, north up. {CUT_NOTE} Use cut_y with view='iso' for a 3D cutaway of one storey.")
    framed = f" {FRAME_NOTE} Labels are local coordinates." if view in FRAMED_VIEWS and annotate else ""
    return (f"Artifact {artifact_id}{sized} {view} preview. {ORIENTATION_NOTE}{framed} "
            "To check interiors, use view='floors' or a cut_y/cut_x/cut_z.")


async def handle_get_starlark_preview(api_client: MinecraftAPIClient, artifact_id: str, view: str = "sheet",
                                      max_px: int | None = None, cut_x: int | None = None,
                                      cut_y: int | None = None, cut_z: int | None = None,
                                      annotate: bool = True, **arguments) -> CallToolResult:
    cut = {key: value for key, value in (("cut_x", cut_x), ("cut_y", cut_y), ("cut_z", cut_z)) if value is not None}
    try:
        data, info = await _starlark_client().get_artifact_preview(artifact_id, view, max_px, cut or None, annotate)
    except httpx.HTTPStatusError as exc:
        status = exc.response.status_code
        if status == 404:
            return _failure("not_found", f"Artifact {artifact_id} is unavailable (evicted or never built).",
                            "Recompile the original source, entry, props, and root_size, then use the returned ID.")
        if status == 503:
            return _failure("preview_unavailable", _detail(exc),
                            "The artifact is still placeable; inspect it in the world with a dry run instead.")
        return _service_error(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    return CallToolResult(content=[
        _image(data),
        TextContent(type="text", text=_preview_text(artifact_id, view, cut, info, annotate)),
    ])


async def handle_get_starlark_docs(api_client: MinecraftAPIClient, topic: str = "quickstart",
                                  component: str | None = None, **arguments) -> CallToolResult:
    try:
        return format_success_response(await _starlark_client().get_catalog(topic, component))
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)


async def handle_list_starlark_examples(api_client: MinecraftAPIClient, **arguments) -> CallToolResult:
    try:
        result = await _starlark_client().list_examples()
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    examples = result.get("examples") or []
    lines = [f"{len(examples)} example script(s); fetch one with get_starlark_example:"]
    for example in examples:
        lines.append(f"- {example['name']}" + (f" - {example['summary']}" if example.get("summary") else ""))
    return format_success_response("\n".join(lines))


async def handle_get_starlark_example(api_client: MinecraftAPIClient, name: str, **arguments) -> CallToolResult:
    try:
        return format_success_response(await _starlark_client().get_example(name))
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code in (400, 404):
            return _failure("not_found", f"Example {name!r} was not found. Use list_starlark_examples for valid names.")
        return _service_error(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)


def _params_text(params: list[dict[str, Any]]) -> str:
    return ", ".join(p["name"] + (f"={p['default']!r}" if "default" in p else "") for p in params)


def _load_line(load_path: str, exports: list[str]) -> str:
    return f'load("{load_path}", ' + ", ".join(f'"{name}"' for name in exports) + ")"


def _size_text(entry: dict[str, Any]) -> str:
    # With exported components the stored size is just the demo build(); component size follows its arguments.
    size = "x".join(str(n) for n in entry["size"])
    return f"demo build() {size}" if entry.get("exports") else size


def _signatures_text(entry: dict[str, Any]) -> str:
    signatures = entry.get("signatures") or {}
    return ", ".join(signatures.get(name, name) for name in entry["exports"])


def _library_uses(loads: list[str]) -> list[str]:
    uses = []
    for load in loads:
        path, _, symbols = load.partition(":")
        if path.startswith("library/"):
            _, name, version = path.removesuffix(".star").split("/", 2)
            uses.append(f"{name}@{version.lstrip('v')} ({symbols})")
    return uses


async def handle_save_starlark_script(
    api_client: MinecraftAPIClient, name: str, artifact_id: str | None = None, source: str | None = None,
    title: str | None = None, description: str | None = None, tags: list[str] | None = None,
    author: str | None = None, notes: str | None = None, parent: str | None = None,
    entry: str | None = None, props: dict[str, Any] | None = None, root_size: list[int] | None = None,
    **arguments,
) -> CallToolResult:
    body = {"name": name, "artifact_id": artifact_id, "source": source, "title": title,
            "description": description, "tags": tags, "author": author, "notes": notes,
            "parent": parent, "entry": entry, "props": props, "root_size": root_size}
    try:
        result = await _starlark_client().save_library({k: v for k, v in body.items() if v is not None})
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    if not result.get("ok"):
        compact = compact_diagnostics(result)
        return _response(compact, "Not saved: the script must build first.\n" + diagnostic_text(compact))
    ref = f"{result['name']}@{result['version']}"
    lines = [f"Saved {ref}." if result["created"] else f"{ref} already holds this exact source; nothing new saved.",
             f"Size {_size_text(result)}, artifact {result['artifact_id']}."]
    if support_text(result.get("support")):
        lines.append(support_text(result["support"]))
    if result.get("deprecated"):
        lines.append(deprecation_text(result["name"], result["deprecated"])
                     + " Saving a version does not clear this; deprecate_starlark_script(undo=true) does.")
    if result.get("dropped_props"):
        lines.append(f"Grid props ({', '.join(result['dropped_props'])}) are site-specific, so they were left out: "
                     "the saved version and its stats are the build without them. Pass a fresh ground when building it.")
    if result["params"]:
        lines.append(f"Entry params: {_params_text(result['params'])}.")
    if result["exports"]:
        lines.append(f"Exports {_signatures_text(result)}; other scripts reuse them with: "
                     + _load_line(result["load_path"], result["exports"]))
    else:
        lines.append(
            f"No UpperCamel component exported, so others can only fork it (get_starlark_script(\"{result['name']}\")), "
            "not load() it. Consider saving a new version that moves the body into a parametrized component "
            "build() calls, e.g. def MageTower(height=12): return component(name=\"MageTower\", min_size=[...], ...) "
            "and def build(): return MageTower()."
        )
    return format_success_response("\n".join(lines))


async def handle_search_starlark_library(
    api_client: MinecraftAPIClient, query: str = "", tag: str | None = None, author: str | None = None,
    max_size: list[int | None] | None = None, limit: int = 10, include_deprecated: bool = False, **arguments,
) -> CallToolResult:
    max_x, max_y, max_z = (list(max_size or []) + [None, None, None])[:3]
    try:
        result = await _starlark_client().search_library(q=query, tag=tag, author=author, max_x=max_x,
                                                         max_y=max_y, max_z=max_z, limit=limit,
                                                         include_deprecated=True if include_deprecated else None)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    entries = result.get("results") or []
    if not entries:
        return format_success_response("No saved scripts match. Write a new one and save it with save_starlark_script.")
    lines = [f"{len(entries)} saved script(s); get_starlark_script(name) returns source and details, and "
             "build_starlark_structure(library=name, props=...) builds one without copying its source:"]
    for entry in entries:
        line = f"- {entry['name']}@{entry['latest']}" + (" [DEPRECATED]" if entry.get("deprecated") else "")
        line += f" — {entry['title']} ({_size_text(entry)}"
        line += f"; tags {', '.join(entry['tags'])})" if entry["tags"] else ")"
        line += f": {entry['description']}"
        if entry.get("params"):
            line += f"\n  entry params: {_params_text(entry['params'])}"
        if entry["exports"]:
            line += f"\n  exports {_signatures_text(entry)} via {entry['load_path']}"
        if entry.get("deprecated"):
            line += "\n  " + deprecation_text(entry["name"], entry["deprecated"])
        lines.append(line)
    return format_success_response("\n".join(lines))


async def handle_get_starlark_script(api_client: MinecraftAPIClient, name: str, version: int | None = None,
                                     **arguments) -> CallToolResult:
    client = _starlark_client()
    try:
        meta = await client.get_library_entry(name)
        resolved, source = await client.get_library_source(name, version)
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code in (400, 404):
            return _failure("not_found", _detail(exc), "Use search_starlark_library to find saved scripts.")
        return _service_error(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    record = next(v for v in meta["versions"] if v["version"] == resolved)
    ref = f"{name}@{resolved}"
    lines = [f"# {ref} — {meta['title']}" + (f" (latest is v{meta['latest']})" if resolved != meta["latest"] else ""),
             meta["description"],
             f"Size {_size_text(record)}, {record['block_count']} blocks, "
             f"ground_level={record['ground_level']}; entry {record['entry']}({_params_text(record['params'])})"
             + (f" built with props {record['props']}" if record["props"] else "") + "."]
    if meta.get("deprecated"):
        lines.insert(1, deprecation_text(name, meta["deprecated"]))
    if meta["tags"]:
        lines.append("Tags: " + ", ".join(meta["tags"]))
    lineage = [f"author {record['author']}" if record.get("author") else "",
               f"forked from {record['parent']}" if record.get("parent") else "",
               f"notes: {record['notes']}" if record.get("notes") else ""]
    if any(lineage):
        lines.append("; ".join(part for part in lineage if part))
    if record["exports"]:
        lines.append(f"Exports {_signatures_text(record)}; reuse: "
                     + _load_line(f"../library/{name}/v{resolved}.star", record["exports"]))
    uses = _library_uses(record["loads"])
    if uses:
        lines.append("Uses library: " + ", ".join(uses))
    dependents = meta.get("used_by") or []
    if dependents:
        lines.append("Used by: " + ", ".join(f"{d['name']}@{d['version']} (loads v{d['loads_version']})"
                                             for d in dependents)
                     + ". Loads are pinned, so new versions never change these until they are re-saved.")
    lines.append(f"Build as is: build_starlark_structure(library=\"{ref}\", props={{...}}) (props override the "
                 f"saved ones; no need to copy the source). Fork: edit and build the source below, then "
                 f"save_starlark_script with parent=\"{ref}\" (same name for a new version, or a new name).")
    lines.append(f"\n```python\n{source.rstrip()}\n```")
    return format_success_response("\n".join(lines))


async def handle_deprecate_starlark_script(api_client: MinecraftAPIClient, name: str, reason: str | None = None,
                                           replaced_by: str | None = None, undo: bool = False,
                                           **arguments) -> CallToolResult:
    body: dict[str, Any] = {"undo": True} if undo else {"reason": reason, "replaced_by": replaced_by}
    try:
        result = await _starlark_client().deprecate_library(name, {k: v for k, v in body.items() if v is not None})
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code == 404:
            return _failure("not_found", _detail(exc), "Use search_starlark_library to find saved scripts.")
        if exc.response.status_code == 400:
            return _failure("invalid_request", _detail(exc))
        return _service_error(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return _service_error(exc)
    if undo:
        return format_success_response(f"{result['name']} is no longer deprecated; it shows in searches again.")
    return format_success_response(
        f"Deprecated {result['name']} (latest v{result['latest']}). " + deprecation_text(result["name"], result["deprecated"])
        + " It is hidden from search_starlark_library unless include_deprecated=true. Saved versions stay loadable "
        "and buildable, so scripts and placed builds that use them keep working.")
