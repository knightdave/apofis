# Releasing Apofis

Each push to `main` builds, signs and publishes a pre-release: tag `pre-N`, versionCode `N` (the CI run number), name `X.Y.Z-pre.N`, where `X.Y.Z` is the patch after the highest `vX.Y.Z` tag of the commit. A normal release is a signed tag `vX.Y.Z` on `main`; the owner chooses the version, and CI takes the name from the tag.

## The rules that never change

- A release tag points only at the commit that passed CI and the full emulator scenario set (the candidate). Any later commit on `main` must pass that set again before it can be tagged.
- A pushed tag is never moved or deleted, not even when its release job failed before publishing.
- The APK signing key never changes. Its certificate digest is in `release/signing-cert.sha256`; a release whose certificate differs is never published, and the file is never changed to make one pass.
- Tags are signed by the SSH key in `release/allowed-signers` (fingerprint `SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM`). If signing fails, no tag is pushed; a tag signed with any other key is a new decision for the owner.

## The freeze

From the moment a candidate is recorded, nothing merges to `main` except a commit that replaces the candidate (a fix needed by the scenario set, or a release repair under "Rollback" below). That commit becomes the new candidate and reruns the full scenario set. The freeze ends when the release job is green and both checks under "Verify" have passed. If the outcome is "no tag" or "tag not pushed", the freeze stays until the owner decides. The owner's report from the Pixel is a trial check, not a merge gate; if the published release needs an installation fix, publish the fix in the next patch release. The freeze also keeps a push to `main` and a tag from publishing at the same moment: nothing locks the two against each other.

## The candidate

A commit of `main` is the candidate when all of this holds for that one SHA:

1. The push run of `ci.yml` on `main` is green, and its pre-release `pre-N` exists (a run that is not newer than a published release publishes nothing).
2. The full emulator scenario set passed: `tools/emulator/run.sh` on a machine with KVM, see [tools/emulator/README.md](tools/emulator/README.md). It uses a private server with a scripted model, so it costs no model turn.
3. The freeze held and `main` on origin is still the SHA.

Then write `Candidate passed: <SHA>` into the ledger, the file that `scripts/tag-release.sh` reads. The pre-release `pre-N` stays published and unchanged until the owner's checks end. A new commit or a version edit is a new candidate.

## Picture check on the phone

For a release that carries the picture add-on, the owner also checks the candidate on the phone:

1. Without an add-on, Settings, Pictures says "Add-on needed". With one that is too old, the row in Settings, Speech that needs a newer one says so. Either shows a command that names the candidate's SHA.
2. Install the add-on with that command, restart the gateway and run the `curl` checks, as in [server/apofis-media/README.md](server/apofis-media/README.md). Settings, Pictures, Check again then says "Ready".
3. With one paid model turn that the owner grants, make a picture. It shows under its reply, and still opens offline after airplane mode on, a force stop and a restart of the app.
4. With "Hermes" chosen in both rows of Settings, Speech: speak a message, and have a reply read aloud.
5. Remove the test picture and the test chat.

A step that was declined or not run is recorded "unverified", never "passed".

## Make the tag

Always with the script of the tested commit itself, never from a working tree, from the main checkout:

```sh
GIT_NO_REPLACE_OBJECTS=1 git fetch --no-tags --no-prune --no-prune-tags --refmap= origin refs/heads/main &&
  GIT_NO_REPLACE_OBJECTS=1 git show <SHA>:scripts/tag-release.sh | bash -s -- <version> <SHA> SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM <ledger file>
```

The fetch names `main` only and never prunes or fetches tags. The script creates and pushes the signed annotated tag `v<version>` only when the last `Candidate passed:` line of the ledger names the SHA, `main` on origin is that SHA, origin has one push URL equal to its fetch URL, the newest push run of `ci.yml` on `main` for the SHA succeeded, and the tag verifies against that commit's `release/allowed-signers` with the given fingerprint. It never retags or deletes. Its last line starts with `tag-release:`; without that line the outcome is unknown. After a failed or unconfirmed push, run the same command again. If signing fails, nothing is pushed: record "tag not pushed: signing failed" with the filled-in command.

## What CI refuses

- A release from anything but `main` or a `v*` tag, and a tag that is not a signed, annotated `vX.Y.Z` of its own name on a commit of `main` (`scripts/check-release-tag.sh`, before any signing secret is used). This catches mistakes only: whoever can push a tag can also change the workflow. A GitHub tag protection rule for `v*` is the owner's option.
- An APK whose signing certificate is not the recorded one (`scripts/check-signing-cert.sh`).
- A version that is not newer: when a published release has a versionCode at least as high, a `main` run publishes nothing and a tag run fails.

Only the release job's `Build` step receives the signing secrets.

## The release page and recovery

`scripts/publish-release.sh` creates a release once and never edits or deletes a release or a tag. The notes start with `versionCode: N`. After a normal release, write the notes on its page by hand, but **keep that first line**: the script reads it.

- A run failed: rerun its failed jobs (`gh run rerun <run id> --failed`). A run that already published changes nothing.
- A leftover draft is visible to the owner only and may be deleted.
- A release page made by hand before its job got there has no APK and stops the run: delete the page, not the tag, and rerun.
- A published release is never replaced: publish the next one.

## Verify

1. The release job is green. `gh release view v<version> --json isPrerelease,assets,body` shows `isPrerelease: false`, one asset `apofis-<version>.apk` and a `versionCode: N` line, with N above that of every earlier release.
2. `gh api repos/knightdave/apofis/releases/latest --jq .tag_name` prints `v<version>`. Download the asset (`gh release download v<version> -p '*.apk'`) and check it, with `<build-tools>` as `scripts/sdk-versions.sh` prints it:

   ```sh
   scripts/check-signing-cert.sh "$ANDROID_HOME/build-tools/<build-tools>/apksigner" apofis-<version>.apk release/signing-cert.sha256
   "$ANDROID_HOME/build-tools/<build-tools>/aapt2" dump badging apofis-<version>.apk | head -1
   ```

   The badging shows package `pl.rycerz.apofis`, `versionName='<version>'` and the versionCode N. A downloaded candidate APK is checked the same way.

## Rollback

- A failure that a rerun cannot fix abandons that tag; it stays where it is. If the tested commit is unchanged, the next patch tag goes on the same SHA. A fix that lands on `main` is a new candidate and passes the full scenario set first.
- A certificate mismatch is a stop for the owner. Never change `release/signing-cert.sha256` to get past it.
- A published bad release: publish the next patch tag with a higher versionCode first, then mark the bad release as a pre-release and check that `releases/latest` names the new tag.
