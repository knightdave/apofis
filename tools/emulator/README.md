# End-to-end tests on an emulator

Runs against the real server are off: `run-e2e.sh` refuses every selection (see "Real-server runs are off" below).
Only the offline self-test runs; the sections on real-server runs describe the dormant workflow.

`run-e2e.sh` runs the end-to-end tests of the `:e2e` module on a headless Android emulator on another machine,
against the real Hermes server on the build host.

`:e2e` is a separate, self-instrumenting test APK (`com.android.test`): the tests run in their own process, so
they can clear, force-stop and relaunch the app without killing themselves. They drive the app through UI Automator
and accessibility actions, find elements by the app's own string resources, and run shell commands as the device's
shell user. Tests:

- `HarnessSelfTest` (no app, no server): the harness's own decisions (approval block detection, reply and step
  identity by test tags, tool-call, interrupted-result and steer-row parsing) against canned screens and server rows.
- `SmokeE2eTest` (no model run): connect through loopback, connect to a private address with local network access
  granted, and the local network flow (asked first for a literal private address; a refusal still tries; the failed
  attempt offers "Allow local network access and retry", which connects once access is granted).
- `SurvivalE2eTest` (one model run each): `connectAndChat`, `replySurvivesAirplaneMode`, `replySurvivesScreenOff`,
  `replySurvivesProcessDeath`, `offlineMessageSendsItself`, `steerDuringRun`, `stopDuringRun`. Each starts from
  cleared app data (`pm clear`, checked), grants `ACCESS_LOCAL_NETWORK` and connects. Every prompt's first line
  carries the run's nonce, so the chat's server title does. The chat's identity comes from the chat the test opened:
  it reads the open chat's key K from the chat screen's tag `chat.key:<K>` before sending, journals `send <K>
  <scenario>` before pressing Send, and at the scenario's end (also when it failed) writes its one completing line
  `chat <scenario> <K> <ids>`: from the app's database, only the row whose key is K, its server ids (current first,
  then earlier ones), or `none` when the app never created it on the server. No other row is read or journaled. Chat items are found only by the app's test tags (`user:<key>`,
  `reply:<key>/...`, `step:<replyKey>:<i>:<tool>`, `notice:<key>`, `composer.send`, `composer.stop`, `status.line`,
  `chat.key:<key>`, exposed as resource ids): a reply counts only as the reply item right after this scenario's user
  message item, holding the marker; the running step must be a `terminal` step of that reply whose own text is exactly
  the command. For steer, the items must be the prompt, its reply, the steering message, then one final reply, and
  that final reply is the one checked. Interruptions are asserted positively (airplane mode setting on and the status line saying
  Offline; `dumpsys power` read and not Awake; the pid read, then `pidof` succeeding with no result and `/proc/<pid>`
  gone). The server's record must agree (prompt once, one final answer with the marker, the exact terminal command;
  for stop, that call's own result interrupted; for steer, in this order: the prompt, the command, exactly one steer
  row of exactly the steering text, then the last final answer ending with BANANA, with no other user turn). The
  harness never approves anything: an approval block on screen fails the scenario without being touched.
- `PushE2eTest` (Milestone 3, see "Push" below): `connectorLifecycle`, `hostilePushes` and `permissionAndTestPush` (no
  model run), and `pushWakesKilledApp` (one model run). `--full` never runs them: they need push provisioning.
- `ShareE2eTest`, `M4E2eTest` and `ImageE2eTest` (Milestone 4, see "Milestone 4" below): sharing into the app,
  temporary chats and the per-chat model choice. `--full` never runs them.
- `PictureE2eTest` (Milestone 5, see "Milestone 5" below): the one picture method, reached through `--m5-model` only.

Set `APOFIS_E2E_HOST` to an SSH destination for an x86_64 emulator machine with Nix and KVM.

## What a run does

0. Takes this host's lock (`flock`), then the emulator host's lock `~/tmp/apofis-e2e/.state/lock.d`: a directory
   holding one file, `owner`, with the run id. It is created complete (a new directory renamed into place, which never
   replaces an existing lock) and does not depend on any connection. Taking it again with the same run id succeeds, so
   a lost answer is simply asked again. A lock of another run is never taken over: the run stops before changing
   anything and prints how to check that run's processes and remove its lock by hand (see below). The cleanup removes
   the lock only when it holds this run's id. Records the listeners in the port ranges (5037, 5554-5585, 18642-18662)
   for the postcheck.
1. `rsync`s the working tree (minus `.git`, `.claude/` and everything in `.gitignore`) to `~/tmp/apofis-e2e/` and
   `git add`s it there, so the flake sees exactly the tracked and new files.
2. Opens a reverse tunnel `ssh -R 127.0.0.1:<port>:127.0.0.1:8642` (first free port from 18642) and checks with `ss`
   that the actual listener is `127.0.0.1:<port>` only. Its stdin is held by the script, so it closes when the script
   dies. The app reaches Hermes at `http://10.0.2.2:<port>`; `adb reverse` maps the same port to the device's
   loopback for the loopback smoke test and the tests' own read-only API calls.
