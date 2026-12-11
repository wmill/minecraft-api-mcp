"""anchor="corner": x/z name the north-west corner of the rotated footprint instead of the rotation pivot."""

import gzip
import struct
from copy import deepcopy
from unittest.mock import AsyncMock

import pytest

from minecraft_mcp.handlers import place_many, render, schematics, starlark, structures
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS
from minecraft_mcp.utils import ground
from minecraft_mcp.utils.nbt_size import NbtSizeError, structure_size

ROTATIONS = ("NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90")


def _name(name: str) -> bytes:
    raw = name.encode()
    return struct.pack(">H", len(raw)) + raw


def structure_nbt(size=(7, 5, 4), compress=True) -> bytes:
    """A minimal structure file: tags before and after `size` exercise the skipping reader."""
    body = b"\x0a" + _name("")
    body += b"\x03" + _name("DataVersion") + struct.pack(">i", 4438)
    body += b"\x09" + _name("palette") + b"\x0a" + struct.pack(">i", 1)
    body += b"\x08" + _name("Name") + _name("minecraft:stone") + b"\x00"
    body += b"\x0b" + _name("ints") + struct.pack(">i", 2) + struct.pack(">ii", 1, 2)
    body += b"\x09" + _name("size") + b"\x03" + struct.pack(">i", 3) + struct.pack(">iii", *size)
    body += b"\x09" + _name("blocks") + b"\x0a" + struct.pack(">i", 0)
    body += b"\x00"
    return gzip.compress(body) if compress else body


NBT = structure_nbt()  # 7 wide (x), 4 long (z)


def text(result) -> str:
    return "\n".join(item.text for item in result.content if item.type == "text")


def test_structure_size_reads_gzipped_and_raw():
    assert structure_size(NBT) == (7, 5, 4)
    assert structure_size(structure_nbt((2, 3, 9), compress=False)) == (2, 3, 9)
    with pytest.raises(NbtSizeError):
        structure_size(gzip.compress(b"\x0a" + _name("") + b"\x00"))
    with pytest.raises(NbtSizeError):
        structure_size(gzip.compress(gzip.decompress(NBT)[:20]))


@pytest.mark.parametrize("rotation", ROTATIONS)
def test_corner_origin_puts_the_footprint_at_the_corner(rotation):
    ox, oz = ground.origin_for_corner(100, -50, 7, 4, rotation)
    min_x, min_z, max_x, max_z = ground.footprint(ox, oz, 7, 4, rotation)
    assert (min_x, min_z) == (100, -50)
    turned = rotation in ("CLOCKWISE_90", "COUNTERCLOCKWISE_90")
    assert (max_x - min_x + 1, max_z - min_z + 1) == ((4, 7) if turned else (7, 4))


def test_anchored_origin():
    assert ground.anchored_origin(10, 20, "CLOCKWISE_180", "origin", b"not nbt") == (10, 20, None)
    x, z, info = ground.anchored_origin(10, 20, "CLOCKWISE_90", "corner", NBT)
    # CW90 at origin (x0, z0) covers x0-3..x0, z0..z0+6.
    assert (x, z) == (13, 20)
    assert info["footprint"] == {"min_x": 10, "min_z": 20, "max_x": 13, "max_z": 26}
    assert "origin x=13, z=20" in ground.anchor_text(info)
    with pytest.raises(ValueError):
        ground.anchored_origin(0, 0, "NONE", "middle", NBT)


def test_schemas_offer_anchor():
    tools = {t.name: t.inputSchema for t in TOOL_SCHEMAS}
    assert tools["place_starlark_structure"]["properties"]["anchor"]["enum"] == ["origin", "corner"]
    assert "anchor" in tools["build_starlark_structure"]["properties"]["placement"]["properties"]
    assert "anchor" in tools["place_schematic"]["properties"]
    assert "anchor" in tools["place_many"]["properties"]["placements"]["items"]["properties"]
    assert "anchor" in tools["render_region"]["properties"]["proposed"]["properties"]


ARTIFACT = {"ok": True, "artifact_id": "slk_0123456789abcdef", "size": [7, 5, 4], "y_offset": -1,
            "block_count": 10, "ground_level": 1}


@pytest.fixture
def service(monkeypatch):
    client = AsyncMock()
    client.get_artifact.return_value = deepcopy(ARTIFACT)
    client.get_artifact_nbt.return_value = NBT
    client.get_artifact_source.return_value = "def build(): pass"
    client.build.return_value = deepcopy(ARTIFACT)
    monkeypatch.setattr(starlark, "_starlark_client", lambda: client)
    monkeypatch.setattr(structures, "_starlark_client", lambda: client)
    monkeypatch.setattr(place_many, "_starlark_client", lambda: client)
    return client


