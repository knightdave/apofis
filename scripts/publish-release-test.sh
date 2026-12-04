#!/bin/sh
# Self-test for publish-release.sh with the fake GitHub CLI of scripts/fake-gh.py: throwaway bytes for the
# APK, a fake repository whose releases, tags, scripted failures and hooks are made here, and the call log
# read after every run. Each case runs the script on a fresh repository, for a main run (tag pre-N) and for
# a tag run (vX.Y.Z), and checks its status, its message and its history of changes: a failing case must
# leave every existing release as it was.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
export POFIS_TEST_HERE="$here"
exec python3 -I - "$@" <<'PY'
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile

HERE = os.environ["POFIS_TEST_HERE"]
SCRIPT = os.path.join(HERE, "publish-release.sh")
FAKE = os.path.join(HERE, "fake-gh.py")
SHA = "c" * 40
OTHER = "d" * 40
TAG_OBJECT = "e" * 40
TREE = "2" * 40
DATE = "2026-12-01T00:00:00Z"
CODE = 9
APK = bytes(index * 7 % 251 for index in range(3000))
LOCAL = hashlib.sha256(APK).hexdigest()
OTHER_DIGEST = "sha256:" + "f" * 64
OTHER_APK = b"other bytes" * 200
KINDS = ("main", "tag")
ERROR = "::error::publish-release:"
WORK = tempfile.mkdtemp(prefix="publish-release-test.")
failures = 0


def check(name, got, want, result=None):
    global failures
    if got == want:
        print("ok   %s" % name)
        return
    failures += 1
    print("FAIL %s (got %r, want %r)" % (name, got, want))
    if result is not None:
        for line in (result.out + result.err).splitlines()[:4]:
            print("     | " + line)


def tag_of(kind, code=CODE):
    return "pre-%s" % code if kind == "main" else "v0.2.1"


def name_of(kind, code=CODE):
    return "0.2.1-pre.%s" % code if kind == "main" else "0.2.1"


def asset_name(kind, code=CODE):
    return "apofis-%s.apk" % name_of(kind, code)


def created(kind, code=CODE):
    return "release create %s; release upload %s" % (tag_of(kind, code), tag_of(kind, code))


class Repo:
    """A fresh fake repository: the build commit, another commit and the annotated tag v0.2.1."""

    def __init__(self):
        self.root = tempfile.mkdtemp(dir=WORK)
        self.state = os.path.join(self.root, "state")
        self.bin = os.path.join(self.root, "bin")
        os.mkdir(self.state)
        os.mkdir(self.bin)
        wrapper = os.path.join(self.bin, "gh")
        with open(wrapper, "w") as handle:
            handle.write('#!/bin/sh\nexec python3 -I "%s" "$@"\n' % FAKE)
        os.chmod(wrapper, 0o755)
        self.apk = self.write("app-release.apk", APK)
        self.admin("init")
        self.admin("commit", SHA, "the build commit", DATE, "-", TREE)
        self.admin("commit", OTHER, "another commit", DATE, "-", TREE)
        self.admin("tag-object", TAG_OBJECT, "v0.2.1", SHA)
        self.admin("ref", "refs/tags/v0.2.1", TAG_OBJECT, "tag")

    def write(self, name, data):
        path = os.path.join(self.root, name)
        with open(path, "wb") as handle:
            handle.write(data)
        return path

    def admin(self, *args, text=False):
        done = subprocess.run([sys.executable, "-I", FAKE, "admin", *(str(arg) for arg in args)], check=True,
                              env=dict(os.environ, FAKE_GH_STATE=self.state), capture_output=True, text=True)
        return done.stdout if text else None

    def log(self):
        path = os.path.join(self.state, "log.jsonl")
        if not os.path.exists(path):
            return []
        with open(path) as handle:
            return [json.loads(line) for line in handle if line.strip()]

    def release(self, tag):
        for record in json.loads(self.admin("show", "releases", text=True)):
            if record["tag_name"] == tag:
                return record
        return None

    def asset_bytes(self, asset):
        with open(os.path.join(self.state, "blobs", str(asset["id"])), "rb") as handle:
            return handle.read()


class Result:
    def __init__(self, status, out, err):
        self.status, self.out, self.err = status, out, err

    @property
    def text(self):
        return self.out + self.err


def run(repo, kind, code=CODE, **overrides):
    env = {
        "PATH": repo.bin + os.pathsep + os.environ.get("PATH", ""), "HOME": repo.root, "GH_TOKEN": "dummy",
        "GITHUB_REPOSITORY": "o/r", "GITHUB_SHA": SHA,
        "GITHUB_REF_TYPE": "branch" if kind == "main" else "tag",
        "APOFIS_VERSION_CODE": str(code), "APOFIS_VERSION_NAME": name_of(kind, code),
        "RELEASE_TAG": tag_of(kind, code), "FAKE_GH_STATE": repo.state, "PUBLISH_READBACK_PAUSE": "0",
    }
    env.update(overrides)
    apk = env.pop("APOFIS_TEST_APK", repo.apk)
    done = subprocess.run(["sh", SCRIPT, apk], env=env, cwd=repo.root, capture_output=True, text=True)
    return Result(done.returncode, done.stdout, done.stderr)


