"""
Response formatting utilities for the Minecraft MCP server.

Provides consistent formatting for success and error responses across all tool handlers.
"""

import json
import httpx
from typing import Any, Dict, List, Optional
from mcp.types import CallToolResult, TextContent


def format_success_response(text: str) -> CallToolResult:
    """
    Format a successful tool response.
    
    Args:
        text: The success message text
        
    Returns:
        CallToolResult with the formatted success message
    """
    return CallToolResult(
        content=[TextContent(type="text", text=text)]
    )


def area_lock_error(error: Exception) -> dict | None:
    if not isinstance(error, httpx.HTTPStatusError) or error.response.status_code != 409:
        return None
    try:
        payload = error.response.json()
    except ValueError:
        return None
    if isinstance(payload, dict) and payload.get("code") in {
        "area_locked", "invalid_area_lock", "outside_area_lock",
    }:
        return payload
    return None


def server_error_message(error: Exception) -> str | None:
    """The API's own explanation (`{"error": ...}`) for a failed request, if it sent one."""
    if not isinstance(error, httpx.HTTPStatusError):
        return None
    try:
        payload = error.response.json()
    except ValueError:
        return None
    message = payload.get("error") if isinstance(payload, dict) else None
    return message if isinstance(message, str) and message else None


def undo_hint(result: dict) -> str:
    """One line describing whether a recorded placement can be undone."""
    if result.get("undo_available") and result.get("build_id"):
        return f"Undo with undo_build(build_id=\"{result['build_id']}\")."
    if result.get("undo_available") is False:
        return f"Undo unavailable: {result.get('undo_unavailable_reason', 'unknown')}."
    return ""


def _listed(group: dict, describe) -> str:
    """'N (a, b, c)' with '+M more' when the entry list is shorter than the total."""
    entries = group.get("entries") or []
    names = ", ".join(describe(e) for e in entries)
    more = (group.get("total") or 0) - len(entries)
    if more > 0:
        names += f", +{more} more"
    return f"{group.get('total')} ({names})"


def _build_name(entry: dict) -> str:
    name = entry.get("name") or ""
    return f"{entry.get('build_id', '?')} ({name})" if name else str(entry.get("build_id", "?"))


def overlap_lines(result: dict) -> list[str]:
    """Own reservation, other reservations, recorded builds, smoothed terrain and block edits from a dry run."""
    lines = []
    own = result.get("own_reservation")
    if own:
        if own.get("status") == "active":
            lines.append(f"Your reservation '{own.get('label')}' is not counted as an overlap.")
        else:
            lines.append("Your lock_id is unknown or expired.")
    reservations = result.get("reservations") or {}
    if reservations.get("total"):
        label = "Overlapping other reservations" if own else "Overlapping reservations"
        lines.append(f"{label}: {_listed(reservations, lambda e: e.get('label') or '?')}.")
    builds = result.get("builds") or {}
    if builds.get("status") == "unavailable":
        lines.append("Overlapping recorded builds: unavailable.")
    elif builds.get("total"):
        lines.append(f"Overlapping recorded builds (bounding boxes intersect; they may share no blocks): "
                     f"{_listed(builds, _build_name)}.")
    terrain = builds.get("terrain") or {}
    if terrain.get("total"):
        lines.append(f"Terrain smoothing under it (expected, not counted above): {_listed(terrain, _build_name)}.")
    edits = builds.get("edits") or {}
    if edits.get("total"):
        lines.append(f"set_blocks and prefab edits inside it (not counted above): {_listed(edits, _build_name)}.")
    return lines


def _short(block: str | None) -> str:
    return (block or "?").removeprefix("minecraft:")


def conflict_lines(body: dict, indent: str = "- ") -> list[str]:
    """Later builds a restore would erase blocks of (undo/redo/revise 409 bodies and revision dry runs)."""
    lines = []
    builds = body.get("builds") or []
    for build in builds:
        who = _build_name(build)
        if build.get("basis") == "blocks":
            samples = build.get("samples") or []
            shown = "; ".join(f"{_short(e.get('block'))} at ({e.get('x')}, {e.get('y')}, {e.get('z')}) "
                              f"-> {_short(e.get('restored'))}" for e in samples[:5])
            more = (build.get("erased_blocks") or 0) - min(len(samples), 5)
            if more > 0:
                shown += f"; +{more} more"
            lines.append(f"{indent}{who}: would lose {build.get('erased_blocks')} block(s): {shown}")
        elif build.get("basis") == "bounding_box":
            lines.append(f"{indent}{who}: no saved template, so judged by bounding box (may lose blocks)")
        else:
            lines.append(f"{indent}overlapping later build {who} ({build.get('status')})")
    extra = (body.get("total") or 0) - len(builds)
    if extra > 0:
        lines.append(f"{indent}+{extra} more build(s)")
    unaffected = body.get("unaffected") or []
    if body.get("unaffected_total"):
        lines.append(f"Overlapping but losing no blocks (not a conflict): {body['unaffected_total']} "
                     f"({', '.join(_build_name(b) for b in unaffected)})")
    return lines


