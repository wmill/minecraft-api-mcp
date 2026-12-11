from unittest.mock import AsyncMock

import httpx
import pytest

from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
from minecraft_mcp.client.operations import PendingOperation
from minecraft_mcp.client.starlark_service import StarlarkServiceClient
from minecraft_mcp.handlers import place_many, structures
from minecraft_mcp.handlers.place_many import handle_place_many
from minecraft_mcp.tools.area_locks import LOCK_WRITE_TOOLS
from minecraft_mcp.tools.registry import TOOL_HANDLERS
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS


def status_error(status: int, body=None) -> httpx.HTTPStatusError:
    request = httpx.Request("POST", "http://test")
    response = httpx.Response(status, json=body, request=request)
    return httpx.HTTPStatusError("error", request=request, response=response)


def text(result) -> str:
    return "\n".join(item.text for item in result.content if item.type == "text")


def bounds_at(x, y, z, size=5):
    return {"min_x": x, "min_y": y, "min_z": z, "max_x": x + size - 1, "max_y": y + size - 1, "max_z": z + size - 1}


def dry_run_result(x, y, z, **extra):
    return {"success": True, "dry_run": True, "bounds": bounds_at(x, y, z),
            "overwrite": {"template_blocks": 100, "replaced": 7, "air_carved": 2, "placed_into_air": 90, "unchanged": 3},
            "lock_check": {"ok": True}, "reservations": {"total": 0}, "builds": {"total": 0}, **extra}


@pytest.fixture
def clients(monkeypatch):
    api = AsyncMock(spec=MinecraftAPIClient)
    placed = iter(range(1, 100))

    async def place(nbt, filename, x, y, z, world, rotation, include_entities, replace, dry_run, **kwargs):
        if dry_run:
            return dry_run_result(x, y, z)
        return {"success": True, "build_id": f"b{next(placed)}", "undo_available": True}

    api.place_nbt_structure_bytes.side_effect = place
    service = AsyncMock(spec=StarlarkServiceClient)
    service.get_artifact.return_value = {"artifact_id": "slk_1", "y_offset": -1, "entry": "build", "props": {"w": 5}}
    service.get_artifact_nbt.return_value = b"artifact-nbt"
    service.get_artifact_source.return_value = "def build(): pass"
    schematics = AsyncMock()
    schematics.get_schematic.return_value = {"title": "Cottage", "image_metadata": {"placement": {"ground_level": 2}}}
    schematics.get_schematic_nbt.return_value = b"schematic-nbt"
    monkeypatch.setattr(structures, "_starlark_client", lambda: service)
    monkeypatch.setattr(place_many, "_starlark_client", lambda: service)
    monkeypatch.setattr(structures, "_schematic_client", lambda: schematics)
    return api, service, schematics


BATCH = [
    {"artifact_id": "slk_1", "x": 0, "y": 70, "z": 0, "label": "bakery"},
    {"schematic_id": "s7", "x": 20, "y": 70, "z": 0, "rotation": "CLOCKWISE_90"},
]


def real_calls(api):
    return [c for c in api.place_nbt_structure_bytes.await_args_list if not c.args[9]]


def test_registration():
    tool = next(t for t in TOOL_SCHEMAS if t.name == "place_many")
    assert TOOL_HANDLERS["place_many"] is handle_place_many
    assert "place_many" in LOCK_WRITE_TOOLS
    assert "lock_id" in tool.inputSchema["properties"]
    assert tool.inputSchema["properties"]["placements"]["maxItems"] == place_many.MAX_PLACEMENTS


@pytest.mark.asyncio
async def test_checks_everything_then_places_in_order(clients):
    api, service, _ = clients
    result = await handle_place_many(api, placements=BATCH)
    assert not result.isError, text(result)
    calls = api.place_nbt_structure_bytes.await_args_list
    # Two dry runs first, then two placements, in batch order.
    assert [c.args[9] for c in calls] == [True, True, False, False]
    first, second = real_calls(api)
    assert first.args[1:7] == ("slk_1.nbt", 0, 69, 0, "minecraft:overworld", "NONE")  # y_offset -1
    assert second.args[1:7] == ("s7.nbt", 20, 68, 0, "minecraft:overworld", "CLOCKWISE_90")  # ground level 2
    # Provenance as the single-place tools record it.
    assert first.kwargs["provenance"]["kind"] == "starlark"
    assert first.kwargs["provenance"]["source"] == "def build(): pass"
    assert first.kwargs["provenance"]["props"] == {"w": 5}
    assert second.kwargs["provenance"] == {
        "kind": "schematic", "schematic_id": "s7", "y_offset": -2, "target": {"x": 20, "y": 70, "z": 0},
        "details": {"apply_ground_offset": True, "include_entities": True, "title": "Cottage"}}
    body = result.structuredContent
    assert body["status"] == "placed" and body["placed"] == 2 and body["undo_order"] == ["b2", "b1"]
    assert [i["status"] for i in body["items"]] == ["placed", "placed"]
    assert "#1 bakery (artifact slk_1)" in text(result)
    assert 'undo_build(build_ids=["b2", "b1"])' in text(result)


@pytest.mark.asyncio
async def test_dry_run_places_nothing(clients):
    api, _, _ = clients
    result = await handle_place_many(api, placements=BATCH, dry_run=True)
    assert not result.isError
    assert real_calls(api) == []
    assert result.structuredContent["status"] == "dry_run"
    assert "all 2 placements pass" in text(result) and "replaces 7 blocks (2 carved to air)" in text(result)


