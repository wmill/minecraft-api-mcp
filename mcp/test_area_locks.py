import asyncio
import json
from unittest.mock import AsyncMock

import anyio
import httpx
import pytest
from mcp.shared.memory import create_connected_server_and_client_session

from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
from minecraft_mcp.handlers import schematics, starlark
from minecraft_mcp.server import MinecraftMCPServer
from minecraft_mcp.tools.area_locks import LOCK_WRITE_TOOLS
from minecraft_mcp.tools.registry import get_handler
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS
from minecraft_mcp.utils.formatting import format_error_response
from minecraft_mcp.utils.starlark_models import Placement, StarlarkResult


CONFLICT = {
    "success": False, "code": "area_locked", "error": "Placement area overlaps an active reservation",
    "reservation": {"label": "other house", "world": "minecraft:overworld",
                    "bounds": {"min_x": 0, "min_y": 60, "min_z": 0, "max_x": 9, "max_y": 80, "max_z": 9},
                    "expires_at": "2026-01-01T00:15:00Z"},
}


def conflict_exception():
    response = httpx.Response(409, json=CONFLICT, request=httpx.Request("POST", "http://minecraft/api/world/structure/place"))
    return httpx.HTTPStatusError("conflict", request=response.request, response=response)


def mock_http(monkeypatch, handler):
    original = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: original(transport=httpx.MockTransport(handler), **kwargs))


def test_schema_registry_and_optional_tokens():
    tools = {tool.name: tool for tool in TOOL_SCHEMAS}
    for name in LOCK_WRITE_TOOLS:
        assert "lock_id" in tools[name].inputSchema["properties"]
        assert "lock_id" not in tools[name].inputSchema.get("required", [])
    for name in ("acquire_area_lock", "update_area_lock", "release_area_lock", "list_area_locks"):
        assert name in tools
        assert get_handler(name) is not None
    assert "lock_id" not in tools["get_players"].inputSchema["properties"]


async def test_concurrent_mcp_calls_keep_tokens_isolated_and_surface_conflicts(monkeypatch):
    requests = []

    async def respond(request):
        await asyncio.sleep(0)
        requests.append(request)
        return httpx.Response(409, json=CONFLICT)

    mock_http(monkeypatch, respond)
    server = MinecraftMCPServer("http://minecraft")
    args = dict(start_x=0, start_y=60, start_z=0, blocks=[[[{"blockName": "minecraft:stone"}]]])
    with anyio.fail_after(10):
        async with create_connected_server_and_client_session(server.server) as client:
            results = await asyncio.gather(
                client.call_tool("set_blocks", {**args, "lock_id": "first"}),
                client.call_tool("set_blocks", {**args, "lock_id": "second"}),
                client.call_tool("set_blocks", args),
            )
    assert sorted(r.headers.get("X-Area-Lock-Id", "") for r in requests) == ["", "first", "second"]
    assert all("lock_id" not in json.loads(r.content) for r in requests)
    assert server.api_client.lock_id is None
    for result in results:
        assert result.isError
        assert result.structuredContent == CONFLICT
        assert "other house" in result.content[0].text


async def test_management_tools_retain_token_arguments_and_wire_shapes(monkeypatch):
    requests = []

    def respond(request):
        requests.append(request)
        return httpx.Response(200, json={"success": True})

    mock_http(monkeypatch, respond)
    server = MinecraftMCPServer("http://minecraft")
    bounds = CONFLICT["reservation"]["bounds"]
    with anyio.fail_after(10):
        async with create_connected_server_and_client_session(server.server) as client:
            for name, arguments in [
                ("acquire_area_lock", {"bounds": bounds, "label": "house"}),
                ("update_area_lock", {"lock_id": "token"}),
                ("update_area_lock", {"lock_id": "token", "bounds": bounds}),
                ("list_area_locks", {"world": "minecraft:overworld", "bounds": bounds}),
                ("release_area_lock", {"lock_id": "token"}),
            ]:
                result = await client.call_tool(name, arguments)
                assert not result.isError, result
    assert [r.method for r in requests] == ["POST", "PATCH", "PATCH", "GET", "DELETE"]
    assert json.loads(requests[0].content) == {"bounds": bounds, "world": "minecraft:overworld", "label": "house"}
    assert json.loads(requests[1].content) == {}
    assert json.loads(requests[2].content) == {"bounds": bounds}
    assert requests[1].url.path == "/api/area-locks/token"
    assert requests[3].url.params["min_y"] == "60"
    assert all("X-Area-Lock-Id" not in r.headers for r in requests)


