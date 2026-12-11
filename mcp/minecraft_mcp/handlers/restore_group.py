"""undo_build / redo_build with build_ids: restore several recorded placements as one checked group.

Every build is checked first (it exists, and its undo or redo snapshot is available); if any check fails
nothing is restored. Then the builds are restored in the order given, stopping at the first failure. The
mod restores one build per request, so a failure part-way leaves the earlier builds restored; the result
says which, and how to put them back (the opposite tool in reverse order).

Pass place_many's undo_order as is: it lists the batch last-placed first, so builds that overlap each other
are restored newest first and never conflict with one another.
"""

from __future__ import annotations

from typing import Any

import httpx
from mcp.types import CallToolResult, TextContent

from ..client.minecraft_api import MinecraftAPIClient
from ..client.operations import PendingOperation

MAX_GROUP_BUILDS = 32


def _http_problem(exc: httpx.HTTPStatusError) -> dict[str, Any]:
    try:
        body = exc.response.json()
    except ValueError:
        body = None
    body = body if isinstance(body, dict) else {}
    problem = {"status": exc.response.status_code, "code": body.get("code") or f"http_{exc.response.status_code}",
               "error": body.get("error") or str(exc)}
    if body.get("builds"):
        problem["builds"] = body["builds"]
    return problem


def _invalid(message: str) -> CallToolResult:
    return CallToolResult(content=[TextContent(type="text", text=f"❌ {message}")],
                          structuredContent={"status": "invalid_request", "error": message}, isError=True)


def _validate(build_ids: Any) -> list[str] | str:
    if not isinstance(build_ids, list) or not build_ids:
        return "build_ids must be a non-empty list of build ids."
    if len(build_ids) > MAX_GROUP_BUILDS:
        return f"At most {MAX_GROUP_BUILDS} builds per call (got {len(build_ids)})."
    if not all(isinstance(b, str) and b.strip() for b in build_ids):
        return "Every entry in build_ids must be a non-empty string."
    ids = [b.strip() for b in build_ids]
    duplicates = sorted({b for b in ids if ids.count(b) > 1})
    if duplicates:
        return f"build_ids lists {', '.join(duplicates)} more than once."
    return ids


async def _check(api_client: MinecraftAPIClient, build_id: str, redo: bool) -> dict[str, Any]:
    item: dict[str, Any] = {"build_id": build_id, "name": None, "build_status": None, "problem": None}
    try:
        info = await api_client.get_build_source(build_id)
    except httpx.HTTPStatusError as exc:
        problem = _http_problem(exc)
        if exc.response.status_code == 404:
            problem["code"] = "build_not_found"
        item["problem"] = problem
        return item
    except Exception as exc:
        item["problem"] = {"code": "check_failed", "error": f"{type(exc).__name__}: {exc}"}
        return item
    build = info.get("build") or {}
    item["name"], item["build_status"] = build.get("name"), build.get("status")
    if not info.get("redo_available" if redo else "undo_available"):
        item["problem"] = {"code": "redo_unavailable" if redo else "undo_unavailable",
                           "error": _unavailable_reason(build.get("status"), info.get("stored") or {}, redo)}
    return item


def _unavailable_reason(status: str | None, stored: dict[str, Any], redo: bool) -> str:
    if redo:
        if status != "REVERTED":
            return f"Only an undone (REVERTED) build can be redone; this one is {status}."
        return "No redo snapshot is saved for this build."
    if status == "REVERTED":
        return "Already undone (REVERTED); redo_build puts it back."
    if status == "SUPERSEDED":
        return "Replaced by a revision (SUPERSEDED); undo the revision instead."
    if status != "COMPLETED":
        return f"Only a COMPLETED placement can be undone; this one is {status}."
    if not stored.get("undo_snapshot"):
        return "No undo snapshot is saved (the region was too large, or this is not a placement)."
    return "Undo is not available for this build."


def _label(item: dict[str, Any]) -> str:
    return f"{item['build_id']} ({item['name']})" if item.get("name") else item["build_id"]


