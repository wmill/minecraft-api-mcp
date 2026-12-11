"""Handlers for the optional schematic catalog service."""

from __future__ import annotations

from ..client.operations import PendingOperation, pending_result

import base64
from typing import Optional

import httpx
from mcp.types import CallToolResult, ImageContent, TextContent

from ..client.minecraft_api import MinecraftAPIClient
from ..client.schematic_service import SchematicServiceClient
from ..config import SCHEMATIC_SERVICE_URL
from ..utils import ground
from ..utils.formatting import format_dry_run, format_error_response, format_success_response, undo_hint


def _schematic_client() -> SchematicServiceClient:
    return SchematicServiceClient(SCHEMATIC_SERVICE_URL)


def _ground_level(row: dict) -> int:
    placement = (row.get("image_metadata") or {}).get("placement") or {}
    return placement.get("ground_level") or 0


THUMBNAIL_PX = 192
MAX_THUMBNAILS = 5
ORIENTATION_NOTE = (
    "Views: top has north up/east right; north/south/east/west are elevations seen from that side; "
    "iso is seen from the south-east (south face left, east face right). At rotation NONE the "
    "south view faces +Z; CLOCKWISE_90 turns that side west, CLOCKWISE_180 north, "
    "COUNTERCLOCKWISE_90 east."
)


def _image(data: bytes) -> ImageContent:
    return ImageContent(type="image", mimeType="image/png", data=base64.b64encode(data).decode("ascii"))


def _unavailable(error: Exception) -> CallToolResult:
    return CallToolResult(
        content=[
            TextContent(
                type="text",
                text=(
                    "Schematic service is unavailable. Start it with the optional "
                    f"schematics compose profile or set SCHEMATIC_SERVICE_URL. Error: {error}"
                ),
            )
        ]
    )


