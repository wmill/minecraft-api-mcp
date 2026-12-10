import json
from unittest.mock import AsyncMock

import pytest

from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
from minecraft_mcp.handlers.blocks import format_heightmap_rows, handle_get_heightmap


def payload(width: int, length: int, min_x: int = -3, min_z: int = 98) -> dict:
    # heights[x_offset][z_offset]: encode the offsets so every value says where it came from.
    heights = [[60 + dx + 100 * dz for dz in range(length)] for dx in range(width)]
    flat = [h for column in heights for h in column]
    return {
        "success": True, "world": "minecraft:overworld", "heightmap_type": "WORLD_SURFACE",
        "area_bounds": {"min": {"x": min_x, "z": min_z}, "max": {"x": min_x + width - 1, "z": min_z + length - 1}},
        "size": {"x": width, "z": length}, "height_range": {"min": min(flat), "max": max(flat)},
        "heights": heights,
    }


def test_rows_are_z_lines_with_x_groups_of_ten():
    text = format_heightmap_rows(payload(23, 3))
    lines = text.splitlines()
    assert "x -3..19 (23 columns, west to east), z 98..100 (3 rows, north to south)" in lines[0]
    assert "groups start at x = -3, 7, 17" in lines[2]
    rows = lines[3:]
    assert [row.split(":")[0] for row in rows] == ["z= 98", "z= 99", "z=100"]
    # Row dz=1 holds heights[dx][1] for dx = 0..22, west to east, in groups of 10, 10, 3.
    groups = [group.split() for group in rows[1].split(":", 1)[1].split("|")]
    assert [len(g) for g in groups] == [10, 10, 3]
    assert [int(v) for g in groups for v in g] == [160 + dx for dx in range(23)]


def test_a_large_area_stays_compact():
    # 100x100 points used to be 10,000+ lines of indented JSON.
    data = payload(100, 100)
    data["heights"] = [[64 + (dx * dz) % 12 for dz in range(100)] for dx in range(100)]
    text = format_heightmap_rows(data)
    assert len(text.splitlines()) == 103
    assert len(text) < len(json.dumps(data, indent=2)) / 3


@pytest.mark.asyncio
async def test_handler_returns_rows():
    client = AsyncMock(spec=MinecraftAPIClient)
    client.get_heightmap.return_value = payload(2, 2, 0, 0)
    result = await handle_get_heightmap(client, 0, 0, 1, 1)
    assert result.content[0].text.splitlines()[3:] == ["z=0: 60 61", "z=1: 160 161"]
