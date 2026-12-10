"""build_starlark_structure(ground=...): survey the footprint and pass local terrain heights as a prop."""

from copy import deepcopy
from unittest.mock import AsyncMock

import httpx
import pytest

from minecraft_mcp.handlers import revisions, starlark
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS
from minecraft_mcp.utils import ground as terrain

SCRIPT = "def build(ground=None):\n    return None\n"
BUILT = {"ok": True, "artifact_id": "slk_0123456789abcdef", "size": [3, 6, 2], "block_count": 10,
         "entity_count": 0, "ground_level": 2, "y_offset": -2, "build_ms": 5, "cached": False,
         "nbt_bytes": 100, "palette": []}


def survey_for(height):
    """A fake survey_site that reports height(x, z) for every requested column."""
    calls = []

    async def survey_site(x1, z1, x2, z2, world=None, lock_id=None, include_grid=False):
        calls.append({"bounds": (x1, z1, x2, z2), "world": world, "include_grid": include_grid})
        grid = [[height(x, z) for z in range(z1, z2 + 1)] for x in range(x1, x2 + 1)]
        return {"success": True, "ground_grid": grid, "water": {"columns": 0, "fraction": 0.0}}
    return survey_site, calls


@pytest.fixture
def service(monkeypatch):
    client = AsyncMock()
    client.build.return_value = deepcopy(BUILT)
    monkeypatch.setattr(starlark, "_starlark_client", lambda: client)
    return client


# Same boxes as the mod's PlacementBounds.structure for a 3-wide (x), 2-long (z) footprint at (10, 20).
@pytest.mark.parametrize("rotation, box", [
    ("NONE", (10, 20, 12, 21)),
    ("CLOCKWISE_90", (9, 20, 10, 22)),
    ("CLOCKWISE_180", (8, 19, 10, 20)),
    ("COUNTERCLOCKWISE_90", (10, 18, 11, 20)),
])
def test_footprint_matches_mod_placement_bounds(rotation, box):
    assert terrain.footprint(10, 20, 3, 2, rotation) == box
    # Local (0, 0) is always the placement origin.
    assert terrain.local_to_world(10, 20, 0, 0, rotation) == (10, 20)


def test_schema_exposes_ground():
    tool = next(t for t in TOOL_SCHEMAS if t.name == "build_starlark_structure")
    assert {"x", "z", "y", "width", "length", "prop", "world", "rotation"} <= set(tool.inputSchema["properties"]["ground"]["properties"])


@pytest.mark.asyncio
async def test_ground_follows_placement_and_is_relative_to_its_y(service):
    api = AsyncMock()
    api.survey_site, calls = survey_for(lambda x, z: 64 + (x - 10) + 10 * (z - 20))
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1", "undo_available": True}
    service.get_artifact_nbt.return_value = b"nbt"
    result = await starlark.handle_build_starlark_structure(
        api, SCRIPT, props={"wall": "stone"}, root_size=[3, 6, 2],
        placement={"x": 10, "y": 65, "z": 20}, ground={})
    assert not result.isError, result.content[0].text
    assert calls == [{"bounds": (10, 20, 12, 21), "world": "minecraft:overworld", "include_grid": True}]
    props = service.build.await_args.kwargs["props"]
    assert props["wall"] == "stone"
    # ground[x][z] = walking Y - placement y (65).
    assert props["ground"] == [[-1, 9], [0, 10], [1, 11]]
    info = result.structuredContent["ground"]
    assert info["reference_y"] == 65 and info["size"] == [3, 2] and (info["min"], info["max"]) == (-1, 11)
    assert "relative to y=65" in result.content[0].text
    # The grid goes into the recorded props, so revise_build recompiles against the original terrain.
    provenance = api.place_nbt_structure_bytes.await_args.kwargs["provenance"]
    assert provenance["props"]["ground"] == props["ground"]