def history(repo):
    """Every logged call that is not a read: api writes and release changes, in call order."""
    items = []
    for record in repo.log():
        if record.get("kind") in ("init", "release download") or record.get("method") == "GET":
            continue
        if record.get("kind") == "api":
            items.append("api %s %s" % (record["method"], record["path"].split("?")[0]))
        else:
            items.append("%s %s" % (record["kind"], record.get("tag", "")))
    return "; ".join(items)


def downloads(repo):
    return sum(1 for record in repo.log() if record.get("kind") == "release download")


def case(kind, name, setup, status, message=None, changes=None, code=CODE, env=None):
    """One run on a fresh repository. message is (parts that must appear, parts that must not)."""
    repo = Repo()
    if setup is not None:
        setup(repo, kind)
    result = run(repo, kind, code, **(env or {}))
    label = "%s: %s" % (kind, name)
    check(label, result.status, status, result)
    if message is not None:
        wanted, unwanted = message
        check(label + " (message)", all(part in result.text for part in wanted)
              and not any(part in result.text for part in unwanted), True, result)
    if changes is not None:
        check(label + " (history)", history(repo), changes, result)
    return repo, result


def own(repo, kind, draft=False, patch=None, code=CODE):
    """An existing release of this run: published, of the run's channel, with `versionCode: N` in its notes.
    A pre-release carries its lightweight tag on the built commit; v0.2.1 is annotated from the start."""
    args = ["release", tag_of(kind, code), "--code", str(code), "--target", SHA]
    if kind == "tag":
        args.append("--stable")
    if draft:
        args.append("--draft")
    if patch:
        args += ["--set", json.dumps(patch)]
    repo.admin(*args)
    if kind == "main":
        repo.admin("ref", "refs/tags/" + tag_of(kind, code), SHA, "commit")


def asset(repo, kind, *flags, name=None, data=APK, code=CODE):
    repo.admin("asset", tag_of(kind, code), name or asset_name(kind, code), repo.write("asset-bytes.bin", data), *flags)


def complete(repo, kind):
    own(repo, kind)
    asset(repo, kind)


def newer(repo, kind, draft=False, code=10):
    repo.admin("release", "pre-%d" % code, "--code", str(code), *(["--draft"] if draft else []))


def fillers(repo, kind):
    repo.admin("fillers", "100", "--code", "500")


def tag_elsewhere(repo, kind):
    if kind == "main":
        repo.admin("ref", "refs/tags/pre-9", OTHER, "commit")
    else:
        repo.admin("tag-object", "9" * 40, "v0.2.1", OTHER)
        repo.admin("ref", "refs/tags/v0.2.1", "9" * 40, "tag")


def both_digests(result):
    return LOCAL in result.text and OTHER_DIGEST[7:] in result.text


