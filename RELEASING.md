# Releasing Apofis

Each push to `main` triggers a pre-release build. Unless superseded, it publishes a signed APK with the next patch name followed by `-pre.N`, tag `pre-N` and versionCode `N`, where `N` is the CI run number. Normal releases use signed tags named `vX.Y.Z`.

## The rules that never change

- A release tag points only at the commit that passed CI and the full emulator scenario set (the candidate). Any later commit on `main` must pass that set again before it can be tagged.
- A pushed tag is never moved or deleted, not even when its release job failed before publishing.
- The APK signing key never changes. Its certificate digest is in `release/signing-cert.sha256`; a release whose certificate differs is never published, and the file is never changed to make one pass.
- Tags are signed by the SSH key in `release/allowed-signers` (fingerprint `SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM`). If signing fails, no tag is pushed; a tag signed with any other key is a new decision for the owner.

## The freeze

From the moment a candidate is recorded, nothing merges to `main` except a commit that replaces the candidate (a fix needed by the scenario set, or a release repair under "Rollback" below). That commit becomes the new candidate and reruns the full scenario set. The freeze ends when the release job is green and both checks under "Verify" have passed. If the outcome is "no tag" or "tag not pushed", the freeze stays until the owner decides. The owner's report from the Pixel is a trial check, not a merge gate; if the published release needs an installation fix, publish the fix in the next patch release.

## Make the tag

Only one procedure makes a tag, for the controller and for the owner alike. It runs `scripts/tag-release.sh` taken from the tested commit itself, never from a working tree, from the main checkout:

```sh
GIT_NO_REPLACE_OBJECTS=1 git fetch --no-tags --no-prune --no-prune-tags --refmap= origin refs/heads/main &&
  GIT_NO_REPLACE_OBJECTS=1 git show <SHA>:scripts/tag-release.sh | bash -s -- <version> <SHA> SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM <ledger file>
```

The fetch names `main` only and never prunes or fetches tags, so no local tag is removed or added; `GIT_NO_REPLACE_OBJECTS=1` makes git read the real objects, never local replacements.

It stops with a message and pushes nothing unless, in order:

1. the ledger is a regular file, and its last line that starts with `Candidate passed: ` is exactly `Candidate passed: <SHA>`;
2. the same named fetch of `main` succeeds and `main` on origin, as `git ls-remote` reads it now, is exactly `<SHA>`;
3. origin has exactly one push URL and it equals its fetch URL, so the repository checked is the one that receives the tag;
4. the newest push run of `ci.yml` on `main` for `<SHA>` in origin's repository succeeded (`gh run list --repo <origin URL> --branch main --event push`, so a pull request run, the tag's own run or a fork's run never counts);
5. the allowed signers are read from `<SHA>:release/allowed-signers`, not from the working tree;
6. if `v<version>` already exists on `origin`: a local `v<version>` with a different id stops the run (the owner removes it); otherwise the object origin advertised is fetched by name into `FETCH_HEAD` only, must be the object received, must pass the check below, and the script stops there without writing a ref. If it exists only here, that object must pass the check and is pushed. It never retags or deletes;
7. otherwise it creates the signed annotated tag `v<version>` on `<SHA>` (`git tag -s`, message `Apofis <version>`), which then passes the same check.

The check works on the tag object's id, read once: an annotated tag whose own name is `v<version>`, on `<SHA>`, verified against the allowed signers with the expected fingerprint. Exactly that object is pushed, as the typed source `<id>^{tag}` (a ref named like the id cannot be taken instead), with `--no-follow-tags` and without force, so no other tag goes along. Success is printed only when origin, read back after the push, holds that id.

A run that finishes ends with a line that starts with `tag-release:`. No final `tag-release:` line means the outcome is unknown, not that the script did not run; rerun the procedure and confirm the remote tag before recording the outcome. After a failed or unconfirmed push, run the same command again; it checks the tag on origin and never retags. A local tag that was never pushed and fails the check stays; it is the owner's to remove with `git tag -d v<version>`, since the script never deletes.

If signing fails, nothing is pushed: put "tag not pushed: signing failed" and the filled-in command in the handoff, to be run from the main checkout once signing works.

## The tag guard in CI

