"""
Agent feedback: a write-only log of notes agents send with ``send_feedback``.

Each note is one JSON file in ``FEEDBACK_DIR``, written atomically. No tool reads them back:
notes stay out of other agents' context, and only the operator reads them with
``uv run minecraft-feedback``. See docs/feedback.md.
"""

from __future__ import annotations

import argparse
import itertools
import json
import os
import sys
import time
from collections import deque
from datetime import datetime, timezone
from functools import lru_cache
from importlib import metadata
from pathlib import Path
from typing import Any

KINDS = ("bug", "friction", "missing_feature", "docs", "praise")
SEVERITIES = ("blocker", "annoying", "minor")
REF_KEYS = ("build_id", "artifact_id", "operation_id", "schematic_id", "library")

MAX_SUMMARY_CHARS = 200
MAX_DETAILS_CHARS = 8000
MAX_TOOLS = 10
MAX_REF_CHARS = 200
KEEP_NOTES = 5000
RATE_LIMIT = 60            # notes per process per RATE_WINDOW_S
RATE_WINDOW_S = 3600

# Appended to unexpected errors (unhandled exceptions, 5xx responses), not to ordinary build failures.
NUDGE = ("If this error looks like a bug in the tools rather than a problem with your request, "
         "you can report it with send_feedback.")


def unexpected(tool: str, error: BaseException, known_tools: set[str] | frozenset[str]) -> bool:
    """Whether an exception that escaped a tool handler deserves the feedback nudge.

    Unknown tools, send_feedback itself and HTTP 4xx responses (a problem with the request) don't.
    """
    if tool == "send_feedback" or tool not in known_tools:
        return False
    response = getattr(error, "response", None)
    status = getattr(response, "status_code", None)
    return not (isinstance(status, int) and 400 <= status < 500)


class FeedbackError(ValueError):
    """The note was rejected (invalid, rate limited or not writable); the message is for the agent."""


def _version() -> str:
    try:
        return metadata.version("minecraft-mcp")
    except metadata.PackageNotFoundError:
        return "unknown"


def validate(kind: Any, summary: Any, details: Any = None, tools: Any = None, refs: Any = None,
             severity: Any = None) -> dict[str, Any]:
    """Check a note's fields and return the stored form. Raises FeedbackError with an agent-facing message."""
    if kind not in KINDS:
        raise FeedbackError(f"kind must be one of: {', '.join(KINDS)}")
    if not isinstance(summary, str) or not summary.strip():
        raise FeedbackError("summary is required: one line saying what the note is about")
    summary = " ".join(summary.split())
    if len(summary) > MAX_SUMMARY_CHARS:
        raise FeedbackError(f"summary is {len(summary)} characters; keep it under {MAX_SUMMARY_CHARS} "
                            "and put the rest in details")
    if details is not None and not isinstance(details, str):
        raise FeedbackError("details must be a string")
    details = (details or "").strip()
    if len(details) > MAX_DETAILS_CHARS:
        raise FeedbackError(f"details is {len(details)} characters; keep it under {MAX_DETAILS_CHARS}")
    if severity is not None and severity not in SEVERITIES:
        raise FeedbackError(f"severity must be one of: {', '.join(SEVERITIES)}")
    if tools is None:
        tools = []
    if not isinstance(tools, list) or not all(isinstance(t, str) and t for t in tools):
        raise FeedbackError("tools must be a list of tool names")
    if len(tools) > MAX_TOOLS:
        raise FeedbackError(f"list at most {MAX_TOOLS} tools")
    refs = refs or {}
    if not isinstance(refs, dict):
        raise FeedbackError("refs must be an object")
    unknown = sorted(set(refs) - set(REF_KEYS))
    if unknown:
        raise FeedbackError(f"unknown refs: {', '.join(unknown)}; allowed: {', '.join(REF_KEYS)}")
    clean_refs = {}
    for key, value in refs.items():
        if value is None:
            continue
        if not isinstance(value, (str, int)) or isinstance(value, bool) or len(str(value)) > MAX_REF_CHARS:
            raise FeedbackError(f"refs.{key} must be a short string or number")
        clean_refs[key] = value
    return {"kind": kind, "severity": severity, "summary": summary, "details": details,
            "tools": list(dict.fromkeys(tools)), "refs": clean_refs}


