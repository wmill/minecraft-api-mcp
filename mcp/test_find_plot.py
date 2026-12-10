"""find_plot: ranked building sites from the mod's plot search."""

from unittest.mock import AsyncMock

import httpx
import pytest

from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
from minecraft_mcp.handlers.survey import handle_find_plot
from minecraft_mcp.tools.area_locks import LOCK_WRITE_TOOLS
from minecraft_mcp.tools.registry import TOOL_HANDLERS
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS

PLOT = {"rank": 1, "bounds": {"min_x": 120, "min_z": -40, "max_x": 131, "max_z": -32}, "rotated": False,
        "placement": {"x": 120, "y": 70, "z": -40, "rotation": "NONE"}, "walking_y": 70,
        "ground": {"min_y": 69, "max_y": 72, "range": 3}, "max_step": 1, "cut_blocks": 14, "fill_blocks": 9,
        "earthwork_per_column": 0.21, "vegetation_fraction": 0.12, "water_fraction": 0.0}
ROTATED = {**PLOT, "rank": 2, "rotated": True, "bounds": {"min_x": 140, "min_z": -40, "max_x": 148, "max_z": -29},
           "placement": {"x": 148, "y": 71, "z": -40, "rotation": "CLOCKWISE_90"}, "water_fraction": 0.05}
RESPONSE = {"success": True, "world": "minecraft:overworld",
            "area": {"min_x": 100, "min_z": -60, "max_x": 199, "max_z": 39},
            "footprint": {"width": 12, "length": 9}, "plots": [PLOT, ROTATED],
            "search": {"step": 2, "candidates": 4000,
                       "rejected": {"unloaded": 0, "unresolved_ground": 3, "lava": 0, "water": 120, "occupied": 40,
                                    "relief": 0, "slope": 0},
                       "unloaded_columns": 512, "builds": {"status": "available", "count": 3}, "reservations": 1},
            "limitations": "..."}


def text(result) -> str:
    return result.content[0].text


def test_registration():
    tool = next(t for t in TOOL_SCHEMAS if t.name == "find_plot")
    assert TOOL_HANDLERS["find_plot"] is handle_find_plot
    assert tool.annotations.readOnlyHint
    assert tool.name not in LOCK_WRITE_TOOLS
    assert {"x1", "z1", "x2", "z2", "width", "length"} == set(tool.inputSchema["required"])


@pytest.mark.asyncio
async def test_lists_plots_with_placements_and_search_summary():
    api = AsyncMock(spec=MinecraftAPIClient)
    api.find_plots.return_value = RESPONSE
    result = await handle_find_plot(api, 100, -60, 199, 39, 12, 9, max_relief=4, lock_id="tok")
    assert not result.isError
    sent = api.find_plots.await_args.args[0]
    assert sent["width"] == 12 and sent["max_relief"] == 4 and sent["lock_id"] == "tok" and sent["max_step"] is None
    body = text(result)
    assert "2 plot(s) for a 12x9 footprint" in body
    assert "1. x 120..131, z -40..-32 (12x9): walking Y 70" in body
    assert "Place at x=120, y=70, z=-40, rotation NONE." in body
    assert "(9x12, rotated)" in body and "rotation CLOCKWISE_90" in body and "water 5%" in body
    assert "rejected: unresolved_ground 3, water 120, occupied 40" in body
    assert "512 columns" in body and "3 recorded builds avoided; 1 other reservations avoided" in body
    assert "render_region(proposed=...)" in body
    assert result.structuredContent == RESPONSE


@pytest.mark.asyncio
async def test_no_plots_and_unavailable_history_are_explained():
    api = AsyncMock(spec=MinecraftAPIClient)
    api.find_plots.return_value = {**RESPONSE, "plots": [],
                                   "search": {**RESPONSE["search"], "builds": {"status": "unavailable", "count": 0},
                                              "reservations": "skipped", "unloaded_columns": 0}}
    body = text(await handle_find_plot(api, 0, 0, 9, 9, 5, 5))
    assert "No site fits" in body and "NOT checked" in body and "reservations not avoided" in body
    assert "columns of the area were not loaded" not in body


@pytest.mark.asyncio
async def test_errors_carry_codes_and_hints():
    api = AsyncMock(spec=MinecraftAPIClient)
    request = httpx.Request("POST", "http://mc/api/world/blocks/plots")
    api.find_plots.side_effect = httpx.HTTPStatusError("400", request=request, response=httpx.Response(
        400, json={"success": False, "code": "unloaded_chunks", "error": "No chunk in the search area is loaded"},
        request=request))
    result = await handle_find_plot(api, 0, 0, 9, 9, 5, 5)
    assert result.isError and result.structuredContent["code"] == "unloaded_chunks"
    assert "Teleport a player" in text(result)
    api.find_plots.side_effect = httpx.ConnectError("refused")
    result = await handle_find_plot(api, 0, 0, 9, 9, 5, 5)
    assert result.isError and result.structuredContent["code"] == "unavailable"


@pytest.mark.asyncio
async def test_client_drops_unset_fields():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["path"], seen["body"] = request.url.path, request.content
        return httpx.Response(200, json=RESPONSE)

    client = MinecraftAPIClient("http://mc")
    transport = httpx.MockTransport(handler)
    client._http_client = lambda **kwargs: httpx.AsyncClient(transport=transport)
    assert await client.find_plots({"x1": 0, "width": 5, "max_step": None}) == RESPONSE
    assert seen["path"] == "/api/world/blocks/plots"
    assert b"max_step" not in seen["body"] and b'"width":5' in seen["body"].replace(b" ", b"")
