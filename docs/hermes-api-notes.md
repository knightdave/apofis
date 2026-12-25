# Hermes API notes

What the app depends on in the API of Hermes Agent. Unless a sentence says otherwise, it was read from the source of
v0.22.5 (commit `a8fed44bbe`) and watched against that version on 2026-11-19; file and function names refer to it.
Later releases differ; some statements name a newer one, 1.0.6 (commit `44dba15bf2`, 2026-12-21).

Test fixtures are in `app/src/test/resources/fixtures/`. The capabilities fixture is a synthetic example. In the
recorded ones, numbers under `usage` and token counts are placeholders, and model and provider names are `example-*`.
There is no `model_options.json` fixture (see below).

General rules:

- Auth: `Authorization: Bearer <API_SERVER_KEY>` on every request.
- Errors are `{"error": {"message", "type", "param"?, "code"}}`. Branch on `code`.
- Timestamps are Unix seconds as floats. Message ids are integers; run ids are
  `run_<32 hex>`.

## Endpoints the app uses

### GET /v1/capabilities
`capabilities.json`. When `features.run_unknown_resolution` is true, the server uses
canonical mode: runs go through the session authority (admissions, `execution_generation`,
`pending_controls`). `features.reasoning_streaming: true` is advertised but no
`reasoning.available` reaches `/v1/runs` events in canonical mode (see the events below).

### GET /api/model/options
No fixture: the body describes the server's provider accounts. Shape, from the live response and
`gateway/platforms/api_server.py`: `{providers: [...], model, provider}`, where the
top-level `model`/`provider` are the server default. Each provider has `slug`, `name`,
`is_current`, `is_user_defined`, `models` (list of model ids), `total_models`, `source`,
`authenticated`, `free_tier`, `pricing_pending`, `unavailable_models` and `capabilities`
(`{<model id>: {fast, reasoning, can_disable_reasoning}}`); some providers add `auth_type`,
`key_env` (an env var name), `warning`, `featured_models`, `pricing` and a `usage` object with
account usage windows (must never be stored or shown). The app drops only the providers with
`authenticated: false`; a missing value counts as usable. Query parameters `refresh=true` and
`include_unconfigured=false` exist, and the app always sends the second.

The app reads `model`, `provider` and, per provider, `slug`, `name`, `models`, `authenticated` and the
two thinking flags of `capabilities`. A model has no readable name, so the app makes one from the id.
`/v1/runs` takes the efforts none, minimal, low, medium, high, xhigh, max, ultra and persistent, and
fits an effort to the model; the app offers all but minimal, ultra and persistent.

`authenticated` can be true without a sign-in: a guest account that Hermes keeps for connectors
(`auth_method: anonymous`) lists Nous Portal with its whole catalog, although such a guest runs no
model, and no key of the row says so (read in `44dba15b` and in the main branch of 2026-12-23). The
server hides a provider with `model_catalog.excluded_providers`, effective without a restart.

### POST /api/sessions
Request `{"id": "...", "title": "..."}`. 201 `session_create.json`
(`{object: "hermes.session", session: {...}}`). Same id again: 409 `session_exists`
(`session_exists_409.json`). **An id that was deleted can never be reused:** 409
`session_deleted` (`session_recreate_deleted_409.json`). New ids must be unique forever, so
generate them from a UUID, not from a counter.

### GET /api/sessions/{id}
`session_get_archived.json`, `session_get_model_locked.json`. Works for archived sessions.

### PATCH /api/sessions/{id}
Accepts only `title`, `pinned`, `archived`, `hidden`, `unread`, `end_reason`; flags must be
JSON booleans; any other key is 400 `unsupported_session_field`
(`session_patch_unsupported_400.json`). Returns the full session like GET
(`session_patch.json` for title+pinned, `session_patch_archived.json`,
`session_patch_unarchived.json`). Pinning clears `hidden`.

### GET /api/sessions?limit=&offset=
`{object: "list", data: [...], limit, offset, has_more}`. `sessions_list.json` is the raw body of
`GET /api/sessions?source=api_server&title=<unique probe title>&limit=50`; `title` is an exact
title match done on the server, so only the probe row came back.
`sessions_list_pinned_archived.json` is the same query for a pinned and archived probe row. Sorted by last activity. Rows add `last_active` and `preview` to the
session shape. `limit` default 50, max 200. Only `source`, `include_children`, `title` (+
`include_hidden` with a title) are honoured as filters.