def _call(tool: str, ids: list[str]) -> str:
    return f"{tool}(build_ids=[" + ", ".join(f'"{b}"' for b in ids) + "])"


async def restore_group(api_client: MinecraftAPIClient, build_ids: Any, force: bool, *, redo: bool) -> CallToolResult:
    ids = _validate(build_ids)
    if isinstance(ids, str):
        return _invalid(ids)
    action, done_word = ("Redo", "redone") if redo else ("Undo", "undone")
    opposite = "undo_build" if redo else "redo_build"
    items = [await _check(api_client, build_id, redo) for build_id in ids]
    for item in items:
        item["status"] = "refused" if item["problem"] else "not_attempted"

    payload: dict[str, Any] = {"action": action.lower(), "force": force, "items": items}
    problems = [i for i in items if i["problem"]]
    if problems:
        payload.update(status="refused", completed=0, reverse_order=[])
        lines = [f"❌ {action} refused: {len(problems)} of {len(items)} builds can't be {done_word}. "
                 "Nothing was changed."]
        lines += [f"- {_label(i)}: {i['problem']['code']}: {i['problem']['error']}" for i in problems]
        return CallToolResult(content=[TextContent(type="text", text="\n".join(lines))],
                              structuredContent=payload, isError=True)

    method = api_client.redo_build if redo else api_client.undo_build
    failure: dict[str, Any] | None = None
    for item in items:
        try:
            result = await method(item["build_id"], force)
        except PendingOperation as pending:
            item.update(status="pending", operation_id=pending.operation_id)
            failure = item
            break
        except httpx.HTTPStatusError as exc:
            problem = _http_problem(exc)
            item.update(status="failed" if exc.response.status_code < 500 else "unknown", problem=problem)
            failure = item
            break
        except Exception as exc:
            item.update(status="unknown", problem={"code": "request_failed", "error": f"{type(exc).__name__}: {exc}"})
            failure = item
            break
        item["status"] = "done"
        item["build_status"] = result.get("status")
        if result.get("overwrote_later_builds"):
            item["overwrote_later_builds"] = result["overwrote_later_builds"]

    done = [i["build_id"] for i in items if i["status"] == "done"]
    reverse = list(reversed(done))
    payload.update(completed=len(done), reverse_order=reverse)
    forced = sum(i.get("overwrote_later_builds", 0) for i in items)
    if failure is None:
        payload["status"] = done_word
        text = f"{action} completed for all {len(done)} builds, in order: {', '.join(done)}."
        if forced:
            text += f" Forced over {forced} later overlapping build(s)."
        text += " Entities were not changed."
        text += f" Reverse with {_call(opposite, reverse)}."
        return CallToolResult(content=[TextContent(type="text", text=text)], structuredContent=payload)

    lines = []
    if failure["status"] == "pending":
        payload["status"] = "pending"
        lines.append(f"⏳ {action} of {_label(failure)} is still running (operation {failure['operation_id']}); "
                     f"later builds were not attempted. Check it with get_operation before retrying.")
    else:
        payload["status"] = "partial" if done else "failed"
        problem = failure["problem"]
        lines.append(f"❌ {action} stopped at {_label(failure)}: {problem['code']}: {problem['error']}")
        for build in problem.get("builds", []):
            lines.append(f"  - overlapping later build {build.get('build_id')}: {build.get('name')} "
                         f"({build.get('status')})")
        if failure["status"] == "unknown":
            lines.append("  The outcome of that request is unknown; check it with get_build_source before retrying.")
    remaining = [i["build_id"] for i in items if i["status"] == "not_attempted"]
    if done:
        lines.append(f"Already {done_word}: {', '.join(done)}. Put them back with {_call(opposite, reverse)}.")
    else:
        lines.append(f"No build was {done_word}.")
    if remaining:
        lines.append(f"Not attempted: {', '.join(remaining)}.")
    return CallToolResult(content=[TextContent(type="text", text="\n".join(lines))],
                          structuredContent=payload, isError=True)