The release job checks every ref before any APK signing secret is used. A tag must match `^v[0-9]+\.[0-9]+\.[0-9]+$`, its commit must be an ancestor of `origin/main`, and the tag must be annotated, carry its own name, sit on that commit, and have a good SSH signature by the key in that commit's `release/allowed-signers` (`scripts/check-release-tag.sh`). A push to any branch other than `main` stops. The guard catches mistakes; it is not a trust boundary, since anyone who can push a tag can also change the workflow. A GitHub tag protection rule for `v*` is the owner's option.

After the build, `scripts/check-signing-cert.sh` requires exactly one signer whose certificate digest equals `release/signing-cert.sha256`, before the publish lock is taken.

The same full check that a pull request runs (the Python suites, the emulator harness self-test, the pin path guard, lint, the unit tests with the golden verification, the release policy test and the script self-tests) also runs for every push to `main` and for every pushed tag, with a read-only token. These jobs run in parallel. The debug test matrix partitions compiled classes, including future tests, and verifies goldens in each shard. To reproduce a single shard, for example the first of eight, run `./gradlew -PdebugTestShard=0/8 testDebugUnitTest --rerun verifyRoborazziDebug`; omit the property for the whole suite. The `check` status requires every job and shard to succeed. The release job runs for pushes only and waits for that status on the same commit.

## How a release is signed and published

The release job's `Build` step is the only one that receives a signing secret. It decodes the keystore under `umask 077` into a private directory of the runner, runs `./gradlew assembleRelease` with the four signing variables, and removes the keystore when the step ends, after success or failure. A further step with `if: always()` removes anything left. Neither the keystore's path nor a password is written to `GITHUB_ENV`, so no later step, test or script sees one. Lint and the unit tests finished before the `check` gate passed.

Under the publish lock, `scripts/publish-release.sh` first reads every release, page by page, so the repository is known to be visible to the run's token. Then it reads the run's own tag by the service's own HTTP status (`gh api --include`): a tag that cannot be read is refused, never taken for absent. A main run whose `pre-N` tag already exists is refused, whatever commit it names: without a release of that tag nothing explains the tag (which run or hand made it, and whether a release of it was ever published, the tag and the list do not tell), with a release the run verifies that release. A release whose tag is gone, and a tag run without its `vX.Y.Z` tag or with it on another commit, are refused too. Only a main run with no tag at all and a tag run with its tag on the run's commit go on, and then the script:

- skips a main run (the `Skipping pre-release:` notice) or refuses a tag run when a published release already carries a versionCode as high as this run's. Only positive evidence counts: the other release is published (`draft` false with a real RFC 3339 publication timestamp and a known offset), and its code is in its `pre-N` name or in exactly one canonical `versionCode: N` line of its notes (at the start of its line, an unpadded number without a sign, with at most the one carriage return of CRLF). A mention in a sentence is no evidence: such a release supersedes nothing. A padded or signed number, two lines, notes that are not text or a record whose publication cannot be told refuse the run instead of skipping it; a draft never counts;
- makes the release once (`gh release create`), then reads it back and verifies it;
- when a release with this run's tag already exists, never makes, edits or deletes anything: it verifies that release instead, whatever newer releases exist, and the run succeeds only if the record is a release record of that tag, published, of the run's channel, has its tag on the run's commit, exactly one canonical `versionCode: N` line with the run's code, and exactly one asset `apofis-<version>.apk` with the built APK's size and SHA-256 (the expected asset is downloaded and hashed when its name matches and the API gives no digest or `null`; a digest of another shape fails the run). So a rerun of a run that already published verifies and publishes nothing.

The lock (`scripts/release-lock.sh`) is the git ref `refs/locks/publish`. It is never deleted: a holder releases it by a non-forced fast-forward to a released marker, a commit with the message `apofis publish lock released v1` whose only parent is the held lock. That update succeeds only while the ref still names the held lock, so a holder whose stale lock was taken over cannot remove the replacement's lock. A later run takes a ref that points to such a marker at once; any other commit at the ref is an active lock, taken over only when it is older than `LOCK_STALE_SECONDS` (20 minutes). The marker is recognized by exactly that message, or that message ended by the single line feed the Git command line gives a commit message, and by exactly one parent that is a commit id: a commit of any other shape is not a marker. A lock's age is its author date as the API gives it, `YYYY-MM-DDTHH:MM:SSZ`. A commit at the ref without such a date is neither taken over nor broken: the step waits for it and prints a warning that names it, so a malformed commit never hands the lock to a waiter. The `Publish release` step is bounded at 15 minutes once it has started. That bound does not prove that a runner stopped (a lost runner never runs its own cleanup) and does not bound the time between dating the lock commit and starting the step. A holder whose lease ran out can no longer change the lock (its update is refused), but a delayed request of it can still reach the service, so the lease alone is never read as proof that an older run did nothing after it.

