# Emulator tests

The `:e2e` module drives the installed debug app on an Android emulator: what a unit test cannot show (the real network
path, airplane mode, screen off, a killed process, the system's notifications and share intents). CI does not run it.
Run it before a release and after changes to sending, following, notifications or sharing.

## Run

On a Linux machine with KVM and Nix, with a [Hermes](https://github.com/NousResearch/hermes-agent) checkout that has its
Python environment, from the repository root:

```sh
HERMES_DIR=~/hermes-agent nix develop .#emulator -c tools/emulator/run.sh                               # the whole set
HERMES_DIR=~/hermes-agent nix develop .#emulator -c tools/emulator/run.sh SurvivalE2eTest#stopDuringRun  # one class or method
```

`HERMES_PYTHON` names the environment's interpreter when it is not `$HERMES_DIR/venv/bin/python`. The script uses the
loopback ports 18750 to 18752, emulator ports 5640 and 5641 and adb server port 5041 (`HERMES_PORT`, `MODEL_PORT`, `NTFY_PORT`,
`EMU_PORT`, `ANDROID_ADB_SERVER_PORT`) and refuses to start when one is in use. Logs, screenshots and the server's home
stay in `build/emulator/`. It exits 0 only when every test it started passed and the app neither crashed nor stopped
responding.

## The private server

The script starts its own Hermes with a new home and a random key, and no server address or key can be passed in. The
model is `stub_model.py`: it answers the tests' own prompts and runs only their listed `sleep` commands, so a run costs
nothing. The push hook (`server/apofis-push`) is installed in that server and posts to `fake_ntfy.py`; so is the add-on
(`server/apofis-media`), with stand-ins for a speech model and a voice. Outside connections of the server go to a closed port.

## What the set covers

| Class | Scenarios |
|---|---|
| `SmokeE2eTest` | connect through the loopback and through a private address, the local network permission |
| `ChatLookupE2eTest` | the new chat screen, the drawer, the expanding message field |
| `SurvivalE2eTest` | a reply arrives, and survives airplane mode, screen off and process death; offline send, steer, stop |
| `PushE2eTest` | registration with a distributor, hostile pushes, the test push, a push that wakes the killed app |
| `ShareE2eTest` | sharing text and images into the app, the pixel limit |
| `M4E2eTest` | temporary chats, the model choice |
| `ImageE2eTest` | a shared image reaches the server and shows in the bubble |
| `SpeechE2eTest` | a spoken message, turned into text by a stand-in speech service on the phone and by the server |
| `ReadAloudE2eTest` | a reply read aloud by a stand-in voice on the phone and by the server |

## Known limits

Not covered: a real ntfy distributor, a real speech service, voice or model, maker-specific battery killers, mobile network handovers, biometrics, pictures in
replies. Airplane mode and screen off are simulated, which is close to a phone in a pocket but not the same: the screen
going off does not put the emulator into Doze within 40 s. The Connect screen cannot be captured (`FLAG_SECURE`).
