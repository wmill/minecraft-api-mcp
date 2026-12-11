"""place_many: place several Starlark artifacts and catalog schematics as one checked batch.

Every structure is loaded and dry-run first (lock check, loaded chunks, what it overwrites), and the batch is
also checked for placements that overlap each other. Nothing is written unless every placement passes. Then
the placements are made in order, each through the same NBT placement route as place_starlark_structure /
place_schematic (own snapshot, own undoable build record), stopping at the first one that does not succeed.
The lock_id (if any) is sent with every request, so the whole batch runs under one reservation.
"""

from __future__ import annotations

from typing import Any

import httpx
from mcp.types import CallToolResult, TextContent

from ..client.minecraft_api import MinecraftAPIClient
from ..client.operations import PendingOperation
from ..utils.formatting import area_lock_error
from . import structures
from .schematics import schematic_provenance
from .starlark import _detail, _starlark_client, starlark_provenance

MAX_PLACEMENTS = 32


def _bounds_text(b: dict[str, Any] | None) -> str:
    if not b:
        return "bounds unknown"
    return f"({b['min_x']}, {b['min_y']}, {b['min_z']}) to ({b['max_x']}, {b['max_y']}, {b['max_z']})"


def _intersects(a: dict[str, Any], b: dict[str, Any]) -> bool:
    return all(a[f"min_{k}"] <= b[f"max_{k}"] and b[f"min_{k}"] <= a[f"max_{k}"] for k in "xyz")


def _http_problem(exc: Exception) -> dict[str, Any]:
    if isinstance(exc, httpx.HTTPStatusError):
        try:
            body = exc.response.json()
        except ValueError:
            body = None
        if isinstance(body, dict):
            return {"code": str(body.get("code") or f"http_{exc.response.status_code}"),
                    "message": str(body.get("error") or _detail(exc))}
        return {"code": f"http_{exc.response.status_code}", "message": _detail(exc)}
    if isinstance(exc, httpx.HTTPError):
        return {"code": "unavailable", "message": f"Minecraft API unavailable: {exc}"}
    return {"code": "internal_error", "message": str(exc)}


def _describe(item: dict[str, Any]) -> str:
    name = f"#{item['index']}" + (f" {item['label']}" if item.get("label") else "")
    source = f"{item['kind']} {item['id']}" if item.get("kind") else "structure"
    where = ""
    if item.get("position"):
        p = item["position"]
        where = f" at ({p['x']}, {p['y']}, {p['z']})"
        if item.get("requested") and item["requested"]["y"] != p["y"]:
            where += f" (requested y={item['requested']['y']})"
        where += f", {item['rotation']}"
        if item.get("anchor"):
            c = item["anchor"]["corner"]
            where += f", north-west corner ({c['x']}, {c['z']})"
    return f"{name} ({source}){where}"


