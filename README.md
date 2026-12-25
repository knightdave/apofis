# Apofis

Apofis is an Android app (Kotlin, Jetpack Compose) for the Hermes Agent API server. With it you chat with your own Hermes agent from your phone.

Apofis is an unofficial project. It is not affiliated with, endorsed by or connected to Hermes Agent or Kelivo.

## What it does

- Replies appear as they are written. While a reply runs, you can steer it with a new message or queue messages.
- You can send photos, and share text and images from other apps into Apofis. It asks before it sends.
- You can speak a message. The speech service of your phone turns it into text while you speak, or your Hermes server does (needs the add-on); you choose in the settings.
- You can have a reply read aloud, with the voice of your phone or of your Hermes server (needs the add-on).
- Slash commands.
- For each chat you choose the model and how much it thinks.
- All chats of the agent are in one list. Chats of the API server can be continued on the phone, whichever program started them. Other chats (for example from Telegram, the command line or a scheduled job) are marked "Read only": you can read and archive them, but there is no message field, because the server does not take a message there.
- An open chat shows what another program writes into it.
- Temporary chats.
- When Hermes wants your approval for a command or asks a question, you answer in the chat.
- Notifications when a reply finishes or fails, when Hermes needs your answer, or when a program posts a new chat.
- Pictures that the agent saves and names in a reply show under that reply (needs the add-on).

## Requirements

- An Android phone with Android 12 (API 31) or newer.
- A Hermes API server that the phone can reach (local network, VPN or public address), and its API key.

## Install

Install and update with [Obtainium](https://github.com/ImranR98/Obtainium):

- Open on the phone: `obtainium://add/https://github.com/knightdave/apofis`
- Or add this URL in Obtainium by hand: https://github.com/knightdave/apofis

The APKs are on the [Releases](https://github.com/knightdave/apofis/releases) page. Releases are tagged `vX.Y.Z`. Each change on `main` also builds a pre-release, tagged `pre-N`.

For releases only, open the app's settings in Obtainium, turn off "Include prereleases" and turn on "Verify the 'latest' tag". Android will not install an older build over a newer one: if you have a newer pre-release, wait for the next release.

Early builds had the app id `xyz.rycerz.apofis`. Android sees them as a different app and nothing moves over: set up the new app, let the old one send what it has queued, turn its push off, then remove it.

## Server add-ons

Both are optional and run on your Hermes server.

- [Push hook](server/apofis-push/README.md): notifications arrive at once, through the ntfy app on the phone. ntfy.sh sees when an event happened and its kind, but no text. Without the hook the app checks every 15 minutes at best, and Android can delay a check up to about an hour while the app is closed.
- [Picture and speech add-on](server/apofis-media/README.md): turns the messages you speak into text with the speech to text set up in Hermes, reads replies aloud with its text to speech, and shows pictures from the Hermes profile's `cache/generated/images/` and `cache/images/` folders. Without it, you see a file tile with the name and "Copy file path". **With it, anyone who has your server's API key can fetch pictures from these two folders, also pictures that no chat ever showed.** Read its README before you install it.

## Check a download

Every APK is signed with one key. The SHA-256 digest of its certificate is in [release/signing-cert.sha256](release/signing-cert.sha256):

```
b13d0d93e9f095a9c74a42647d03df2b25c6a703e86981aeb90a7f864c2c0c73
```

Check a downloaded APK with the Android SDK's build tools:

```sh
apksigner verify --print-certs apofis-<version>.apk
```

It must show exactly one signer with that `certificate SHA-256 digest`.

Release tags are signed with an SSH key. Its public half is in [release/allowed-signers](release/allowed-signers) (fingerprint `SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM`). In a clone:

```sh
git -c gpg.ssh.allowedSignersFile=release/allowed-signers tag -v v<version>
```

It must print `Good "git" signature` with that fingerprint.

## Build

The Nix dev shell has JDK 21 and the Android SDK:

```sh
nix develop -c ./gradlew assembleDebug
```

The APK is in `app/build/outputs/apk/debug/`. The checks that CI runs:

```sh
nix develop -c ./gradlew lintDebug testDebugUnitTest verifyRoborazziDebug
nix develop -c ./gradlew testReleaseUnitTest --tests '*ReleasePolicyTest'
python3 -I -m unittest discover -s server/apofis-push -p 'test_*.py'
python3 -I -m unittest discover -s server/apofis-media -p 'test_*.py'
```

Tests on an emulator are described in [tools/emulator/README.md](tools/emulator/README.md). How releases are made is in [RELEASING.md](RELEASING.md).

## License

MIT, see [LICENSE](LICENSE).

The icons in `app/src/main/res/drawable/lucide_*.xml` are converted from [Lucide](https://github.com/lucide-icons/lucide) and are under the ISC license, see [licenses/LUCIDE-LICENSE](licenses/LUCIDE-LICENSE).
