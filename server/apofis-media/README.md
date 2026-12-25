# apofis-media

A Hermes plugin that lets the Apofis app show the pictures the agent saves and names in a reply, and lets Hermes turn a message you speak into text and read a reply aloud. Without it the app shows such a picture as a file tile with "Copy file path", and only the phone's own services can turn speech into text and read aloud.

## What it does

It adds four routes to the Hermes API server, under the API key the app already uses:

- `GET /apofis-media/v1/ping` says whether the plugin is ready, with its protocol version and limits, whether speech to text is on and whether it can read aloud.
- `POST /apofis-media/v1/file` takes `{"path": "<absolute path>"}` and answers the bytes of that picture.
- `POST /apofis-media/v1/transcribe` takes a recording (Ogg) as its body and answers `{"text": "<its words>"}`, empty when it heard none.
- `POST /apofis-media/v1/speak` takes `{"text": "<a piece of a reply>"}` and answers its sound (MP3, Ogg, WAV, FLAC or MP4), empty when there is nothing in it to say.

## What installing it means

> Installing this add-on lets anyone with this server's API key fetch files by path from this profile's `cache/generated/images/` and `cache/images/` folders, even files never mentioned in a chat. The second folder can contain received pictures. The read happens on the gateway host, even with a Docker terminal. It needs no model turn or tool approval and adds no chat transcript entry. Hermes must allow the path. The add-on returns at most 10 MiB from a regular file with a supported picture name and a PNG, JPEG, GIF or WebP signature. It does not sanitize the bytes, prove who made the file, or return a snapshot from the time of the reply. Files elsewhere are not served. Treat the key as an owner credential and keep private pictures out of these delivery folders if other clients hold that key.

A link or hard link that resolves into one of these folders is served like any file there. A folder that is itself a link serves nothing.

A recording goes through Hermes's own speech to text, with the provider and settings of `stt` in your `config.yaml`, as a voice message from any other program would. If that provider is an online one, the recording goes there. It lies in the temporary folder of the gateway host only while it is turned into text, readable by the gateway's account alone.

A text to read aloud goes through Hermes's own text to speech, with the provider, voice and settings of `tts` in your `config.yaml`. If that provider is an online one, the text goes there, and a paid one is paid for it: anyone with the key can have texts read. The sound file stays in Hermes's audio cache for a day, like that of any voice message.

## Requirements

- The Hermes API server is on (the app already needs it), and plugins run in process, which is the default.
- A reverse proxy in front of the API server forwards `/apofis-media/`.
- The server address in the app has no `/p/<profile>` part: the routes exist only at the top level.

## Install

On the gateway host, as the account the gateway runs as and with the gateway's `HERMES_HOME`:

1. In the app, open Settings, Pictures. When it says "Add-on needed", copy the command it shows (Speech to text and Read aloud show it too, when they need the add-on or a newer one). It has this form, with the commit of the app's release:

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

In the app, Settings, Pictures, tap Check again: it says Ready. In Speech to text and in Read aloud, Hermes can be chosen. If Speech to text says "Speech to text is off on your server", turn on `stt` in `config.yaml`. Then check that the routes refuse a request without the key (use your API server's port):

```sh
B=http://127.0.0.1:8642/apofis-media/v1
curl -s -o /dev/null -w '%{http_code}\n' "$B/ping"
curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' -d '{"path":"/x.png"}' "$B/file"
curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: audio/ogg' -d 'x' "$B/transcribe"
curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' -d '{"text":"x"}' "$B/speak"
```

Each prints `401`. A `404` means the route is not there: the plugin is not installed, or the gateway was not restarted. If the app does not say Ready, look for the last `apofis-media:` line in `logs/gateway.log`.

## Update and remove

An installed add-on keeps working with newer releases of the app while the app says Ready. To update it, run the command that Speech to text or Read aloud shows: it removes the old version and installs the new one. Then restart the gateway. No command there means that no update is needed.

To remove it for good:

```sh
hermes plugins remove apofis-media
hermes gateway restart
```

The app then shows pictures that are not on the phone yet as file tiles again; fetched pictures stay on the phone. Version 1.1.0 added speech to text, version 1.2.0 reading aloud.

## The voice

The voice is the one of `tts` in `config.yaml`, for every reply, whatever its language. The default, `en-US-AriaNeural` of Microsoft's online service, speaks only English. A voice for several languages, tried with Polish and English:

```sh
hermes config set tts.edge.voice en-US-EmmaMultilingualNeural
```

Not every "Multilingual" voice can speak Polish. Some are slow: then there are pauses while a reply is read.

Hermes installs the library for this service when it first needs it, and a gateway that is already running may not be able to load it. Install it first, then restart the gateway:

```sh
hermes pm install --extra edge-tts
hermes gateway restart
```

When the app says "Your server could not read it aloud":

- If the library was installed after the gateway started, for example by a first try, restart the gateway once more.
- If Hermes logs a `403`, its library is too old for this service: update Hermes. 1.0.8 and 1.1.1 have one that works.

## Limits

- PNG, JPEG, GIF and WebP, by name and by signature, at most 10 MiB each.
- A picture request of at most 8 KiB, with a path of at most 1024 characters.
- Two files are read at a time; further requests wait.
- A recording of at most 2 MiB (the app stops at three minutes, about 0.5 MB) and a text of at most 2000 characters (the app sends a reply in pieces; request at most 16 KiB, sound at most 10 MiB), one of either at a time: a local speech model can take gigabytes of memory.
- The plugin logs only `apofis-media: ready` or `apofis-media: not ready (<reason>)`, never a path, a key or a word that was spoken or read. Hermes itself may log a requested path, for example with a Docker terminal, and that it transcribed a file or made a sound file.
- No answer repeats anything from the request.

## Development

The tests run offline, with fakes for aiohttp and Hermes:

```sh
python3 -I -m unittest discover -s server/apofis-media -p 'test_*.py' -v
```