def format_dry_run(result: dict) -> str:
    """Compact summary of a placement dry run (no world change)."""
    o = result.get("overwrite") or {}
    b = result.get("bounds") or {}
    lines = [
        "Dry run only; the world was not changed.",
        f"Bounds: ({b.get('min_x')}, {b.get('min_y')}, {b.get('min_z')}) to "
        f"({b.get('max_x')}, {b.get('max_y')}, {b.get('max_z')}), rotation {result.get('rotation')}.",
        f"Template blocks: {o.get('template_blocks', 0)}; would replace {o.get('replaced', 0)} existing blocks "
        f"({o.get('air_carved', 0)} carved to air), fill {o.get('placed_into_air', 0)} air cells, "
        f"leave {o.get('unchanged', 0)} unchanged.",
    ]
    categories = {k: v for k, v in (o.get("replaced_by_category") or {}).items() if v}
    if categories:
        lines.append("Replaced by category: " + ", ".join(f"{k} {v}" for k, v in categories.items()) + ".")
    top = o.get("top_replaced") or []
    if top:
        lines.append("Most replaced: " + ", ".join(f"{t['block']} x{t['count']}" for t in top[:5]) + ".")
    lock = result.get("lock_check") or {}
    if lock and not lock.get("ok"):
        lines.append(f"Placement would be rejected: {lock.get('code')}: {lock.get('error')}")
    lines.extend(overlap_lines(result))
    if result.get("undo_snapshot") is False:
        lines.append("Note: this placement is too large for an undo snapshot.")
    revision = result.get("revision")
    if revision:
        c = revision.get("cleared_bounds") or {}
        lines.append(f"Revision of build {revision.get('replaces_build_id')}: it is first cleared back to its saved terrain "
                     f"over ({c.get('min_x')}, {c.get('min_y')}, {c.get('min_z')}) to ({c.get('max_x')}, {c.get('max_y')}, "
                     f"{c.get('max_z')}); the counts above compare with that terrain.")
        current = revision.get("vs_current") or {}
        if current:
            lines.append(f"Compared with what stands there now: {current.get('unchanged', 0)} blocks stay the same, "
                         f"{current.get('replaced', 0)} change, {current.get('placed_into_air', 0)} fill air.")
        conflicts = revision.get("conflicts") or {}
        if conflicts.get("total"):
            lines.append(f"Clearing it would erase blocks of {conflicts['total']} later build(s)"
                         + (f" ({conflicts['erased_blocks']} blocks known)" if conflicts.get("erased_blocks") else "")
                         + (". The revision will be refused unless force=true:" if conflicts.get("blocking") else ":"))
            lines.extend(conflict_lines(conflicts, "  - "))
        elif conflicts.get("unaffected_total"):
            lines.extend(conflict_lines(conflicts, "  - "))
    return "\n".join(lines)


def format_error_response(error: Exception, context: str = "") -> CallToolResult:
    """
    Format an error response with consistent error messaging.
    
    Args:
        error: The exception that occurred
        context: Optional context about what operation failed
        
    Returns:
        CallToolResult with the formatted error message
    """
    conflict = area_lock_error(error)
    if conflict is not None:
        return CallToolResult(isError=True, structuredContent=conflict,
                              content=[TextContent(type="text", text=json.dumps(conflict))])
    message = server_error_message(error)
    if message:
        reason = f"{message} (HTTP {error.response.status_code})"
        error_text = f"Error {context or 'from Minecraft API'}: {reason}"
    elif context:
        error_text = f"Error {context}: {str(error)}"
    else:
        error_text = f"Error connecting to Minecraft API: {str(error)}"
    if isinstance(error, httpx.HTTPStatusError) and error.response.status_code >= 500:
        from .. import feedback
        if feedback.default_store() is not None:
            error_text += "\n\n" + feedback.NUDGE

    return CallToolResult(
        content=[TextContent(type="text", text=error_text)]
    )


def format_api_error(result: Dict[str, Any], operation: str) -> CallToolResult:
    """
    Format an error response when the API returns a failure result.
    
    Args:
        result: The API response dictionary
        operation: Description of the operation that failed
        
    Returns:
        CallToolResult with the formatted error message
    """
    error_msg = result.get('error', 'Unknown error')
    return CallToolResult(
        content=[TextContent(type="text", text=f"❌ Failed to {operation}: {error_msg}")]
    )


def format_validation_error(message: str) -> CallToolResult:
    """
    Format a validation error response.
    
    Args:
        message: The validation error message
        
    Returns:
        CallToolResult with the formatted validation error
    """
    return CallToolResult(
        content=[TextContent(type="text", text=f"❌ {message}")]
    )


def format_coordinate(x: float, y: float, z: float, precision: int = 1) -> str:
    """
    Format coordinates as a string.
    
    Args:
        x: X coordinate
        y: Y coordinate
        z: Z coordinate
        precision: Number of decimal places (default: 1)
        
    Returns:
        Formatted coordinate string like "(x, y, z)"
    """
    return f"({x:.{precision}f}, {y:.{precision}f}, {z:.{precision}f})"


