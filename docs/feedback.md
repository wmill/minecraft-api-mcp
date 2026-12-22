# Agent feedback

Agents using the MCP tools can tell the operator what went wrong or what was hard with `send_feedback`. The
notes go into a write-only log. No tool reads them back, so one conversation's notes never reach another
agent's context. Only the operator reads them, with `minecraft-feedback`.

## The tool

`send_feedback(kind, summary, details?, tools?, severity?, refs?)`

| Field | Notes |
|---|---|
| `kind` | `bug`, `friction` (it worked, but was hard or confusing), `missing_feature`, `docs`, `praise` |
| `summary` | One line, at most 200 characters (whitespace collapsed) |
| `details` | At most 8,000 characters: what happened, what was expected, the workaround |
| `tools` | Up to 10 tool names the note is about |
| `severity` | `blocker`, `annoying`, `minor` |
| `refs` | `build_id`, `artifact_id`, `operation_id`, `schematic_id`, `library` (other keys are rejected, so a `lock_id` can't be stored by accident) |

The tool description asks agents not to report ordinary failures they fixed themselves, such as Starlark build
errors, lock conflicts or bad coordinates. The result is a receipt with the note id, telling the agent to carry
on with its task.

### Nudges

The feedback suggestion is appended only to unexpected errors:

- an exception that escaped a tool handler (`MinecraftMCPServer.call_tool`), unless it was an HTTP 4xx response,
- a 5xx response formatted by `format_error_response`.

Validation errors, 4xx responses, Starlark diagnostics and handler-formatted failures get no nudge.

## Storage

- One JSON file per note, `FEEDBACK_DIR/fb-{epoch_ms}-{pid}-{seq}.json`, written atomically. Each note adds
  `id`, `ts` (UTC ISO time) and `server_version`.
- The newest 5,000 notes are kept. Each MCP process accepts at most 60 notes an hour, so a looping agent can't
  push out the rest.
- No conversation identity is recorded. The Docker MCP runs streamable HTTP in stateless mode, so calls can't be
  tied to a session. Use the note's timestamp with spy mode to see the surrounding calls.
- `FEEDBACK_DIR` defaults to `feedback-data/` at the repository root (git-ignored). Set it empty to turn
  feedback off: `send_feedback` is then left out of the tool list and no nudges are added.
- In Docker the `mcp` service writes to the `feedback_data` volume at `/feedback`
  (`FEEDBACK_DIR=${FEEDBACK_DIR-/feedback}`).

## Reading the log

```bash
cd mcp
uv run minecraft-feedback list                          # one line per note, oldest first
uv run minecraft-feedback list --since 2026-12-01 --kind bug --tool place_many
uv run minecraft-feedback show fb-1766400000000-12-0000  # one note in full
uv run minecraft-feedback export --since 2026-12-01 > feedback.md   # Markdown grouped by kind

# Docker
docker compose exec mcp uv run minecraft-feedback export
```

`--dir` overrides `FEEDBACK_DIR`. The log is read-only: there is no triage state, so delete or archive files
by hand if you want to clear it.
