from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from starlark_service import cache, support
from starlark_service.app import create_app
from starlark_service.support import Cell


def lint(cells: dict) -> list[dict]:
    return [issue.to_dict() for issue in support.lint(cells)]


def column(*blocks) -> dict:
    """Cells stacked from y=0 upwards at x=z=0; each entry is a name or (name, props)."""
    cells = {}
    for y, block in enumerate(blocks):
        name, props = (block, {}) if isinstance(block, str) else block
        cells[(0, y, 0)] = Cell(name, props)
    return cells


@pytest.mark.parametrize("support_block, ok", [
    ("stone", True),
    ("glass", True),
    (("oak_slab", {"type": "top"}), True),
    (("oak_slab", {"type": "bottom"}), False),
    ("oak_fence", True),
    ("cobblestone_wall", True),
    ("glass_pane", True),
    ("chest", False),
    ("oak_leaves", False),
    ("air", False),
    (("oak_stairs", {"half": "top", "facing": "north"}), True),
    (("oak_stairs", {"half": "bottom", "facing": "north"}), False),
    ("hopper", False),
    ("enchanting_table", False),
])
def test_standing_lantern_needs_a_centred_top(support_block, ok):
    issues = lint(column(support_block, ("lantern", {"hanging": "false"})))
    assert (issues == []) is ok
    if not ok:
        assert issues[0]["block"] == "lantern" and issues[0]["support_pos"] == [0, 0, 0]


@pytest.mark.parametrize("above, ok", [
    ("stone", True),
    (("chain", {"axis": "y"}), True),
    ("oak_fence", True),
    (("oak_slab", {"type": "bottom"}), True),
    (("oak_slab", {"type": "top"}), False),
    (("oak_fence_gate", {"open": "false"}), False),
    ("chest", True),
])
def test_hanging_lantern_needs_a_centred_underside(above, ok):
    assert (lint(column(("lantern", {"hanging": "true"}), above)) == []) is ok


def test_unwritten_or_outside_support_is_not_reported():
    # y=0 rests on the world; a gap inside the build keeps the world's block too.
    assert lint({(0, 0, 0): Cell("torch"), (0, 2, 0): Cell("lantern")}) == []


def test_unwritten_cells_above_ground_count_as_air():
    # Hanging lantern under an unwritten cell, and a ladder with nothing written behind it.
    cells = {(0, 1, 0): Cell("lantern", {"hanging": "true"}), (1, 1, 1): Cell("ladder", {"facing": "south"}),
             (2, 0, 0): Cell("torch")}
    found = {tuple(i["pos"]): i["found"] for i in lint_sized(cells, (3, 3, 2), 0)}
    assert found == {(0, 1, 0): support.UNWRITTEN, (1, 1, 1): support.UNWRITTEN}
    # Below ground level unwritten cells are buried in terrain; outside the build they are unknown.
    assert lint_sized({(0, 1, 0): Cell("torch")}, (1, 3, 1), 1) == []
    assert lint_sized({(0, 2, 0): Cell("lantern", {"hanging": "true"})}, (1, 3, 1), 0) == []


def lint_sized(cells, size, ground_level):
    return [issue.to_dict() for issue in support.lint(cells, size, ground_level)]


def test_wall_torch_and_ladder_need_a_full_face_behind():
    # facing=north hangs on the block to the south.
    torch = {(0, 0, 0): Cell("wall_torch", {"facing": "north"}), (0, 0, 1): Cell("stone")}
    assert lint(torch) == []
    torch[(0, 0, 1)] = Cell("glass_pane")
    assert lint(torch)[0]["needs"].startswith("a full block face behind it (to the south)")
    ladder = {(0, 0, 0): Cell("ladder", {"facing": "east"}), (-1, 0, 0): Cell("oak_fence")}
    assert lint(ladder)[0]["support_pos"] == [-1, 0, 0]


