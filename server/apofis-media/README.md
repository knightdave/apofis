# apofis-media

A Hermes plugin that lets the Apofis app show the pictures the agent saves and names in a reply. Without it the app shows such a picture as a file tile with "Copy file path".

## What it does

It adds two routes to the Hermes API server, under the API key the app already uses:

- `GET /apofis-media/v1/ping` says whether the plugin is ready, with its protocol version and limits.
- `POST /apofis-media/v1/file` takes `{"path": "<absolute path>"}` and answers the bytes of that picture.

## What installing it means

> Installing this add-on lets anyone with this server's API key fetch files by path from this profile's `cache/generated/images/` and `cache/images/` folders, even files never mentioned in a chat. The second folder can contain received pictures. The read happens on the gateway host, even with a Docker terminal. It needs no model turn or tool approval and adds no chat transcript entry. Hermes must allow the path. The add-on returns at most 10 MiB from a regular file with a supported picture name and a PNG, JPEG, GIF or WebP signature. It does not sanitize the bytes, prove who made the file, or return a snapshot from the time of the reply. Files elsewhere are not served. Treat the key as an owner credential and keep private pictures out of these delivery folders if other clients hold that key.

A link or hard link that resolves into one of these folders is served like any file there. A folder that is itself a link serves nothing.

## Requirements

- The Hermes API server is on (the app already needs it), and plugins run in process, which is the default.
- A reverse proxy in front of the API server forwards `/apofis-media/`.
- The server address in the app has no `/p/<profile>` part: the routes exist only at the top level.

## Install

On the gateway host, as the account the gateway runs as and with the gateway's `HERMES_HOME`:

1. In the app, open Settings, Pictures. When it says "Add-on needed", copy the command it shows. It has this form, with the commit of the app's release:

   ```sh
   hermes plugins install knightdave/apofis/server/apofis-media --ref <commit> --enable
   ```

   Run it. If the install scan asks a question, read its findings and answer no when unsure. Do not add `--force`.

2. The output must name `<gateway's Hermes home>/plugins/apofis-media` and say `Plugin apofis-media enabled.` If not, stop here.

3. Restart the gateway once, even if the installer says the plugin is already active: routes are added only when the API server starts.

   ```sh
   hermes gateway restart
   ```

## Check

In the app, Settings, Pictures, tap Check again: it says Ready. Then check that both routes refuse a request without the key (use your API server's port):

```sh
B=http://127.0.0.1:8642/apofis-media/v1
curl -s -o /dev/null -w '%{http_code}\n' "$B/ping"
curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' -d '{"path":"/x.png"}' "$B/file"
```

Each prints `401`. A `404` means the route is not there: the plugin is not installed, or the gateway was not restarted. If the app does not say Ready, look for the last `apofis-media:` line in `logs/gateway.log`.

## Update and remove

An installed add-on keeps working with newer releases of the app while the app says Ready. To update it, remove it and install again as above:

```sh
hermes plugins remove apofis-media
```

To remove it for good, run the same command and then `hermes gateway restart`. The app then shows pictures that are not on the phone yet as file tiles again; fetched pictures stay on the phone.

## Limits

- PNG, JPEG, GIF and WebP, by name and by signature, at most 10 MiB each.
- A request body of at most 8 KiB and a path of at most 1024 characters.
- Two files are read at a time; further requests wait.
- The plugin logs only `apofis-media: ready` or `apofis-media: not ready (<reason>)`, never a path or a key. Hermes itself may log a requested path, for example with a Docker terminal.
- No answer repeats anything from the request.

## Development

The tests run offline, with fakes for aiohttp and Hermes:

```sh
python3 -I -m unittest discover -s server/apofis-media -p 'test_*.py' -v
```
