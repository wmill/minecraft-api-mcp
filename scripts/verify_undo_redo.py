"""Live regression on the disposable server, using the starlark-service uv environment.

Run with --snapshot-dir ../build/redo-smoke/build-snapshots. Restart that server
and rerun with --resume to verify that both directions survive a process restart.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import json
from pathlib import Path

import httpx
import nbtlib
from nbtlib import Compound, File, Int, List, String


def structure(material: str, item: str) -> bytes:
    root = Compound({
        "DataVersion": Int(4438), "size": List[Int]([2, 2, 2]),
        "palette": List[Compound]([
            Compound({"Name": String(material)}), Compound({"Name": String("minecraft:chest")}),
            Compound({"Name": String("minecraft:air")}),
        ]),
        "blocks": List[Compound]([
            Compound({"pos": List[Int]([x, y, z]), "state": Int(1 if (x, y, z) == (0, 1, 0) else 0 if y == 0 else 2),
                      **({"nbt": Compound({"id": String("minecraft:chest"), "Items": List[Compound]([
                          Compound({"Slot": nbtlib.Byte(0), "id": String(item), "count": Int(3)})])})}
                         if (x, y, z) == (0, 1, 0) else {})})
            for x in range(2) for y in range(2) for z in range(2)
        ]), "entities": List[Compound]([]),
    })
    stream = BytesIO()
    File(root).write(stream)
    return stream.getvalue()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--snapshot-dir", type=Path, required=True)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    # This harness deliberately targets only the separately configured disposable world.
    properties = (args.snapshot_dir.parent / "server.properties").read_text()
    assert "motd=Disposable undo redo verification" in properties
    client = httpx.Client(base_url="http://127.0.0.1:7071", timeout=40)
    report_path = args.snapshot_dir.parent / "verification.json"
    chunk = dict(start_x=9, start_y=80, start_z=10, size_x=2, size_y=2, size_z=2)

    def post(path, *, expected=200, **kwargs):
        response = client.post(path, **kwargs)
        assert response.status_code == expected, (path, response.status_code, response.text)
        return response.json()

    def blocks():
        return post("/api/world/blocks/chunk", json=chunk)["blocks"]

    def place(material, item):
        return post("/api/world/structure/place", files={"nbt_file": ("regression.nbt", structure(material, item))},
                    data={"x": "10", "y": "80", "z": "10", "rotation": "CLOCKWISE_90", "include_entities": "false"})

    def restore(build_id, redo=False, **kwargs):
        return post(f"/api/builds/{build_id}/{'redo' if redo else 'undo'}", **kwargs)

    def verify_block_edits():
        line = dict(start_x=20, start_y=90, start_z=20, size_x=5, size_y=1, size_z=1)

        def cells():
            return [x[0][0]["block_name"].removeprefix("minecraft:")
                    for x in post("/api/world/blocks/chunk", json=line)["blocks"]]

        def put(*names):
            return post("/api/world/blocks/set", json={"start_x": 20, "start_y": 90, "start_z": 20, "blocks": [
                [[name and {"block_name": f"minecraft:{name}"}]] for name in names]})

        put("dirt", "dirt", "dirt", "dirt", "dirt")
        ends = put("gold_block", None, None, None, "gold_block")
        assert ends["undo_available"] and ends["blocks_set"] == 2
        middle = put(None, None, "iron_block")
        # Undo and redo write only the edit's own cells: the later iron block between them stays.
        restore(ends["build_id"])
        assert cells() == ["dirt", "dirt", "iron_block", "dirt", "dirt"]
        restore(ends["build_id"], True)
        assert cells() == ["gold_block", "dirt", "iron_block", "dirt", "gold_block"]
        over = put("stone")
        conflict = restore(ends["build_id"], expected=409)
        assert [b["build_id"] for b in conflict["builds"]] == [over["build_id"]], conflict
        for edit in (over, middle, ends):
            restore(edit["build_id"])
        assert cells() == ["dirt"] * 5
        unchanged = put("dirt")
        assert unchanged["undo_unavailable_reason"] == "nothing_changed" and "build_id" not in unchanged
        post("/api/world/blocks/set", expected=400,
             json={"start_x": 0, "start_y": 90, "start_z": 0, "blocks": [[[None] * 16] * 16] * 17})

    def verify_prefabs():
        """Undo each prefab in turn over a prepared floor and wall, then check nothing but it was touched."""
        area = dict(start_x=18, start_y=90, start_z=2, size_x=10, size_y=9, size_z=10)

        def region():
            chunk = post("/api/world/blocks/chunk", json=area)
            return chunk["blocks"], chunk["signs"]

        def cube(x, y, z, sx, sy, sz, name):
            return post("/api/world/blocks/set", json={"start_x": x, "start_y": y, "start_z": z, "blocks": [
                [[{"block_name": f"minecraft:{name}"}] * sz] * sy] * sx})

        cube(18, 90, 2, 10, 9, 10, "air")
        cube(18, 90, 2, 10, 1, 10, "stone")
        cube(18, 91, 2, 10, 5, 1, "stone")
        cube(22, 93, 7, 1, 1, 1, "glowstone")  # in the stairs' clearance
        at = dict(x=20, y=91, z=3)
        start = dict(start_x=20, start_y=91, start_z=3)
        prefabs = {
            "door": dict(start_x=19, start_y=91, start_z=6, width=2, facing="north", block_type="minecraft:oak_door", double_doors=True),
            "stairs": dict(start_x=20, start_y=91, start_z=7, end_x=23, end_y=94, end_z=8, block_type="minecraft:stone_bricks",
                           stair_type="minecraft:oak_stairs", staircase_direction="east", fill_support=True),
            "window-pane": dict(**start, end_x=24, end_z=3, height=3, block_type="minecraft:glass_pane"),
            "torch": dict(**at, block_type="minecraft:wall_torch"),
            "ladder": dict(**at, height=4, block_type="minecraft:ladder", facing="south"),
            "sign": dict(**at, block_type="minecraft:oak_wall_sign", front_lines=["first"]),
        }
        for name, body in prefabs.items():
            before = region()
            placed = post(f"/api/world/prefabs/{name}", json=body)
            assert placed["undo_available"], (name, placed)
            after = region()
            assert after != before, name
            restore(placed["build_id"])
            assert region() == before, name
            restore(placed["build_id"], True)
            assert region() == after, name
            if name != "sign":
                restore(placed["build_id"])
        # New text on the same sign changes no block state, but must still be undoable.
        before = region()
        rewritten = post("/api/world/prefabs/sign", json={**prefabs["sign"], "front_lines": ["second"]})
        assert region()[1][0]["front_lines"][0] == "second"
        restore(rewritten["build_id"])
        assert region() == before and before[1][0]["front_lines"][0] == "first"
        again = post("/api/world/prefabs/sign", json=prefabs["sign"])
        assert again["undo_unavailable_reason"] == "nothing_changed", again
        post("/api/world/prefabs/door", expected=400, json={**prefabs["door"], "block_type": "minecraft:stone"})

    def verify_exact_restore():
        """Undo brings back each saved state as it was, while blocks just outside still react to the change."""
        area = dict(start_x=2, start_y=100, start_z=20, size_x=9, size_y=5, size_z=5)

        def cells():
            return {(x, y, z): block for x, plane in enumerate(post("/api/world/blocks/chunk", json=area)["blocks"])
                    for y, row in enumerate(plane) for z, block in enumerate(row)
                    if block["block_name"] != "minecraft:air"}

        def put(x, y, z, name, **states):
            return post("/api/world/blocks/set", json={"start_x": 2 + x, "start_y": 100 + y, "start_z": 20 + z, "blocks": [
                [[{"block_name": f"minecraft:{name}", "block_states": states}]]]})["build_id"]

        failures = []

        def check(label, setup, change, seen=lambda after: True):
            post("/api/world/blocks/set", json={"start_x": 2, "start_y": 100, "start_z": 20, "blocks": [
                [[{"block_name": "minecraft:air"}] * 5] * 5] * 9})
            setup()
            before = cells()
            build_id = change()
            after = cells()
            assert after != before and seen(after), (label, after)
            restore(build_id)
            if cells() != before:
                failures.append((label, "undo", before, cells()))
            restore(build_id, True)
            if cells() != after:
                failures.append((label, "redo", after, cells()))

        check("floating sign", lambda: put(2, 2, 2, "oak_sign"), lambda: put(2, 2, 2, "stone"))
        check("floating wall torch", lambda: put(2, 2, 2, "wall_torch", facing="east"), lambda: put(2, 2, 2, "stone"))
        check("fence with a kept shape", lambda: put(2, 2, 2, "oak_fence", north="true"), lambda: put(2, 2, 2, "stone"))
        check("dry fence under water", lambda: (put(2, 1, 2, "glass"), put(1, 2, 2, "glass"), put(3, 2, 2, "glass"),
                                                put(2, 2, 1, "glass"), put(2, 2, 3, "glass"),
                                                put(2, 2, 2, "oak_fence", north="true")), lambda: put(2, 2, 2, "water"))
        # The neighbour lies outside the edit, so only a shape update from the restored cell can reset it.
        check("neighbouring fence", lambda: put(2, 2, 2, "oak_fence"), lambda: put(3, 2, 2, "stone"),
              lambda after: after[2, 2, 2]["block_states"]["east"] == "true")
        # A torch that needs the edited block still drops when undo takes the block away.
        wall = put(5, 2, 2, "stone")
        put(6, 2, 2, "wall_torch", facing="east")
        restore(wall)
        if (6, 2, 2) in cells():
            failures.append(("torch on an undone wall", cells()))
        assert not failures, failures

    if args.resume:
        report = json.loads(report_path.read_text())
        restore(report["build_id"], True, json={"force": True})
        assert blocks() == report["redo_blocks"]
        restore(report["build_id"], json={"force": True})
        report["restart_verified"] = True
        report_path.write_text(json.dumps(report, indent=2))
        print("Restart: redo and subsequent undo passed")
        return

    verify_block_edits()
    verify_prefabs()
    verify_exact_restore()
    place("minecraft:dirt", "minecraft:apple")
    baseline = blocks()
    placement = place("minecraft:stone", "minecraft:diamond")
    assert placement["undo_available"]
    build_id = placement["build_id"]
    post("/api/world/blocks/set", json={"start_x": 9, "start_y": 80, "start_z": 11,
                                      "blocks": [[[{"block_name": "minecraft:gold_block"}]]]})
    edited = blocks()
    force = {"force": True}
    # The gold block is a later recorded edit, so undoing the structure under it needs force.
    assert restore(build_id, expected=409)["builds"][0]["erased_blocks"] == 1
    assert restore(build_id, json=force)["redo_available"]
    assert blocks() == baseline
    redo_file = args.snapshot_dir / f"{build_id}.redo.nbt"
    saved = nbtlib.load(redo_file)
    assert any(str(entry.get("nbt", {}).get("Items", "")).find("minecraft:diamond") >= 0 for entry in saved["blocks"])
    restore(build_id, expected=409)
    assert restore(build_id, True)["undo_available"]
    assert blocks() == edited
    restore(build_id, True, expected=409)
    restore(build_id, json=force)
    assert blocks() == baseline
    # The second undo captured the actual redone world, including chest contents.
    assert nbtlib.load(redo_file) == saved

    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(lambda _: client.post(f"/api/builds/{build_id}/redo"), range(2)))
    assert sorted(response.status_code for response in responses) == [200, 409]
    restore(build_id, json=force)

    bounds = dict(min_x=9, min_y=80, min_z=10, max_x=10, max_y=81, max_z=11)
    lock = post("/api/area-locks", json={"bounds": bounds, "label": "undo-redo-regression"})["lock_id"]
    try:
        restore(build_id, True, expected=409, json={"force": True})
        restore(build_id, True, headers={"X-Area-Lock-Id": lock})
        restore(build_id, headers={"X-Area-Lock-Id": lock}, json=force)
    finally:
        client.delete(f"/api/area-locks/{lock}").raise_for_status()

    place("minecraft:bricks", "minecraft:emerald")
    overlapping = blocks()
    assert restore(build_id, True, expected=409)["code"] == "redo_conflict"
    restore(build_id, True, json={"force": True})
    assert blocks() == edited
    assert restore(build_id, expected=409)["code"] == "undo_conflict"
    restore(build_id, json={"force": True})
    assert blocks() == overlapping

    pending = args.snapshot_dir / f"{build_id}.pending"
    pending.write_text("test-only marker; no restore started\n")
    try:
        restore(build_id, expected=409)
        restore(build_id, True, expected=409)
        assert blocks() == overlapping
    finally:
        pending.unlink()
    report_path.write_text(json.dumps({"build_id": build_id, "redo_blocks": edited,
                                     "seed": 104729, "bounds": bounds, "restart_verified": False}, indent=2))
    print("Passed: rotated placement, edits, air, chest inventory, repeated undo/redo, duplicate/concurrent requests,")
    print("area locks, overlap conflicts/force, and pending-recovery blocking,")
    print("block edits (sparse undo/redo, conflicts, size cap), prefabs, exact restore")
    print(f"Build: {build_id}; restart the disposable server and run --resume")


if __name__ == "__main__":
    main()
