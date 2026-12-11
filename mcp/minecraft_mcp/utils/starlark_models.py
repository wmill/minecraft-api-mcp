"""Shared Starlark input/output contracts for handlers and tool schemas."""

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


BUILD_NAME_DESCRIPTION = ("Name for the recorded build, shown in dry runs, surveys and build queries (e.g. 'Bakery'). Defaults to the library script, root component or schematic title; a revision keeps a chosen name.")


class Placement(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    x: int
    y: int = Field(description="Desired world walking plane; ground offset is applied automatically.")
    z: int
    world: str = "minecraft:overworld"
    rotation: Literal["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"] = "NONE"
    anchor: Literal["origin", "corner"] = Field(default="origin", description=(
        "What x/z name. 'origin' (default): the structure's local (0, 0), which is also the rotation pivot, so "
        "a rotated build extends west and/or north of x/z. 'corner': the north-west (min x, min z) corner of the "
        "footprint after rotation, as find_plot and survey_site report areas; the origin is worked out from the "
        "structure's size."))
    include_entities: bool = True
    apply_y_offset: bool = True
    dry_run: bool = Field(default=False, description="Report what placement would overwrite without changing the world.")
    name: str | None = Field(default=None, max_length=255, description=BUILD_NAME_DESCRIPTION)


class GroundSpec(BaseModel):
    """Survey the build's footprint and pass the terrain heights to the entry function as a prop."""
    model_config = ConfigDict(extra="forbid", strict=True)

    prop: str = Field(default="ground", pattern=r"^[A-Za-z_][A-Za-z0-9_]*$",
                      description="Entry-function parameter that receives the grid (default 'ground').")
    x: int | None = Field(default=None, description="World X of local x=0. Defaults to placement.x.")
    z: int | None = Field(default=None, description="World Z of local z=0. Defaults to placement.z.")
    y: int | None = Field(default=None, description=(
        "Reference walking-plane Y the heights are relative to. Defaults to placement.y, else the "
        "footprint's median ground; place at this y so the heights line up."))
    width: int | None = Field(default=None, ge=1, description=(
        "Local X extent to survey. Defaults to root_size, then props width/length, then the size the "
        "script builds without the grid."))
    length: int | None = Field(default=None, ge=1, description="Local Z extent to survey (see width).")
    world: str | None = Field(default=None, description="World to survey. Defaults to placement.world, else the overworld.")
    rotation: Literal["NONE", "CLOCKWISE_90", "CLOCKWISE_180", "COUNTERCLOCKWISE_90"] | None = Field(
        default=None, description="Rotation the artifact will be placed with. Defaults to placement.rotation, else NONE.")


class DiagnosticGroup(BaseModel):
    code: str
    message: str
    component_path: str | None = None
    file: str | None = None
    line: int | None = None
    region: dict[str, Any] | None = None
    details: dict[str, Any] = Field(default_factory=dict)
    count: int
    coordinate_samples: list[list[int]] = Field(default_factory=list)
    hint: str | None = None


class PlacementResult(BaseModel):
    status: Literal["placed", "failed", "unknown", "dry_run"]
    requested_position: dict[str, int]
    position: dict[str, int]
    world: str
    rotation: str
    # anchor="corner": the requested corner, the resolved origin and the footprint.
    anchor: dict[str, Any] | None = None
    build_id: str | None = None
    build_name: str | None = None
    undo_available: bool | None = None
    undo_unavailable_reason: str | None = None
    # Staged builds: stages sent and stages placed (equal on success).
    stages: int | None = None
    stages_placed: int | None = None
    overwrite: dict[str, Any] | None = None
    lock_check: dict[str, Any] | None = None
    reservations: dict[str, Any] | None = None
    own_reservation: dict[str, Any] | None = None
    builds: dict[str, Any] | None = None
    # revise_build: the build this placement replaced in place, and its new status.
    revision: dict[str, Any] | None = None
    warning: str | None = None


class StarlarkResult(BaseModel):
    ok: bool
    artifact_id: str | None = None
    compilation_ok: bool | None = None
    size: list[int] | None = None
    block_count: int | None = None
    entity_count: int | None = None
    ground_level: int | None = None
    y_offset: int | None = None
    cached: bool | None = None
    build_ms: int | None = None
    nbt_bytes: int | None = None
    palette: list[dict[str, Any]] | None = None
    # Staged builds only (`stage=` in the script): install stages in order, ticks between them.
    stages: list[dict[str, Any]] | None = None
    stage_delay_ticks: int | None = None
    placement: PlacementResult | None = None
    # build_starlark_structure(ground=...): where the terrain grid came from, never the grid itself.
    ground: dict[str, Any] | None = None
    # build_starlark_structure(library=...) / revise_build(library=...): the saved script built, as name@N.
    library: str | None = None
    # Blocks Minecraft would drop on placement: count, by_block and the first issues (local coordinates).
    support: dict[str, Any] | None = None
    error_kind: str | None = None
    lock_error: dict[str, Any] | None = None
    message: str | None = None
    hint: str | None = None
    diagnostics: list[DiagnosticGroup] | None = None
    diagnostic_count: int | None = None
    omitted_group_count: int | None = None