def test_buttons_follow_their_mount_face():
    floor = {(0, 1, 0): Cell("stone_button", {"face": "floor"}), (0, 0, 0): Cell("oak_slab", {"type": "bottom"})}
    assert lint(floor)[0]["found"] == "oak_slab"
    ceiling = {(0, 0, 0): Cell("lever", {"face": "ceiling"}), (0, 1, 0): Cell("stone")}
    assert lint(ceiling) == []


def test_doors_plants_signs_and_gravity():
    assert lint(column("stone", ("oak_door", {"half": "lower"}), ("oak_door", {"half": "upper"}))) == []
    assert lint(column("oak_slab", ("oak_door", {"half": "lower"}))) != []
    assert lint(column("andesite", "poppy"))[0]["needs"].startswith("dirt")
    assert lint(column("grass_block", "poppy")) == []
    assert lint(column("dirt", "wheat")) != []
    assert lint(column("oak_fence", "oak_sign")) == []  # fences are solid for signs
    assert lint(column("white_carpet", "oak_sign")) != []
    assert lint(column("air", "sand"))[0]["block"] == "sand"
    assert lint(column("torch", "sand")) == []  # torches are not replaceable: sand stays


def test_cascade_reports_blocks_whose_support_drops():
    issues = lint(column("air", ("oak_door", {"half": "lower"}), ("oak_door", {"half": "upper"})))
    assert [issue["pos"][1] for issue in issues] == [1, 2]
    assert issues[1]["cascade"] is True and "itself unsupported" in issues[1]["found"]


def test_report_counts_and_caps_issues():
    cells = {(x, 1, 0): Cell("torch") for x in range(30)} | {(x, 0, 0): Cell("air") for x in range(30)}
    report = support.report(support.lint(cells))
    assert report["count"] == 30 and report["by_block"] == {"torch": 30}
    assert len(report["issues"]) == support.MAX_ISSUES and report["version"] == support.VERSION


LANTERN_ON_CHEST = (
    "def build():\n"
    '    return component(name="Shelf", props={}, body=group([\n'
    '        place_block([0, 0, 0], block("minecraft:chest", {"facing": "north"})),\n'
    '        place_block([0, 1, 0], block("minecraft:lantern", {"hanging": "false"})),\n'
    "    ]))\n"
)


def test_build_reports_unsupported_blocks_with_their_component(config):
    client = TestClient(create_app(config))
    result = client.post("/build", json={"source": LANTERN_ON_CHEST, "root_size": [1, 2, 1]}).json()
    assert result["ok"] is True
    assert result["support"]["count"] == 1
    issue = result["support"]["issues"][0]
    assert issue["block"] == "lantern" and issue["found"] == "chest" and issue["component"] == "Shelf"
    assert client.post("/build", json={"source": LANTERN_ON_CHEST, "root_size": [1, 2, 1]}).json()["support"] == result["support"]


def test_cached_artifact_without_lint_is_relinted_from_nbt(config):
    client = TestClient(create_app(config))
    built = client.post("/build", json={"source": LANTERN_ON_CHEST, "root_size": [1, 2, 1]}).json()
    stale = {key: value for key, value in cache.load_metadata(config.cache_dir, built["artifact_id"]).items()
             if key != "support"}
    cache.store_metadata(config.cache_dir, built["artifact_id"], stale)
    again = client.post("/build", json={"source": LANTERN_ON_CHEST, "root_size": [1, 2, 1]}).json()
    assert again["cached"] is True and again["support"]["count"] == 1
    assert "component" not in again["support"]["issues"][0]  # the NBT has no provenance
    assert again["support"]["version"] == support.VERSION
    assert cache.load_metadata(config.cache_dir, built["artifact_id"])["support"]["count"] == 1


def test_build_reports_the_root_component_name(config):
    client = TestClient(create_app(config))
    assert client.post("/build", json={"source": LANTERN_ON_CHEST, "root_size": [1, 2, 1]}).json()["root_component"] == "Shelf"
    bare = "def build():\n    return group([place_block([0, 0, 0], block(\"minecraft:stone\"))])\n"
    assert "root_component" not in client.post("/build", json={"source": bare, "root_size": [1, 1, 1]}).json()
