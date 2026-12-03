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

## Verify

1. The release job is green. `gh release view v<version> --json isPrerelease,assets,body` shows `isPrerelease: false`, one asset `apofis-<version>.apk` and a `versionCode: N` line. N is greater than every `versionCode:` value in the notes of the earlier releases:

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

- A transient failure of a release not yet published: `gh run rerun <run id>`.
- A failure a rerun cannot fix abandons that tag; it stays where it is. If the tested commit is unchanged, the next patch tag goes on the same SHA. If the fix lands on `main`, it is a new candidate that passes the full scenario set first.
- A certificate mismatch is a stop for the owner. Never change `release/signing-cert.sha256` to get past it.
- A published bad release: publish the next patch tag with a higher versionCode first, then mark the bad release as a pre-release and check that `releases/latest` names the new tag.