### Recover a failed publication

The publication step names the affected tag in every failure and, once its inputs are read, prints what this run built (`This run built <asset>: <n> bytes, sha256 <digest>`). Its last line is one recovery line for the case at hand. Removal is advised in two states only, both proven by what the script read: a pre-release of the run proven incomplete (its release and its `pre-N` tag), and a draft release proven to be the run's own and incomplete (the draft release alone, never a tag). Every other message keeps the tag, the release and its bytes where they are and says so. Outside the one positively identified incomplete pre-release case, no tag is advised deleted or moved; a `vX.Y.Z` tag is never advised deleted or moved. Where a rerun could not publish (the tag is not this run's to publish under, or it exists without a release) the message says that a newer release is published instead. Nothing below is done by a script: a published release is never edited or deleted automatically. Every rerun below means the failed jobs of a run made by the updated workflow only, never a run made before the released marker existed and never a tag newly pushed on such a commit (see "The publish lock: the rollout boundary and the runs before it").

- **The releases could not be read** (`the releases could not be read`): nothing was published. Run the failed jobs of the run again (`gh run rerun <run id> --failed`) once the API answers.
- **The tag could not be read** (`could not be read`, `cannot be established`): nothing was published and nothing was skipped. The service answered something that is neither the tag nor its confirmed absence (another status, no status line, a document of another shape). Nothing is removed: the owner inspects the tag by hand against the message, fixes what fails (the token, the API) and reruns the failed jobs.
- **The tag is not this run's to publish under** (`points at commit`, `without any release`, `does not exist`): nothing was published and nothing was skipped. The tag sits on another commit, or a `pre-N` tag exists without any release (which run or hand made it, and whether a release of it was ever published, the tag and the list do not tell), or a release exists whose tag is gone, or a tag run lacks its tag. Nothing is removed or changed: no tag is deleted or moved or made again. While the tag is not this run's to publish under, the failed jobs of this run are not rerun (a rerun is refused the same way); the owner settles the cause by hand, and a newer release is published instead (the next push to main, or the next patch tag).
- **Whether the run is superseded cannot be told** (`cannot be told`): another release is neither a draft nor provably published, or its notes carry a versionCode line that is not canonical. Nothing was published and nothing was skipped. The owner inspects the release the message names by hand (its notes, its publication state), corrects it by hand if it is wrong, and reruns the failed jobs.
- **The release was made but could not be verified** (`was created but could not be verified`): the release exists, or its record could not be read back. The message says which: an unreadable record, or one of another tag or shape, asks for inspection by hand and nothing is removed; an incomplete release or other bytes are the two cases below. A rerun of the failed jobs verifies the existing release and publishes nothing.
- **The release was not made** (`was not made`): the creation command failed, which proves nothing by itself. The script read the releases and the tag again, and its message says what that showed: no release listed and no tag (a main run: fix the cause and rerun the failed jobs, which publish again), or no release listed and the tag where it was (a tag run: the same), or a tag now without a release (the case above: nothing is removed and the run is not rerun under it), or a draft (the draft case below), or the release complete (the command failed after the service finished; the script says so and the run succeeds), or something it could not read (inspect by hand; nothing is removed).
- **A published release of the run is incomplete** (no asset, an unuploaded or wrongly named asset, and nothing else wrong): this narrow classification requires a usable publication timestamp and positive matching tag, channel and version evidence. Every required asset field must be present and known; any size/digest conflict, malformed digest, unknown time or state, or missing/null required field makes it inspection-only instead. A wrongly named asset needs a matching digest from that asset record. If its digest is absent, preserve the release, tag and assets for inspection. For a proven incomplete pre-release, the owner removes the incomplete release and its `pre-N` tag by hand and reruns the failed jobs, or uploads a retained APK with the right bytes by hand. For a `vX.Y.Z` tag the tag is never deleted or moved: the owner uploads the retained APK by hand or publishes a newer release first and marks this one as a pre-release.
- **The published bytes differ from this run's bytes** (another size or digest, `left as it is`): a rebuilt APK is not the published one. The published APK is never removed or replaced for a rebuild. If it is wrong, publish the next release first and mark this one as a pre-release (see Rollback).
- **The asset record carries a digest of another shape** (`which is not sha256 followed by 64 hex digits`): the script neither trusts that digest nor replaces it by the bytes. The message prints what this run built; the owner inspects the release and asset record by hand and may download the asset to compare its SHA-256 with the printed local digest. That manual comparison alone does not establish either the incomplete-release case or the different-bytes case. While the stored digest or any publication/asset state is unresolved, the owner does not remove the release or tag and does not upload or replace bytes.
- **A draft of the run's tag is left** (`it is a draft`): an earlier attempt stopped before publishing, proven by the release list and by everything else in the record matching this run (its tag on this run's commit, its channel, its version code), with a null publication time and no unknown or conflicting asset evidence. A draft that conflicts with this run in any of these, has a non-null or invalid publication time, or has missing, unknown or conflicting byte metadata is not this run's to remove and belongs to the last case. Only after those positive checks, the owner inspects it by hand and deletes the draft release by hand, never a tag. For a `vX.Y.Z` tag the tag stays where it is and the failed jobs of this run are rerun, which publishes under it. For a `pre-N` tag: if the tag is then left without a release, the failed jobs are not rerun (a rerun is refused under a tag without a release) and the next push to main publishes the next pre-release instead; if the tag went with the draft, the failed jobs are rerun and publish it.
- **Two records carry the tag**, or the release is of the wrong channel, commit or version code, or a record is not a release record, or a draft conflicts with this run: the owner inspects the tag by hand. The script never decides which record is right and removes nothing; a rerun of the failed jobs is refused again until the cause is settled by hand.