def format_coordinate_range(x1: int, y1: int, z1: int, x2: int, y2: int, z2: int) -> str:
    """
    Format a coordinate range as a string.
    
    Args:
        x1, y1, z1: First corner coordinates
        x2, y2, z2: Second corner coordinates
        
    Returns:
        Formatted range string like "from (x1, y1, z1) to (x2, y2, z2)"
    """
    return f"from ({x1}, {y1}, {z1}) to ({x2}, {y2}, {z2})"


def format_list_with_limit(items: List[str], limit: int = 20, item_formatter: Optional[callable] = None) -> str:
    """
    Format a list of items with an optional limit and overflow message.
    
    Args:
        items: List of items to format
        limit: Maximum number of items to show (default: 20)
        item_formatter: Optional function to format each item (default: str)
        
    Returns:
        Formatted string with items and overflow message if needed
    """
    if item_formatter is None:
        item_formatter = str
    
    result = ""
    for item in items[:limit]:
        result += f"- {item_formatter(item)}\n"
    
    if len(items) > limit:
        result += f"... and {len(items) - limit} more items\n"
    
    return result


def format_player_info(player: Dict[str, Any], facing: str) -> str:
    """
    Format player information as a string.
    
    Args:
        player: Player data dictionary with name, uuid, position, rotation
        facing: Cardinal direction the player is facing
        
    Returns:
        Formatted player info string
    """
    pos = player['position']
    rot = player['rotation']
    
    result = f"- **{player['name']}** (UUID: {player['uuid']})\n"
    result += f"  Position: {format_coordinate(pos['x'], pos['y'], pos['z'])}\n"
    result += f"  Rotation: Yaw {rot['yaw']:.1f}°, Pitch {rot['pitch']:.1f}°\n"
    result += f"  Facing: {facing}\n"
    
    return result


def format_entity_info(entity: Dict[str, Any]) -> str:
    """
    Format entity information as a string.
    
    Args:
        entity: Entity data dictionary with id and display_name
        
    Returns:
        Formatted entity info string
    """
    return f"{entity['id']} ({entity['display_name']})"


def format_block_counts(block_counts: Dict[str, int], total_blocks: int) -> str:
    """
    Format block count statistics as a string.
    
    Args:
        block_counts: Dictionary mapping block IDs to counts
        total_blocks: Total number of blocks
        
    Returns:
        Formatted block statistics string
    """
    result = ""
    
    # Sort by count descending
    sorted_blocks = sorted(block_counts.items(), key=lambda x: x[1], reverse=True)
    
    for block_id, count in sorted_blocks:
        percentage = (count / total_blocks * 100) if total_blocks > 0 else 0
        result += f"- {block_id}: {count} blocks ({percentage:.1f}%)\n"
    
    return result


def format_success_with_position(operation: str, entity_type: str, position: Dict[str, float], 
                                  extra_info: Optional[str] = None) -> CallToolResult:
    """
    Format a success response that includes position information.
    
    Args:
        operation: Description of the operation (e.g., "spawned", "placed")
        entity_type: Type of entity/structure that was placed
        position: Position dictionary with x, y, z keys
        extra_info: Optional additional information to append
        
    Returns:
        CallToolResult with formatted success message
    """
    text = f"✅ Successfully {operation} {entity_type} at {format_coordinate(position['x'], position['y'], position['z'])}"
    if extra_info:
        text += f"\n{extra_info}"
    
    return CallToolResult(
        content=[TextContent(type="text", text=text)]
    )


def format_success_with_count(operation: str, count: int, item_type: str, 
                               location: Optional[str] = None, extra_info: Optional[str] = None) -> CallToolResult:
    """
    Format a success response that includes a count.
    
    Args:
        operation: Description of the operation (e.g., "placed", "filled")
        count: Number of items affected
        item_type: Type of items (e.g., "blocks", "doors")
        location: Optional location description
        extra_info: Optional additional information to append
        
    Returns:
        CallToolResult with formatted success message
    """
    text = f"✅ Successfully {operation} {count} {item_type}"
    if location:
        text += f" {location}"
    if extra_info:
        text += f"\n{extra_info}"
    
    return CallToolResult(
        content=[TextContent(type="text", text=text)]
    )


TEXT_KEY = "text"


def with_text_summary(result: CallToolResult) -> CallToolResult:
    """Copy a result's text summary into its structured content as ``text``.

    Some clients (Claude Code among them) show the model only ``structuredContent`` when a tool returns it,
    so the summary, hints and warnings written for the model in ``content`` would never be seen. The summary
    goes first so it is read before the data. Text that is itself JSON is a dump of the structured content and
    is not repeated; an existing ``text`` key is left alone.
    """
    structured = result.structuredContent
    if not isinstance(structured, dict) or TEXT_KEY in structured:
        return result
    text = "\n".join(item.text for item in result.content if isinstance(item, TextContent)).strip()
    if not text:
        return result
    try:
        json.loads(text)
        return result
    except ValueError:
        pass
    return result.model_copy(update={"structuredContent": {TEXT_KEY: text, **structured}})
