"""
Build management tool handlers for the Minecraft MCP server.

Handles undo/redo of recorded placements, finding builds by location, and build status.
"""

from ..client.operations import PendingOperation, pending_result

from typing import List, Optional

import httpx
from mcp.types import CallToolResult, TextContent

from ..client.minecraft_api import MinecraftAPIClient
from .restore_group import restore_group
from ..utils.formatting import (
    conflict_lines,
    format_success_response,
    format_error_response
)


async def handle_undo_build(
    api_client: MinecraftAPIClient,
    build_id: Optional[str] = None,
    force: bool = False,
    build_ids: Optional[List[str]] = None,
    **arguments
) -> CallToolResult:
    """Restore the undo snapshot of an NBT placement build, or of several (build_ids) in order."""
    return await _restore(api_client, build_id, build_ids, force, redo=False)


async def handle_redo_build(
    api_client: MinecraftAPIClient,
    build_id: Optional[str] = None,
    force: bool = False,
    build_ids: Optional[List[str]] = None,
    **arguments
) -> CallToolResult:
    """Restore the snapshot saved before undo, preserving another undo; build_ids redoes several in order."""
    return await _restore(api_client, build_id, build_ids, force, redo=True)


async def _restore(api_client: MinecraftAPIClient, build_id: Optional[str], build_ids: Optional[List[str]],
                   force: bool, *, redo: bool) -> CallToolResult:
    if (build_id is None) == (build_ids is None):
        message = "Pass exactly one of build_id (one build) or build_ids (several, restored in order)."
        return CallToolResult(content=[TextContent(type="text", text=f"❌ {message}")],
                              structuredContent={"status": "invalid_request", "error": message}, isError=True)
    if build_ids is not None:
        return await restore_group(api_client, build_ids, force, redo=redo)
    return await _restore_build(api_client, build_id, force, redo=redo)


async def _restore_build(api_client: MinecraftAPIClient, build_id: str, force: bool, *, redo: bool) -> CallToolResult:
    action = "Redo" if redo else "Undo"
    try:
        method = api_client.redo_build if redo else api_client.undo_build
        result = await method(build_id, force)
    except PendingOperation as pending:
        return pending_result(pending)
    except httpx.HTTPStatusError as exc:
        try:
            payload = exc.response.json()
        except ValueError:
            payload = None
        if isinstance(payload, dict):
            lines = [f"❌ {action} failed ({exc.response.status_code}): {payload.get('error', 'Unknown error')}"]
            lines.extend(conflict_lines(payload))
            return CallToolResult(content=[TextContent(type="text", text="\n".join(lines))],
                                  structuredContent=payload, isError=True)
        return format_error_response(exc, f"{action.lower()}ing build")
    except Exception as exc:
        return format_error_response(exc, f"{action.lower()}ing build")
    text = f"{action} completed for build {result.get('build_id', build_id)}: saved blocks restored."
    if result.get("overwrote_later_builds"):
        text += f" Forced over {result['overwrote_later_builds']} later build(s)"
        text += (f", erasing {result['erased_later_blocks']} of their blocks." if result.get("erased_later_blocks")
                 else ".")
    text += " Entities were not changed."
    if result.get("parent_build_id"):
        parent, status = result["parent_build_id"], result.get("parent_status")
        text += (f" This was a revision: build {parent} is back in the world ({status})." if status == "COMPLETED" and not redo
                 else f" Build {parent}, which this revision replaced, is {status}.")
    if result.get("undo_available"):
        text += f' Undo with undo_build(build_id="{build_id}").'
    if result.get("redo_available"):
        text += f' Redo with redo_build(build_id="{build_id}").'
    return CallToolResult(content=[TextContent(type="text", text=text)], structuredContent=result)


