"""
Tool registry for the Minecraft MCP Server.

This module maps tool names to their handler functions, providing a central
registry for tool discovery and routing.
"""

from typing import Callable, Optional
from mcp.types import CallToolResult

from ..handlers import area_locks, world, blocks, messages, prefabs, builds, system, effects, schematics, starlark, survey, terrain
from ..handlers import access, feedback, markers, operations, place_many, render, revisions


# Tool handler type
ToolHandler = Callable[..., CallToolResult]


# Map tool names to handler functions
TOOL_HANDLERS: dict[str, ToolHandler] = {
    "get_operation": operations.handle_get_operation,
    "send_feedback": feedback.handle_send_feedback,
    "mark_area": markers.handle_mark_area,
    "remove_area_marker": markers.handle_remove_area_marker,
    "acquire_area_lock": area_locks.handle_acquire_area_lock,
    "update_area_lock": area_locks.handle_update_area_lock,
    "release_area_lock": area_locks.handle_release_area_lock,
    "list_area_locks": area_locks.handle_list_area_locks,
    # World tools

    "get_players": world.handle_get_players,
    "get_entities": world.handle_get_entities,
    "spawn_entity": world.handle_spawn_entity,
    
    # Block tools
    "set_blocks": blocks.handle_set_blocks,
    "get_blocks_chunk": blocks.handle_get_blocks_chunk,
    "fill_box": blocks.handle_fill_box,
    "get_heightmap": blocks.handle_get_heightmap,
    "survey_site": survey.handle_survey_site,
    "find_plot": survey.handle_find_plot,
    "check_access": access.handle_check_access,
    "render_region": render.handle_render_region,
    "summarize_heightmap": blocks.handle_summarize_heightmap,
    "map_terrain": blocks.handle_map_terrain,
    "smooth_terrain": terrain.handle_smooth_terrain,
    
    # Message tools
    "broadcast_message": messages.handle_broadcast_message,
    "send_message_to_player": messages.handle_send_message_to_player,
    
    # Prefab tools
    "place_nbt_structure": prefabs.handle_place_nbt_structure,
    "place_door_line": prefabs.handle_place_door_line,
    "place_stairs": prefabs.handle_place_stairs,
    "place_window_pane_wall": prefabs.handle_place_window_pane_wall,
    "place_torch": prefabs.handle_place_torch,
    "place_sign": prefabs.handle_place_sign,
    "place_ladder": prefabs.handle_place_ladder,
    
    # System tools
    "teleport_player": system.handle_teleport_player,
    "test_server_connection": system.handle_test_server_connection,
    "get_coordinate_conventions": system.handle_coordinate_conventions,
    
    # Build management tools
    "create_build": builds.handle_create_build,
    "add_build_task": builds.handle_add_build_task,  # Deprecated
    "add_build_task_single_block_set": builds.handle_add_build_task_single_block_set,
    "add_build_task_block_set": builds.handle_add_build_task_block_set,
    "add_build_task_block_fill": builds.handle_add_build_task_block_fill,
    "add_build_task_prefab_door": builds.handle_add_build_task_prefab_door,
    "add_build_task_prefab_stairs": builds.handle_add_build_task_prefab_stairs,
    "add_build_task_prefab_window": builds.handle_add_build_task_prefab_window,
    "add_build_task_prefab_torch": builds.handle_add_build_task_prefab_torch,
    "add_build_task_prefab_sign": builds.handle_add_build_task_prefab_sign,
    "add_build_task_prefab_ladder": builds.handle_add_build_task_prefab_ladder,
    "execute_build": builds.handle_execute_build,
    "replay_build": builds.handle_replay_build,
    "undo_build": builds.handle_undo_build,
    "redo_build": builds.handle_redo_build,
    "get_build_source": revisions.handle_get_build_source,
    "verify_build": revisions.handle_verify_build,
    "revise_build": revisions.handle_revise_build,
    "clone_build": builds.handle_clone_build,
    "query_builds_by_location": builds.handle_query_builds_by_location,
    "get_build_status": builds.handle_get_build_status,
    "audit_build": builds.handle_audit_build,
    "translate_build": builds.handle_translate_build,
    "delete_build_task": builds.handle_delete_build_task,
    "update_build_task": builds.handle_update_build_task,
    "preview_build": builds.handle_preview_build,

    # Effect tools
    "rain_fire": effects.handle_rain_fire,

    # Schematic library tools
    "get_schematic_tags": schematics.handle_get_schematic_tags,
    "search_schematics": schematics.handle_search_schematics,
    "get_schematic": schematics.handle_get_schematic,
    "get_schematic_image": schematics.handle_get_schematic_image,
    "place_schematic": schematics.handle_place_schematic,
    "place_many": place_many.handle_place_many,

    # Starlark build service tools
    "build_starlark_structure": starlark.handle_build_starlark_structure,
    "place_starlark_structure": starlark.handle_place_starlark_structure,
    "get_starlark_preview": starlark.handle_get_starlark_preview,
    "get_starlark_docs": starlark.handle_get_starlark_docs,
    "list_starlark_examples": starlark.handle_list_starlark_examples,
    "get_starlark_example": starlark.handle_get_starlark_example,
    "save_starlark_script": starlark.handle_save_starlark_script,
    "search_starlark_library": starlark.handle_search_starlark_library,
    "get_starlark_script": starlark.handle_get_starlark_script,
    "deprecate_starlark_script": starlark.handle_deprecate_starlark_script,
}


def get_handler(tool_name: str) -> Optional[ToolHandler]:
    """
    Get the handler function for a tool name.
    
    Args:
        tool_name: Name of the tool to get handler for
        
    Returns:
        Handler function if found, None otherwise
    """
    return TOOL_HANDLERS.get(tool_name)