### The publish lock: the rollout boundary and the runs before it

A run made by the workflow from before the released marker existed deletes the lock ref when it releases. If such a run was still alive while a run of the new workflow took over its lock, its deletion would remove the new holder's lock and a third run could enter. So the first new lock user starts only after every release run of the old workflow, on `main` and on tags, has finished its cleanup, and after the queued jobs are checked: the controller records both before the merge of the new workflow, and publication is held if that cannot be established. The two protocols are never mixed.

**Never rerun a release run that was made before the released marker existed**: a run of a commit whose workflow file has no `needs: check` in its release job (`git show <commit>:.github/workflows/ci.yml`, where `<commit>` is the commit the run was made for: the pushed commit for a `main` run, the tagged commit for a tag run), not even to retry a transient failure. It would run the old release code against the new lock. The same holds for a replacement tag: a tag newly pushed on such a commit runs that commit's workflow, so a candidate that needs a new tag must itself be on the updated workflow. Recover with a run of the current workflow: rerun only failed jobs of runs made by it, or push the fix as a new commit.

## Verify

1. The release job is green. `gh release view v<version> --json isPrerelease,assets,body` shows `isPrerelease: false`, one asset `apofis-<version>.apk` and a `versionCode: N` line. N is greater than the versionCode of every earlier release: the `N` of its `pre-N` tag, or the canonical `versionCode: N` line of its notes (a versionCode mentioned inside a sentence counts for nothing, as for the script):

   ```sh
   gh api --paginate repos/knightdave/apofis/releases --jq '.[] | select(.tag_name != "v<version>") | .body'
   ```

2. `gh api repos/knightdave/apofis/releases/latest --jq .tag_name` prints `v<version>`. Download the asset (`gh release download v<version> -p '*.apk'`) and check it:

   ```sh
   scripts/check-signing-cert.sh "$ANDROID_HOME/build-tools/<build-tools>/apksigner" apofis-<version>.apk release/signing-cert.sha256
   "$ANDROID_HOME/build-tools/<build-tools>/aapt2" dump badging apofis-<version>.apk | head -1
   ```

   The badging shows package `xyz.rycerz.apofis`, `versionName='<version>'` and the versionCode N of step 1. `<build-tools>` is the `build_tools` value that `scripts/sdk-versions.sh` prints.

## Releases with the picture add-on

### The pin