async def test_set_blocks_translates_schema_and_preserves_wrong_lock_error(monkeypatch):
    requests = []
    conflict = {**CONFLICT, "code": "outside_area_lock"}

    def respond(request):
        requests.append(request)
        payload = json.loads(request.content)
        assert payload["blocks"] == [[[None, {
            "block_name": "minecraft:oak_stairs",
            "block_states": {"facing": "east", "half": "top"},
        }]]]
        return httpx.Response(409, json=conflict)

    mock_http(monkeypatch, respond)
    server = MinecraftMCPServer("http://minecraft")
    arguments = dict(start_x=3094, start_y=71, start_z=950, lock_id="other-area",
                     blocks=[[[None, {"blockName": "minecraft:oak_stairs",
                                      "blockStates": {"facing": "east", "half": "top"}}]]])
    with anyio.fail_after(10):
        async with create_connected_server_and_client_session(server.server) as client:
            result = await client.call_tool("set_blocks", arguments)
    assert len(requests) == 1
    assert requests[0].headers["X-Area-Lock-Id"] == "other-area"
    assert result.isError
    assert result.structuredContent == conflict
    assert arguments["blocks"][0][0][1]["blockStates"]["facing"] == "east"


async def test_set_blocks_reports_how_to_undo(monkeypatch):
    body = {"success": True, "blocks_set": 1, "blocks_skipped": 0, "world": "minecraft:overworld",
            "build_id": "b-1", "undo_available": True}
    mock_http(monkeypatch, lambda request: httpx.Response(200, json=body))
    server = MinecraftMCPServer("http://minecraft")
    arguments = dict(start_x=1, start_y=64, start_z=1, blocks=[[[{"blockName": "minecraft:stone"}]]])
    async with create_connected_server_and_client_session(server.server) as client:
        text = (await client.call_tool("set_blocks", arguments)).content[0].text
        assert 'undo_build(build_id="b-1")' in text
        body.update(undo_available=False, undo_unavailable_reason="snapshots_disabled")
        text = (await client.call_tool("set_blocks", arguments)).content[0].text
        assert "Undo unavailable: snapshots_disabled" in text


@pytest.mark.parametrize("tool, arguments, reply, summary", [
    ("place_door_line", dict(start_x=1, start_y=64, start_z=1, facing="north", block_type="minecraft:oak_door"), {}, "1 door(s)"),
    ("place_stairs", dict(start_x=1, start_y=64, start_z=1, end_x=3, end_y=66, end_z=1, block_type="minecraft:stone",
                          stair_type="minecraft:stone_stairs", staircase_direction="east"), {"blocks_placed": 3}, "3 blocks"),
    ("place_window_pane_wall", dict(start_x=1, start_y=64, start_z=1, end_x=3, end_z=1, height=2,
                                    block_type="minecraft:glass_pane"), {"panes_placed": 6}, "6 pane(s)"),
    ("place_torch", dict(x=1, y=64, z=1, block_type="minecraft:torch"), {}, "minecraft:torch"),
    ("place_sign", dict(x=1, y=64, z=1, block_type="minecraft:oak_sign", front_lines=["hi"]), {}, "Text: hi"),
    ("place_ladder", dict(x=1, y=64, z=1, height=2), {"blocks_placed": 2}, "2 ladder block(s)"),
])
async def test_prefabs_report_how_to_undo(monkeypatch, tool, arguments, reply, summary):
    body = {"success": True, "build_id": "b-1", "undo_available": True, **reply}
    mock_http(monkeypatch, lambda request: httpx.Response(200, json=body))
    server = MinecraftMCPServer("http://minecraft")
    async with create_connected_server_and_client_session(server.server) as client:
        text = (await client.call_tool(tool, arguments)).content[0].text
    assert summary in text
    assert 'undo_build(build_id="b-1")' in text