@pytest.mark.asyncio
async def test_rotated_placement_samples_rotated_columns(service):
    api = AsyncMock()
    api.survey_site, calls = survey_for(lambda x, z: 100 * x + z)
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1", "undo_available": True}
    service.get_artifact_nbt.return_value = b"nbt"
    result = await starlark.handle_build_starlark_structure(
        api, SCRIPT, root_size=[3, 6, 2], placement={"x": 10, "y": 0, "z": 20, "rotation": "CLOCKWISE_90"},
        ground={})
    assert not result.isError, result.content[0].text
    assert calls[0]["bounds"] == (9, 20, 10, 22)
    grid = service.build.await_args.kwargs["props"]["ground"]
    for lx in range(3):
        for lz in range(2):
            wx, wz = terrain.local_to_world(10, 20, lx, lz, "CLOCKWISE_90")
            assert grid[lx][lz] == 100 * wx + wz


@pytest.mark.asyncio
async def test_without_placement_uses_median_and_says_where_to_place(service):
    api = AsyncMock()
    api.survey_site, _ = survey_for(lambda x, z: None if (x, z) == (0, 0) else 70 + x)
    result = await starlark.handle_build_starlark_structure(
        api, SCRIPT, props={"width": 3, "length": 2}, ground={"x": 0, "z": 0, "prop": "terrain"})
    assert not result.isError, result.content[0].text
    grid = service.build.await_args.kwargs["props"]["terrain"]
    # Resolved walking Ys are 70, 71, 71, 72, 72: lower median 71.
    assert grid == [[None, -1], [0, 0], [1, 1]]
    text = result.content[0].text
    assert "Place it at x=0, y=71, z=0, rotation NONE" in text
    assert "1 unresolved columns as None" in text


@pytest.mark.asyncio
async def test_size_is_measured_by_building_without_the_grid(service):
    api = AsyncMock()
    api.survey_site, calls = survey_for(lambda x, z: 64)
    result = await starlark.handle_build_starlark_structure(api, SCRIPT, ground={"x": 5, "z": 5, "y": 64})
    assert not result.isError, result.content[0].text
    assert service.build.await_count == 2
    assert "ground" not in (service.build.await_args_list[0].kwargs["props"] or {})
    assert calls[0]["bounds"] == (5, 5, 7, 6)
    assert result.structuredContent["ground"]["size_measured"] is True


@pytest.mark.parametrize("ground, placement, props, message", [
    ({}, None, {}, "needs the world column"),
    ({"x": 1}, {"x": 2, "y": 0, "z": 0}, {}, "ground.x (1) differs from placement.x (2)"),
    ({"x": 0, "z": 0}, None, {"ground": 1}, "props already has 'ground'"),
    ({"x": 0, "z": 0, "width": 101, "length": 100}, None, {}, "exceeds 10000 columns"),
])
@pytest.mark.asyncio
async def test_invalid_ground_requests(service, ground, placement, props, message):
    api = AsyncMock()
    result = await starlark.handle_build_starlark_structure(api, SCRIPT, props=props, placement=placement, ground=ground)
    assert result.isError
    assert message in result.content[0].text
    api.survey_site.assert_not_awaited()


@pytest.mark.asyncio
async def test_unloaded_chunks_explain_how_to_fix(service):
    api = AsyncMock()
    request = httpx.Request("POST", "http://mc/api/world/blocks/survey")
    response = httpx.Response(400, json={"success": False, "code": "unloaded_chunks", "error": "All footprint chunks must already be loaded"},
                              request=request)
    api.survey_site.side_effect = httpx.HTTPStatusError("400", request=request, response=response)
    result = await starlark.handle_build_starlark_structure(api, SCRIPT, root_size=[3, 6, 2], ground={"x": 0, "z": 0})
    assert result.isError
    assert result.structuredContent["error_kind"] == "ground_unavailable"
    assert "teleport a player" in result.content[0].text
    service.build.assert_not_awaited()


def test_build_source_text_shows_grid_shape_not_values():
    lines = revisions._source_summary({"kind": "starlark", "artifact_id": "slk_1", "props": {"ground": [[1, 2], [3, 4], [5, 6]], "w": 3}})
    assert any("<3x2 grid>" in line and '"w": 3' in line for line in lines)