async def handle_place_many(api_client: MinecraftAPIClient, placements: list[dict[str, Any]] | None = None,
                            world: str | None = None, dry_run: bool = False, allow_overlap: bool = False,
                            include_entities: bool = True, **arguments) -> CallToolResult:
    if not isinstance(placements, list) or not placements:
        return _result({"ok": False, "status": "invalid_request", "items": []},
                       "placements must be a non-empty list.", error=True)
    if len(placements) > MAX_PLACEMENTS:
        return _result({"ok": False, "status": "invalid_request", "items": []},
                       f"At most {MAX_PLACEMENTS} placements per batch; split it.", error=True)
    world_name = world or "minecraft:overworld"

    # 1. Load every structure.
    items: list[dict[str, Any]] = []
    plans: list[dict[str, Any] | None] = []
    for index, spec in enumerate(placements, start=1):
        item: dict[str, Any] = {"index": index, "status": "ok", "problems": []}
        if isinstance(spec, dict):
            if spec.get("label"):
                item["label"] = str(spec["label"])[:80]
            for kind in ("artifact", "schematic"):
                if spec.get(f"{kind}_id"):
                    item.update(kind=kind, id=str(spec[f"{kind}_id"]))
        try:
            plan = await structures.load_structure(spec, f"placements[{index - 1}]")
        except structures.StructureSourceError as exc:
            item["problems"].append({"code": exc.code, "message": exc.message, **({"hint": exc.hint} if exc.hint else {})})
            plan = None
        except PendingOperation as pending:  # not expected for reads; never claim an outcome
            item["problems"].append({"code": "pending", "message": str(pending)})
            plan = None
        if plan is not None:
            item.update(kind=plan["kind"], id=plan["id"], rotation=plan["rotation"],
                        requested={k: plan[k] for k in ("x", "y", "z")},
                        position={"x": plan["x"], "y": plan["place_y"], "z": plan["z"]})
            if plan.get("anchor"):
                item["anchor"] = plan["anchor"]
        items.append(item)
        plans.append(plan)

    # 2. Dry-run each loaded structure: bounds, lock check, loaded chunks, overwrite.
    for item, plan in zip(items, plans):
        if plan is None:
            continue
        try:
            result = await api_client.place_nbt_structure_bytes(
                plan["nbt"], plan["filename"], plan["x"], plan["place_y"], plan["z"], world_name,
                plan["rotation"], include_entities, True, True)
        except PendingOperation as pending:
            item["problems"].append({"code": "pending", "message": str(pending)})
            continue
        except Exception as exc:
            item["problems"].append(_http_problem(exc))
            continue
        if not result.get("success"):
            item["problems"].append({"code": str(result.get("code") or "dry_run_failed"),
                                     "message": str(result.get("error") or result)})
            continue
        item["bounds"] = result.get("bounds")
        overwrite = result.get("overwrite") or {}
        item["overwrite"] = {key: overwrite.get(key, 0)
                             for key in ("template_blocks", "replaced", "air_carved", "placed_into_air", "unchanged")}
        lock = result.get("lock_check") or {}
        if lock and not lock.get("ok"):
            item["problems"].append({"code": str(lock.get("code") or "area_locked"),
                                     "message": str(lock.get("error") or "Rejected by an area lock.")})
        builds = result.get("builds") or {}
        if builds.get("total"):
            item["overlapping_builds"] = [e.get("build_id") for e in builds.get("entries", []) if e.get("build_id")]
        if result.get("undo_snapshot") is False:
            item["undo_snapshot"] = False

    # 3. Placements in the batch that overlap each other (a later one would overwrite an earlier one).
    overlaps = []
    bounded = [item for item in items if item.get("bounds")]
    for i, a in enumerate(bounded):
        for b in bounded[i + 1:]:
            if _intersects(a["bounds"], b["bounds"]):
                overlaps.append([a["index"], b["index"]])
                if not allow_overlap:
                    for x, y in ((a, b), (b, a)):
                        x["problems"].append({"code": "batch_overlap",
                                              "message": f"Overlaps placement #{y['index']} in this batch."})

    for item in items:
        if item["problems"]:
            item["status"] = "blocked"
    blocked = [item for item in items if item["status"] == "blocked"]
    payload: dict[str, Any] = {"world": world_name, "items": items, "overlaps": overlaps}
    if blocked or dry_run:
        payload.update(ok=not blocked, status="dry_run" if not blocked else "refused", placed=0)
        return _result(payload, _check_text(items, overlaps, dry_run, allow_overlap), error=bool(blocked))

    # 4. Place in order; stop at the first placement that does not clearly succeed.
    for item in items:
        item["status"] = "not_attempted"
    stopped = False
    for item, plan in zip(items, plans):
        if stopped:
            break
        assert plan is not None
        try:
            stages, provenance = await _placement_extras(plan, include_entities)
            result = await api_client.place_nbt_structure_bytes(
                plan["nbt"], plan["filename"], plan["x"], plan["place_y"], plan["z"], world_name,
                plan["rotation"], include_entities, True, False,
                **({"stages": stages, "stage_delay_ticks": plan["metadata"].get("stage_delay_ticks")} if stages else {}),
                provenance=provenance, name=item.get("label"))
        except PendingOperation as pending:
            item.update(status="pending", operation_id=pending.operation_id)
            item["problems"].append({"code": "pending", "message": str(pending)})
            stopped = True
            continue
        except Exception as exc:
            problem = _http_problem(exc)
            rejected = (area_lock_error(exc) is not None
                        or (isinstance(exc, httpx.HTTPStatusError)
                            and 400 <= exc.response.status_code < 500 and exc.response.status_code != 408))
            item["status"] = "failed" if rejected else "unknown"
            item["problems"].append(problem)
            stopped = True
            continue
        if not result.get("success"):
            # A staged placement can stop part way; treat anything but success as needing inspection.
            item["status"] = "failed"
            item["problems"].append({"code": str(result.get("code") or "placement_failed"),
                                     "message": str(result.get("error") or result)})
            if result.get("build_id"):
                item["build_id"] = result["build_id"]
            stopped = True
            continue
        item.update(status="placed", build_id=result.get("build_id"),
                    undo_available=result.get("undo_available"))
        for key in ("build_name", "undo_unavailable_reason", "warning", "stages_placed"):
            if result.get(key) is not None:
                item[key] = result[key]

    placed = [item for item in items if item["status"] == "placed"]
    payload["placed"] = len(placed)
    payload["undo_order"] = [item["build_id"] for item in reversed(placed) if item.get("build_id")]
    payload["ok"] = len(placed) == len(items)
    payload["status"] = "placed" if payload["ok"] else ("partial" if placed else "failed")
    if any(item["status"] == "pending" for item in items):
        payload["status"] = "pending"
    return _result(payload, _placed_text(items, payload), error=not payload["ok"])


