# Apofis

Apofis is a native Android client (Kotlin, Jetpack Compose) for the Hermes Agent API server. It lets you chat with your own Hermes agent from your phone.

Apofis is an unofficial project. It is not affiliated with, endorsed by or connected to Hermes Agent or Kelivo.

## What works

- Chat with your Hermes agent, with replies streamed as they arrive.
- Steer a running reply with a new message, and queue messages while a reply runs.
- Send photos with a message.
- Share text and images into the app from other apps, with a confirmation before anything is sent.
- Slash commands from the composer.
- The model and how much it thinks, chosen per chat right in the message field. The list shows the providers your server reports as set up, with readable names.
- All chats of the agent in one list. A chat that came through the API server can be continued on the phone, whichever program started it. The others, for example from a chat platform, the command line or a scheduled job, have a lock: here they can only be read and archived, because the server refuses an ordinary message there from an API client.
- Temporary chats.
- Notifications for every chat of the server's API, whichever program works in it: a reply finished or failed, or a program posted a new chat. At once through ntfy with the [push hook](server/apofis-push/README.md) on the server. Without it the app checks every 15 minutes at best; Android can hold a check back for up to about an hour while the app is closed.
- An open chat shows by itself what another program writes into it.

Pictures the agent saves in the Hermes profile's `cache/generated/images/` or `cache/images/` folder and names in a reply show under that reply, including in old chats and offline once loaded. This needs the server add-on. Without it, or when a picture is saved elsewhere, a file tile shows the name and "Copy file path". Inline data images keep working as before.

## Server add-on

`server/apofis-media` is a Hermes plugin in this repository with two routes under the API key.

> Installing this add-on lets anyone with this server's API key fetch files by path from this profile's `cache/generated/images/` and `cache/images/` folders, even files never mentioned in a chat. The second folder can contain received pictures. The read happens on the gateway host, even with a Docker terminal. It needs no model turn or tool approval and adds no chat transcript entry. Hermes must allow the path. The add-on returns at most 10 MiB from a regular file with a supported picture name and a PNG, JPEG, GIF or WebP signature. It does not sanitize the bytes, prove who made the file, or return a snapshot from the time of the reply. Files elsewhere are not served. Treat the key as an owner credential and keep private pictures out of these delivery folders if other clients hold that key.

A link or hard link that resolves into one of these folders is served like any file there; the add-on trusts how you administer your Hermes home.

To install, copy the command from Settings, Pictures when the row says "Add-on needed", and run it on the gateway host as the account the gateway runs as, with the gateway's `HERMES_HOME`. Run `hermes gateway restart` once only after the installer's output shows the expected Location under that home and `Plugin apofis-media enabled.`; otherwise stop without restarting. Never use `--force`. The full install, verify, update and rollback steps are in [server/apofis-media/README.md](server/apofis-media/README.md).

## Requirements

- An Android phone running Android 12 (API 31) or newer.
- A Hermes API server reachable from the phone (local network, VPN or public address).

## Install

Install and update with [Obtainium](https://github.com/ImranR98/Obtainium):

- Open on the phone: `obtainium://add/https://github.com/knightdave/apofis`
- Or add the repository URL in Obtainium by hand: https://github.com/knightdave/apofis

APKs are published on the [Releases](https://github.com/knightdave/apofis/releases) page. Each push to `main` triggers a pre-release build named for the next patch, for example `0.2.1-pre.N` after `v0.2.0`, with tag `pre-N`. Here `N` is the CI run number. Normal releases use signed tags named `vX.Y.Z`.

To follow normal releases only, open the app's settings in Obtainium, turn off "Include prereleases" and turn on "Verify the 'latest' tag" before checking for updates. If your installed pre-release has a higher versionCode than the latest normal release, Android will not install that release over it. Wait for a normal release with a higher versionCode.

The app id is `pl.rycerz.apofis`. Earlier builds used `xyz.rycerz.apofis`; Android treats the two as different apps, so the new one installs beside the old one and nothing moves across: connection, API key, settings, queued messages, local-only chats and the photos you sent stay in the old app. In Obtainium add the repository again as a new app; the old entry stops at the last build with the old id. Before removing the old app, let it send everything queued and turn push off in its own settings.

## Verify a release

Every APK, pre-releases included, is signed with one key. Its certificate's SHA-256 digest is recorded in [release/signing-cert.sha256](release/signing-cert.sha256):

```
b13d0d93e9f095a9c74a42647d03df2b25c6a703e86981aeb90a7f864c2c0c73
```

Check a downloaded APK with the Android SDK's build tools:

```sh
apksigner verify --print-certs apofis-0.1.0.apk
```

It must show exactly one signer with that `certificate SHA-256 digest`. Release tags are annotated and signed with an SSH key whose public half is in [release/allowed-signers](release/allowed-signers) (fingerprint `SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM`). In a clone:

```sh
git -c gpg.ssh.allowedSignersFile=release/allowed-signers tag -v v0.1.0
```

It must print `Good "git" signature` with that fingerprint.

## How releases are made

A normal release is made only from a commit of `main` that passed CI and the emulator scenario set: `scripts/tag-release.sh` creates and pushes the signed tag after checking the commit, the CI run and the signature. For a tag, CI refuses to build, before any APK signing secret is used, unless the tag is a signed `vX.Y.Z` on a commit of `main`, and it refuses to publish an APK whose signing certificate is not the recorded one. The procedure, the checks and the rollback rules are in [RELEASING.md](RELEASING.md).

## Build

The dev shell provides JDK 21 and the Android SDK through Nix:

```sh
nix develop -c ./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`. Run the checks with:

```sh
nix develop -c ./gradlew testDebugUnitTest lintDebug
```

## License

MIT, see [LICENSE](LICENSE).

The icons in `app/src/main/res/drawable/lucide_*.xml` are converted from [Lucide](https://github.com/lucide-icons/lucide) and are under the ISC license, see [licenses/LUCIDE-LICENSE](licenses/LUCIDE-LICENSE).
