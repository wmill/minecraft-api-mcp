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