async def handle_query_builds_by_location(
    api_client: MinecraftAPIClient,
    min_x: int,
    min_y: int,
    min_z: int,
    max_x: int,
    max_y: int,
    max_z: int,
    world: Optional[str] = None,
    include_in_progress: bool = False,
    **arguments
) -> CallToolResult:
    """
    Find builds that intersect with a specified area.
    
    Args:
        api_client: The Minecraft API client
        min_x: Minimum X coordinate
        min_y: Minimum Y coordinate
        min_z: Minimum Z coordinate
        max_x: Maximum X coordinate
        max_y: Maximum Y coordinate
        max_z: Maximum Z coordinate
        world: World name (optional)
        include_in_progress: Whether to include builds in progress
        **arguments: Additional arguments (ignored)
        
    Returns:
        CallToolResult with list of builds in the area
    """
    try:
        result = await api_client.query_builds_by_location(
            min_x, min_y, min_z, max_x, max_y, max_z,
            world, include_in_progress
        )
        
        if result.get("success"):
            builds = result["builds"]
            if not builds:
                response_text = f"No builds found in area ({min_x}, {min_y}, {min_z}) to ({max_x}, {max_y}, {max_z})"
                return format_success_response(response_text)
            
            response_text = f"**Found {len(builds)} builds in area ({min_x}, {min_y}, {min_z}) to ({max_x}, {max_y}, {max_z}):**\n\n"
            
            for build_result in builds:
                build = build_result['build']
                intersecting_tasks = build_result.get('intersectingTasks', [])
                response_text += f"**{build['name']}** (ID: {build['id']})\n"
                response_text += f"- Status: {build['status']}\n"
                response_text += f"- Description: {build.get('description', 'No description')}\n"
                response_text += f"- Created: {build.get('createdAt', 'N/A')}\n"
                if build.get('completedAt'):
                    response_text += f"- Completed: {build['completedAt']}\n"
                if build.get('source'):
                    response_text += f"- Source: {source_label(build['source'])}\n"
                if build.get('parentBuildId'):
                    response_text += f"- Revision of: {build['parentBuildId']}\n"
                response_text += f"- Intersecting Tasks: {len(intersecting_tasks)}\n"
                response_text += f"- World: {build['world']}\n\n"
            if any(b['build'].get('source') for b in builds):
                response_text += "get_build_source shows a placement's script; revise_build changes it in place.\n"
            
            return format_success_response(response_text)
        else:
            return CallToolResult(
                content=[TextContent(type="text", text=f"❌ Failed to query builds: {result.get('error', 'Unknown error')}")]
            )
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as e:
        return format_error_response(e, "querying builds by location")


async def handle_get_build_status(
    api_client: MinecraftAPIClient,
    build_id: str,
    **arguments
) -> CallToolResult:
    """
    Get build details, status, and task information.

    Args:
        api_client: The Minecraft API client
        build_id: Build UUID
        **arguments: Additional arguments (ignored)

    Returns:
        CallToolResult with build status and task details
    """
    try:
        result = await api_client.get_build_status(build_id)

        if result.get("success"):
            build = result["build"]
            tasks = result.get("tasks", [])

            response_text = f"**Build Status: {build['name']}**\n\n"
            response_text += f"**Build Details:**\n"
            response_text += f"- ID: {build['id']}\n"
            response_text += f"- Name: {build['name']}\n"
            response_text += f"- Description: {build.get('description', 'No description')}\n"
            response_text += f"- Status: {build['status']}\n"
            response_text += f"- World: {build['world']}\n"
            response_text += f"- Created: {build.get('created_at', 'N/A')}\n"
            if build.get('completed_at'):
                response_text += f"- Completed: {build['completed_at']}\n"
            if build.get('parent_build_id'):
                response_text += f"- Revision of: {build['parent_build_id']}\n"
            if result.get('source'):
                response_text += f"- Source: {source_label(result['source'])} (get_build_source shows details)\n"

            response_text += f"\n**Recorded Tasks ({len(tasks)}):**\n"
            if not tasks:
                response_text += "No recorded tasks\n"
            else:
                for task in tasks:
                    status_icon = "✅" if task['status'] == 'COMPLETED' else "❌" if task['status'] == 'FAILED' else "⏳"
                    response_text += f"\n{status_icon} **Task {task.get('task_order', 'N/A')}: {task.get('task_type', 'unknown')}**\n"
                    response_text += f"   - ID: {task.get('id', 'N/A')}\n"
                    response_text += f"   - Status: {task['status']}\n"

                    # Include description if available
                    description = task.get('description', '')
                    if description:
                        response_text += f"   - Description: {description}\n"

                    # Include task_data with formatting
                    task_data = task.get('task_data', {})
                    if task_data:
                        response_text += f"   - Task Data:\n"
                        for key, value in task_data.items():
                            response_text += f"      - {key}: {value}\n"

                    if task.get('error_message'):
                        response_text += f"   - Error: {task['error_message']}\n"
                    if task.get('lock_error'):
                        response_text += f"   - Reservation conflict: {task['lock_error']}\n"

            bb = result.get("bounding_box")
            if bb:
                response_text += (
                    f"\n**Bounding Box:** ({bb['min_x']}, {bb['min_y']}, {bb['min_z']}) to "
                    f"({bb['max_x']}, {bb['max_y']}, {bb['max_z']})  "
                    f"[{bb['size_x']} x {bb['size_y']} x {bb['size_z']} blocks]\n"
                )

            return CallToolResult(content=[TextContent(type="text", text=response_text)], structuredContent=result)
        else:
            return CallToolResult(
                content=[TextContent(type="text", text=f"❌ Failed to get build status: {result.get('error', 'Unknown error')}")]
            )
    except PendingOperation as pending:
        return pending_result(pending)
    except Exception as e:
        return format_error_response(e, "getting build status")


def source_label(source: dict) -> str:
    """One-line provenance of a recorded placement."""
    kind = source.get("kind")
    if kind == "starlark":
        return f"Starlark {source.get('artifact_id')}" + ("" if source.get("has_source", True) else " (script not recorded)")
    if kind == "schematic":
        return f"schematic {source.get('schematic_id')}"
    return str(kind)