async def test_multipart_and_restore_forward_token(monkeypatch):
    requests = []

    def respond(request):
        requests.append(request)
        return httpx.Response(200, json={"success": True})

    mock_http(monkeypatch, respond)
    client = MinecraftAPIClient("http://minecraft").with_area_lock("owner")
    await client.place_nbt_structure_bytes(b"nbt", "house.nbt", 1, 60, 2)
    await client.undo_build("build")
    await client.redo_build("build")
    assert all(r.headers["X-Area-Lock-Id"] == "owner" for r in requests)
    assert requests[0].headers["content-type"].startswith("multipart/form-data")
    assert [r.url.path for r in requests[1:]] == ["/api/builds/build/undo", "/api/builds/build/redo"]


async def test_staged_multipart_sends_stage_files_in_order(monkeypatch):
    requests = []

    def respond(request):
        requests.append(request)
        return httpx.Response(200, json={"success": True})

    mock_http(monkeypatch, respond)
    client = MinecraftAPIClient("http://minecraft").with_area_lock("owner")
    await client.place_nbt_structure_bytes(b"final", "door.nbt", 1, 60, 2, stages=[b"zero", b"one"], stage_delay_ticks=4)
    body = requests[0].content
    assert requests[0].headers["X-Area-Lock-Id"] == "owner"
    assert body.index(b'name="nbt_file"') < body.index(b'filename="door.stage0.nbt"') < body.index(b'filename="door.stage1.nbt"')
    assert body.count(b'name="stage_nbt_file"') == 2
    assert b'name="stage_delay_ticks"\r\n\r\n4' in body


async def test_starlark_preserves_lock_details_and_artifact_for_retry(monkeypatch):
    api = AsyncMock()
    api.place_nbt_structure_bytes.side_effect = conflict_exception()
    service = AsyncMock()
    service.get_artifact_nbt.return_value = b"nbt"
    result = await starlark._place(api, service, {"artifact_id": "artifact"}, Placement(x=0, y=60, z=0))
    assert result.isError
    payload = StarlarkResult.model_validate(result.structuredContent)
    assert payload.error_kind == "area_locked"
    assert payload.lock_error == CONFLICT
    assert payload.artifact_id == "artifact"
    assert payload.placement.status == "failed"
    api.place_nbt_structure_bytes.assert_awaited_once()


async def test_schematic_preserves_lock_details(monkeypatch):
    service = AsyncMock()
    service.get_schematic.return_value = {}
    service.get_schematic_nbt.return_value = b"nbt"
    monkeypatch.setattr(schematics, "_schematic_client", lambda: service)
    api = AsyncMock()
    api.place_nbt_structure_bytes.side_effect = conflict_exception()
    result = await schematics.handle_place_schematic(api, "house", 0, 60, 0)
    assert result.isError
    assert result.structuredContent == CONFLICT


def test_invalid_expired_and_outside_tokens_remain_structured_errors():
    for code in ("invalid_area_lock", "outside_area_lock"):
        response = httpx.Response(409, json={"code": code, "error": "cannot write"},
                                  request=httpx.Request("POST", "http://minecraft"))
        result = format_error_response(httpx.HTTPStatusError("conflict", request=response.request, response=response))
        assert result.isError
        assert result.structuredContent["code"] == code