3. On the emulator host, removes leftover run directories of interrupted runs, then in `nix develop .#emulator` builds
   and installs `app-debug.apk` and `e2e-debug.apk`. No key exists on the emulator host at this point, and Gradle
   never sees it.
4. Creates the AVD `apofis-e2e`, starts its own adb server (`adb -P 5037 nodaemon server`, stopped by pid) and the
   emulator with `env -i` (only paths it needs, all inside `~/tmp/apofis-e2e/.state`), `-no-metrics
   -crash-report-mode disabled`, `-no-window -no-snapshot -wipe-data -accel on -cores 4 -memory 4096`. Creates the
   empty session journal on the device.
5. Asks the build host for the key over the SSH session's stdin. A subshell reads it and pipes it to `adb shell`,
   whose device shell reads it and passes it to `am instrument -w -r -e apofisKey ...`. The key is never on a host
   command line, in an environment, in a file or in a long-lived shell variable on the emulator host. Every shell on
   either host that can receive key bytes runs with `ulimit -c 0` (checked) before the key is read.
6. Always, also on failure or interrupt: pulls the device files and a filtered logcat (tags `ApofisE2e`, `ApofisWake`, `ApofisShare`,
   `TestRunner`, `AndroidRuntime`, errors of `ActivityManager`), reports the session journal (only exact lines, a complete file, with a count),
   stops the emulator and adb server (every stop and check under `timeout` with a kill fallback), deletes the AVD (the
   app's storage, the only place the key rests, goes with it). Only when every writer is gone, it stages a fixed
   allowlist in `.state/runs/<run-id>/export/`: `instrument.txt`, `results.txt` (one line per test result file),
   `logcat.txt` and the screenshots named in the scenario list. Everything else of the run is deleted. The staged files
   are scanned for the key in raw, URL-encoded and base64 forms (patterns sent by the build host at that moment), then
   hashed and made read-only. Only when all of this succeeded does it send the checksums and, as its very last line,
   the completion token `COMPLETE <run id> <count>`. Without patterns (SSH lost), on a scan error or a match, the staged
   files are deleted and only a fixed code naming the stage is sent.
7. The build host copies the export only when the remote stage exited 0, its last output line is exactly this run's
   completion token and the checksum lines before it parse. A timeout, a dropped connection, a line after the token or
   anything else copies nothing. It copies exactly those names into `build/e2e/.incoming-<run-id>/` (never descending
   into a directory), verifies every checksum, that nothing else arrived, and scans the copy, then renames it to
   `build/e2e/<run-id>/` in one step. rsync writes its temporary files only inside the incoming
   directory. On any failure or interrupt it deletes everything inside the incoming directory, whatever the name
   (`find -mindepth 1 -delete`, then `rmdir`), and forgets the directory only once it is verified gone; a delete that
   fails ends the run non-zero, naming the directory to remove by hand. Before creating, deleting or renaming, `build`,
   `build/e2e` and the incoming directory must be real directories (no symbolic links), and the incoming directory's
   canonical path must be exactly `<repository>/build/e2e/.incoming-<run-id>`. A `build/e2e/<run-id>/` therefore exists
   only when fully verified. The cleanup ignores further INT, TERM and HUP from its first line.
8. Decides first whether the journal is complete. It needs positive evidence of what ran: the verified copy's
   `results.txt`, present, readable, non-empty and a results list; without it the run fails ("sessions may remain")
   whatever the journal says. Every scenario that passed must have a send line, and every
   scenario with a send line must have exactly one `chat` line for the same key with server ids (a `chat` line also
   needs its send). Otherwise the run fails ("sessions may remain"), and no server request is made for any incomplete
   or unmatched entry. Then deletes the sessions of the complete entries: each only after a `GET` on that exact id returns the same id, an `apofis-` id,
   with the run's nonce in its title (a turn still running is retried). For the steer scenario's session it also
   requires the steered turn in order (exactly one steer row with exactly the steering text, every ordinary user row
   before it, the last final answer after it ending with BANANA); for the journaled stopped run, `GET /v1/runs/<id>`
   must name that session and say `cancelled`. Anything else is left alone and fails. A missing or unreadable journal fails
   the run ("sessions may remain") with no server request at all. `--m5-model` alone keeps its one chat instead (see
   "Milestone 5").
9. Within one 240 s deadline: waits until no e2e process is left on the emulator host, removes this run's directory,
   releases the lock (only if it holds this run's id), and requires one token per fact with its expected value:
   `EMULATOR=absent ADB=absent REMOTE=absent AVD=absent RUNDIR=absent LOCK=released PORTS=closed DONE` (PORTS: no
   listener in the port ranges that was not there before). Every probe answers absent/present/unknown (`unknown`
   when any step failed or its output did not parse; each step's status is checked on its own, not a pipeline's last;
   ports are `closed` only after a parsed listing). A missing token,
   an `unknown` value or running out of time fails. Then it compares `~`, `~/.android`, `~/.config`, `~/.cache`, `~/.local` and the user's `/tmp` entries with
   before the run. The whole cleanup on the build host is limited to 15 minutes; past that it reports failure and
   exits instead of hanging.

No output of the emulator host ever reaches the terminal: every SSH call's output is captured and never printed (the
remote's stderr is discarded). The emulator host reports progress and failures as fixed codes, which the build host
prints as its own text; anything else is shown only as "an unexpected line (not shown)". The listing comparison
reports only a count. Test failures' stack traces are printed from the verified copy of `instrument.txt`.

`--full` passes only when every smoke test, every self-test (by name) and all seven scenarios ran and passed, and each
smoke and scenario test left its screenshot, a PASS line in `results.txt`, the interruption screenshots
(`2-airplane-offline.png`, `5-offline-waiting.png`) and logcat. A partial suite fails.

The remote side sends a heartbeat every 5 s; when the connection is gone it stops itself and cleans up (nothing can be
exported without the build host's scan patterns). Ctrl-C or SIGTERM on the build host stops the remote run the same
way and still waits for its cleanup and checks.

## Real-server runs are off

The app can list chats this install did not create. A real-server run could carry other clients' titles, previews and
transcripts into screenshots, UI trees, logcat and test reports, and neither a filename allowlist nor a key pattern can
clean that: the private text is in the pixels and the accessibility tree, not in a name or a secret-shaped string. So
`run-e2e.sh` refuses every selection, and its internal `--remote` and `--in-shell` entries, before it reads anything,
takes a lock, touches a ledger, runs a command, contacts a host or exports a file: it prints one `REFUSED:` line and
exits with status 6. No switch, token or environment variable turns it back on.

Only the self-test runs (`tools/emulator/run-e2e-selftest.sh`): it drives the harness body through its functions,
offline, with recorders in place of every host.

Any future run, an owner-authorized one included, first needs a separately reviewed isolation and evidence policy: an
isolated synthetic server and account, conversations the run creates and removes by its own nonce, and a written rule
for which evidence may leave the device.

## Running

Only the offline self-test runs. All other selections are refused; the commands and download notes below describe the
dormant real-server workflow, not prerequisites for the self-test.

```sh
tools/emulator/run-e2e-selftest.sh                     # the script's own safeguards, locally: no host, no key
```

The first run downloads the emulator and system image into the emulator host's Nix store (about 2 GB, a few
minutes) and Gradle's dependencies into `~/tmp/apofis-e2e/.state/gradle`. Later runs take a few minutes.

## Safety rules

- The API key is read from `~/.hermes/.env` on the build host and sent only when the instrumentation starts (see
  step 5). It is never printed. To test the leak path without the key, set `APOFIS_E2E_CANARY` to a string of at
  least 16 characters: it is added to the scan patterns, and a file containing it on the emulator host fails the run.
- The Connect screen sets `FLAG_SECURE`, so screenshots are taken only after connecting.
- On the emulator host everything lives in `~/tmp/apofis-e2e/` (Nix keeps using its own cache in the real home).
  No `sudo`, no services, no changes to the user's configuration. Emulator console, adb and the tunnel listen on
  127.0.0.1 only.
- Tests create Hermes sessions only through the app (ids start with `apofis-`), and the build host deletes only
  sessions whose identity it has proved (step 8). Prompts only run `sleep N # apofis-e2e-<n>` (the marker is a shell
  comment, so the command stays one segment and the app's running step shows it whole).

## Push (Milestone 3)

The push pass runs before the owner installs the hook, against Hermes as it is, with a local fake ntfy. Nothing it runs
contacts ntfy.sh or any other push host.

| Invocation | Selects | Push provisioning | Model starts |
|---|---|---|---|
| `--smoke` | `SmokeE2eTest`, `HarnessSelfTest` | no | 0 |
| `--full`, `--scenario <name>` | as before (never `PushE2eTest`), outside the ledger | no | as before |
| `--push` | `PushE2eTest` `connectorLifecycle`, `hostilePushes`, `permissionAndTestPush` | yes | 0 |
| `--push-model` | `PushE2eTest#pushWakesKilledApp`, `SurvivalE2eTest#connectAndChat`, `SurvivalE2eTest#replySurvivesProcessDeath` | the push method | at most 3 |
| `--test PushE2eTest#pushWakesKilledApp` | that method alone: gate 2 | the push method | at most 1 (reserves 1) |
| `--m4` | `ShareE2eTest#shareTextAndImageOpensNewChat`, `ShareE2eTest#pixelCapJustOverRefused`, `M4E2eTest#temporaryToggleMarks`, with no live transport (Milestone 4) | no | 0 |
| `--m4-model` | `ImageE2eTest#imageSendConfirms`, `M4E2eTest#temporaryChatGoneAfterLeaving`, `M4E2eTest#modelChoiceReachesRun`, `SurvivalE2eTest#replySurvivesProcessDeath` (Milestone 4) | no | at most 4 |
| `--test <Class#method>` | a push method or a method of `--push-model` or `--m4-model`: as its row, reserving 1; any other test of the module: as before | per row | per row |
| anything else (`--test PushE2eTest`, `--test ImageE2eTest`, `--test M4E2eTest`, `--test PictureE2eTest`, a suite name such as `--test push-model`, `--test m4-model` or `--test m5-model`, an unknown class, method or scenario, extra arguments) | refused before any action | | |

- **Identities.** Before anything else the build host mints one install id (a random UUID) per push scenario, the topic
  (`up` and 12 random letters and digits) and, once the tunnel port is known, a port free on both hosts. For each
  install it lists the server's records with `apofis_push.py check --state-db ~/.hermes/state.db --only-install <id>
  --ids --log -` and a run-private `HERMES_HOME`: the listing must succeed and be empty, or the run stops. This listing
  is the only thing that opens the live database, read-only.
- **The fake ntfy** (`fake_ntfy.py`) runs on the build host with a minimal environment in a run-private directory,
  listens on `127.0.0.1:<port>` only, and reaches the device through a second reverse tunnel and `adb reverse`. It
  queues messages for the topic (`POST /<topic>`, at most 64 of at most 4096 bytes) and hands the oldest to the tests
  (`GET /<topic>/poll`); at most 8 requests at once. `POST /trigger` (gate 2, at most 3 times, one at a time, only with
  an empty topic) runs the real hook in its private home with a fixed anonymous approval event against `fixture.db`, a
  synthetic database it builds in its directory with one hidden record of `pushWakesKilledApp`'s install naming the
  fake. It answers once the hook's detached child has released its slot and exited (killing its process group past
  30 s), and 200 only with proof that this invocation's child posted exactly once to this fake (one new hook log line
  `matched regs=1 <this origin>=200`, exactly one message received meanwhile, the fixed `{"kind":"needs_input"}`). On
  stop it admits no further trigger, waits for a hook parent still starting, and kills any child still holding a slot.
  The harness starts it as its own child and passes its own pid (`--owner-pid`): the fake starts only if that process
  is its parent, and checks about twice a second that it still is. If the harness dies without its cleanup, the fake
  is reparented, stops (bounded teardown, killing any hook child still holding a slot) and, when every child is
  accounted for, removes the files it created in its run directory; the harness's own temporary directory on the
  build host stays (as on main). The cleanup stops it, requires "stopped: child released|killed" and its port closed here (otherwise it
  fails and keeps the private directory for inspection); the postcheck covers the tunnel's port there.
- **The distributor** is the e2e APK (`FakeDistributor`, accepted only by debug builds): it answers the app's REGISTER
  with `NEW_ENDPOINT http://127.0.0.1:<port>/<topic>?up=1` and sends MESSAGE, UNREGISTERED and TEMP_UNAVAILABLE for the
  tests. `AppDriver.freshStart` writes the scenario's `install_id`, `e2e_nonce` (the run nonce) and `e2e_origin` into the
  cleared app's `shared_prefs/push.xml` and reads them back before the launch; anything else fails the scenario before
  push can be turned on. The debug app then titles every record `<id> op-<marker> e2e-<nonce>` and commits each create
  intent with the id's reservation. Nothing logs the push prefs, an endpoint or a token: diagnostics are fixed
  categories, and the distributor logs only a known action from the app.
- **What the scenarios claim.** The device checks the records it expects by id (exact id, source, hidden flag and title
  against the app's own intent, and for the current record the app's stored record and endpoint), compared and never
  logged; the exact namespace is the host's listing at the end of the run. For a foreign distributor's migration the
  claim is: Off in Settings, an UNREGISTER with the old token, no further REGISTER at the test distributor and no stored
  mention of the foreign package; where an outgoing REGISTER goes is covered by the app's unit tests. "No notification"
  means none is active after the delivery. Every quiet delivery needs a new push-caused wake check that took no run.
- **Intents and cleanup (rule C3).** At each push scenario's end (also on failure) and before every `pm clear`, the tests
  journal `pushintent <id> <title>` for every intent in the app's prefs, or `pushintent-missing <scenario>` when they
  cannot be read. The app never deletes a push record, so the harness's cleanup is what removes them: for each journaled
  intent whose id is of one of this run's installs and whose title ends with this run's nonce, `GET` (404: nothing to
  do), then only for `source == "api_server"` and exactly the journaled title, `DELETE` and `GET` 404. An install with a
  missing export is not cleaned; nothing is ever deleted without an intent. Then every install is listed again: any
  record left fails the run with "push records may remain", naming it, without deleting it.
- **The ledger.** Every model method's selection (`--push-model`, `--m4-model` and their `--test` selections) first
  reserves its proved upper bound (1 per method) in `~/.local/state/apofis-e2e/model-budget-m4` (Milestone 4; Milestone
  3's `model-budget-m3` is closed and stays untouched), shared by every worktree and appended under `flock`
  (`reserve <run id> <method> <bound>`), and refuses when the counted starts plus the new bounds would pass 10, the ledger
  is unreadable, not exactly in its two line forms or torn, or a proposal repeats a run and method or one already
  reserved (one parser reads existing and proposed entries). A reservation belongs to the invocation that made it:
  only it may change it. Once the key was handed to the device the reservation stays at its bound whatever was
  observed; it is released (`observed <run id> <method> 0`) only when the key never left the build host. Every
  model-capable run, ledgered or not (`--full`, `--scenario`,
  model-capable `--test`), prints how often `apofis_push.py` appears in `~/.hermes/config.yaml` and the allowlist (count
  only, "unknown" when a file cannot be read): with the hook installed, each model run can send one contentless wake
  naming a test chat to the owner's ntfy endpoint.
- **Logs.** The exported logcat adds the app's debug tag `ApofisWake` (one line per wake check: cause, runs, settled,
  failed, outcome; no ids).

## Milestone 4

| Invocation | Selects | Model starts (proved upper bound) |
|---|---|---|
| `--m4` | `ShareE2eTest#shareTextAndImageOpensNewChat`, `ShareE2eTest#pixelCapJustOverRefused`, `M4E2eTest#temporaryToggleMarks` | 0 |
| `--m4-model` | `ImageE2eTest#imageSendConfirms`, `M4E2eTest#temporaryChatGoneAfterLeaving`, `M4E2eTest#modelChoiceReachesRun`, `SurvivalE2eTest#replySurvivesProcessDeath` | 4 (one message each, no steer) |
| `--test M4E2eTest#modelPickIsReachable` | the model sheet through the slash palette: the alternative picked and stored, Server default restored, nothing sent | 0 (no reservation) |

- **The budget.** At most 10 model starts in the whole milestone, across all worktrees and retries, reserved in
  `~/.local/state/apofis-e2e/model-budget-m4` (see "The ledger" above): `--m4-model` and every single `--test` of a
  model method, `SurvivalE2eTest#replySurvivesProcessDeath` included. Settlement is Milestone 3's rule: a reservation is
  released only when the key never left the build host; once it was handed to the device it stays at its bound (a
  crash, a 404 at counting, a refusal before admission and `modelChoiceReachesRun` whatever its outcome). Observed starts
  come from the run's own log lines (the cleanup's session lines and each method's `ApofisE2e` lines), never from the
  server. `--m4-model` is reserved once: when the ledger already holds a reservation (released or not) of any of its
  methods, it is refused before any reservation. The check reads the ledger while this host's lock is held, which every
  invocation by this user takes before it reserves, so no other invocation can reserve or release in between. Retries then go method by method with `--test <Class#method>`, in the
  table's order (not enforced). During Milestone 4, `--full`, `--scenario <name>`, `--test SurvivalE2eTest` and `--test
  SurvivalE2eTest#<another method>` are not to be used: they still start model runs (and print the hook warning) but are
  outside the ledger, so their starts would not be counted.
- **No live transport (`--m4`).** Each method clears the app's data, connects through the emulator's host alias (this
  setup connect reaches the server), then turns airplane mode on and waits until the setting is on and the status line
  says Offline before its first action. It never sends and makes no request of its own. Its end clears the app's data
  (checked; it also stops the process) before airplane mode goes off, so nothing it did can reach the server on a
  reconnect. On the build host `--m4` fails when the session journal holds any line at all.
- **The share fixtures.** The e2e APK serves three generated PNGs from `FixtureImageProvider` (authority
  `xyz.rycerz.apofis.e2e.fixtures`, not exported, `grantUriPermissions`): 640 x 480 for the caption shares, 8001 x 8000
  (64,008,000 pixels, one row past the decoder's cap) and 8000 x 8000 (exactly the cap). They are solid 1-bit grayscale
  PNGs of a few kilobytes, written by a streaming encoder, never through a Bitmap; `pixelCapJustOverRefused` first checks
  through its own resolver that both large ones are within the byte cap and sized as named. The tests share them with
  `ACTION_SEND` and the read grant in ClipData, started from the test process. No app manifest names the provider
  (checked by the self-test), and the e2e APK's manifest is never merged into the app.
- **The share log check.** After `--m4` the exported logcat (tag `ApofisShare`, the app's debug line per refused image)
  must hold exactly one `ApofisShare: image <reason>` line, and its reason must be `TOO_LARGE`: the 8001 x 8000 share's.
- **The two reads.** After `--m4` passes, the build host reads `GET /v1/toolsets` and `GET /api/model/options` with the
  key, each reduced at once to fixed booleans: `image_gen_enabled` (an enabled toolset offers `image_generate`) and, for
  `providers`, `model`, `provider`, `slug`, `models`, `capabilities`, `usage`, `limit` and `warning`, whether the answer
  holds that key (at the top level or on a provider row). It logs only `<key>=true|false|unknown` (`unknown` for a
  non-200 answer or a body that does not parse); no body, value or status is printed or kept.
- **The model picker check.** `modelPickIsReachable` needs the slash palette, so it is in neither suite.
  Run it once as `--test M4E2eTest#modelPickIsReachable` (no reservation) before the first run that includes
  `modelChoiceReachesRun`: it opens the model sheet through the palette, picks the same alternative that method would,
  proves the chat's stored choice, restores Server default the same way and sends nothing. Both methods use one picker
  that proves the sheet gone and the stored choice before anything is sent. Both run with the driver's fixed
  diagnostics on for their whole length (setup, picker, Send, every wait): a failure names its step only, never the
  screen (the sheet lists model and provider names).
- **The choice outcome.** `modelChoiceReachesRun` logs one of `proved`, `served differs`, `not proved: no runtime`,
  `not proved: no alternative` (recorded results), or `not admitted: zero starts`, `unknown: run record unreadable`,
  `unproved failure, starts unknown` (failures). `not admitted: zero starts` rests on the app's own mark: the app marks a
  send as attempted before the request and clears the mark only on a definite refusal or a failure before the request
  left; the request may have reached the server and been refused. No word claims a status code. A run record that cannot
  be read is read again on a timeout, a dropped connection or a 5xx while time is left; an invalid or foreign record is
  never trusted; the identity-checked session evidence (counts only) is logged whatever the record gave.
- **Leaving a chat.** `imageSendConfirms` and `temporaryChatGoneAfterLeaving` leave their temporary chat only after
  the phone itself has settled the run (no run it follows, no pending send for the chat) and then every id the app will
  delete for it (its current id, its lineage and its key, as the app builds them) is journaled and proved this run's
  by a GET of that id with this run's nonce in its title; one unproved id fails the method before the leave, and
  nothing else runs between the proof and the tap. An id the server adds to that chat between the proof and the
  phone's delete (the app's refresh after a finish can still write the row) is deleted without its own proof; a chat
  of one short message gets no new id. After the leave, `temporaryChatGoneAfterLeaving` judges by the server's answers
  for each id, the phone's own row for that key and the note in the next chat; it does not observe the drawer:
  which rows the drawer draws is covered by the app's unit tests.
- **Errors of the app.** The device hides error dialogs (`hide_error_dialogs`, so a launcher not responding just after
  boot cannot cover the app). The run therefore fails when the exported logcat holds the system's line for a fatal
  exception (`AndroidRuntime`) or a not-responding (`ActivityManager`, `ANR in`) of the app or its test process, with a
  fixed message and no log text. Another app's not-responding does not fail it; a force-stop or a kill (the survival
  test's) logs neither.
- **Temporary chats.** Their ids (`apofis-tmp-<uuid>`) are app ids for the journal and the cleanup. A journaled id that
  answers 404 at cleanup counts as gone (the app deleted it): it passes the cleanup, which is not by itself a pass of
  the scenario.
- **What the exported logcat names.** By design it names this run's test texts (prompts, captions) and journaled
  session ids: the cleanup needs the ids as proof of ownership. The harness's own new lines (the share check, the two
  reads, the ledger and the refusals) name none of them, and never a model or provider (checked with canaries by the
  self-test).

## Milestone 5

| Invocation | Selects | Model starts (proved upper bound) |
|---|---|---|
| `--m5-model` | `PictureE2eTest#agentPictureShows`: the agent is asked for one small picture; it must show under its reply and open in the viewer | 1 (one message, no steer) |

`PictureE2eTest` is reached no other way: `--smoke` and `--full` leave the class out, and `--test PictureE2eTest` and
`--test PictureE2eTest#<method>` are refused. The method costs one paid model turn, so who runs it is fixed: the owner,
or the controller after the owner's explicit go for that one run, starts the driver on the build host, and it drives the
emulator host. Never an agent on a general grant.

- **Its own ledger.** `--m5-model` reserves its one start in the ledger file `model-budget-m5` (limit 1), beside
  `model-budget-m4`, Milestone 4's ledger, which it never writes. Milestone 4's limit of 10 and every other selection
  are unchanged: only `--m5-model` moves to the new file, and it does so before the host lock is taken. The start is
  released only when the run failed before any attempt to hand the key to the device. The harness marks that handoff
  before it writes the key, so from the first attempt on the start stays counted, also when the write or the method
  failed, and a second `--m5-model` is refused. That refusal names the ledger by its file name and the limit, never by
  its path, and neither the reservation nor the cleanup's release and count lets through a diagnostic that would name
  the path. A count that `--m5-model` cannot read, after a successful reservation or in the cleanup, is logged
  `unknown`; that does not undo the reservation.
- **The port.** The gate sends the key to a URL that holds `APOFIS_HERMES_PORT`. Unset or empty means 8642. Otherwise it
  must be one to five decimal digits naming a port from 1 to 65535, which `--m5-model` checks before the key is read.
  Anything else, a longer number that pads a valid port with zeros included, ends the run with a fixed text that does
  not repeat the value: no request, nothing reserved.
- **The readiness gate.** Under the host lock, after the key is read and before anything is reserved, the build host
  asks the add-on once (`GET /apofis-media/v1/ping` on this host's loopback, directly: with none of the user's curl
  configuration and no proxy; it asks for the body unencoded, as the app does, and asks curl to stop at 4,097 bytes) and
  sorts the answer into one class. A transfer that curl stops, one that runs out of time (20 s) and any other curl
  failure are `ping failed`, read before any status. The gate never accepts a completed body over 4,096 bytes: it is
  `not ready or incompatible`, whatever the status. By its manual, a curl older than 8.4.0 does not stop a body of
  unannounced size: there such a body is bounded by the transfer time only, not by its size. A body file whose size
  cannot be read is `ping failed` too. Then the status decides: 404 or 405
  `add-on absent`, 401 `key refused`, any other status than 200 `ping failed`, and a 200 is `READY` only when the app's
  own ping would accept the answer, else `not ready or incompatible`. An empty body (a body file that curl did not leave
  counts as one) is classed by its status. A 200 is judged by its headers first and then by its body. The gate reads the
  response's headers from a dump it keeps in a private file, removes with the body file and never prints. It takes the
  dump only when all of it, at most 256 KiB, has one grammar: zero or more informational blocks (status 1xx, but not
  101), then exactly one final block, a 200, then nothing. A block is a status line (its version spelled `HTTP/1.0`,
  `HTTP/1.1`, `HTTP/2` or `HTTP/3`), field lines and one empty line; every line ends in LF, a CR before it allowed; a
  field line is a name of token characters, directly a colon, then printable ASCII and tabs. A dump the gate cannot read
  whole by this grammar is `not ready or incompatible`: another version spelling, a folded line, a blank before the
  colon, a byte above 0x7E, a second final status, a trailer block or an unterminated line, for example. The gate asks
  the add-on on this host's loopback directly, and the grammar is ASCII only, narrower than HTTP on purpose: a 200 with
  a non-ASCII byte in a header value (as some reverse proxies add) is `not ready or incompatible`. So is a final block
  with any `Content-Encoding` field that is not `identity` (in any letter case; each field counts on its own, and a list
  is no identity): the app refuses any other encoding before it reads the body. The body is `READY` only as strict UTF-8
  without a byte order mark; one JSON value nested at most 400 containers deep,
  with no `NaN`, `Infinity` or `-Infinity` anywhere; and an object with `name` equal to `"apofis-media"`, `protocol` the
  integer 1, `ready` the literal `true`, `max_bytes` a positive integer and `types` an array of strings that holds
  `"png"` (`1.0`, `1e0`, `true` and `"1"` are not an integer). So a byte order mark, another encoding than UTF-8, those
  three constants, nesting past the bound, a non-JSON body and wrong types are all `not ready or incompatible`. No class
  is final, `READY` included, before both files are removed, and no path is ever printed when a file cannot be counted
  or removed: a removal that fails is `ping failed`, and a temp file that stays, and with it the run's temp directory,
  fails an `--m5-model` run with a fixed text (other selections end as before). One line names the class, never the
  headers, the body or the status. Every class but `READY` ends the run with "nothing reserved, no model started".
- **The method and its logs.** The method's own new log lines and failure texts hold fixed facts: they name a step,
  never a label, a file name, a path, a reply text or a body. The shared driver helpers it uses log as they do for every
  model method (the server address, the harness's own prompt, the test session ids), so an exported log is not
  redacted: those logs stay on the owner's machines. The method fails before any send unless Settings, Pictures says
  Ready within 60 s. In a new chat it sends one fixed prompt (a 64 by 64 PNG in one colour, a two-column comparison
  table), awaits the completed run (300 s) and then the phone's own settlement of the chat. Three results, each on its
  own log line:
  - **Picture shows** (the pass): a drawn picture among the reply's attachment rows. The search looks at the reply's
    rows, also those below the fold, within its time and progress bounds: it has 120 s, and it gives a direction up
    when the list refuses a scroll or after three accepted scrolls in a row that changed nothing in the list. That is a
    bounded best effort, not a proof that every row was seen. After a pass it goes back to a row that is still loading
    and keeps it on screen until that row is through, the asked picture is drawn or the time to look for it is up. It
    prefers the picture the prompt asked for: one of another name is opened only when the asked one was not found,
    because no row still loading may be it or because only the last 10 s are left, which the search keeps, once it has
    seen such a picture, for going back to it. The tile is activated through its own click action (the tile is not
    tapped at screen coordinates; the setup steps tap, as every method's do), and the picture counts as shown only when
    the viewer's own window shows it: a window other than the chat's, with the viewer's close button. Logged `picture
    shows: true`.
  - **Name matched** (recorded): `true` only for a picture that was opened, when the viewer showed it and its tile's
    label names the file the prompt asked for. The line is written after the viewer showed the picture; a search that
    found none, a refused click or a viewer without the picture says `false`.
  - **Instructions followed** (recorded): the shown picture's path, read from the app's binding table (exactly one row
    for this chat, this reply and the shown name), contains `/cache/generated/images/` and stands in the reply's text
    as the app joined it (the reply's assistant rows, scanned once), outside fenced blocks, on a line that is exactly
    `MEDIA:` followed by that path (no space, marker or punctuation around it); and the reply draws a table: the app's
    own table bar (the table's title beside its Copy button) is on screen and no raw pipe line is. One fixed line,
    `instructions followed: true`, `false` or `A15 not shown` when it cannot be judged. On a message page that was
    full while nothing on it ended the reply, so that the reply may go on past it, only a missing line is left
    unjudged: a line that is found counts.
  The three lines appear however the method ends, also after a failure (a killed process writes no further line; for a
  failing device log see "Known limits"): each line the steps did not write is written with its fixed words (`false`,
  `false`, `A15 not shown`) before the journal's completing line. A missing recorded result never fails the method and
  never repeats the run. While the method waits for the picture, a line `tile states: ...` names the tile states it sees
  (string names only).
- **The kept chat.** `--m5-model` deletes nothing. The session journal must hold exactly the one scenario's send and
  chat line; anything else fails the run with "sessions may remain" and no id is touched. An empty journal fails the
  same way: once the key was handed to the device, a method that failed does not prove that it failed before it sent.
  Every id of that chat line that is verified as this run's (a GET on that exact id returns it with the run's nonce in
  its title) is logged `sessions: <id> kept for the phone check`, and no other id is, several when the chat has a
  lineage; an id that answers 404 is gone and is not kept. With no verified id the run fails and nothing is deleted.
  That GET follows the gate's curl policy: none of the user's curl configuration, no proxy, this host's loopback and the
  checked port (the other selections' requests are unchanged).
  The owner then opens that chat on the phone for the picture check, deletes it in the app and removes the picture
  file on the server by hand (`rm -i`): the harness does neither.
- **The verdict.** `evaluate` requires exactly one test row in the instrumentation results, the pass of
  `PictureE2eTest#agentPictureShows`; any other test, or that method reported twice, fails the run.
- **What the self-test covers.** The shell guards are tested offline: the selection, the port check, the ledger, the
  readiness gate, the kept chat and the verdict. Recording `curl`, `ssh` and `adb` executables are put first in `PATH`,
  `HOME` is a private directory, for the gate's cases and the kept chat's request a stand-in for `timeout` checks the
  harness's own time bound, and the last check asserts what the recorders saw. The device behaviour of the method has
  never been executed: no emulator has run `--m5-model` (CI runs the harness's self-test, not the emulator). On a host
  where a real Hermes listens, run it inside a network namespace, with a fresh `HOME`:
  `env HOME="$(mktemp -d)" unshare -rn bash tools/emulator/run-e2e-selftest.sh`. There the script is root in its user
  namespace, so it starts itself once more without any capability (`setpriv`): its checks that rely on file
  permissions keep their meaning. Run it in the foreground only: started in the background (`&` from a script or a
  tool) it inherits an ignored SIGINT, which bash cannot undo, and the check that interrupts an import then fails on
  correct code.

## Cleaning up by hand

Normally nothing is left: the script verifies it. If the postcheck cannot verify that the run's processes are gone,
the lock stays in place (`~/tmp/apofis-e2e/.state/lock.d`) and the script prints these commands. The script never
removes a lock it does not own, so a lock left by a dead run stays until you remove it:

```sh
ssh "$APOFIS_E2E_HOST" "pgrep -u \$(id -u) -af -- '[-]avd apofis-e2e|run-e2e[.]sh --(remote|in-shell)|adb -P 503[7] nodaemon'" # must print nothing
ssh "$APOFIS_E2E_HOST" 'rm -f ~/tmp/apofis-e2e/.state/lock.d/owner && rmdir ~/tmp/apofis-e2e/.state/lock.d'
```

Leftover run directories are removed by the next run. The AVD is deleted at the end of every run; a run finding one
left behind deletes it first.

To remove everything from the emulator host:

```sh
cd ~/tmp/apofis-e2e
nix develop .#emulator -c env ANDROID_AVD_HOME="$PWD/.state/avd" avdmanager delete avd -n apofis-e2e # if one is left
# then delete ~/tmp/apofis-e2e (run artifacts in .state/runs, Gradle caches in .state/gradle) with your file manager
# or rm; the emulator and image stay in the Nix store until the next garbage collection.
```

## Known limits

An emulator cannot test real push delivery through ntfy (the fake stands in for it), haptics, blur and rendering quality on real GPUs, OEM battery
optimisation and app killers, real mobile network handovers, or biometric hardware. Airplane mode and screen-off
are simulated through `cmd connectivity` and key events, which is close to, but not the same as, a phone in a
pocket: airplane mode cuts the emulator's virtual Wi-Fi and cellular, so the app really loses the path to
`10.0.2.2` (the scenarios assert the status line shows it), and screen off does not put the emulator into Doze
within 40 s. The Connect screen cannot be captured in screenshots (`FLAG_SECURE`).

Milestone 5: the table part of the "instructions followed" result proves that the app drew a table in the reply, not how
many columns it has (the check is the app's own table bar, the table's title beside its Copy button, and no raw pipe
line on screen; when the method cannot tell that structure apart in the accessibility tree, the result is `A15 not
shown`); the result is recorded, never required. The `MEDIA:` line check reads the server's text uncut, so it can also
count a line the app never scanned (one after the sixteenth distinct path the app takes from a reply, or past the
400,000 characters it stores of one row), which takes a reply unlike the short one this method's prompt asks for. The
gate's reading of the response headers has only been exercised with the selftest's recorder, never with a real curl;
if a run refuses a READY add-on as not ready or incompatible, look there first. The budget ledger is enforced by the
driver on the build host; the script's internal worker entry points are trusted, as for the Milestone 4 ledger. A
second loading picture whose row is partly cut off can keep the search waiting on it. The three result lines are written
to the device log: if the log itself fails, no line can be promised (the journal's completing line is written
independently of that). The attachment tree self-test, `HarnessSelfTest#attachmentRowIsItsReplysItem`, runs
automatically in the `--smoke` and `--full` selections, not in `--m5-model`, and can also be selected by name with
`--test`, always on the emulator. The e2e module has no host test source set, so this check of the `attachment:`
mapping of `UiTree` runs only in an emulator run that selects it.