@pytest.mark.asyncio
async def test_place_starlark_corner_sends_and_records_the_origin(service):
    api = AsyncMock()
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1", "undo_available": True}
    result = await starlark.handle_place_starlark_structure(
        api, ARTIFACT["artifact_id"], 100, 70, 200, rotation="CLOCKWISE_180", anchor="corner")
    assert not result.isError, text(result)
    call = api.place_nbt_structure_bytes.await_args
    # CW180 covers x0-6..x0, z0-3..z0, so the origin is the south-east corner.
    assert call.args[2:5] == (106, 69, 203)
    assert call.kwargs["provenance"]["target"] == {"x": 106, "y": 70, "z": 203}
    placement = result.structuredContent["placement"]
    assert placement["requested_position"] == {"x": 100, "y": 70, "z": 200}
    assert placement["anchor"]["footprint"] == {"min_x": 100, "min_z": 200, "max_x": 106, "max_z": 203}
    assert "Corner anchor" in text(result)


@pytest.mark.asyncio
async def test_default_anchor_is_unchanged(service):
    api = AsyncMock()
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1"}
    await starlark.handle_place_starlark_structure(api, ARTIFACT["artifact_id"], 100, 70, 200,
                                                   rotation="CLOCKWISE_180")
    assert api.place_nbt_structure_bytes.await_args.args[2:5] == (100, 69, 200)


@pytest.mark.asyncio
async def test_build_with_ground_and_corner_surveys_the_corner_footprint(service):
    api = AsyncMock()
    surveyed = []

    async def survey_site(x1, z1, x2, z2, world=None, lock_id=None, include_grid=False):
        surveyed.append((x1, z1, x2, z2))
        return {"success": True, "ground_grid": [[64] * (z2 - z1 + 1) for _ in range(x2 - x1 + 1)]}

    api.survey_site = survey_site
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1"}
    result = await starlark.handle_build_starlark_structure(
        api, "def build(ground=None): pass", root_size=[7, 5, 4],
        placement={"x": 100, "y": 64, "z": 200, "rotation": "COUNTERCLOCKWISE_90", "anchor": "corner"}, ground={})
    assert not result.isError, text(result)
    assert surveyed == [(100, 200, 103, 206)]
    # CCW90 covers x0..x0+3, z0-6..z0.
    assert api.place_nbt_structure_bytes.await_args.args[2:5] == (100, 63, 206)
    assert result.structuredContent["ground"]["origin"] == {"x": 100, "z": 206}

    refused = await starlark.handle_build_starlark_structure(
        api, "def build(ground=None): pass", root_size=[7, 5, 4],
        placement={"x": 100, "y": 64, "z": 200, "anchor": "corner"}, ground={"x": 100})
    assert refused.isError and "ground.x/z" in text(refused)


@pytest.mark.asyncio
async def test_place_schematic_corner(monkeypatch):
    catalog = AsyncMock()
    catalog.get_schematic.return_value = {"title": "Hut"}
    catalog.get_schematic_nbt.return_value = NBT
    monkeypatch.setattr(schematics, "_schematic_client", lambda: catalog)
    api = AsyncMock()
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b2"}
    result = await schematics.handle_place_schematic(api, "42", 0, 70, 0, rotation="CLOCKWISE_90", anchor="corner")
    assert not result.isError, text(result)
    call = api.place_nbt_structure_bytes.await_args
    assert (call.args[2], call.args[4]) == (3, 0)
    assert call.kwargs["provenance"]["target"]["x"] == 3
    assert result.structuredContent["anchor"]["corner"] == {"x": 0, "z": 0}

    bad = await schematics.handle_place_schematic(api, "42", 0, 70, 0, anchor="centre")
    assert bad.isError and "anchor" in text(bad)


@pytest.mark.asyncio
async def test_place_many_and_render_proposed_resolve_corners(service):
    api = AsyncMock()

    async def place(nbt, filename, x, y, z, world, rotation, include_entities, replace, dry_run, **kwargs):
        if dry_run:
            return {"success": True, "dry_run": True, "bounds": {"min_x": x - 3, "min_y": y, "min_z": z,
                                                                 "max_x": x, "max_y": y + 4, "max_z": z + 6}}
        return {"success": True, "build_id": "b1"}

    api.place_nbt_structure_bytes.side_effect = place
    result = await place_many.handle_place_many(api, placements=[
        {"artifact_id": ARTIFACT["artifact_id"], "x": 10, "y": 70, "z": 20, "rotation": "CLOCKWISE_90",
         "anchor": "corner"}])
    assert not result.isError, text(result)
    assert api.place_nbt_structure_bytes.await_args.args[2:5] == (13, 69, 20)
    assert result.structuredContent["items"][0]["anchor"]["corner"] == {"x": 10, "z": 20}
    assert "north-west corner (10, 20)" in text(result)

    plan = await structures.load_structure({"artifact_id": ARTIFACT["artifact_id"], "x": 10, "y": 70, "z": 20,
                                            "rotation": "CLOCKWISE_90", "anchor": "corner"}, "proposed")
    assert (plan["x"], plan["z"]) == (13, 20)
    words = render._proposed_text(plan, {}, "minecraft:overworld", "extent", "rgn_1")
    assert "x=10, y=70, z=20, rotation CLOCKWISE_90, anchor corner" in words and "origin x=13, z=20" in words
    with pytest.raises(structures.StructureSourceError):
        await structures.load_structure({"artifact_id": "slk_1", "x": 0, "y": 0, "z": 0, "anchor": "x"}, "p")
