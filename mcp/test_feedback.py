"""send_feedback: validation, the write-only note log, nudges on unexpected errors, and the operator CLI."""

import json
from unittest.mock import AsyncMock

import httpx
import pytest
from mcp.shared.memory import create_connected_server_and_client_session

from minecraft_mcp import feedback
from minecraft_mcp import server as server_module
from minecraft_mcp.feedback import FeedbackError, FeedbackStore, validate
from minecraft_mcp.handlers.feedback import handle_send_feedback
from minecraft_mcp.server import MinecraftMCPServer
from minecraft_mcp.tools.registry import get_handler
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS
from minecraft_mcp.utils.formatting import format_error_response


def text(result):
    return "\n".join(c.text for c in result.content if c.type == "text")


def notes(directory):
    return [json.loads(p.read_text()) for p in sorted(directory.glob("fb-*.json"))]


def status_error(code):
    request = httpx.Request("POST", "http://mc/api/world/blocks/set")
    return httpx.HTTPStatusError("boom", request=request, response=httpx.Response(code, request=request))


def test_registered_with_schema():
    schema = next(t for t in TOOL_SCHEMAS if t.name == "send_feedback")
    assert schema.inputSchema["required"] == ["kind", "summary"]
    assert set(schema.inputSchema["properties"]["kind"]["enum"]) == set(feedback.KINDS)
    assert get_handler("send_feedback") is handle_send_feedback


def test_validate_normalizes_fields():
    note = validate("friction", "  place_many  is\nslow ", "details", ["place_many", "place_many"],
                    {"build_id": 12, "artifact_id": None}, "minor")
    assert note == {"kind": "friction", "severity": "minor", "summary": "place_many is slow", "details": "details",
                    "tools": ["place_many"], "refs": {"build_id": 12}}


@pytest.mark.parametrize("args, message", [
    (("nope", "x"), "kind must be one of"),
    (("bug", "  "), "summary is required"),
    (("bug", "x" * 201), "keep it under 200"),
    (("bug", "x", "d" * 8001), "keep it under 8000"),
    (("bug", "x", None, "set_blocks"), "tools must be a list"),
    (("bug", "x", None, None, {"lock_id": "secret"}), "unknown refs: lock_id"),
    (("bug", "x", None, None, {"build_id": True}), "refs.build_id"),
    (("bug", "x", None, None, None, "urgent"), "severity must be one of"),
])
def test_validate_rejects(args, message):
    with pytest.raises(FeedbackError, match=message):
        validate(*args)


def test_store_writes_one_file_per_note_and_prunes(tmp_path):
    store = FeedbackStore(tmp_path, keep=2)
    ids = [store.submit(validate("bug", f"note {n}"), now=1_000 + n) for n in range(3)]
    stored = notes(tmp_path)
    assert [n["id"] for n in stored] == ids[1:]
    assert stored[-1]["summary"] == "note 2" and stored[-1]["ts"].startswith("1970-01-01T00:16:42")
    assert "server_version" in stored[-1]
    assert not list(tmp_path.glob(".*.tmp"))


def test_store_rate_limit(tmp_path):
    store = FeedbackStore(tmp_path, rate_limit=2, rate_window_s=60)
    store.submit(validate("bug", "a"), now=0)
    store.submit(validate("bug", "b"), now=1)
    with pytest.raises(FeedbackError, match="Too much feedback"):
        store.submit(validate("bug", "c"), now=2)
    store.submit(validate("bug", "d"), now=61)
    assert [n["summary"] for n in notes(tmp_path)] == ["a", "b", "d"]


async def test_handler_saves_and_never_echoes_other_notes(tmp_path):
    result = await handle_send_feedback(None, kind="docs", summary="map_terrain contour units unclear",
                                        tools=["map_terrain"], severity="minor")
    assert not result.isError
    saved = notes(tmp_path / "feedback")
    assert len(saved) == 1 and saved[0]["id"] in text(result)
    second = await handle_send_feedback(None, kind="bug", summary="other")
    assert "map_terrain" not in text(second)


async def test_handler_reports_invalid_note(tmp_path):
    result = await handle_send_feedback(None, kind="bug")
    assert result.isError and "summary is required" in text(result)
    assert not (tmp_path / "feedback").exists()


async def test_handler_reports_unwritable_dir(tmp_path, monkeypatch):
    blocker = tmp_path / "file"
    blocker.write_text("")
    monkeypatch.setenv("FEEDBACK_DIR", str(blocker / "sub"))
    feedback.default_store.cache_clear()
    result = await handle_send_feedback(None, kind="bug", summary="x")
    assert result.isError and "not writable" in text(result)


async def call(server, name, arguments):
    async with create_connected_server_and_client_session(server.server) as client:
        return await client.call_tool(name, arguments)


async def test_tool_hidden_and_no_nudge_when_off(monkeypatch):
    monkeypatch.setenv("FEEDBACK_DIR", "")
    feedback.default_store.cache_clear()
    server = MinecraftMCPServer("http://unused")
    assert "send_feedback" not in {t.name for t in server.tool_schemas}
    monkeypatch.setattr(server_module, "get_handler", lambda name: AsyncMock(side_effect=RuntimeError("kaput")))
    assert feedback.NUDGE not in text(await call(server, "test_server_connection", {}))
    assert feedback.NUDGE not in text(format_error_response(status_error(500)))


async def test_nudge_on_unexpected_exception_only(monkeypatch):
    server = MinecraftMCPServer("http://unused")
    assert "send_feedback" in {t.name for t in server.tool_schemas}
    errors = {"test_server_connection": RuntimeError("kaput"), "get_players": status_error(400),
              "send_feedback": RuntimeError("kaput")}
    monkeypatch.setattr(server_module, "get_handler", lambda name: AsyncMock(side_effect=errors[name]))
    assert feedback.NUDGE in text(await call(server, "test_server_connection", {}))
    assert feedback.NUDGE not in text(await call(server, "get_players", {}))
    assert feedback.NUDGE not in text(await call(server, "send_feedback", {"kind": "bug", "summary": "x"}))
    assert feedback.NUDGE not in text(await call(server, "no_such_tool", {}))


def test_nudge_on_5xx_api_errors_only():
    assert feedback.NUDGE in text(format_error_response(status_error(500), "filling box"))
    assert feedback.NUDGE not in text(format_error_response(status_error(409), "filling box"))
    assert feedback.NUDGE not in text(format_error_response(ValueError("bad"), "filling box"))


def test_cli_list_show_export(tmp_path, capsys):
    store = FeedbackStore(tmp_path)
    first = store.submit(validate("bug", "undo lost blocks", "steps...", ["undo_build"], {"build_id": 7}, "blocker"),
                         now=1_767_225_600)   # 2026-01-01
    store.submit(validate("praise", "find_plot is great"), now=1_767_312_000)

    assert feedback.main(["--dir", str(tmp_path), "list", "--since", "2026-01-02"]) == 0
    out = capsys.readouterr().out
    assert "find_plot is great" in out and "undo lost blocks" not in out

    assert feedback.main(["--dir", str(tmp_path), "show", first]) == 0
    out = capsys.readouterr().out
    assert "# undo lost blocks" in out and "build_id: 7" in out and "steps..." in out

    assert feedback.main(["--dir", str(tmp_path), "export", "--tool", "undo_build"]) == 0
    out = capsys.readouterr().out
    assert "## Bug (1)" in out and "Praise" not in out

    assert feedback.main(["--dir", str(tmp_path), "show", "fb-missing"]) == 1
