#!/bin/sh
# Usage: publish-release.sh <apk>   (run while holding the publish lock)
# Publishes only if no published release carries a versionCode as high as this run's. pre-N
# tags carry the code in their name, other releases in a "versionCode: N" line of their notes.
# A stale main pre-release is skipped; a stale tag release fails.
# A release that already carries this run's tag is never made again and never changed. It is
# verified as this run's release: published, of the run's channel, its tag on the run's commit,
# the run's version code in its notes, exactly one asset with the built APK's name, size and
# SHA-256 (fetched and hashed when the API gives no digest; a digest of another shape fails the
# run). Then the run succeeds. Anything
# else fails the run and names the tag. The same is verified after a creation, so an
# incomplete release never reads as the stale-main skip. No release is ever edited or deleted.
# The releases are read page by page; a page that cannot be read fails the run before anything
# is made. RELEASING.md, "Recover a failed publication", says what the owner does then.
set -eu
[ $# -eq 1 ] || { echo "usage: $0 <apk>" >&2; exit 2; }
exec python3 -I - "$@" <<'PY'
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time

PER_PAGE = 100
MAX_PAGES = 50
READBACK_ATTEMPTS = max(1, int(os.environ.get("PUBLISH_READBACK_ATTEMPTS", "3")))
READBACK_PAUSE = float(os.environ.get("PUBLISH_READBACK_PAUSE", "5"))
RECOVERY = 'RELEASING.md, "Recover a failed publication"'
PRE_TAG = re.compile(r"^pre-([0-9]+)$")
RELEASE_TAG = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+$")
CODE_ANYWHERE = re.compile(r"versionCode: ([0-9]+)")
CODE_LINE = re.compile(r"^versionCode: ([0-9]+)\r?$", re.M)
COUNTS = {2: "two", 3: "three", 4: "four"}


class Refused(Exception):
    """A read or a change that did not answer as it must."""


def say(line):
    sys.stdout.write(line + "\n")


def stop(reason, lines):
    say("::error::publish-release: " + reason)
    for line in lines:
        say(line)
    sys.exit(1)


def gh(*args, what, verb="read"):
    """Runs gh: its output when it succeeds, a Refused carrying gh's own last words when not."""
    done = subprocess.run(["gh", *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if done.returncode != 0:
        words = " ".join(line.strip() for line in done.stderr.splitlines() if line.strip())
        raise Refused("%s could not be %s: %s" % (what, verb, words[:400] or "gh exited with %d" % done.returncode))
    return done.stdout


def read_json(path, what):
    text = gh("api", path, what=what)
    if not text.strip():
        raise Refused("%s answered nothing" % what)
    try:
        return json.loads(text)
    except ValueError as error:
        raise Refused("%s is not JSON (%s)" % (what, error))


class Publication:
    def __init__(self, apk):
        env = os.environ
        self.repo = env.get("GITHUB_REPOSITORY", "")
        self.sha = env.get("GITHUB_SHA", "")
        self.kind = env.get("GITHUB_REF_TYPE", "")
        self.code_text = env.get("APOFIS_VERSION_CODE", "")
        self.name = env.get("APOFIS_VERSION_NAME", "")
        self.tag = env.get("RELEASE_TAG", "")
        self.run_id = env.get("GITHUB_RUN_ID", "?")
        problems = self.input_problems(apk)
        if problems:
            stop("the inputs of this run do not describe a release:", problems
                 + ["Nothing was published.", "Recovery: %s (%s)." % (RECOVERY, self.tag)])
        self.code = int(self.code_text)
        self.prerelease = self.kind == "branch"
        self.asset_name = "apofis-%s.apk" % self.name
        self.apk = apk
        with open(apk, "rb") as handle:
            self.built = handle.read()
        self.local = hashlib.sha256(self.built).hexdigest()

    # The inputs: what the workflow's Set version step wrote. Anything else is a mistake of the
    # workflow, and no release is made from it.
    def input_problems(self, apk):
        found = []
        if not re.fullmatch(r"[A-Za-z0-9._-]+/[A-Za-z0-9._-]+", self.repo):
            found.append("GITHUB_REPOSITORY is not an owner and a repository: %r" % self.repo)
        if not re.fullmatch(r"[0-9a-f]{40}", self.sha):
            found.append("GITHUB_SHA is not a commit id: %r" % self.sha)
        if not re.fullmatch(r"[1-9][0-9]*", self.code_text):
            found.append("APOFIS_VERSION_CODE must be a positive decimal number without padding, not %r" % self.code_text)
        if self.kind == "tag":
            if not RELEASE_TAG.match(self.tag) or self.name != self.tag[1:]:
                found.append("a tag run releases vX.Y.Z and names it without the v: RELEASE_TAG %r, APOFIS_VERSION_NAME %r"
                             % (self.tag, self.name))
        elif self.kind == "branch":
            if self.tag != "pre-" + self.code_text:
                found.append("a main run releases pre-<versionCode>: RELEASE_TAG %r, APOFIS_VERSION_CODE %r"
                             % (self.tag, self.code_text))
            if not self.name or "/" in self.name or not re.fullmatch(r"[A-Za-z0-9._+-]+", self.name):
                found.append("APOFIS_VERSION_NAME is not a release name: %r" % self.name)
        else:
            found.append("GITHUB_REF_TYPE must be branch or tag, not %r" % self.kind)
        if not os.path.isfile(apk):
            found.append("the APK %s is not a file" % apk)
        return found

    def recovery(self, found=()):
        where = RECOVERY
        if self.kind == "tag":
            return ("Recovery: the tag is never deleted or moved. The owner inspects %s by hand and repairs the release "
                    "there, or publishes a newer release first and marks %s as a pre-release (%s)." % (self.tag, self.tag, where))
        if any("this run built" in line for line in found):
            return ("Recovery: the published APK is left as it is. If it is wrong, the owner publishes a newer release "
                    "first and marks %s as a pre-release (%s)." % (self.tag, where))
        return ("Recovery: the owner inspects %s by hand. An incomplete release and its tag are removed by hand before "
                "the failed jobs of this run are run again, or the retained APK is uploaded by hand (%s)." % (self.tag, where))

    def list_releases(self):
        """Every release record, page by page. Drafts are listed too: the job's token sees them."""
        records = []
        page = 1
        while True:
            found = read_json("repos/%s/releases?per_page=%d&page=%d" % (self.repo, PER_PAGE, page),
                              "the list of releases, page %d" % page)
            if not isinstance(found, list) or not all(isinstance(item, dict) and isinstance(item.get("tag_name"), str)
                                                      for item in found):
                raise Refused("the list of releases, page %d, is not a list of release records" % page)
            records.extend(found)
            if len(found) < PER_PAGE:
                return records
            page += 1
            if page > MAX_PAGES:
                raise Refused("more than %d releases exist; this script reads no further" % (PER_PAGE * MAX_PAGES))

    @staticmethod
    def code_of(record):
        """The versionCode a release carries: in its pre-N tag, else the first one in its notes."""
        named = PRE_TAG.match(record["tag_name"])
        if named:
            return int(named.group(1))
        noted = CODE_ANYWHERE.search(record.get("body") or "")
        return int(noted.group(1)) if noted else None

    def tag_commit(self):
        """The commit the tag names, through annotated tags. Refused when it cannot be read."""
        target = self.read_ref()
        for _ in range(8):
            if target.get("type") == "commit" and isinstance(target.get("sha"), str):
                return target["sha"]
            if target.get("type") != "tag" or not isinstance(target.get("sha"), str):
                break
            target = read_json("repos/%s/git/tags/%s" % (self.repo, target["sha"]),
                               "the annotated tag %s" % self.tag).get("object") or {}
        return "no commit"

    def read_ref(self):
        return read_json("repos/%s/git/ref/tags/%s" % (self.repo, self.tag),
                         "the tag %s" % self.tag).get("object") or {}

    def fetch_digest(self):
        """The sha256 of the asset's downloaded bytes."""
        with tempfile.TemporaryDirectory(prefix="apofis-asset.") as folder:
            target = os.path.join(folder, self.asset_name)
            gh("release", "download", self.tag, "--pattern", self.asset_name, "--output", target,
               what="the download of the asset %s" % self.asset_name)
            with open(target, "rb") as handle:
                data = handle.read()
        return hashlib.sha256(data).hexdigest()

    def digest_of(self, asset):
        """The published asset's sha256 and whether it was fetched.

        A digest the API gives must be `sha256:` and 64 hex digits: that value is compared and the bytes are not
        fetched. A digest of any other shape (another algorithm or length, other characters, nothing, a number) is
        refused: a record of another shape says nothing about what the service holds, so the bytes are not taken in
        its place. Only a digest the API leaves out (absent, or null, as for an asset uploaded before the API gave
        digests) is replaced by the sha256 of the downloaded bytes.
        """
        api = asset.get("digest")
        if api is None:
            return self.fetch_digest(), True
        if isinstance(api, str) and re.fullmatch(r"sha256:[0-9a-fA-F]{64}", api):
            return api[7:].lower(), False
        raise Refused("the asset %s carries the digest %r, which is not sha256 followed by 64 hex digits"
                      % (self.asset_name, api))

    # What keeps a release record from being this run's release, and the asset's digest. An empty
    # list means it is. A read that fails raises Refused: nothing is then taken as verified.
    def verify(self, record):
        found = []
        if record.get("draft") is not False:
            found.append("it is a draft, not a published release")
        elif not record.get("published_at"):
            found.append("it is not marked as published")
        if record.get("prerelease") is not self.prerelease:
            found.append("it is a pre-release" if record.get("prerelease") else "it is not a pre-release")
        codes = CODE_LINE.findall(record.get("body") or "")
        if not codes:
            found.append("its notes have no versionCode line")
        elif len(codes) > 1:
            found.append("its notes have %d versionCode lines" % len(codes))
        elif int(codes[0]) != self.code:
            found.append("its notes say versionCode: %s, this run built %d" % (codes[0], self.code))
        commit = self.tag_commit()
        if commit != self.sha:
            found.append("its tag points at commit %s, not this run's commit %s" % (commit, self.sha))
        assets = record.get("assets")
        if not isinstance(assets, list) or not all(isinstance(asset, dict) for asset in assets):
            raise Refused("the asset list of the release %s is not a list of assets" % self.tag)
        if len(assets) != 1:
            found.append("it has no asset, expected %s" % self.asset_name if not assets
                         else "it has %d assets, expected exactly one (%s)" % (len(assets), self.asset_name))
            return found, None
        asset = assets[0]
        if asset.get("name") != self.asset_name:
            found.append("its asset is named %s, expected %s" % (asset.get("name"), self.asset_name))
        if asset.get("state") != "uploaded":
            found.append("its asset %s is not uploaded (state %s)" % (self.asset_name, asset.get("state")))
        if asset.get("size") != len(self.built):
            found.append("its asset %s has %s bytes, this run built %d bytes"
                         % (self.asset_name, asset.get("size"), len(self.built)))
        digest, fetched = self.digest_of(asset)
        if digest != self.local:
            found.append("its asset %s has sha256 %s, this run built %s" % (self.asset_name, digest, self.local))
        return found, digest

    def create(self):
        """gh release create with the APK named as published: one call, three requests (draft, upload, publish)."""
        with tempfile.TemporaryDirectory(prefix="apofis-publish.") as folder:
            copy = os.path.join(folder, self.asset_name)
            shutil.copyfile(self.apk, copy)
            args = ["release", "create", self.tag, copy, "--title", "Apofis %s" % self.name,
                    "--notes", "versionCode: %d" % self.code, "--generate-notes"]
            if self.kind == "tag":
                args.append("--verify-tag")
            else:
                args += ["--prerelease", "--target", self.sha]
            gh(*args, what="the creation of the release %s" % self.tag, verb="made")

    def readback(self):
        """The release by its tag, read again after a creation; Refused when no attempt succeeds."""
        errors = []
        for attempt in range(1, READBACK_ATTEMPTS + 1):
            if attempt > 1:
                time.sleep(READBACK_PAUSE)
            try:
                record = read_json("repos/%s/releases/tags/%s" % (self.repo, self.tag), "the release %s" % self.tag)
            except Refused as error:
                errors.append(str(error))
                continue
            if attempt > 1:
                say("::notice::The release %s was read on attempt %d; before that: %s" % (self.tag, attempt, "; ".join(errors)))
            return record
        raise Refused("; ".join(errors))

    def describe(self, digest):
        return "%s, %d bytes, sha256 %s" % (self.asset_name, len(self.built), digest)

    def unverified(self, created, error, found):
        lead = ("%s was created but could not be verified: " % self.tag) if created else \
            ("%s already exists and cannot be verified as this run's release: " % self.tag)
        stop(lead + str(error) + ". Nothing further is changed: no release is edited or deleted.",
             ["Recovery: inspect %s by hand (its asset must be %s) or run the failed jobs of this run again: the rerun "
              "verifies the existing release and publishes nothing (%s)." % (self.tag, self.describe(self.local), RECOVERY)]
             if created else [self.recovery(found)])

    def run(self):
        try:
            releases = self.list_releases()
        except Refused as error:
            stop("the releases could not be read: %s. Nothing was published for %s (run %s)." % (error, self.tag, self.run_id),
                 ["Recovery: run the failed jobs of this run again once the API answers (%s, %s)." % (RECOVERY, self.tag)])
        ours = [record for record in releases if record["tag_name"] == self.tag]
        # A draft of another tag does not supersede: only a published release does.
        published = [number for number in (self.code_of(record) for record in releases
                                           if record["tag_name"] != self.tag and record.get("draft") is not True)
                     if number is not None]
        newest = max(published) if published else None
        if not ours:
            if newest is not None and newest >= self.code:
                if self.kind == "tag":
                    say("::error::versionCode %d is not higher than the published %d. Push a new tag to release."
                        % (self.code, newest))
                    sys.exit(1)
                say("::notice::Skipping pre-release: versionCode %d is not higher than the published %d." % (self.code, newest))
                return
            try:
                self.create()
            except Refused as error:
                stop("the release %s was not made: %s. If a draft of %s is left behind, the owner removes it by hand."
                     % (self.tag, error, self.tag), ["Recovery: %s (%s)." % (RECOVERY, self.tag)])
            try:
                found, digest = self.verify(self.readback())
            except Refused as error:
                self.unverified(True, error, [])
            if found:
                self.unverified(True, "; ".join(found), found)
            say("::notice::Published %s: %s verified." % (self.tag, self.describe(digest)))
            return
        if len(ours) != 1:
            count = COUNTS.get(len(ours), str(len(ours)))
            stop("%s releases carry the tag %s, so which one is this run's cannot be told. Nothing was changed."
                 % (count, self.tag), [self.recovery()])
        try:
            found, digest = self.verify(ours[0])
        except Refused as error:
            stop("%s already exists and cannot be verified as this run's release: %s. Nothing was changed."
                 % (self.tag, error), [self.recovery()])
        if found:
            stop("%s already exists and cannot be verified as this run's release: %s. Nothing was changed."
                 % (self.tag, "; ".join(found)), [self.recovery(found)])
        say("::notice::%s is already published and verified: %s." % (self.tag, self.describe(digest)))


Publication(sys.argv[1]).run()
PY