@pytest.mark.asyncio
async def test_overlapping_placements_block_the_batch_unless_allowed(clients):
    api, _, _ = clients
    batch = [{"artifact_id": "slk_1", "x": 0, "y": 70, "z": 0}, {"artifact_id": "slk_1", "x": 3, "y": 70, "z": 3}]
    result = await handle_place_many(api, placements=batch)
    assert result.isError and real_calls(api) == []
    assert result.structuredContent["overlaps"] == [[1, 2]]
    assert result.structuredContent["status"] == "refused"
    assert "batch_overlap: Overlaps placement #2" in text(result)

    api.place_nbt_structure_bytes.reset_mock()
    result = await handle_place_many(api, placements=batch, allow_overlap=True)
    assert not result.isError and len(real_calls(api)) == 2


@pytest.mark.asyncio
async def test_every_problem_is_reported_and_nothing_placed(clients):
    api, service, _ = clients
    original = api.place_nbt_structure_bytes.side_effect

    async def place(nbt, filename, x, y, z, *args, **kwargs):
        if x == 20:
            return {"success": False, "code": "unloaded_chunks", "error": "Chunks in the placement bounds are not loaded"}
        if x == 40:
            return dry_run_result(x, y, z, lock_check={"ok": False, "code": "area_locked", "error": "Reserved by 'market'"})
        return await original(nbt, filename, x, y, z, *args, **kwargs)

    api.place_nbt_structure_bytes.side_effect = place
    service.get_artifact.side_effect = [{"artifact_id": "slk_1"}, status_error(404, {"detail": "gone"}),
                                        {"artifact_id": "slk_1"}, {"artifact_id": "slk_1"}]
    batch = [{"artifact_id": "slk_1", "x": x, "y": 70, "z": 0} for x in (0, 10, 20, 40)] + [{"x": 1, "y": 2, "z": 3}]
    result = await handle_place_many(api, placements=batch)
    assert result.isError and real_calls(api) == []
    codes = [[p["code"] for p in i["problems"]] for i in result.structuredContent["items"]]
    assert codes == [[], ["artifact_not_found"], ["unloaded_chunks"], ["area_locked"], ["invalid_request"]]
    body = text(result)
    assert "Nothing was placed: 4 of 5" in body and "build_starlark_structure" in body
    assert "#2 (artifact slk_1)" in body and "#5 (structure)" in body


@pytest.mark.asyncio
async def test_stops_at_first_failed_placement(clients):
    api, _, _ = clients
    original = api.place_nbt_structure_bytes.side_effect

    async def place(nbt, filename, x, y, z, world, rotation, include_entities, replace, dry_run, **kwargs):
        if x == 20 and not dry_run:
            raise status_error(409, {"code": "outside_area_lock", "error": "Placement is outside the reservation"})
        return await original(nbt, filename, x, y, z, world, rotation, include_entities, replace, dry_run, **kwargs)

    api.place_nbt_structure_bytes.side_effect = place
    batch = BATCH + [{"artifact_id": "slk_1", "x": 40, "y": 70, "z": 0}]
    result = await handle_place_many(api, placements=batch)
    assert result.isError
    body = result.structuredContent
    assert [i["status"] for i in body["items"]] == ["placed", "failed", "not_attempted"]
    assert body["status"] == "partial" and body["undo_order"] == ["b1"]
    assert "Placed 1 of 3, then stopped" in text(result) and "outside_area_lock" in text(result)


@pytest.mark.asyncio
async def test_server_error_is_unknown_and_pending_is_never_success(clients):
    api, _, _ = clients
    original = api.place_nbt_structure_bytes.side_effect
    failure: list[Exception] = [status_error(500, {"error": "boom"})]

    async def place(*args, **kwargs):
        if not args[9] and failure:
            raise failure.pop()
        return await original(*args, **kwargs)

    api.place_nbt_structure_bytes.side_effect = place
    result = await handle_place_many(api, placements=BATCH)
    assert [i["status"] for i in result.structuredContent["items"]] == ["unknown", "not_attempted"]
    assert "inspect the world" in text(result)

    failure.append(PendingOperation("op-9", "/api/operations/op-9"))
    result = await handle_place_many(api, placements=BATCH)
    assert result.isError and result.structuredContent["status"] == "pending"
    assert result.structuredContent["items"][0]["operation_id"] == "op-9"
    assert "get_operation" in text(result)


@pytest.mark.asyncio
async def test_staged_artifact_sends_its_stages(clients):
    api, service, _ = clients
    service.get_artifact.return_value = {"artifact_id": "slk_1", "stages": [{"stage": 0}, {"stage": 1}],
                                         "stage_delay_ticks": 4}
    await handle_place_many(api, placements=BATCH[:1])
    (call,) = real_calls(api)
    assert call.kwargs["stages"] == [b"artifact-nbt", b"artifact-nbt"] and call.kwargs["stage_delay_ticks"] == 4


@pytest.mark.parametrize("placements, message", [([], "non-empty"), ([{"x": 0}] * 33, "At most 32")])
@pytest.mark.asyncio
async def test_invalid_batches(clients, placements, message):
    api, _, _ = clients
    result = await handle_place_many(api, placements=placements)
    assert result.isError and message in text(result)
    api.place_nbt_structure_bytes.assert_not_awaited()


@pytest.mark.asyncio
async def test_labels_become_build_names(clients):
    api, _, _ = clients
    await handle_place_many(api, BATCH)
    assert [c.kwargs.get("name") for c in real_calls(api)] == ["bakery", None]