SKIP_PREFIX = "Skipping pre-release:"
for kind in KINDS:
    tag = tag_of(kind)
    is_main = kind == "main"

    ### A fresh run publishes once and verifies what it published
    repo, result = case(kind, "fresh: publishes and verifies", None, 0, (["Published " + tag], []), created(kind))
    record = repo.release(tag) or {"assets": []}
    assets = record["assets"]
    check("%s: fresh: the published asset equals the built bytes" % kind,
          [asset["name"] for asset in assets] == [asset_name(kind)]
          and all(repo.asset_bytes(asset) == APK for asset in assets)
          and [asset["size"] for asset in assets] == [len(APK)]
          and [asset["digest"] for asset in assets] == ["sha256:" + LOCAL], True, result)

    ### Stale runs
    repo, result = case(kind, "stale: a newer published release", newer, 0 if is_main else 1)
    check("%s: stale: a newer published release (history)" % kind, history(repo), "", result)
    if is_main:
        check("main: stale: skipped when a newer release is published", result.out,
              "::notice::Skipping pre-release: versionCode 9 is not higher than the published 10.\n", result)
        check("main: stale: the skip line is the whole output and keeps the RECEIPT prefix", result.err, "", result)
    else:
        check("tag: stale: refused when a newer release is published", result.out,
              "::error::versionCode 9 is not higher than the published 10. Push a new tag to release.\n", result)
        check("tag: stale: the refusal is the whole output", result.err, "", result)
    case(kind, "stale: an equal code in another release counts as newer",
         lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 9, "--stable"), 0 if is_main else 1, changes="")
    case(kind, "stale: a newer draft does not supersede", lambda repo, kind: newer(repo, kind, draft=True), 0,
         (["Published " + tag], []), created(kind))
    repo, result = case(kind, "stale: a newer release on a later page supersedes",
                        lambda repo, kind: (fillers(repo, kind), repo.admin("release", "pre-501", "--code", 501, "--id", 5)),
                        0 if is_main else 1, changes="", code=500)
    check("%s: stale: a newer release on a later page is named" % kind, result.out,
          ("::notice::Skipping pre-release: versionCode 500 is not higher than the published 501.\n" if is_main
           else "::error::versionCode 500 is not higher than the published 501. Push a new tag to release.\n"), result)

    ### A rerun of a run whose release exists: verified, never skipped as stale and never changed
    case(kind, "retry: a complete own release is verified, not skipped", complete, 0,
         (["already published and verified"], [SKIP_PREFIX]), "")
    case(kind, "retry: a complete own release is verified despite a newer release",
         lambda repo, kind: (complete(repo, kind), newer(repo, kind)), 0, (["already published and verified"], [SKIP_PREFIX]), "")
    if not is_main:
        case("tag", "retry: an annotated tag on this commit is verified", complete, 0, (["already published and verified"], []), "")
    case(kind, "retry: a draft own release fails and changes nothing",
         lambda repo, kind: (own(repo, kind, draft=True), asset(repo, kind)), 1, ([ERROR, "draft", tag], []), "")
    case(kind, "retry: a published own release without its asset fails and changes nothing", own, 1, ([ERROR, "no asset"], []), "")
    case(kind, "retry: an unuploaded asset fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, "--state", "starter")), 1, ([ERROR, "not uploaded"], []), "")
    case(kind, "retry: an extra asset fails and changes nothing",
         lambda repo, kind: (complete(repo, kind), asset(repo, kind, name="extra.apk")), 1, ([ERROR, "2 assets"], []), "")
    case(kind, "retry: a wrongly named asset fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, name="other.apk")), 1, ([ERROR, "other.apk", asset_name(kind)], []), "")
    case(kind, "retry: a wrong size fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, "--size", "2999")), 1, ([ERROR, "2999 bytes", "%d bytes" % len(APK)], []), "")
    repo, result = case(kind, "retry: a wrong digest fails and changes nothing",
                        lambda repo, kind: (own(repo, kind), asset(repo, kind, "--digest", OTHER_DIGEST)), 1, ([ERROR, tag], []), "")
    check("%s: retry: a wrong digest names both digests" % kind, both_digests(result), True, result)
    check("%s: retry: a wrong digest is compared, never fetched" % kind, downloads(repo), 0, result)
    repo, result = case(kind, "retry: an absent digest is fetched and hashed",
                        lambda repo, kind: (own(repo, kind), asset(repo, kind, "--no-digest")), 0,
                        (["already published and verified"], []), "")
    check("%s: retry: an absent digest is fetched and hashed (one download)" % kind, downloads(repo), 1, result)
    repo, result = case(kind, "retry: a null digest is fetched and hashed",
                        lambda repo, kind: (own(repo, kind), asset(repo, kind, "--no-digest"),
                                            repo.admin("patch-asset", tag, '{"digest": null}')), 0,
                        (["already published and verified"], []), "")
    check("%s: retry: a null digest is fetched and hashed (one download)" % kind, downloads(repo), 1, result)

    ### A digest the API gives must be sha256 with 64 hex digits: anything else is refused, never replaced by the bytes
    malformed = {"another length": "sha256:" + "f" * 63, "other characters": "sha256:" + "z" * 64,
                 "another algorithm": "sha512:" + "f" * 128, "nothing": ""}
    for why, text in malformed.items():
        repo, result = case(kind, "retry: a malformed digest (%s) fails and changes nothing" % why,
                            lambda repo, kind, text=text: (own(repo, kind), asset(repo, kind, "--digest", text)), 1,
                            ([ERROR, tag, "not sha256 followed by 64 hex digits", repr(text)], []), "")
        check("%s: retry: a malformed digest (%s) fetches nothing" % (kind, why), downloads(repo), 0, result)
    case(kind, "retry: a malformed digest (a number) fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind), repo.admin("patch-asset", tag, '{"digest": 0}')), 1,
         ([ERROR, tag, "not sha256 followed by 64 hex digits"], []), "")
    case(kind, "retry: an absent digest with other bytes fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, "--no-digest", data=OTHER_APK)), 1, ([ERROR, tag], []), "")
    case(kind, "retry: a wrong channel fails and changes nothing",
         lambda repo, kind: (own(repo, kind, patch={"prerelease": not is_main}), asset(repo, kind)), 1,
         ([ERROR, "is a pre-release" if not is_main else "not a pre-release"], []), "")
    case(kind, "retry: a missing version code fails and changes nothing",
         lambda repo, kind: (own(repo, kind, patch={"body": "no code here"}), asset(repo, kind)), 1, ([ERROR, "versionCode"], []), "")
    case(kind, "retry: a duplicate version code fails and changes nothing",
         lambda repo, kind: (own(repo, kind, patch={"body": "versionCode: 9\nversionCode: 9"}), asset(repo, kind)), 1,
         ([ERROR, "2 versionCode lines"], []), "")
    case(kind, "retry: a wrong version code fails and changes nothing",
         lambda repo, kind: (own(repo, kind, patch={"body": "versionCode: 8"}), asset(repo, kind)), 1, ([ERROR, "versionCode: 8"], []), "")
    case(kind, "retry: a tag on another commit fails and changes nothing",
         lambda repo, kind: (complete(repo, kind), tag_elsewhere(repo, kind)), 1, ([ERROR, OTHER], []), "")
    case(kind, "retry: duplicate own-tag records fail and changes nothing",
         lambda repo, kind: (complete(repo, kind), repo.admin("release", tag, "--code", 9, "--draft", "--id", 5)), 1,
         ([ERROR, "two releases carry the tag " + tag], []), "")
    case(kind, "retry: an own release on a later page is found",
         # The own release gets the lowest id, so the list puts it on the second page.
         lambda repo, kind: (own(repo, kind, code=500), repo.admin("set", tag_of(kind, 500), '{"id": 50}'),
                             asset(repo, kind, code=500), fillers(repo, kind)),
         0, (["already published and verified"], [SKIP_PREFIX]), "", code=500)

    ### Reads that fail: nothing is published, nothing is changed
    case(kind, "lookup failure: the tag of an own release cannot be dereferenced",
         lambda repo, kind: (complete(repo, kind), repo.admin("fail", "GET", "git/ref/tags/" + tag, "--times", 99)),
         1, ([ERROR, tag, "could not be read"], []), "")
    case(kind, "lookup failure: a later page that cannot be read publishes nothing",
         lambda repo, kind: (fillers(repo, kind), repo.admin("fail", "GET", "releases?per_page=100&page=2")), 1,
         ([ERROR, tag_of(kind, 500)], []), "", code=500)
    case(kind, "lookup failure: the first page cannot be read",
         lambda repo, kind: repo.admin("fail", "GET", "releases"), 1, ([ERROR, tag], []), "")
    case(kind, "lookup failure: an empty page body fails",
         lambda repo, kind: repo.admin("fail", "GET", "releases", "--empty"), 1, ([ERROR, tag], []), "")

    ### The readback after a creation
    case(kind, "fresh: a readback failure after create is retried and then verified",
         lambda repo, kind: repo.admin("fail", "GET", "releases/tags/" + tag, "--times", 2), 0, (["Published " + tag], []),
         created(kind))
    case(kind, "fresh: a repeated readback failure after create fails, naming the tag",
         lambda repo, kind: repo.admin("fail", "GET", "releases/tags/" + tag, "--times", 99), 1, ([ERROR, tag, "created"], []),
         created(kind))
    case(kind, "fresh: an empty readback body after create fails",
         lambda repo, kind: repo.admin("fail", "GET", "releases/tags/" + tag, "--times", 99, "--empty"), 1, ([ERROR, tag], []),
         created(kind))
    case(kind, "fresh: a readback without the asset fails",
         lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "set", tag, '{"assets": []}'), 1, ([ERROR, tag, "asset"], []),
         created(kind))
    repo, result = case(kind, "fresh: a readback with another digest fails",
                        lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "set", tag, json.dumps({"assets": [
                            {"id": 1, "name": asset_name(kind), "size": len(APK), "state": "uploaded", "digest": OTHER_DIGEST}]})),
                        1, ([ERROR, tag], []), created(kind))
    check("%s: fresh: a readback with another digest names both digests" % kind, both_digests(result), True, result)
    case(kind, "fresh: a readback with a malformed digest fails, naming the tag",
         lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "patch-asset", tag,
                                       json.dumps({"digest": "sha256:" + "f" * 63})),
         1, ([ERROR, tag, "not sha256 followed by 64 hex digits"], []), created(kind))

    ### The script's own inputs
    case(kind, "inputs: the release tag must match the run", None, 1, ([ERROR, "pre-8" if is_main else "v0.2.2"], []), "",
         env={"RELEASE_TAG": "pre-8" if is_main else "v0.2.2"})
    case(kind, "inputs: a padded version code fails", None, 1, ([ERROR], []), "", code="09")
    case(kind, "inputs: a missing APK fails", None, 1, ([ERROR], []), "", env={"APOFIS_TEST_APK": "no-such.apk"})

shutil.rmtree(WORK)
sys.exit(1 if failures else 0)
PY
