"""Compact terrain survey with structured errors and no raw grid."""

import httpx
from mcp.types import CallToolResult, TextContent

from ..client.minecraft_api import MinecraftAPIClient
from ..utils.survey_models import SurveyResult


async def handle_survey_site(api_client: MinecraftAPIClient, x1: int, z1: int,
                             x2: int, z2: int, world: str | None = None, lock_id: str | None = None,
                             **arguments) -> CallToolResult:
    try:
        payload = await api_client.survey_site(x1, z1, x2, z2, world, lock_id)
    except httpx.HTTPStatusError as exc:
        try:
            payload = exc.response.json()
            if not isinstance(payload, dict) or "error" not in payload:
                raise ValueError("Not a survey error")
            payload = {**payload, "success": False}
        except ValueError:
            payload = {"success": False, "code": "http_error", "error": f"Survey HTTP error {exc.response.status_code}"}
    except httpx.HTTPError as exc:
        payload = {"success": False, "code": "unavailable", "error": f"Survey service unavailable: {exc}"}

    try:
        result = SurveyResult.model_validate(payload)
        if result.success:
            g, s, grade = result.ground, result.slope, result.grading
            text = (f"Survey {result.size['x']}x{result.size['z']} in {result.world}: "
                    f"ground walking Y {g.min_y}..{g.max_y}, median {g.median_y}; "
                    f"{g.unresolved_columns} unresolved columns. "
                    f"Adjacent slope mean {s.mean_step:.2f}, max {s.max_step} blocks/block.\n"
                    f"Water {result.water.fraction:.1%}, lava {result.lava.fraction:.1%}, "
                    f"vegetation evidence {result.vegetation.fraction:.1%}.\n")
            if grade.suggested_walking_y is None:
                text += f"No suggested Y: {grade.unavailable_reason}.\n"
            else:
                text += (f"Suggested walking-plane Y {grade.suggested_walking_y}; "
                         f"estimated cut {grade.cut_blocks}, fill {grade.fill_blocks} blocks.\n")
            builds = str(result.builds.total) if result.builds.status == "available" else "unavailable"
            if result.builds.terrain and result.builds.terrain.total:
                builds += f" (plus {result.builds.terrain.total} terrain smoothing)"
            if result.builds.edits and result.builds.edits.total:
                builds += f" (plus {result.builds.edits.total} set_blocks edits)"
            others = "other reservations" if lock_id is not None else "reservations"
            text += f"Overlaps: {result.reservations.total} {others}; recorded builds: {builds}.\n"
            own = result.own_reservation
            if own is not None and own.status == "active":
                cover = "covers the whole footprint" if own.covers_footprint else "does NOT cover the whole footprint"
                text += f"Your reservation '{own.label}' {cover} (expires {own.expires_at}).\n"
            elif own is not None:
                text += "Your lock_id is unknown or expired; acquire a new reservation before building.\n"
            text += result.limitations
        else:
            text = f"Survey failed ({result.code}): {result.error}"
            if result.missing_chunks:
                text += f"\n{len(result.missing_chunks)} chunks are not loaded; coordinates are in missing_chunks."
    except (ValueError, TypeError, AttributeError, KeyError):
        result = SurveyResult(success=False, code="invalid_response", error="Minecraft API returned an invalid survey response")
        text = result.error
    return CallToolResult(content=[TextContent(type="text", text=text)],
                          structuredContent=result.model_dump(exclude_unset=True), isError=not result.success)


def _plot_line(plot: dict) -> str:
    b, g, p = plot["bounds"], plot["ground"], plot["placement"]
    size_x, size_z = b["max_x"] - b["min_x"] + 1, b["max_z"] - b["min_z"] + 1
    line = (f"{plot['rank']}. x {b['min_x']}..{b['max_x']}, z {b['min_z']}..{b['max_z']} ({size_x}x{size_z}"
            f"{', rotated' if plot['rotated'] else ''}): walking Y {plot['walking_y']}, ground {g['min_y']}..{g['max_y']}"
            f" (max step {plot['max_step']}); cut {plot['cut_blocks']} / fill {plot['fill_blocks']} blocks "
            f"({plot['earthwork_per_column']}/column); vegetation {plot['vegetation_fraction']:.0%}")
    if plot.get("water_fraction"):
        line += f", water {plot['water_fraction']:.0%}"
    return line + f". Place at x={p['x']}, y={p['y']}, z={p['z']}, rotation {p['rotation']}."