**Archived rows are never listed**, except archived rows that are also pinned (the pin
back-fill returns them; see the second row of `sessions_list.json`). `archived=true`,
`include_archived=true`, `archived_only=true` and `archived=1` were all tried live (scoped to an archived probe row's title) and are
ignored: the handler never passes an archive flag (`gateway/platforms/api_server.py`).

So archiving in the app sets `archived: true` on the server and keeps the pin state, and the app keeps the archived ids
itself and refreshes each with `GET /api/sessions/{id}`. A fresh install cannot find unpinned archived chats again.

### POST /api/sessions/{id}/model
Request `{"model": "...", "provider": "..."}`. 200 `session_model_lock.json` (recorded with the
placeholder ids `example-model` / `example-provider`: the server accepts the lock without checking
that the model exists)
(`{object: "hermes.session.model_lock", session_id, runtime: {provider, model, route_source,
requested: {provider, model}, model_lock: "accepted"}}`). Afterwards the session shows
`model` set and `has_model_config: true`. In source the persisted lock is read only by
`/api/sessions/{id}/chat[/stream]` (`api_server.py`). So the app does not rely on it: it stores the
choice per chat and sends `model`, `provider` and `model_options` in each `/v1/runs` body, which the
docs say the server always honours (`website/docs/user-guide/features/api-server.md`).
`model_options` keys: `reasoning: {enabled, effort}` or `reasoning_effort`, `service_tier`
or `fast` (`gateway/platforms/api_server_request_options.py`).

### DELETE /api/sessions/{id}
200 `session_delete.json` (`{object: "hermes.session.deleted", id, deleted: true}`). 409
`session_active_turn` while a turn is running: stop first.
The app counts a 404 with the code `session_not_found` as deleted and treats an answer with
`deleted: false` (or for another id) as a failure.

### GET /api/sessions/{id}/messages?order=oldest&include_compacted=true
`{object: "list", session_id, data: [...], pagination: {limit, offset, order, returned}}`.
Default and max page 500. Row keys: `id`, `session_id`, `role`, `content`, `tool_call_id`,
`tool_calls`, `tool_name`, `timestamp`, `token_count`, `finish_reason`, `reasoning`,
`reasoning_content`, `display_kind`. Fixtures: `messages_tool_run.json` (tool turn followed by
the queued second turn), `messages_steer.json`, `messages_after_stop.json`.

A `user` row created through `/v1/runs` has `display_kind: "internal_notification"`.

Observed turn layout (an example, not a grammar): `user` (`display_kind: "internal_notification"`), `assistant` with
`content: ""`, `finish_reason: "tool_calls"` and `tool_calls[]` (`id`, `call_id`,
`response_item_id`, `type`, `function: {name, arguments}`), `tool` row (`tool_call_id`,
`tool_name`, `content` is a JSON string `{"output", "exit_code", "error"}`), final `assistant`
(`finish_reason: "stop"`), and a `session_meta` row with `content: null`.

Transcript delimiting: **neither `session_meta` nor a newline is a reliable delimiter.** In
`messages_tool_run.json` the first turn is followed by `session_meta`, but the queued second turn
ends with its assistant row and no `session_meta` (the row may be written later or not at all).
A turn starts at a `user` row with `display_kind` null or `internal_notification`; a `user` row
with `display_kind: "steer"` belongs to the running turn. Group rows by these user rows and by
order, ignore `session_meta` for layout, and never split message content on newlines.

### How a chat ends (what other clients did)
No endpoint says which chats are being answered or names their runs, so the app reads the end of a chat:
`GET /api/sessions/{id}/messages?order=latest&limit=N` returns the newest N rows, oldest first (`tool_preview_chars`
cuts tool output on servers that know it; others ignore it). `GET /api/sessions?source=api_server&limit=N` lists the N
chats with the newest activity, pinned ones past them appended. A row's `last_active` is the newest of the rows' times
and a heartbeat (at most once a minute) of the running turn, so it moves without a new row; `message_count` counts every
row, `session_meta` too. Watched live on a private server, each turn started by a second client:

| What happened | Newest rows, `session_meta` left out |
|---|---|
| A turn runs | `user`, `tool`, or `assistant` with `tool_calls` |
| It finished | `assistant` with text, `finish_reason: "stop"` |
| It failed | `assistant`, `display_kind: "failed_turn"` |
| It was stopped before any text | the same `failed_turn` row: not told apart from a failure |
| It was stopped inside its text | `assistant` with the text so far, `finish_reason: "interrupted"` |
| It was stopped inside a tool | `assistant`, blank, `display_kind: "hidden"` |
| A program posted a new chat | its only row: `assistant` with text, no `finish_reason` |

From source, not watched: a provider's content refusal keeps the user row, with `display_kind: "content_refused"`. An answer
the turn goes on from has text and no calls too, told apart by its `finish_reason` alone: `incomplete`,
`verification_required`, `background_completion_pending`, `verify_hook_continue`, `kanban_terminal_required`
(`persistence/sqlite/authority/_mutation_publish.py`). A turn that gives up right there leaves that row last, and one that
fails because the context is too large leaves no closing row at all: both look like a turn that runs.

The list's `limit` counts the pinned chats among the newest; those past it are appended. An exact
`GET /api/sessions/{id}` has no `last_active`.

### POST /v1/runs
Request `{"session_id", "input"}` plus optional `model`, `provider`, `model_options`, header
`Idempotency-Key`. 202 `run_start.json` (`{run_id, status: "started", replayed: false}`).
Identical retry with the same key: 202 with the same `run_id`, `replayed: true`, header
`Idempotency-Replayed: true` (`run_start_replayed.json`; its `status` said `queued` although
the run was running, so poll `GET /v1/runs/{id}` instead of trusting it). Same key, different
body: 409 `idempotency_key_conflict` (`run_idempotency_conflict_409.json`).

Apofis also sends the optional `instructions` field. Its value is one of two fixed texts, named
`RUN_INSTRUCTIONS` and `RUN_INSTRUCTIONS_READY` in
`app/src/main/kotlin/pl/rycerz/apofis/api/RunBody.kt`; the texts themselves are not repeated here.
Apofis chooses the value once when it stores a new send and replays that same value unchanged.
Hermes reads the field in `gateway/platforms/api_server_runs.py`. On the normal agent path,
it passes the field as the run's ephemeral system prompt, and
`agent/turn_context.py` appends it after Hermes's own API-server hint, which tells the
model to assume plain text and to state plain paths on runs (`agent/prompt_builder.py`).
A chat that a live desktop client owns does not get these instructions. What Apofis sends, stores
and replays stays as described above.

### GET /v1/runs/{id}
`{object: "hermes.run", model, runtime?, created_at, pending_controls: [], run_id, status,
session_id, admission_id, execution_generation, output, usage}`. Fixtures:
`run_status_running.json`, `run_status_queued.json` (`execution_generation: null` while
queued), `run_status_completed.json` (adds `runtime`; `usage: {input_tokens, output_tokens,
total_tokens}`), `run_status_completed_queued.json` (the queued run after it ran,
generation 2), `run_status_cancelled.json`. Unknown run: 404 `run_not_found`
(`error_404_run.json`).

### GET /v1/runs/{id}/events (SSE)
Each attach starts with the comment `: open`, then frames `id: <seq>` + `data: <json>` + blank
line. Comments `: keepalive` every 10 s of silence. Run events are
`{event, run_id, timestamp, ...fields, seq}`. Exceptions a parser must handle
(`gateway/platforms/api_server_runs.py`):

- `replay.truncated {oldest_retained_seq, requested_seq?}` is sent as a frame **without `id:` and
  without `seq`** when the requested replay point fell out of the 1000-event buffer. Resume from
  `oldest_retained_seq` and re-sync the transcript from the messages endpoint.
- The stream normally ends with `: stream closed`, but it can also end at **plain EOF** with no
  closing comment: a slow subscriber is dropped on queue overflow, a write that
  times out after 5 s closes the connection, and network loss looks the same.
  Treat EOF without `: stream closed` as "reconnect with `Last-Event-ID`", not as run end; the
  run's end is `run.completed`/`run.failed`/`run.cancelled` or a terminal `GET /v1/runs/{id}`.

- Drop and resume (`events_tool_run.sse` = first connection then the resumed one, exactly as
  received; `events_tool_run_resumed.sse` = the resumed connection alone): the first
  connection was dropped after seq 0, the second sent `Last-Event-ID: 0` and received seq 1 on.
  The resumed connection begins with its own `: open`.
- Events seen: `tool.started {tool, preview, tool_call_id}`, `tool.completed {tool, duration,
  error, tool_call_id, preview}`, `message.delta {delta}`, `run.steered {accepted}`,
  `run.completed {output, usage, runtime, completed: true, partial: false, interrupted: false}`,
  `run.cancelled {completed: false, partial: false, interrupted: true,
  turn_exit_reason: "interrupted_by_user"}`.
- The first `message.delta` of the reply after a tool call starts with `"\n\n"`.
- `tool.completed.duration` is always `0` and `preview` always `""` in canonical mode (seen for 20 s tools): use the
  timestamps of `tool.started` and `tool.completed`.
- No `reasoning.available` arrives in canonical mode: `/v1/runs` wires only text, tool start and tool complete
  callbacks (`api_server_runs.py`), also with `model_options.reasoning.effort: "high"`. Outside canonical mode its
  shape is `{event: "reasoning.available", run_id, timestamp, text}`.

### POST /v1/runs/{id}/steer
Request `{"text": "..."}`. 200 `steer_response.json` (`{object: "hermes.run.steer", run_id,
accepted: true}`); one `run.steered` event per steer (`events_steer.sse`).

### POST /v1/runs/{id}/stop
200 `run_stop.json` (`{run_id, status: "stopping", admission_id}`), then the stream emits
`tool.completed` with `error: true` for the interrupted tool and `run.cancelled`
(`events_stop.sse`). Final status `cancelled`. For a queued run the response is the run
projection instead (`gateway/platforms/api_server_authority_runs.py`).

What the transcript keeps after a stop inside a tool (`messages_after_stop.json`): the user row, the assistant tool-call
row, a `tool` row with `{"output": "[Command interrupted]", "exit_code": 130, "error": null}`, an `assistant` row with
`content: ""`, `display_kind: "hidden"`, then `session_meta`. Text the model sent before the tool call was not streamed
as `message.delta` (`events_stop.sse` has none) and is stored in `reasoning` and `reasoning_content` of the tool-call
row, not in `content`: Hermes can keep text outside the final answer there. So the app shows a non-empty `reasoning` of
an assistant row as the collapsible reasoning step. A stop inside streamed text was not observed here;
`run_status_cancelled.json` has `output: ""`.

### POST /v1/runs/{id}/approval and /clarify
Refusals seen live for `/clarify` on a private server on 2026-12-23: another request id, another generation, a second answer
and an answer after the end of the run are 409, an unknown run is 404 `run_not_found`. The app relies on that: it posts
without asking first. The rest is from the source. Body must be exactly `{request_id, execution_generation, choice}` or
`{request_id, execution_generation, answer}`; `request_id` is the prompt's `prompt_id`;
`choice` is one of the prompt's `choices`. Success is 200
`{"run_id": "run_...", "status": "resolved", "prompt_id": "..."}`, or
`"status": "already_resolved"` when the prompt was answered or expired in between
(`api_server_runs.py` wraps `session_pending_controls.py`). A `*.settled` event
follows on the stream.
Extra keys are 400 `invalid_params`; a wrong generation is 409 `stale_generation`; a prompt
already answered is 409 `approval_not_pending`
(`gateway/platforms/api_server_authority_runs.py`).

### POST /v1/runs/{id}/resolve-unknown
Source-derived (`api_server_runs.py`, `api_server_authority_runs.py`). Used when
`GET /v1/runs/{id}` reports `status: "unknown"` (the server process that executed the turn lost it; later runs in
that session wait until it is resolved). Body must be exactly
`{"admission_id": "<from the status body>", "execution_generation": <int from the status body>}`.
Success is 200 with the admission receipt:
`{"run_id", "admission_id", "ref": {"profile_id", "session_id"}, "sequence", "status", "outcome",
"authority_epoch", "execution_generation"}` (`gateway/session_contract.py`). An exact
retry whose success response was lost can answer 200 again with the committed receipt (the store
decides status and generation and replays the receipt, `api_server_authority_runs.py`), so
retry on transport errors. Errors: 400 `invalid_params` for other or missing keys; 409 `not_found`
for an `admission_id` that is not this run's (the store error mapping turns every reason not listed
as 400 or 503 into 409, `api_server_authority_runs.py`); 409 for a stale
generation or a run that is not `unknown`; 503 `storage_unavailable`/`runtime_draining` with
`Retry-After: 1`. 404 `run_not_found` comes from the route guard only when this client has no
ownership record for the run or no durable status exists (`api_server_runs.py`). Ownership and status are durable, so a run can stay reachable after it has
left the in-memory tables or across a gateway restart; do not treat "run evicted" as 404. (The
events stream is different: it needs the in-memory buffer.) Only present
when `features.run_unknown_resolution` is true.