The release job writes a nonempty `APOFIS_COMMIT` only when every pin check of
`scripts/check-server-pin.sh` passes. A `::warning::` from that script means the build shows no
install command; that candidate is not handed to the owner.

### The candidate check

For a release that carries the add-on, the owner checks the candidate in this order:

1. **Start state.** The server URL has no `/p/<profile>` part, and any proxy forwards
   `/apofis-media/`. Settings, Pictures says "Add-on needed" and shows a command naming the
   candidate's `<SHA>`.
2. **Install.** Run that command on the gateway host as the account the gateway runs as, with the
   gateway's `HERMES_HOME`. Never add `--force`.
3. **Restart.** Continue only after the installer's output shows the expected Location under that
   home and `Plugin apofis-media enabled.`; otherwise stop without restarting. Then run
   `hermes gateway restart` once.
4. **Ready.** In Settings, Pictures, Check again shows "Ready".
5. **Verifier.** On the gateway host as the same account, run
   `python3 -I <Location>/verify.py --port <API server port>; echo "exit=$?"`. V1 to V9 must all be
   PASS and the exit status must be `exit=0`.
6. **Phone picture.** Immediately before the paid send, tap Check again and wait for "Ready".
   With the owner's grant for one paid model turn, make a picture and show it on the phone under
   its reply. It must still show and open offline after airplane mode is on, App
   info, Force stop, and the app and chat are opened again. Turn airplane mode off afterwards.
7. **Clean up.** Remove the test picture with `rm -i`, then delete the chat used for the check.

The full install, verify, update and rollback steps are in
[server/apofis-media/README.md](server/apofis-media/README.md). A step declined or not run is
recorded "unverified", never "passed".

### Two different records

`Picture acceptance passed: <SHA>` is written when Check again showed Ready, the verifier passed,
and the phone showed the picture on that same SHA. No script reads this record.

`Candidate passed: <SHA>`, the record `scripts/tag-release.sh` reads, is written only when every
existing release gate of this file has evidence on that same SHA: the push run of `ci.yml` on
`main` is green, the full emulator scenario set passed on it, the freeze held, and `main` on origin
is that SHA. Picture acceptance alone never makes a commit taggable. No extra paid scenario is run
or requested implicitly: the emulator set and every paid turn are granted by the owner.

### Candidate retention

The candidate's pre-release `pre-<N>` stays published and unedited, with its asset unchanged, until
the owner's checks end. A later push to `main` does not replace it as the build of the owner's
trial. A retained older build is never taggable once `main` has moved past it, because the tag
rules require `main` on origin to be the candidate's SHA. A replacement commit or a version edit is
a new candidate and passes every check again.

Publication is skipped when the versionCode is not higher (`scripts/publish-release.sh`), so the
controller confirms that the pre-release exists before the handoff.

### Checking the downloaded candidate APK

As under "Verify" for a release, `scripts/check-signing-cert.sh` must pass on the downloaded
candidate APK, and `aapt2 dump badging` must show package `xyz.rycerz.apofis`, the expected
versionName and versionCode `<N>`.

### The version

The owner chooses each normal release version; CI takes its name from the signed tag without the `v`. For a main build, CI finds the highest `vX.Y.Z` reachable from the build commit, compares the three numbers as decimals and increases the patch by one. For example, `v0.2.0` gives `0.2.1-pre.N`; this does not commit the next normal release to `0.2.1`. With no reachable `v*` tag, CI uses `0.1.0-pre.N`. A malformed `v*` tag is ignored if a valid one is reachable; if all reachable `v*` tags are malformed, the build stops.

## Rollback

- A transient failure of a release not yet published: `gh run rerun <run id> --failed`, for a run made by the current workflow only (see "The publish lock: the rollout boundary and the runs before it"); the same holds for a replacement tag, which runs the workflow of the commit it is pushed on, so the candidate must itself be on the updated workflow. A rerun of a run that already published verifies the existing release and publishes nothing.
- A failure a rerun cannot fix abandons that tag; it stays where it is. If the tested commit is unchanged, the next patch tag goes on the same SHA. If the fix lands on `main`, it is a new candidate that passes the full scenario set first.
- A certificate mismatch is a stop for the owner. Never change `release/signing-cert.sha256` to get past it.
- A published bad release: publish the next patch tag with a higher versionCode first, then mark the bad release as a pre-release and check that `releases/latest` names the new tag.
