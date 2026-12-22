"""send_feedback: store an agent's note about the tools in the write-only feedback log."""

from typing import Any

from mcp.types import CallToolResult, TextContent

from .. import feedback


def _text(text: str, error: bool = False) -> CallToolResult:
    return CallToolResult(content=[TextContent(type="text", text=text)], isError=error)


async def handle_send_feedback(api_client, kind: Any = None, summary: Any = None, details: Any = None,
                               tools: Any = None, refs: Any = None, severity: Any = None,
                               **arguments) -> CallToolResult:
    store = feedback.default_store()
    if store is None:
        return _text("Feedback is turned off on this server; the note was not saved.", error=True)
    try:
        note = feedback.validate(kind, summary, details, tools, refs, severity)
        note_id = store.submit(note)
    except feedback.FeedbackError as exc:
        return _text(f"❌ {exc}", error=True)
    return _text(f"Thanks, feedback saved as {note_id}. The operator reads these; no reply will come "
                 "in this conversation, so carry on with your task.")