async def handle_get_schematic_tags(
    api_client: MinecraftAPIClient,
    limit: int = 20,
    **arguments,
) -> CallToolResult:
    try:
        result = await _schematic_client().get_schematic_tags(limit=limit)
    except httpx.HTTPError as exc:
        return _unavailable(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return format_error_response(exc, "getting schematic tags")

    def format_items(items: list[dict], key: str) -> str:
        return ", ".join(f"{item.get(key)} ({item.get('count', 0)})" for item in items if item.get(key))

    facets = result.get("facets") or {}
    lines = [f"Available placeable schematic hints via {result.get('source', 'service')}:"]

    tag_text = format_items(result.get("tags") or [], "tag")
    if tag_text:
        lines.append(f"Top tags: {tag_text}")

    for label, name in (
        ("Structure types", "structure_type"),
        ("Styles", "style"),
        ("Sizes", "size_category"),
    ):
        text = format_items(facets.get(name) or [], "value")
        if text:
            lines.append(f"{label}: {text}")

    if len(lines) == 1:
        return format_success_response("No placeable schematic tags found.")
    return format_success_response("\n".join(lines))


async def handle_search_schematics(
    api_client: MinecraftAPIClient,
    query: str,
    limit: int = 10,
    structure_type: Optional[str] = None,
    style: Optional[str] = None,
    size_category: Optional[str] = None,
    has_interior: Optional[bool] = None,
    include_thumbnails: bool = False,
    **arguments,
) -> CallToolResult:
    client = _schematic_client()
    try:
        result = await client.search_schematics(
            query=query,
            limit=limit,
            structure_type=structure_type,
            style=style,
            size_category=size_category,
            has_interior=has_interior,
        )
    except httpx.HTTPError as exc:
        return _unavailable(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return format_error_response(exc, "searching schematics")

    rows = result.get("results", [])
    if not rows:
        return format_success_response("No matching placeable schematics found.")

    lines = [f"Found {len(rows)} placeable schematic(s) via {result.get('source', 'service')}:"]
    for row in rows:
        size = row.get("size") or {}
        size_text = "x".join(str(size.get(axis, "?")) for axis in ("width", "height", "depth"))
        line = "- {id}: {title} [{kind}, {style}, {size}] blocks={blocks}".format(
            id=row.get("schematic_id"),
            title=row.get("title", "Untitled"),
            kind=row.get("structure_type", "unknown"),
            style=row.get("style", "unknown"),
            size=size_text,
            blocks=row.get("non_air_block_count", "?"),
        )
        ground_level = _ground_level(row)
        if ground_level:
            line += f" ground_level={ground_level}"
        lines.append(line)
    if not include_thumbnails:
        return format_success_response("\n".join(lines))

    # Thumbnails are best-effort: a missing image never fails the search.
    content: list[TextContent | ImageContent] = []
    for row in rows[:MAX_THUMBNAILS]:
        schematic_id = str(row.get("schematic_id"))
        try:
            data = await client.get_schematic_image(schematic_id, "iso", THUMBNAIL_PX)
        except Exception:
            continue
        content.append(TextContent(type="text", text=f"{schematic_id}: {row.get('title', 'Untitled')}"))
        content.append(_image(data))
    if len(rows) > MAX_THUMBNAILS:
        lines.append(f"(Thumbnails shown for the first {MAX_THUMBNAILS} results.)")
    return CallToolResult(content=[TextContent(type="text", text="\n".join(lines)), *content])


async def handle_get_schematic(
    api_client: MinecraftAPIClient,
    schematic_id: str,
    **arguments,
) -> CallToolResult:
    try:
        row = await _schematic_client().get_schematic(str(schematic_id))
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code == 404:
            return format_success_response(f"Schematic {schematic_id} was not found.")
        return _unavailable(exc)
    except httpx.HTTPError as exc:
        return _unavailable(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return format_error_response(exc, "getting schematic metadata")

    size = row.get("size") or {}
    top_blocks = (row.get("image_metadata") or {}).get("top_blocks") or []
    top_block_text = ", ".join(
        f"{block.get('name')} ({block.get('fraction', 0):.0%})" for block in top_blocks[:5]
    )
    lines = [
        f"{row.get('schematic_id')}: {row.get('title')}",
        row.get("description", ""),
        f"Type: {row.get('structure_type')} | Style: {row.get('style')} | Size: {size}",
        f"Placeable: {row.get('placeable')} | Blocks: {row.get('non_air_block_count')}",
    ]
    if top_block_text:
        lines.append(f"Top blocks: {top_block_text}")
    ground_level = _ground_level(row)
    if ground_level:
        lines.append(
            f"Ground level: {ground_level} (this many bottom layers are terrain-fill; "
            "place_schematic embeds them below the requested y by default)"
        )
    if row.get("views") != []:
        lines.append(f"Preview: get_schematic_image(schematic_id=\"{row.get('schematic_id')}\", view=\"sheet\")")
    return format_success_response("\n".join(line for line in lines if line))


async def handle_get_schematic_image(
    api_client: MinecraftAPIClient,
    schematic_id: str,
    view: str = "sheet",
    max_px: Optional[int] = None,
    **arguments,
) -> CallToolResult:
    try:
        data = await _schematic_client().get_schematic_image(str(schematic_id), view, max_px)
    except httpx.HTTPStatusError as exc:
        status = exc.response.status_code
        if status in (400, 404, 413):
            try:
                detail = exc.response.json().get("detail", str(exc))
            except ValueError:
                detail = str(exc)
            return CallToolResult(
                content=[TextContent(type="text", text=f"No preview for schematic {schematic_id} ({view}): {detail}")],
                isError=True,
            )
        return _unavailable(exc)
    except httpx.HTTPError as exc:
        return _unavailable(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return format_error_response(exc, "getting schematic image")
    return CallToolResult(content=[
        _image(data),
        TextContent(type="text", text=f"Schematic {schematic_id} {view}. {ORIENTATION_NOTE}"),
    ])


def schematic_provenance(schematic_id: str, metadata: dict, target: dict, place_y: int,
                         apply_ground_offset: bool, include_entities: bool) -> dict:
    """What the mod records with a schematic placement so it can be inspected and revised later."""
    return {
        "kind": "schematic", "schematic_id": schematic_id, "y_offset": place_y - target["y"], "target": target,
        "details": {"apply_ground_offset": apply_ground_offset, "include_entities": include_entities,
                    **({"title": str(metadata["title"])[:200]} if metadata.get("title") else {})},
    }


async def handle_place_schematic(
    api_client: MinecraftAPIClient,
    schematic_id: str,
    x: int,
    y: int,
    z: int,
    world: Optional[str] = None,
    rotation: str = "NONE",
    include_entities: bool = True,
    replace_blocks: bool = True,
    apply_ground_offset: bool = True,
    dry_run: bool = False,
    anchor: str = "origin",
    name: Optional[str] = None,
    **arguments,
) -> CallToolResult:
    return await place_schematic(api_client, str(schematic_id), x, y, z, world, rotation, include_entities,
                                 replace_blocks, apply_ground_offset, dry_run, anchor=anchor, name=name)


async def place_schematic(
    api_client: MinecraftAPIClient, schematic_id: str, x: int, y: int, z: int, world: Optional[str],
    rotation: str, include_entities: bool, replace_blocks: bool, apply_ground_offset: bool, dry_run: bool,
    *, replaces_build_id: Optional[str] = None, force: bool = False, anchor: str = "origin",
    name: Optional[str] = None,
) -> CallToolResult:
    """Place a catalog schematic, recording its id as the build's provenance. With
    `replaces_build_id` the placement revises that build in place (see revise_build)."""
    from .starlark import revision_conflict, revision_conflict_text, revision_text

    client = _schematic_client()
    try:
        metadata = await client.get_schematic(schematic_id)
        nbt_bytes = await client.get_schematic_nbt(schematic_id)
    except httpx.HTTPStatusError as exc:
        if exc.response.status_code == 404:
            return format_success_response(f"Schematic {schematic_id} is not available as converted NBT.")
        return _unavailable(exc)
    except httpx.HTTPError as exc:
        return _unavailable(exc)
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        return format_error_response(exc, "loading schematic NBT")

    try:
        x, z, anchor_info = ground.anchored_origin(x, z, rotation, anchor, nbt_bytes)
    except ValueError as exc:
        return CallToolResult(content=[TextContent(type="text", text=(
            f"Can't place schematic {schematic_id} with anchor={anchor!r}: {exc}"))], isError=True)
    anchor_note = ground.anchor_text(anchor_info)
    ground_level = _ground_level(metadata)
    place_y = y - ground_level if apply_ground_offset else y
    provenance = None if dry_run else schematic_provenance(
        schematic_id, metadata, {"x": x, "y": y, "z": z}, place_y, apply_ground_offset, include_entities)
    action = "revising build" if replaces_build_id else "placing schematic"
    try:
        result = await api_client.place_nbt_structure_bytes(
            nbt_bytes,
            f"{schematic_id}.nbt",
            x,
            place_y,
            z,
            world,
            rotation,
            include_entities,
            replace_blocks,
            dry_run,
            provenance=provenance,
            replaces_build_id=replaces_build_id,
            force=force,
            name=name,
        )
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as exc:
        overlap = revision_conflict(exc)
        if overlap is not None:
            return CallToolResult(content=[TextContent(type="text", text=(
                "Revision refused; nothing was changed. " + revision_conflict_text(overlap)
                + " Pass force=true only if erasing them is intended."))], structuredContent=overlap, isError=True)
        return format_error_response(exc, action)

    offset_note = (f"Structure origin y={place_y} (requested walking plane y={y}, ground_level offset {ground_level})."
                   if apply_ground_offset and ground_level else "")
    if anchor_info and isinstance(result, dict):
        result = {**result, "anchor": anchor_info}
    if result.get("success") and result.get("dry_run"):
        text = format_dry_run(result) + (f"\n{offset_note}" if offset_note else "")
        text += f"\n{anchor_note}" if anchor_note else ""
        return CallToolResult(content=[TextContent(type="text", text=text)], structuredContent=result)

    if not result.get("success"):
        return CallToolResult(
            content=[TextContent(type="text", text=f"Failed to place schematic {schematic_id}: {result}")],
            isError=True,
        )

    title = metadata.get("title", f"Schematic {schematic_id}")
    msg = f"Placed schematic {schematic_id} ({title}) at ({x}, {place_y}, {z}) with rotation {rotation}."
    if offset_note:
        msg += f"\n{offset_note}"
    if anchor_note:
        msg += f"\n{anchor_note}"
    if result.get("build_id"):
        msg += f"\nRecorded as build: {result['build_id']}" + (
            f" ({result['build_name']})" if result.get("build_name") else "")
    if result.get("revision"):
        msg += f"\n{revision_text(result)}"
    elif undo_hint(result):
        msg += f"\n{undo_hint(result)}"
    if result.get("warning"):
        msg += f"\nWarning: {result['warning']}"
    return CallToolResult(content=[TextContent(type="text", text=msg)], structuredContent=result)