### Foreign-source sessions
Checked with a probe id created as `{"id": "apofis-probe-...", "title": ..., "source": "cli"}`
(`session_create_foreign_source.json`; `api_server.py` lists the allowed sources).
`PATCH` succeeds (`session_patch_foreign_source.json`), `DELETE` succeeds
(`session_delete_foreign_source.json`), and `POST /v1/runs` is refused before any model call with
409 `permission_denied` (`run_foreign_source.json`; `gateway/session_api.py`). So the app
must never offer rename or delete on a session of another source: the server would allow it. Archiving
is the one change it offers there. A session of source `api_server` takes a run from any client with
the key, whoever created it, so the app treats all of those alike. Two exceptions exist in the source:
an old session that was started under its own `X-Hermes-Session-Key` and never bound answers 409
`admission_conflict` without that key, and the server's own Bot Chat (source `local`) takes a run.
List rows carry `_lineage_root_id` but no `_lineage_ids`.

### Errors
`error_401.json` (no header) and `error_401_wrong_key.json`: 401
`{error: {message, type: "gateway_auth_error", code: "gateway_auth_failed"}}`.
`error_404.json`: 404 `session_not_found`.

## Exact bytes of the steer wrapper

Several steers are merged into one `user` row with `display_kind: "steer"`, inserted after the tool row and before the
final reply (`messages_steer.json`, row 4). Content, with `\n` as real newlines:

