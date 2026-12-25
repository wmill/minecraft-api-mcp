# Edit operations

World edits, prefabs, NBT placement, terrain smoothing, entities, fire, teleport,
messages, markers, reservations, and undo/redo register an operation before
dispatch. Responses include `X-Operation-Id`. Read-only queries and dry runs keep
their existing waiting behavior.

Edits which finish within the endpoint's wait window return their usual HTTP
status and JSON body. Otherwise the response is HTTP 202 with
`Location: /api/operations/{operation_id}` and a body such as:

```json
{"operation_id":"...","status":"queued","status_url":"/api/operations/..."}
```

Poll `GET /api/operations/{operation_id}`. Status is `queued`, `running`,
`succeeded`, `failed`, or `cancelled`. Terminal responses also include
`result_status` (the original HTTP status) and `result` (the original JSON body,
with reservation tokens redacted). A 202 response does not claim success.
Completion includes existing build recording and snapshot persistence. A failure
can still represent a partial world edit; preserve snapshot recovery markers.

Optional `Idempotency-Key` headers identify a logical mutation. An identical retry
reuses its operation. Reusing a key with a different method, path, canonical JSON
or multipart file/form payload, or area-lock context returns 409. Request object
field order and multipart boundary changes do not change identity. Keys must be
nonblank and at most 256 characters. Polling never exposes keys or request bodies,
and redacts reservation tokens unless the poller sends the operation's
`Idempotency-Key` header. A delayed reservation acquisition therefore obtains its
token by polling with its key (or by an identical keyed retry) within the
operation's lifetime; anyone else polling sees the redacted result.

Terminal records and their keys expire after one hour. The registry holds at most
10,000 records, never evicts active operations, and rejects new submissions with
503 when full. These guarantees last only within the current server process and
retention window. An unknown/expired operation returns 404: its outcome is unknown,
and that response must not trigger automatic resubmission.

MCP creates a key for each logical mutation, keeps it across a transport retry,
and polls (with that key) once per second for up to 120 seconds. After that it
returns a distinct `pending` result with its operation ID and instructions to use
`get_operation`, and remembers the key in process so `get_operation` can still
retrieve a reservation token.
Schematic and Starlark placement follow the same contract.

Shutdown closes admission and cancels callbacks that have not started. Cancelled
callbacks cannot mutate the world. Running edits retain their actual outcome.
Cleanup runs off the Minecraft server thread, lets background persistence settle,
waits at most ten seconds for owned workers, logs unresolved work, and then closes
PostgreSQL.

## Task queue removal

Queued build tasks (create, add, execute, replay, clone, translate, audit, preview) and
box fills were removed in favour of Starlark structures; the code is at git tag
`last-build-queue`. Builds they created stay in the database and still count in
location queries, surveys and plot searches. Builds still `IN_PROGRESS` and tasks still
`EXECUTING` from an older server are marked `FAILED` on startup.

## Size limits

Heightmaps are capped at 10,000 points and chunks at 64 blocks per dimension.
Block sets are capped at 4,096 cells, counting the array's enclosing box.
Dimensions must be positive and end coordinates must fit signed 32-bit coordinates.
Subtraction and volume checks cannot wrap; heightmaps accept reversed corners. Invalid
bounds fail before world access, dispatch, or allocation.