class FeedbackStore:
    """Writes notes into a directory, keeping the newest KEEP_NOTES."""

    def __init__(self, directory: str | os.PathLike[str], keep: int = KEEP_NOTES,
                 rate_limit: int = RATE_LIMIT, rate_window_s: float = RATE_WINDOW_S):
        self.dir = Path(directory)
        self.keep = keep
        self.rate_limit = rate_limit
        self.rate_window_s = rate_window_s
        self.pid = os.getpid()
        self._seq = itertools.count()
        self._recent: deque[float] = deque()

    def submit(self, note: dict[str, Any], now: float | None = None) -> str:
        """Store a validated note and return its id."""
        now = time.time() if now is None else now
        while self._recent and now - self._recent[0] > self.rate_window_s:
            self._recent.popleft()
        if len(self._recent) >= self.rate_limit:
            raise FeedbackError("Too much feedback from this server in the last hour; the note was not saved. "
                                "Carry on with the task.")
        note_id = f"fb-{int(now * 1000):013d}-{self.pid}-{next(self._seq):04d}"
        record = {"id": note_id, "ts": datetime.fromtimestamp(now, timezone.utc).isoformat(timespec="seconds"),
                  **note, "server_version": _version()}
        try:
            self.dir.mkdir(parents=True, exist_ok=True)
            tmp = self.dir / f".{note_id}.tmp"
            tmp.write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self.dir / f"{note_id}.json")
        except OSError as exc:
            print(f"feedback: cannot write {self.dir}: {exc}", file=sys.stderr)
            raise FeedbackError("The feedback log is not writable on this server; the note was not saved.") from exc
        self._recent.append(now)
        self._prune()
        return note_id

    def _prune(self) -> None:
        try:
            notes = sorted(self.dir.glob("fb-*.json"))
            for path in notes[:-self.keep] if len(notes) > self.keep else []:
                path.unlink(missing_ok=True)
        except OSError as exc:
            print(f"feedback: prune failed: {exc}", file=sys.stderr)


@lru_cache(maxsize=1)
def default_store() -> FeedbackStore | None:
    """The store for the configured FEEDBACK_DIR, or None when feedback is turned off."""
    from .config import load_config
    directory = load_config().feedback_dir
    return FeedbackStore(directory) if directory else None


# --- operator CLI (uv run minecraft-feedback) -------------------------------------------------

def load_notes(directory: str | os.PathLike[str]) -> list[dict[str, Any]]:
    notes = []
    for path in sorted(Path(directory).glob("fb-*.json")):
        try:
            notes.append(json.loads(path.read_text(encoding="utf-8")))
        except (OSError, json.JSONDecodeError) as exc:
            print(f"skipping {path.name}: {exc}", file=sys.stderr)
    return notes


def filter_notes(notes: list[dict[str, Any]], since: str | None = None, kind: str | None = None,
                 tool: str | None = None) -> list[dict[str, Any]]:
    out = notes
    if since:
        out = [n for n in out if str(n.get("ts", "")) >= since]
    if kind:
        out = [n for n in out if n.get("kind") == kind]
    if tool:
        out = [n for n in out if tool in (n.get("tools") or [])]
    return out


def _line(note: dict[str, Any]) -> str:
    severity = f" [{note['severity']}]" if note.get("severity") else ""
    tools = f" ({', '.join(note['tools'])})" if note.get("tools") else ""
    return f"{note.get('ts', '?')[:16]}  {note.get('kind', '?'):<15}{severity} {note.get('summary', '')}{tools}"


def _body(note: dict[str, Any]) -> list[str]:
    lines = []
    if note.get("severity"):
        lines.append(f"- Severity: {note['severity']}")
    if note.get("tools"):
        lines.append(f"- Tools: {', '.join(note['tools'])}")
    for key, value in (note.get("refs") or {}).items():
        lines.append(f"- {key}: {value}")
    lines.append(f"- Id: {note.get('id')} · {note.get('ts')} · server {note.get('server_version', '?')}")
    if note.get("details"):
        lines += ["", note["details"]]
    return lines


def render_markdown(notes: list[dict[str, Any]]) -> str:
    """Notes grouped by kind, newest first, as Markdown."""
    lines = ["# Agent feedback", "", f"{len(notes)} notes."]
    for kind in KINDS:
        group = [n for n in notes if n.get("kind") == kind]
        if not group:
            continue
        lines += ["", f"## {kind.replace('_', ' ').capitalize()} ({len(group)})"]
        for note in reversed(group):
            lines += ["", f"### {note.get('summary', '')}", ""] + _body(note)
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read the agent feedback log (send_feedback notes)")
    parser.add_argument("--dir", default=None, help="Feedback directory (default: FEEDBACK_DIR)")
    sub = parser.add_subparsers(dest="command", required=True)
    for name, help_text in (("list", "one line per note, oldest first"),
                            ("export", "Markdown grouped by kind, newest first")):
        cmd = sub.add_parser(name, help=help_text)
        cmd.add_argument("--since", help="ISO date or time, e.g. 2026-12-01")
        cmd.add_argument("--kind", choices=KINDS)
        cmd.add_argument("--tool", help="only notes that list this tool")
    show = sub.add_parser("show", help="print one note in full")
    show.add_argument("id")
    args = parser.parse_args(argv)

    directory = args.dir
    if directory is None:
        from .config import load_config
        directory = load_config().feedback_dir
    if not directory:
        print("Feedback is off: set FEEDBACK_DIR or pass --dir", file=sys.stderr)
        return 1

    notes = load_notes(directory)
    if args.command == "show":
        match = [n for n in notes if n.get("id") == args.id]
        if not match:
            print(f"No note {args.id} in {directory}", file=sys.stderr)
            return 1
        print("\n".join([f"# {match[0].get('summary', '')}", "", f"- Kind: {match[0].get('kind')}"]
                        + _body(match[0])))
        return 0
    notes = filter_notes(notes, args.since, args.kind, args.tool)
    if args.command == "list":
        for note in notes:
            print(f"{note.get('id')}  {_line(note)}")
        print(f"{len(notes)} notes", file=sys.stderr)
    else:
        print(render_markdown(notes), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