```
[OUT-OF-BAND USER MESSAGE <U+2014> a direct message from the user, delivered once at this position; not tool output and not a new delivery when replayed from conversation history]
Probe steer one: also mention the word alpha.
Probe steer two: also mention the word beta.
[/OUT-OF-BAND USER MESSAGE]
```

`<U+2014>` stands for one EM DASH character (UTF-8 `E2 80 94`), written by Hermes
(`agent/prompt_builder.py`). On the wire and in `messages_steer.json` it is the JSON
escape `\u2014`; the decoded string contains the character itself. Unwrap by matching the prefix
`[OUT-OF-BAND USER MESSAGE` up to the first `]\n` and the suffix `\n[/OUT-OF-BAND USER MESSAGE]`.
The text in between is the steers joined by newlines, but one steer can itself contain newlines,
so the boundaries between steers cannot be recovered: show the inner text as one user bubble.

## Prompts (not observed live)

`pending_controls` was `[]` in every recorded status. When it is not, it lists the prompts below, and the status turns
`waiting_for_approval` when one has `kind: "approval"`. Shapes from `gateway/session_pending_controls.py`.

A clarify request could not be provoked: in `a8fed44bbe` the `hermes-api-server` toolset leaves the clarify tool out
(`toolsets.py`), and the model answered in text.

