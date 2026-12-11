"""Load a Starlark artifact or catalog schematic for placement: validate the spec, fetch its NBT and metadata,
and work out the Y it is actually placed at (the artifact's y_offset or the schematic's ground offset).

Shared by render_region(proposed=...) and place_many so both place a structure exactly as
place_starlark_structure / place_schematic would.
"""

from __future__ import annotations

from typing import Any

import httpx

from ..utils import ground
from .schematics import _ground_level, _schematic_client
from .starlark import _detail, _starlark_client

AXES = ("x", "y", "z")
ROTATIONS = ("NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90")


class StructureSourceError(Exception):
    def __init__(self, code: str, message: str, hint: str | None = None):
        super().__init__(message)
        self.code, self.message, self.hint = code, message, hint


async def load_structure(spec: dict[str, Any], label: str) -> dict[str, Any]:
    """Validate `spec` (artifact_id | schematic_id, x, y, z, rotation, anchor, apply_offset) and fetch its NBT.

    Returns a plan with kind, id, nbt, filename, metadata, x/y/z (y as requested; x/z the placement origin,
    resolved from a corner anchor), place_y, offset, rotation, apply_offset, anchor (None, or the corner
    info from ground.anchored_origin) and place_tool. `label` names the spec in error messages (e.g. "proposed", "placements[2]").
    Raises StructureSourceError."""
    if not isinstance(spec, dict):
        raise StructureSourceError("invalid_request", f"{label} must be an object.")
    artifact_id, schematic_id = spec.get("artifact_id"), spec.get("schematic_id")
    if bool(artifact_id) == bool(schematic_id):
        raise StructureSourceError("invalid_request", f"{label} needs exactly one of artifact_id or schematic_id.")
    position = {}
    for key in AXES:
        value = spec.get(key)
        if not isinstance(value, int) or isinstance(value, bool):
            raise StructureSourceError("invalid_request",
                                       f"{label}.{key} is required (an integer, the placement position).")
        position[key] = value
    rotation = str(spec.get("rotation") or "NONE").upper()
    if rotation not in ROTATIONS:
        raise StructureSourceError("invalid_request", f"{label}.rotation must be one of {', '.join(ROTATIONS)}.")
    apply_offset = spec.get("apply_offset", True) is not False
    anchor = str(spec.get("anchor") or "origin").lower()
    if anchor not in ground.ANCHORS:
        raise StructureSourceError("invalid_request", f"{label}.anchor must be one of {', '.join(ground.ANCHORS)}.")
    plan: dict[str, Any] = {**position, "rotation": rotation, "apply_offset": apply_offset}
    if artifact_id:
        artifact_id = str(artifact_id)
        client = _starlark_client()
        try:
            metadata = await client.get_artifact(artifact_id)
            plan["nbt"] = await client.get_artifact_nbt(artifact_id)
        except httpx.HTTPStatusError as exc:
            if exc.response.status_code == 404:
                raise StructureSourceError(
                    "artifact_not_found", f"No artifact {artifact_id}.",
                    "Artifacts are cached and can be evicted; rebuild it with build_starlark_structure.") from exc
            raise StructureSourceError("starlark_service_error", _detail(exc)) from exc
        except httpx.HTTPError as exc:
            raise StructureSourceError("starlark_service_unavailable", f"The starlark service is unreachable: {exc}",
                                       "Start the starlark compose profile or check STARLARK_SERVICE_URL.") from exc
        offset = int(metadata.get("y_offset") or 0) if apply_offset else 0
        plan.update(kind="artifact", id=artifact_id, filename=f"{artifact_id}.nbt", offset=offset,
                    metadata={**metadata, "artifact_id": artifact_id}, place_tool="place_starlark_structure")
    else:
        schematic_id = str(schematic_id)
        client = _schematic_client()
        try:
            metadata = await client.get_schematic(schematic_id)
            plan["nbt"] = await client.get_schematic_nbt(schematic_id)
        except httpx.HTTPStatusError as exc:
            if exc.response.status_code == 404:
                raise StructureSourceError("schematic_not_found",
                                           f"Schematic {schematic_id} is not available as converted NBT.") from exc
            raise StructureSourceError("schematic_service_error",
                                       f"Schematic service error {exc.response.status_code}") from exc
        except httpx.HTTPError as exc:
            raise StructureSourceError("schematic_service_unavailable",
                                       f"The schematic service is unreachable: {exc}",
                                       "Start the schematics compose profile or check SCHEMATIC_SERVICE_URL.") from exc
        offset = -_ground_level(metadata) if apply_offset else 0
        plan.update(kind="schematic", id=schematic_id, filename=f"{schematic_id}.nbt", offset=offset,
                    metadata=metadata, place_tool="place_schematic")
    plan["place_y"] = plan["y"] + plan["offset"]
    try:
        plan["x"], plan["z"], plan["anchor"] = ground.anchored_origin(
            plan["x"], plan["z"], rotation, anchor, plan["nbt"])
    except ValueError as exc:
        raise StructureSourceError("invalid_structure", f"{label}: can't read the structure size for "
                                                        f"anchor='corner': {exc}") from exc
    return plan