async def handle_find_plot(api_client: MinecraftAPIClient, x1: int, z1: int, x2: int, z2: int, width: int,
                           length: int, world: str | None = None, allow_rotation: bool | None = None,
                           max_relief: int | None = None, max_step: int | None = None,
                           max_water: float | None = None, clearance: int | None = None, limit: int | None = None,
                           avoid_builds: bool | None = None, avoid_reservations: bool | None = None,
                           lock_id: str | None = None, **arguments) -> CallToolResult:
    payload = {"x1": x1, "z1": z1, "x2": x2, "z2": z2, "width": width, "length": length, "world": world,
               "allow_rotation": allow_rotation, "max_relief": max_relief, "max_step": max_step,
               "max_water": max_water, "clearance": clearance, "limit": limit, "avoid_builds": avoid_builds,
               "avoid_reservations": avoid_reservations, "lock_id": lock_id}
    try:
        result = await api_client.find_plots(payload)
    except httpx.HTTPStatusError as exc:
        try:
            body = exc.response.json()
            code, error = body.get("code", "http_error"), body.get("error", str(exc))
        except (ValueError, AttributeError):
            code, error = "http_error", f"Plot search HTTP error {exc.response.status_code}"
        hint = {"unloaded_chunks": " Teleport a player into the area so its chunks load, then retry.",
                "search_timeout": " Search a smaller area."}.get(code, "")
        return CallToolResult(content=[TextContent(type="text", text=f"find_plot failed ({code}): {error}.{hint}")],
                              structuredContent={"success": False, "code": code, "error": error}, isError=True)
    except httpx.HTTPError as exc:
        return CallToolResult(content=[TextContent(type="text", text=f"find_plot failed: Minecraft API unavailable: {exc}")],
                              structuredContent={"success": False, "code": "unavailable", "error": str(exc)}, isError=True)

    area, search, plots = result["area"], result["search"], result["plots"]
    rejected = ", ".join(f"{reason} {count}" for reason, count in search["rejected"].items() if count)
    builds = search["builds"]
    builds_text = (f"{builds['count']} recorded builds avoided" if builds["status"] == "available"
                   else "recorded builds NOT checked (build history unavailable)" if builds["status"] == "unavailable"
                   else "recorded builds not avoided")
    reservations = search["reservations"]
    reservations_text = ("reservations not avoided" if reservations == "skipped"
                         else f"{reservations} {'other ' if lock_id else ''}reservations avoided")
    header = (f"{len(plots)} plot(s) for a {width}x{length} footprint in x {area['min_x']}..{area['max_x']}, "
              f"z {area['min_z']}..{area['max_z']} ({result['world']}), best first (least earthwork per column):")
    lines = [header, *(_plot_line(plot) for plot in plots)]
    lines.append(f"Searched {search['candidates']} positions at step {search['step']}"
                 + (f"; rejected: {rejected}" if rejected else "") + ".")
    if search["unloaded_columns"]:
        lines.append(f"{search['unloaded_columns']} columns of the area were not loaded and were skipped.")
    lines.append(f"Occupancy: {builds_text}; {reservations_text}.")
    if not plots:
        lines.append("No site fits. Widen the area, allow water (max_water), relax max_relief/max_step, lower "
                     "clearance, or shrink the footprint; the rejection counts show what ruled sites out.")
    else:
        lines.append("Walking Y is the plot's median dry ground (the y for place_starlark_structure/place_schematic). "
                     "Next: render_region(proposed=...) to see the build on the plot, smooth_terrain to grade it, "
                     "and acquire_area_lock before building. The search reserves nothing.")
    return CallToolResult(content=[TextContent(type="text", text="\n".join(lines))], structuredContent=result)