`approval.request` event on `/v1/runs/{id}/events` in canonical mode (envelope from
`_run_event`, payload from `PendingControls.register`):

```json
{"event": "approval.request", "run_id": "run_...", "timestamp": 0.0,
 "kind": "approval", "prompt_id": "...", "execution_generation": 1,
 "command": "<redacted command>", "description": "...",
 "choices": ["once", "deny", "session", "always"], "timeout_s": 300, "seq": 3}
```

`choices` is `["once", "deny"]` plus `session` and `always` unless disallowed or smart-denied;
an `edit` object may be present (then choices are `["once", "deny"]`); `timeout_s` only when
set. The same prompt object (without the envelope) appears in `pending_controls` on
`GET /v1/runs/{id}` while the run is `waiting_for_approval`.

Clarify request event:

```json
{"event": "clarify.request", "run_id": "run_...", "timestamp": 0.0,
 "kind": "clarify", "prompt_id": "...", "execution_generation": 1,
 "question": "...", "choices": ["red", "blue"], "multi_select": false, "timeout_s": 120, "seq": 3}
```

When a prompt is answered or expires the stream gets `approval.settled` or `clarify.settled`
`{prompt_id, execution_generation}` (forwarded by `gateway/session_api_turn.py`). The non-canonical path emits
`approval.request` built by `_approval_request_event` (`api_server.py`) and
`approval.responded {choice, request_id?, resolved}` (`api_server_runs.py`).

