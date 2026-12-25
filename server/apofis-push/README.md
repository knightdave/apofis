# apofis-push: the Hermes hook that wakes Apofis

## What it does

When a reply in a chat of the API server finishes or fails (whichever program started it), when a
scheduled job posts its result as a new chat there, or when Hermes asks for an approval or a
clarification, Hermes runs this script from its `hooks:` block. The script sends a wake to the phone's
ntfy address:

```
POST https://ntfy.sh/up<12 characters>?up=1
X-UnifiedPush: 1

{"kind":"finished"}
```

`kind` is `finished`, `posted` or `needs_input`. The app then looks at the server itself.

## Requirements

- Linux, `python3` 3.9 or newer on the gateway's `PATH`. Standard library only.
- The ntfy app on the phone, chosen in Apofis under Settings, Notifications.
- The hook was checked with the hook runner of Hermes Agent 1.0.8 and 1.1.1. `posted` needs a Hermes whose
  scheduler can deliver a result as a new API chat. These two releases cannot; there that entry does nothing.

## Install

Run as the account the gateway runs as, from a checkout of the release. The paths are those of the
default profile; for another profile use its folder instead of `~/.hermes`.

1. Copy the script:

   ```sh
   mkdir -p ~/.hermes/agent-hooks
   install -m 0755 server/apofis-push/apofis_push.py ~/.hermes/agent-hooks/apofis_push.py
   ```

2. Add to `~/.hermes/config.yaml`, keeping any hooks already there. Replace `/path/to/hermes-home` with
   the absolute path of the folder above: Hermes expands `~` only at the very start of a command.

   ```yaml
   hooks:
     on_session_end:
       - command: "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"
         timeout: 5
     on_human_input_request:
       - command: "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"
         timeout: 5
     on_session_open:
       - command: "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"
         timeout: 5
   ```

3. Approve the three hooks: Hermes runs only commands listed in `~/.hermes/shell-hooks-allowlist.json`.
   Create the file, or add these entries to its `approvals`. Each command must be exactly the one in
   `config.yaml`.

   ```json
   {
     "approvals": [
       {"event": "on_session_end", "command": "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"},
       {"event": "on_human_input_request", "command": "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"},
       {"event": "on_session_open", "command": "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"}
     ]
   }
   ```

The gateway picks the hooks up within about 30 seconds; if it does not, restart it.

## Check

```sh
hermes hooks list
```

shows the three hooks as allowed. After the phone has registered (Apofis, Settings, Notifications):

```sh
python3 -I ~/.hermes/agent-hooks/apofis_push.py check --allow-origin https://ntfy.sh
```

prints one line per phone, such as `apofis-push-0f8fad5b...-1 valid https://ntfy.sh`, and `regs=1`. It
makes no network request. For another profile, put `HERMES_HOME=/path/to/hermes-home` in front. After a
reply finishes:

```sh
tail -n 5 ~/.hermes/agent-hooks/apofis-push.log
```

shows `on_session_end matched regs=1 https://ntfy.sh=200`. Instead of `200` there can be another
status or the name of an error; `refused:<reason>=skipped` is a record whose address is not allowed;
`skipped session` is a chat that is not a visible chat of the API; `skipped db` is a database that
could not be read; `skipped error` is any other failure. No line at all means that the hook did not run,
or that ntfy did not answer within 25 seconds.

Do not use `hermes hooks test` for this: it runs every hook configured for the event, approved or not.

## Remove

Delete the three entries from `~/.hermes/config.yaml`, then:

```sh
hermes hooks revoke "python3 -I /path/to/hermes-home/agent-hooks/apofis_push.py hook --allow-origin https://ntfy.sh"
rm ~/.hermes/agent-hooks/apofis_push.py ~/.hermes/agent-hooks/apofis-push.*
```

## Privacy and limits

- No title, text, command, chat id or run id is sent. ntfy.sh sees the time, the kind and the phone's
  topic. `X-UnifiedPush: 1` keeps ntfy from passing the message through Firebase. The log holds no
  address, id or text.
- The script sends only to the `--allow-origin` addresses, follows no redirect and uses no proxy.
- A phone registers by creating a hidden chat with the profile's API key. Anyone with that key can
  register a topic of their own (it then learns the kinds and times of wakes) or crowd out real phones.
- Hermes is never held up: the hook returns at once. At most two background processes send at a time
  and a further wake is dropped (the app also checks by itself, every 15 minutes at best). Each request
  gets 5 s and the kernel ends the process after 25 s.
- `state.db` is opened read-only. SQLite may still create its `-wal` and `-shm` files next to it.
- At most 32 phones are woken (`regs=32+` says there are more), found among the newest 200 records of
  the last 90 days.

## Development

```sh
python3 -I -m unittest discover -s server/apofis-push -p 'test_*.py' -v
python3 -I server/apofis-push/hermes_wire_check.py   # optional: needs a Hermes source tree
```

`vectors.json` is the address rule's test table; the app's `EndpointTest` reads it too.
