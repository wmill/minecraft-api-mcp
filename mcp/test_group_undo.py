from unittest.mock import AsyncMock

import httpx
import pytest

from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
from minecraft_mcp.client.operations import PendingOperation
from minecraft_mcp.handlers import builds, restore_group
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS


def status_error(status: int, body=None, path="/api/builds/x/undo") -> httpx.HTTPStatusError:
    request = httpx.Request("POST", f"http://minecraft{path}")
    response = httpx.Response(status, json=body, request=request)
    return httpx.HTTPStatusError("error", request=request, response=response)


def text(result) -> str:
    return "\n".join(item.text for item in result.content if item.type == "text")


def source(build_id, status="COMPLETED", undo=True, redo=False, undo_snapshot=True):
    return {"build": {"id": build_id, "name": f"house {build_id}", "status": status},
            "stored": {"undo_snapshot": undo_snapshot, "redo_snapshot": redo},
            "undo_available": undo, "redo_available": redo}


@pytest.fixture
def api():
    api = AsyncMock(spec=MinecraftAPIClient)
    api.get_build_source.side_effect = lambda build_id: source(build_id)
    api.undo_build.side_effect = lambda build_id, force: {"success": True, "build_id": build_id, "status": "REVERTED"}
    api.redo_build.side_effect = lambda build_id, force: {"success": True, "build_id": build_id, "status": "COMPLETED"}
    return api


def test_schema_offers_build_ids_with_the_handler_limit():
    tools = {tool.name: tool for tool in TOOL_SCHEMAS}
    for name in ("undo_build", "redo_build"):
        schema = tools[name].inputSchema
        assert "required" not in schema
        assert schema["properties"]["build_ids"]["maxItems"] == restore_group.MAX_GROUP_BUILDS


@pytest.mark.asyncio
async def test_checks_all_then_undoes_in_order(api):
    result = await builds.handle_undo_build(api, build_ids=["b3", "b2", "b1"], force=True)
    assert not result.isError, text(result)
    assert [c.args[0] for c in api.get_build_source.await_args_list] == ["b3", "b2", "b1"]
    assert [c.args for c in api.undo_build.await_args_list] == [("b3", True), ("b2", True), ("b1", True)]
    body = result.structuredContent
    assert body["status"] == "undone" and body["completed"] == 3
    assert body["reverse_order"] == ["b1", "b2", "b3"]
    assert [i["build_status"] for i in body["items"]] == ["REVERTED"] * 3
    assert 'redo_build(build_ids=["b1", "b2", "b3"])' in text(result)


@pytest.mark.asyncio
async def test_redo_group(api):
    api.get_build_source.side_effect = lambda build_id: source(build_id, "REVERTED", undo=False, redo=True)
    result = await builds.handle_redo_build(api, build_ids=["b1", "b2"])
    assert not result.isError
    assert [c.args for c in api.redo_build.await_args_list] == [("b1", False), ("b2", False)]
    assert result.structuredContent["status"] == "redone"
    assert 'undo_build(build_ids=["b2", "b1"])' in text(result)


@pytest.mark.asyncio
async def test_any_failed_check_refuses_the_whole_group(api):
    def lookup(build_id):
        if build_id == "gone":
            raise status_error(404, {"error": "Build not found"}, "/api/builds/gone/source")
        if build_id == "old":
            return source(build_id, "REVERTED", undo=False)
        if build_id == "big":
            return source(build_id, undo=False, undo_snapshot=False)
        return source(build_id)

    api.get_build_source.side_effect = lookup
    result = await builds.handle_undo_build(api, build_ids=["b1", "gone", "old", "big"])
    assert result.isError
    api.undo_build.assert_not_awaited()
    body = result.structuredContent
    assert body["status"] == "refused" and body["completed"] == 0
    assert [i["status"] for i in body["items"]] == ["not_attempted", "refused", "refused", "refused"]
    assert [(i["problem"] or {}).get("code") for i in body["items"]] == [
        None, "build_not_found", "undo_unavailable", "undo_unavailable"]
    body_text = text(result)
    assert "3 of 4 builds can't be undone. Nothing was changed." in body_text
    assert "Already undone (REVERTED)" in body_text and "No undo snapshot" in body_text


@pytest.mark.asyncio
async def test_stops_at_first_failure_and_says_how_to_reverse(api):
    async def undo(build_id, force):
        if build_id == "b2":
            raise status_error(409, {"code": "undo_conflict", "error": "Later builds overlap",
                                     "builds": [{"build_id": "z9", "name": "tower", "status": "COMPLETED"}]})
        return {"success": True, "build_id": build_id, "status": "REVERTED"}

    api.undo_build.side_effect = undo
    result = await builds.handle_undo_build(api, build_ids=["b3", "b2", "b1"])
    assert result.isError
    body = result.structuredContent
    assert body["status"] == "partial" and body["reverse_order"] == ["b3"]
    assert [i["status"] for i in body["items"]] == ["done", "failed", "not_attempted"]
    body_text = text(result)
    assert "stopped at b2 (house b2): undo_conflict" in body_text
    assert "overlapping later build z9 (tower)" in body_text
    assert 'redo_build(build_ids=["b3"])' in body_text and "Not attempted: b1" in body_text


@pytest.mark.asyncio
async def test_server_error_is_unknown_and_pending_stops(api):
    api.undo_build.side_effect = [status_error(500, {"error": "boom"})]
    result = await builds.handle_undo_build(api, build_ids=["b1", "b2"])
    assert result.structuredContent["status"] == "failed"
    assert [i["status"] for i in result.structuredContent["items"]] == ["unknown", "not_attempted"]
    assert "unknown" in text(result) and "No build was undone" in text(result)

    api.undo_build.side_effect = [{"success": True, "status": "REVERTED"}, PendingOperation("op-1", "/api/operations/op-1")]
    result = await builds.handle_undo_build(api, build_ids=["b1", "b2"])
    assert result.isError and result.structuredContent["status"] == "pending"
    assert result.structuredContent["items"][1]["operation_id"] == "op-1"
    assert "get_operation" in text(result)


@pytest.mark.parametrize("kwargs, message", [
    ({}, "exactly one of build_id"),
    ({"build_id": "b1", "build_ids": ["b2"]}, "exactly one of build_id"),
    ({"build_ids": []}, "non-empty"),
    ({"build_ids": ["b1"] * 2}, "more than once"),
    ({"build_ids": [f"b{i}" for i in range(33)]}, "At most 32"),
    ({"build_ids": ["b1", ""]}, "non-empty string"),
])
@pytest.mark.asyncio
async def test_invalid_requests(api, kwargs, message):
    result = await builds.handle_undo_build(api, **kwargs)
    assert result.isError and message in text(result)
    api.get_build_source.assert_not_awaited()
    api.undo_build.assert_not_awaited()


@pytest.mark.asyncio
async def test_single_build_pending_is_reported_as_pending(api):
    api.undo_build.side_effect = PendingOperation("op-2", "/api/operations/op-2")
    result = await builds.handle_undo_build(api, "b1")
    assert result.structuredContent["status"] == "pending"