async def _placement_extras(plan: dict[str, Any], include_entities: bool) -> tuple[list[bytes], dict[str, Any]]:
    """Stage NBTs (staged artifacts) and the provenance recorded with the build, as the single-place tools do."""
    requested = {k: plan[k] for k in ("x", "y", "z")}
    if plan["kind"] == "schematic":
        return [], schematic_provenance(plan["id"], plan["metadata"], requested, plan["place_y"],
                                        plan["apply_offset"], include_entities)
    metadata = plan["metadata"]
    client = _starlark_client()
    stages = [await client.get_artifact_nbt(plan["id"], s["stage"]) for s in metadata.get("stages") or []]
    try:
        fetched = await client.get_artifact_source(plan["id"])
    except Exception:
        fetched = None
    source = fetched if isinstance(fetched, str) else None
    return stages, starlark_provenance(metadata, source, metadata, requested, plan["offset"], plan["apply_offset"])


def _result(payload: dict[str, Any], text: str, *, error: bool) -> CallToolResult:
    return CallToolResult(content=[TextContent(type="text", text=text)], structuredContent=payload, isError=error)


def _problem_lines(item: dict[str, Any]) -> list[str]:
    return [f"    {p['code']}: {p['message']}" + (f" {p['hint']}" if p.get("hint") else "") for p in item["problems"]]


def _item_check_line(item: dict[str, Any]) -> str:
    line = f"  {_describe(item)}"
    if item.get("bounds"):
        o = item.get("overwrite") or {}
        line += (f": {_bounds_text(item['bounds'])}; replaces {o.get('replaced', 0)} blocks "
                 f"({o.get('air_carved', 0)} carved to air), fills {o.get('placed_into_air', 0)} air")
    if item.get("overlapping_builds"):
        line += f"; overlaps recorded builds {', '.join(item['overlapping_builds'])}"
    if item.get("undo_snapshot") is False:
        line += "; too large for an undo snapshot"
    return line


def _check_text(items: list[dict[str, Any]], overlaps: list[list[int]], dry_run: bool, allow_overlap: bool) -> str:
    blocked = [item for item in items if item["status"] == "blocked"]
    if blocked:
        lines = [f"Nothing was placed: {len(blocked)} of {len(items)} placements have problems. Fix them and "
                 "call place_many again with the whole batch."]
    else:
        lines = [f"Dry run: all {len(items)} placements pass (lock check, loaded chunks"
                 f"{'' if allow_overlap else ', no overlaps within the batch'}). The world was not changed."]
    for item in items:
        lines.append(_item_check_line(item))
        lines.extend(_problem_lines(item))
    if overlaps and allow_overlap:
        lines.append("Overlapping placements (allowed; later ones overwrite earlier ones): "
                     + ", ".join(f"#{a} and #{b}" for a, b in overlaps) + ".")
    if any(item.get("overlapping_builds") for item in items):
        lines.append("Placements that overlap recorded builds will overwrite them; check with render_region(proposed=...).")
    if not blocked:
        lines.append("Run place_many again without dry_run to place them in this order.")
    return "\n".join(lines)


def _placed_text(items: list[dict[str, Any]], payload: dict[str, Any]) -> str:
    total = len(items)
    placed = payload["placed"]
    if payload["status"] == "placed":
        lines = [f"Placed all {total} structures in {payload['world']}."]
    elif payload["status"] == "pending":
        lines = [f"Placed {placed} of {total}; then a placement was still running when the wait ran out. "
                 "Check it with get_operation before doing anything else; do not resubmit it."]
    else:
        lines = [f"Placed {placed} of {total}, then stopped: a placement did not succeed and the rest were not attempted."]
    for item in items:
        status = item["status"]
        line = f"  {_describe(item)}: {status}"
        if item.get("build_id"):
            line += f", build {item['build_id']}"
        if status == "placed" and item.get("undo_available") is False:
            line += f" (undo unavailable: {item.get('undo_unavailable_reason', 'unknown')})"
        if item.get("warning"):
            line += f". Warning: {item['warning']}"
        lines.append(line)
        lines.extend(_problem_lines(item))
    if any(item["status"] == "unknown" for item in items):
        lines.append("A placement's outcome is unknown: inspect the world (render_region) before retrying; "
                     "entities could be duplicated.")
    if payload["undo_order"]:
        lines.append("Each placement is its own build. Undo the batch with undo_build(build_ids=["
                     + ", ".join(f'"{b}"' for b in payload["undo_order"]) + "]) (last placed first).")
    if payload["status"] in ("partial", "failed"):
        lines.append("To finish, fix the problem and call place_many with only the placements not yet made.")
    return "\n".join(lines)