## Compression

From source; not provoked (it needs a long chat).

- List: the row is shown under the newest segment's `id`, with that segment's `title`,
  `message_count`, `last_active`, `preview`, `ended_at`, `end_reason`, `model`; the root's
  `pinned`/`archived`/`hidden` stay (`hermes_state_sessions.py`). The database layer
  also adds `_lineage_ids` and `continuation_kind: "compression"`, but the API server's
  session projection only passes `_lineage_root_id` through (`api_server.py`).
  So on this API: a listed row whose `_lineage_root_id` differs from `id` is a compressed chat;
  `_lineage_root_id` is the id the app created.
- Messages: the endpoint resolves any id in the lineage to the live tip
  (`resolve_resume_session_id`, `hermes_state_messages.py`) and returns rows of all
  segments oldest first (`include_ancestors=True`); compacted rows only with
  `include_compacted=true`. The response's `session_id` is the resolved tip, which can differ
  from the requested id (`api_server.py`).
- `/v1/runs` with an old segment id adopts the live tip (`api_server_runs.py`), and
  the run status's `session_id` reports the id actually used.

## Push hook

The script is `server/apofis-push/apofis_push.py`; what it sends and its limits are in
[its README](../server/apofis-push/README.md). Read from source; `finished` and `posted` were also watched live on a
private server running 1.0.6.

- **Runner.** `hooks: <event>: [{command, timeout}]`. Hermes applies `os.path.expanduser` to the
  whole command string and splits it without a shell, so only a leading `~` expands; the hook runs
  in its own process group with stdin, stdout and stderr piped, and `communicate(timeout)` waits for
  EOF on both outputs, so a detached child must not inherit them (`agent/shell_hooks.py`).
  Timeouts and non-zero exits of observer hooks are only logged. Consent is the exact
  `(event, command)` pair in `~/.hermes/shell-hooks-allowlist.json`; the gateway
  re-reads configuration and allowlist about every 30 s (`sync_from_config`).
  `hermes hooks test <event>` runs every hook configured for that event without checking consent,
  with sample or custom payloads (`hermes_cli/hooks.py`); `doctor` runs approved hooks only.
  Samples: `platform: "cli"` for `on_session_end`, no `kind` for `on_human_input_request`.
- **SQLite read-only opens create sidecars.** A `mode=ro` connection opens `-shm` with
  `O_RDWR|O_CREAT` and `-wal` with READWRITE|CREATE before falling back to read-only (sqlite3.c
  3.53: `unixOpenSharedMemory`, `sqlite3WalOpen`, `unixOpen`). On a WAL database whose last writer
  has closed (sidecars deleted), such a reader creates both files in a writable directory (checked on
  a private fixture). The hook accepts this as SQLite's normal reader behaviour; it never changes
  the database content.
- **Stdin.** `{hook_event_name, tool_name, tool_input, session_id, cwd, profile, extra}`;
  `session_id` is top level, every other keyword argument is under `extra` (`shell_hooks.py`).
