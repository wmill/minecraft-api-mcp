"""Terrain heights for a Starlark build's footprint, in the build's local coordinates.

`build_starlark_structure(ground=...)` surveys the world columns a build will cover and passes
them to the entry function as a prop: `ground[x][z]` (local x/z, before placement rotation) is
the terrain walking-plane Y (first air above the ground, below vegetation) minus a reference Y,
normally the placement's `y`. With the root at `ground_level = G`, column (x, z)'s walking
surface is local y `G + ground[x][z]` and its top ground block is one below. Unresolved columns
(non-full top surface, nothing within the survey's scan depth) are None.
"""

from __future__ import annotations

from typing import Iterable

ROTATIONS = ("NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90")


def local_to_world(x0: int, z0: int, lx: int, lz: int, rotation: str) -> tuple[int, int]:
    """World column of local (lx, lz) for a structure placed at (x0, z0), rotated about that origin.

    Same pivot as the mod's NBT placement (StructurePlacementData with pivot 0,0,0) and its
    PlacementBounds.structure.
    """
    if rotation == "NONE":
        return x0 + lx, z0 + lz
    if rotation == "CLOCKWISE_90":
        return x0 - lz, z0 + lx
    if rotation == "CLOCKWISE_180":
        return x0 - lx, z0 - lz
    if rotation == "COUNTERCLOCKWISE_90":
        return x0 + lz, z0 - lx
    raise ValueError(f"Unknown rotation: {rotation}")


def footprint(x0: int, z0: int, width: int, length: int, rotation: str) -> tuple[int, int, int, int]:
    """Inclusive world (min_x, min_z, max_x, max_z) covered by a width x length local footprint."""
    corners = [local_to_world(x0, z0, lx, lz, rotation) for lx in (0, width - 1) for lz in (0, length - 1)]
    xs, zs = [c[0] for c in corners], [c[1] for c in corners]
    return min(xs), min(zs), max(xs), max(zs)


ANCHORS = ("origin", "corner")


def origin_for_corner(corner_x: int, corner_z: int, width: int, length: int, rotation: str) -> tuple[int, int]:
    """Placement origin (the rotation pivot) that puts a width x length footprint's north-west (min x, min z)
    corner at (corner_x, corner_z) after rotation. Inverse of footprint()'s min corner."""
    min_x, min_z, _, _ = footprint(0, 0, width, length, rotation)
    return corner_x - min_x, corner_z - min_z


def local_grid(world_grid: list[list[int | None]], min_x: int, min_z: int, x0: int, z0: int,
               width: int, length: int, rotation: str, reference_y: int) -> list[list[int | None]]:
    """Re-index a survey grid ([x - min_x][z - min_z] world walking Y) as [lx][lz] relative heights."""
    grid = []
    for lx in range(width):
        column = []
        for lz in range(length):
            wx, wz = local_to_world(x0, z0, lx, lz, rotation)
            value = world_grid[wx - min_x][wz - min_z]
            column.append(None if value is None else value - reference_y)
        grid.append(column)
    return grid


def resolved(grid: Iterable[Iterable[int | None]]) -> list[int]:
    return [v for column in grid for v in column if v is not None]


def median(values: list[int]) -> int:
    """Lower median, like the survey's."""
    ordered = sorted(values)
    return ordered[(len(ordered) - 1) // 2]


def anchored_origin(x: int, z: int, rotation: str, anchor: str | None, nbt: bytes) -> tuple[int, int, dict | None]:
    """Resolve a placement's x/z to the origin the mod places at.

    anchor "origin" (default): x/z already are the origin (the rotation pivot); returns (x, z, None).
    anchor "corner": x/z are the north-west (min x, min z) corner of the rotated footprint; the origin is
    worked out from the structure's size in `nbt`. Returns (origin_x, origin_z, info) where info records the
    corner, origin and footprint. Raises ValueError (incl. NbtSizeError) on a bad anchor or unreadable NBT.
    """
    from .nbt_size import structure_size

    anchor = (anchor or "origin").lower()
    if anchor not in ANCHORS:
        raise ValueError(f"anchor must be one of {', '.join(ANCHORS)}.")
    if anchor == "origin":
        return x, z, None
    width, _, length = structure_size(nbt)
    ox, oz = origin_for_corner(x, z, width, length, rotation)
    min_x, min_z, max_x, max_z = footprint(ox, oz, width, length, rotation)
    return ox, oz, {"anchor": "corner", "corner": {"x": x, "z": z}, "origin": {"x": ox, "z": oz},
                    "footprint": {"min_x": min_x, "min_z": min_z, "max_x": max_x, "max_z": max_z}}


def anchor_text(info: dict | None) -> str:
    """One sentence saying where a corner anchor put the origin; empty for the default anchor."""
    if not info:
        return ""
    c, o, f = info["corner"], info["origin"], info["footprint"]
    return (f"Corner anchor: footprint x {f['min_x']}..{f['max_x']}, z {f['min_z']}..{f['max_z']} "
            f"(north-west corner {c['x']}, {c['z']}); origin x={o['x']}, z={o['z']}.")