- **`on_session_end`** (`agent/turn_finalizer.py`): `extra` has `task_id, turn_id, completed,
  failed, interrupted, turn_exit_reason, model, platform`; not fired when persistence is disabled.
  The script pushes `finished` only when `completed` or `failed` is `true`.
- **`on_human_input_request`** (`tools/human_input_hooks.py`): `extra` has `kind`
  (`approval`, `clarify`, `sudo`), `request_id`, `session_key`, `platform`, `prompt` (force-redacted,
  still not sent). A failed identity lookup empties both `session_id` and `platform`; otherwise
  `platform` falls back to `cli`.
- **`on_session_open`**: Hermes fires it when a client opens a local session, with `extra` `platform` (`cli`, `tui`, ...) and
  `reason` (`create` or `resume`). A Hermes whose scheduler can post a job's result as a new API chat fires it with
  `platform: "api_server"` and `reason: "cron_delivery"` once the chat is stored (watched live); no turn ends for a post, so
  `on_session_end` never comes. The script pushes `posted` for exactly that.
- **Registration records** (`PushRegistrar.kt` writes them): session id
  `apofis-push-<installId>-<seq>` (lowercase UUID, seq `[1-9][0-9]{0,5}`), `source = 'api_server'`,
  `hidden = 1`, prompt `{"v":1,"endpoint":"<url>"}` of at most 1024 characters, read as
  `COALESCE(system_prompts.prompt, sessions.system_prompt)` (`hermes_state_sessions.py`).
- **Which chats wake the phone.** The session of the event itself must be a visible `api_server` session
  with no reserved id prefix.

## Picture and speech add-on

`server/apofis-media` adds `GET /apofis-media/v1/ping` and `POST /apofis-media/v1/file`, `.../transcribe` and `.../speak`
to the API server, under the same key. What it serves and its limits are in [its README](../server/apofis-media/README.md), the request checks and the
error codes in `media_core.py` there. Read from source; a live server has also loaded it and reported ready. The routes exist only
after it is installed and enabled and the gateway was restarted once. They are top-level routes with no `/p/<profile>`
twin, and a proxy must forward `/apofis-media/`.

Hermes itself can answer before the add-on: 403 for a refused `Origin`, OPTIONS, 413 `body_too_large` and 400
`invalid_content_length`; 401 `gateway_auth_failed` comes from Hermes's key check. A missing route is the web
framework's plain 404. A `/p/<profile>/apofis-media/...` path goes to Hermes's profile ingress, not to the add-on.

`protocol` is an integer. The app supports exactly `APP_PROTOCOL = 1`, declared in
`app/src/main/kotlin/pl/rycerz/apofis/media/AddonStatus.kt`; the plugin declares `PROTOCOL = 1` in
`server/apofis-media/media_core.py`. A change the app cannot ignore, such as a route, a field's meaning or the fence,
raises the protocol. Added fields keep it because the app ignores unknown fields.

Speech: the API server itself has no route for it. `/v1/runs` refuses audio, and `/api/audio/transcribe` belongs to the web
dashboard, a server with its own login. Inside Hermes the plugin service `ctx.media` (documented in its plugin guide)
has `settings().transcription_enabled` and `transcribe(path)`, which use the `stt` settings of the profile. It raises
`ValueError` for every failure, and often for silence too: "empty transcript" from an online provider, "produced no stdout"
or the command's own words from a `type: command` one; only the built-in local one gives an empty text. The add-on takes
them all for an empty text. The ping's `speech` is `true` or `false`; an add-on without that field cannot do it yet.

Reading aloud: no route either (`/api/audio/speak` is the dashboard's). `ctx.media.synthesize(text)` uses the `tts` settings
of the profile, whole texts only, and gives the paths of the files it made in the profile's audio cache, which the gateway
clears after a day. It cleans the text first (`speech.synthesis.text_normalize.prepare_spoken_text`: Markdown, addresses,
file names, emoji); when no word is left, as of a list of files, the add-on answers with no bytes and does not ask the
voice. The app sends a reply in pieces and asks for the next one while one is heard. The ping's `voice` tells whether the add-on can do it, not whether the
provider works: that shows only when a text is read.
