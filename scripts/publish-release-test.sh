#!/bin/sh
# Self-test for publish-release.sh with the fake GitHub CLI of scripts/fake-gh.py: throwaway bytes for the
# APK, a fake repository whose releases, tags, scripted failures, scripted answers and hooks are made here,
# and the call log read after every run. Each case runs the script on a fresh repository, for a main run (tag
# pre-N) and for a tag run (vX.Y.Z), and checks its status, its message and its history of changes: a failing
# case must leave every existing release as it was, and a case that fails before anything is made must leave
# no write at all while a case that fails after the one creation holds exactly that creation. RELEASING.md is
# read for the sentences the messages rely on.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
export POFIS_TEST_HERE="$here"
exec python3 -I - "$@" <<'PY'
import hashlib
import json
import os
import re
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
        detail = result if isinstance(result, str) else result.out + result.err
        for line in detail.splitlines()[:4]:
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


def sequence(repo):
    """The logged calls that matter for an order, by a short name: `list` (the releases), `tag` (a read of the
    run's tag or of its annotated tag object), `readback` (the release by its tag), `create`, `upload`."""
    names = []
    for record in repo.log():
        kind, path = record.get("kind"), str(record.get("path", "")).split("?")[0]
        if kind == "api" and record["method"] == "GET":
            if path == "releases":
                names.append("list")
            elif path.startswith(("git/ref/tags/", "git/tags/")):
                names.append("tag")
            elif path.startswith("releases/tags/"):
                names.append("readback")
        elif kind in ("release create", "release upload"):
            names.append(kind[len("release "):])
    return names


SKIP_PREFIX = "Skipping pre-release:"

# What no message of an uncertain outcome may carry: advice to remove or replace a release, or the stale skip.
NO_REMOVAL = ("removed by hand", "removes the incomplete", "removes it by hand", SKIP_PREFIX)
NO_DESTRUCTION = tuple(part for part in NO_REMOVAL if part != SKIP_PREFIX)
INSPECTION_ONLY = NO_REMOVAL + ("deletes the draft release by hand", "uploaded by hand", "uploads the retained APK")

# Destructive advice, found by its grammar and not by a list of phrases. A segment (a sentence, or the part of one
# between two commas) that names the object and holds a destructive verb is advice to destroy the object unless a
# negation governs that verb: a negation word before it, with no modal, relative pronoun or determiner in between
# (so `never carried a published release, may be deleted` is not governed), or one of the two words after it.
DESTRUCTIVE = re.compile(r"(?:delet\w*|remov\w*|mov\w*|replac\w*|overwrit\w*|retagg?\w*|re-?creat\w*|forc\w*|reset\w*|"
                         r"drop\w*|purge\w*|clean\w*)")
PHRASES = (("made", "again"), ("push", "again"), ("clean", "up"), ("upload", "over"), ("pushes", "again"),
           ("pushed", "again"), ("uploaded", "over"))
SEGMENTS = re.compile(r"[.;:!?()\n]|, ")
NEGATION = {"never", "not", "no", "nothing", "without", "none", "nor"}
SCOPE_END = {"may", "might", "can", "could", "would", "should", "must", "will", "shall", "that", "which", "who",
             "whose", "the", "a", "an"}
TAG_WORDS = r"\btags?\b|\bretagg?\w*"
RELEASE_WORDS = r"\b(?:releases?|APKs?|assets?|drafts?)\b"


def destructive(text, obj):
    """Every segment of `text` that advises destroying or changing what `obj` (a regex) names."""
    found = []
    pairs = [list(pair) for pair in PHRASES]
    for segment in SEGMENTS.split(text):
        if not re.search(obj, segment, re.I):
            continue
        words = [word.strip("\"'").lower() for part in segment.split() for word in part.split("-")]
        verbs = [index for index, word in enumerate(words) if DESTRUCTIVE.fullmatch(word)]
        verbs += [index for index, word in enumerate(words)
                  if any(word == pair[0] and pair[1] in words[index + 1:index + 4] for pair in pairs)]
        for index in verbs:
            before = words[max(0, index - 12):index]
            governed = any(word in NEGATION for word in words[index + 1:index + 3])
            for earlier in reversed(before):
                if earlier in NEGATION:
                    governed = True
                    break
                if earlier in SCOPE_END:
                    break
            if not governed:
                found.append(segment.strip())
                break
    return found


def refusal(*parts):
    """The message of a run refused before anything was made: every part named, and no removal advice."""
    return list(parts), list(NO_REMOVAL)


def advice(result, *parts):
    """True when the message names every part and carries no removal advice."""
    return all(part in result.text for part in parts) and not any(part in result.text for part in NO_REMOVAL)


def audited(kind, name, setup, status, wanted, changes, unwanted=INSPECTION_ONLY):
    """One review-fix-2 assertion: outcome, tagged message, exact writes and preservation together.

    A single check keeps the old-code prediction exact without weakening any part of the contract. The message must
    name this run's tag and every other wanted fact, carry none of the forbidden recovery or skip wording, and pass
    the grammatical destructive-advice scan for both tags and release bytes.
    """
    repo = Repo()
    if setup is not None:
        setup(repo, kind)
    result = run(repo, kind)
    destroyed = destructive(result.text, TAG_WORDS) + destructive(result.text, RELEASE_WORDS)
    message_ok = all(part in result.text for part in wanted) and not any(part in result.text for part in unwanted)
    got = (result.status, message_ok, history(repo), destroyed)
    want = (status, True, changes, [])
    check("%s: review2: %s" % (kind, name), got, want, result)
    return repo, result


def unreadable_tag(repo, kind, how, value=None):
    """The run's tag cannot be read: a status (`fail --status`), no answer at all (`--empty`), or an answer of
    another shape (the text `answer` prints, or a patch of the ref document)."""
    path = "git/ref/tags/" + tag_of(kind)
    if how == "status":
        repo.admin("fail", "GET", path, "--times", 99, "--status", str(value))
    elif how == "empty":
        repo.admin("fail", "GET", path, "--times", 99, "--empty")
    elif how == "patch":
        # The tag exists on this run's commit; what its document says is of another shape.
        repo.admin("ref", "refs/tags/" + tag_of(kind), SHA, "commit")
        repo.admin("patch-ref", "tags/" + tag_of(kind), value)
    else:
        repo.admin("answer", "GET", path, "--times", 99, value)


def readback_answers(text):
    """Once the creation is made, every read of the release by its tag answers `text` instead of the record."""
    return lambda repo, kind: repo.admin("hook", "CREATE", tag_of(kind), "--then", "answer", "GET",
                                         "releases/tags/" + tag_of(kind), "--times", "99", text)


def case(kind, name, setup, status, message=None, changes=None, code=CODE, env=None, removes=None):
    """One run on a fresh repository. message is (parts that must appear, parts that must not).

    Every failing case also advises no destruction: no segment of its message tells the owner to delete, move or
    replace a tag, a release, an APK or an asset, unless `removes` names what the one accepted removal advice may
    name ("release": a draft release proven to be the run's own; "both": a pre-release proven incomplete, with
    its tag)."""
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
    if status != 0 and removes != "both":
        destroyed = destructive(result.text, TAG_WORDS)
        if removes != "release":
            destroyed += destructive(result.text, RELEASE_WORDS)
        check(label + " (advises no destruction)", destroyed, [], result)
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
    # The fake answers a missing ref with the status line the real gh prints (404): a read that took that status
    # for a confirmed absence is followed by the one creation, then the readback, then the tag read again. The tag
    # run's v0.2.1 is annotated, so each of its reads is the ref document and then the tag object: two `tag` calls.
    reads = ["tag"] if is_main else ["tag", "tag"]
    check("%s: fresh: the tag is read first, then the release made, read back and the tag read again" % kind,
          sequence(repo), ["list"] + reads + ["create", "upload", "readback"] + reads, result)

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
    repo, result = case(kind, "retry: a draft own release fails and changes nothing",
                        lambda repo, kind: (own(repo, kind, draft=True), asset(repo, kind)), 1, ([ERROR, "draft", tag], []), "",
                        removes="release")
    # Draft-only recovery, on established facts: the draft release alone may be removed by hand; a tag never.
    check("%s: retry: a draft of the run's tag advises removing the draft release alone, never a tag" % kind,
          all(part in result.text for part in ("deletes the draft release by hand", "the script removes nothing",
                                               "never deleted or moved" if not is_main else "no tag is deleted or moved or made again"))
          and not destructive(result.text, TAG_WORDS), True, result)
    if is_main:
        check("main: retry: a draft's recovery says what a rerun does once the tag is left without a release",
              all(part in result.text for part in ("not rerun", "the next push to main publishes the next pre-release")), True, result)
    # A draft whose other facts conflict with this run (its channel, its version code, its bytes, the commit of its tag)
    # is not this run's to remove: the record is inspected by hand and nothing is deleted, draft or tag.
    channel = "is a pre-release" if not is_main else "not a pre-release"
    for label, draft, said, with_asset in (
            ("a wrong channel", lambda repo, kind: own(repo, kind, draft=True, patch={"prerelease": not is_main}), channel, True),
            ("a wrong version code", lambda repo, kind: own(repo, kind, draft=True, patch={"body": "versionCode: 8"}), "versionCode: 8", True),
            ("other bytes", lambda repo, kind: (own(repo, kind, draft=True), asset(repo, kind, "--digest", OTHER_DIGEST)),
             "sha256 " + OTHER_DIGEST[7:], False),
            ("its tag on another commit", lambda repo, kind: (own(repo, kind, draft=True), tag_elsewhere(repo, kind)), OTHER, True)):
        # A tag on another commit is refused before any record is read, so that message names the tag and the commit.
        repo, result = case(kind, "retry: a draft with %s fails and changes nothing" % label,
                            lambda repo, kind, draft=draft, with_asset=with_asset:
                            (draft(repo, kind), asset(repo, kind) if with_asset else None),
                            1, ([ERROR, tag, said] + ([] if label == "its tag on another commit" else ["draft"]),
                                ["deletes the draft"]), "")
        # What is kept differs by where the refusal comes from: a tag on another commit is refused before any record
        # is read (nothing was published and nothing was skipped), a conflicting record after (nothing was changed).
        check("%s: retry: a draft with %s is left alone: inspect by hand, nothing removed" % (kind, label),
              all(part in result.text for part in ("the script removes nothing", "nothing was skipped" if label == "its tag on another commit" else "Nothing was changed")),
              True, result)
    repo, result = case(kind, "retry: a published own release without its asset fails and changes nothing", own, 1,
                        ([ERROR, "no asset"], []), "", removes="both" if is_main else None)
    if is_main:
        # The one confirmed state in which a pre-release is removed by hand: an incomplete release and nothing else.
        check("main: retry: a confirmed incomplete pre-release alone advises removal or a manual upload",
              all(part in result.text for part in ("removed by hand", "uploaded by hand"))
              and "left as it is" not in result.text, True, result)
    else:
        check("tag: retry: an incomplete release of a tag never advises removing the tag",
              "never deleted or moved" in result.text and "removed by hand" not in result.text, True, result)
    case(kind, "retry: an unuploaded asset fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, "--state", "starter")), 1, ([ERROR, "not uploaded"], []), "",
         removes="both" if is_main else None)
    case(kind, "retry: an extra asset fails and changes nothing",
         lambda repo, kind: (complete(repo, kind), asset(repo, kind, name="extra.apk")), 1, ([ERROR, "2 assets"], []), "")
    case(kind, "retry: a wrongly named asset fails and changes nothing",
         lambda repo, kind: (own(repo, kind), asset(repo, kind, name="other.apk")), 1, ([ERROR, "other.apk", asset_name(kind)], []), "",
         removes="both" if is_main else None)
    repo, result = case(kind, "retry: a wrong size fails and changes nothing",
                        lambda repo, kind: (own(repo, kind), asset(repo, kind, "--size", "2999")), 1,
                        ([ERROR, "2999 bytes", "%d bytes" % len(APK)], []), "")
    check("%s: retry: a wrong size is different bytes: both sizes named, the published asset preserved, no removal" % kind,
          advice(result, LOCAL, "left as it is", "never removed or replaced"), True, result)
    repo, result = case(kind, "retry: a wrong digest fails and changes nothing",
                        lambda repo, kind: (own(repo, kind), asset(repo, kind, "--digest", OTHER_DIGEST)), 1, ([ERROR, tag], []), "")
    check("%s: retry: a wrong digest names both digests" % kind, both_digests(result), True, result)
    check("%s: retry: a wrong digest is compared, never fetched" % kind, downloads(repo), 0, result)
    check("%s: retry: a wrong digest is different bytes: the published asset preserved, no removal" % kind,
          advice(result, LOCAL, "left as it is", "never removed or replaced"), True, result)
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
        check("%s: retry: a malformed digest (%s) names what this run built and advises no removal" % (kind, why),
              advice(result, LOCAL), True, result)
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
    repo, result = case(kind, "retry: duplicate own-tag records fail and changes nothing",
                        lambda repo, kind: (complete(repo, kind), repo.admin("release", tag, "--code", 9, "--draft", "--id", 5)), 1,
                        ([ERROR, "two releases carry the tag " + tag], []), "")
    check("%s: retry: duplicate own-tag records name what this run built and advise no removal" % kind,
          advice(result, LOCAL), True, result)
    case(kind, "retry: an own release on a later page is found",
         # The own release gets the lowest id, so the list puts it on the second page.
         lambda repo, kind: (own(repo, kind, code=500), repo.admin("set", tag_of(kind, 500), '{"id": 50}'),
                             asset(repo, kind, code=500), fillers(repo, kind)),
         0, (["already published and verified"], [SKIP_PREFIX]), "", code=500)

    ### Before anything is skipped or made: who owns the tag, by the service's own answer to a read of it
    # A main run's pre-N tag is made only by the release job, with its release. A pre-N tag without any release is
    # a state the script cannot explain, even on this run's commit (a tag pushed by hand, a release removed by
    # hand): whether an APK went out under it cannot be told, so the run is refused before anything is made or
    # skipped, with or without a newer release. A valid fresh main run has no tag at all (the fresh case above);
    # a valid fresh tag run instead has its tag, and that tag must peel to this run's commit.
    if is_main:
        orphan = lambda repo, kind: repo.admin("ref", "refs/tags/pre-9", SHA, "commit")
        repo, result = case("main", "ownership: a tag on this commit without any release fails before anything is made", orphan, 1,
                            refusal(ERROR, tag, SHA, "without any release", "Nothing was published"), "")
        # The tag is kept: the list and the commit the tag names do not tell how it came to be or whether an APK went
        # out under it, so nothing is deleted, the run is not rerun under it (a rerun is refused the same way) and a
        # newer release is published instead.
        check("main: ownership: an orphan tag is kept: no deletion advice, no rerun under it, a newer release instead",
              all(part in result.text for part in ("the script removes nothing", "not rerun", "A newer release is published"))
              and not destructive(result.text, TAG_WORDS), True, result)
        case("main", "ownership: a tag on this commit without any release is not skipped",
             lambda repo, kind: (orphan(repo, kind), newer(repo, kind)), 1, refusal(ERROR, tag, SHA), "")
    else:
        case("tag", "ownership: a lightweight tag on this commit publishes once",
             lambda repo, kind: repo.admin("ref", "refs/tags/v0.2.1", SHA, "commit"), 0, (["Published v0.2.1"], []), created("tag"))
    case(kind, "ownership: a tag on another commit fails before anything is made", tag_elsewhere, 1,
         refusal(ERROR, tag, OTHER, "points at commit", "Nothing was published"), "")
    case(kind, "ownership: a tag on another commit with a newer release is not skipped",
         lambda repo, kind: (tag_elsewhere(repo, kind), newer(repo, kind)), 1, refusal(ERROR, tag, OTHER), "")
    for label, how, value in (("HTTP 502", "status", 502), ("HTTP 403", "status", 403), ("no answer", "empty", None),
                              ("JSON null", "shape", "null"), ("a JSON array", "shape", "[]"),
                              ("a ref without its object", "patch", '{"object": null}'),
                              ("a ref naming a bare string", "patch", '{"object": "%s"}' % SHA),
                              ("a sha that is not a commit id", "patch", '{"object": {"sha": "zz", "type": "commit"}}')):
        case(kind, "ownership: an indeterminate lookup (%s) fails before anything is made" % label,
             lambda repo, kind, how=how, value=value: unreadable_tag(repo, kind, how, value), 1,
             refusal(ERROR, tag, "cannot be established"), "")
    if not is_main:
        case("tag", "ownership: an indeterminate lookup (an annotated tag object without its object) fails before anything is made",
             lambda repo, kind: repo.admin("patch-tag", TAG_OBJECT, '{"object": null}'), 1,
             refusal(ERROR, tag, "cannot be established"), "")
        case("tag", "ownership: an indeterminate lookup (an annotated tag object that cannot be read) fails before anything is made",
             lambda repo, kind: repo.admin("fail", "GET", "git/tags/" + TAG_OBJECT, "--times", 99), 1,
             refusal(ERROR, tag, "cannot be established"), "")
    case(kind, "ownership: an indeterminate lookup with a newer release is not skipped",
         lambda repo, kind: (unreadable_tag(repo, kind, "status", 502), newer(repo, kind)), 1, refusal(ERROR, tag), "")
    case(kind, "ownership: a rerun whose tag is gone fails and changes nothing",
         lambda repo, kind: (complete(repo, kind), repo.admin("unref", "tags/" + tag)), 1, refusal(ERROR, tag, "does not exist"), "")
    if not is_main:
        case("tag", "ownership: a tag run without its tag fails and changes nothing",
             lambda repo, kind: repo.admin("unref", "tags/v0.2.1"), 1, refusal(ERROR, tag, "does not exist"), "")

    ### What supersedes a fresh run: a published release of another tag with positive evidence, never a guess
    for label, patch in (("draft null", '{"draft": null}'),
                         ("draft null and no publication time", '{"draft": null, "published_at": null}'),
                         ("no publication time", '{"published_at": null}')):
        case(kind, "supersession: a newer release whose publication cannot be told (%s) fails and changes nothing" % label,
             lambda repo, kind, patch=patch: repo.admin("release", "pre-10", "--code", 10, "--set", patch), 1,
             refusal(ERROR, "pre-10", "cannot be told"), "")
    case(kind, "supersession: a stable release whose publication cannot be told fails and changes nothing",
         lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 100, "--stable", "--set", '{"draft": null}'), 1,
         refusal(ERROR, "v0.2.0", "cannot be told"), "")
    case(kind, "supersession: prose that mentions a versionCode does not supersede",
         lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set",
                                       '{"body": "Fixed parsing versionCode: 100"}'), 0,
         (["Published " + tag], [SKIP_PREFIX]), created(kind))
    for label, body, said in (("two lines", "versionCode: 8\nversionCode: 100", "2 versionCode lines"),
                              ("a padded number", "versionCode: 09", "versionCode: 09"),
                              ("a trailing space", "versionCode: 9 ", "versionCode: 9 "),
                              ("a sign", "versionCode: +9", "versionCode: +9")):
        case(kind, "supersession: version evidence that cannot be used (%s) fails and changes nothing" % label,
             lambda repo, kind, body=body: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set",
                                                      json.dumps({"body": body})), 1,
             refusal(ERROR, "v0.2.0", "cannot be told", said), "")
    case(kind, "supersession: notes that cannot be read cannot be told",
         lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set", '{"body": 5}'), 1,
         refusal(ERROR, "v0.2.0", "cannot be told"), "")
    # The policy that stays: a release of another tag with no version metadata supersedes nothing, a pre-N
    # release supersedes by its name whatever its notes say, and a draft never supersedes (the stale cases above).
    case(kind, "supersession: a release without version metadata does not supersede",
         lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set", '{"body": "no code here"}'), 0,
         (["Published " + tag], [SKIP_PREFIX]), created(kind))
    case(kind, "supersession: a newer pre-release supersedes by its name, whatever its notes",
         lambda repo, kind: repo.admin("release", "pre-10", "--code", 10, "--set", '{"body": ""}'), 0 if is_main else 1,
         changes="")

    ### Reads that fail: nothing is published, nothing is changed
    repo, result = case(kind, "lookup failure: the tag of an own release cannot be dereferenced",
                        lambda repo, kind: (complete(repo, kind), repo.admin("fail", "GET", "git/ref/tags/" + tag, "--times", 99)),
                        1, ([ERROR, tag, "could not be read"], []), "")
    check("%s: lookup failure: the failed tag read names what this run built and advises no removal" % kind,
          advice(result, LOCAL), True, result)
    case(kind, "lookup failure: a ref document of another shape is a failed read, not a wrong commit",
         lambda repo, kind: (complete(repo, kind), repo.admin("patch-ref", "tags/" + tag, '{"object": null}')), 1,
         refusal(ERROR, tag, "could not be read", "names no object"), "")
    case(kind, "lookup failure: a ref document naming a bare string is a failed read, not a crash",
         lambda repo, kind: (complete(repo, kind), repo.admin("patch-ref", "tags/" + tag, '{"object": "%s"}' % SHA)), 1,
         refusal(ERROR, tag, "could not be read", "names no object"), "")
    if not is_main:
        case("tag", "lookup failure: an annotated tag object without its object is a failed read",
             lambda repo, kind: (complete(repo, kind), repo.admin("patch-tag", TAG_OBJECT, '{"object": null}')), 1,
             refusal(ERROR, tag, "could not be read", "names no object"), "")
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
         created(kind), removes="both" if is_main else None)
    repo, result = case(kind, "fresh: a readback with another digest fails",
                        lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "set", tag, json.dumps({"assets": [
                            {"id": 1, "name": asset_name(kind), "size": len(APK), "state": "uploaded", "digest": OTHER_DIGEST}]})),
                        1, ([ERROR, tag], []), created(kind))
    check("%s: fresh: a readback with another digest names both digests" % kind, both_digests(result), True, result)
    case(kind, "fresh: a readback with a malformed digest fails, naming the tag",
         lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "patch-asset", tag,
                                       json.dumps({"digest": "sha256:" + "f" * 63})),
         1, ([ERROR, tag, "not sha256 followed by 64 hex digits"], []), created(kind))

    ### The creation command fails: what exists is read again, the releases and then the tag; only what that proves is advised
    # A failed creation proves nothing by itself: the service may hold a draft, a tag made by the creation, an asset. The
    # fake refuses the creation outright (`create`) or the upload after the draft and its tag were made (`upload`); `--
    # after` lets the command do all its work and then report a failure; `--then` changes the state once it has failed.
    attempted = "release create %s" % tag

    def failed_creation(how, *then):
        return lambda repo, kind: repo.admin("fail", how.upper(), tag_of(kind), *(("--then", *then) if then else ()))

    repo, result = case(kind, "creation failure: a refused creation with nothing left is established by the list and the tag",
                        failed_creation("create"), 1,
                        ([ERROR, tag, "was not made", "list no release of " + tag, "does not exist" if is_main else "where it was"],
                         ["nothing of", "Nothing was published"]), attempted)
    check("%s: creation failure: a refused creation is followed by the list and the tag read again" % kind, sequence(repo),
          ["list"] + reads + ["create", "list"] + reads, result)
    case(kind, "creation failure: a list that cannot be read again is not taken for an empty one",
        failed_creation("create", "fail", "GET", "releases", "--times", "99"), 1,
        ([ERROR, tag, "was not made", "could not be read", "Nothing further is changed"],
         ["nothing of", "Nothing was published", "reruns the failed jobs"]), attempted)
    case(kind, "creation failure: a tag that cannot be read again leaves whether it exists untold",
        failed_creation("create", "fail", "GET", "git/ref/tags/" + tag, "--times", "99"), 1,
        ([ERROR, tag, "was not made", "list no release of", "could not be read", "whether it exists cannot be established"],
         ["nothing of", "Nothing was published", "No release of"]), attempted)
    if is_main:
        # The creation made the tag and then failed: a tag without a release. Nothing is deleted and the run is not rerun
        # under it (a rerun is refused as under any such tag); a newer release is published instead.
        case("main", "creation failure: a tag left by the failed creation is kept and the run is not rerun under it",
             failed_creation("create", "ref", "refs/tags/pre-9", SHA, "commit"), 1,
             ([ERROR, "was not made", "now exists", SHA, "not rerun", "A newer release is published"],
              ["nothing of", "Nothing was published", "No release of"]), attempted)
    else:
        # The tag was moved by hand while the creation failed: it is not this run's any more, and nothing is done about it.
        case("tag", "creation failure: a tag that moved during the failure is left where it points",
             failed_creation("create", "ref", "refs/tags/v0.2.1", OTHER, "commit"), 1,
             ([ERROR, "was not made", "points at commit", OTHER, "not rerun", "never deleted or moved"],
              ["nothing of", "Nothing was published", "No release of"]), attempted)
    # A failed upload leaves a draft (and, for a main run, the tag the draft made): the draft release alone may be
    # removed by hand, once it is confirmed to be this run's; a tag never, and a rerun is advised only where it can publish.
    repo, result = case(kind, "creation failure: a failed upload leaves a draft, whose removal by hand never includes a tag",
                        failed_creation("upload"), 1,
                        ([ERROR, tag, "was not made", "draft", "deletes the draft release by hand", "the script removes nothing"], []),
                        created(kind), removes="release")
    check("%s: creation failure: the draft's recovery advises a rerun only where it can publish" % kind,
          "reruns the failed jobs" in result.text if not is_main else "not rerun" in result.text, True, result)
    case(kind, "creation failure: a draft of the wrong channel left by a failed upload is not advised removed",
        failed_creation("upload", "set", tag, json.dumps({"prerelease": not is_main})), 1,
        ([ERROR, "was not made", "draft", "is a pre-release" if not is_main else "not a pre-release", "the script removes nothing"],
         ["deletes the draft"]), created(kind))
    case(kind, "creation failure: a draft whose tag is gone is left alone",
        failed_creation("upload", "unref", "tags/" + tag), 1,
        ([ERROR, "was not made", "does not exist any more", "the script removes nothing"], ["deletes the draft"]), created(kind))
    # The command failed after the service finished: the release the list and the tag prove to be this run's is the
    # publication, and nothing further is written.
    repo, result = case(kind, "creation failure: a command that failed after the service finished ends in the verified publication",
                        lambda repo, kind: repo.admin("fail", "CREATE", tag_of(kind), "--after"), 0,
                        (["Published " + tag, "verified", "the creation command had reported"], []), created(kind))
    # One notice, and no readback path after it: the run ends on the publication it established (the list and the tag
    # read again); it does not go on to read the release by its tag and print a second notice.
    check("%s: creation failure: a command that failed after the service finished prints one notice and ends there" % kind,
          (result.out.count("::notice::Published"), sequence(repo)), (1, ["list"] + reads + ["create", "upload", "list"] + reads), result)

    ### The record read back must be a release record of the requested tag; the version line is the canonical one
    other = {"tag_name": "v9.9.9", "draft": False, "prerelease": is_main, "published_at": "2026-12-01T00:00:00Z",
             "body": "versionCode: 9",
             "assets": [{"id": 1, "name": asset_name(kind), "state": "uploaded", "size": len(APK), "digest": "sha256:" + LOCAL}]}
    case(kind, "fresh: a readback that is a record of another tag fails, naming both", readback_answers(json.dumps(other)), 1,
         ([ERROR, tag, "v9.9.9", "created"], []), created(kind))
    for label, answer in (("JSON null", "null"), ("a JSON array", "[]"), ("a JSON string", '"pre-9"')):
        case(kind, "fresh: a readback that is %s fails, naming the tag" % label, readback_answers(answer), 1,
             ([ERROR, tag, "created", "not a release record"], []), created(kind))
    for label, body in (("a padded number", "versionCode: 09"), ("a trailing space", "versionCode: 9 "), ("a sign", "versionCode: +9")):
        case(kind, "fresh: a readback whose version line has %s fails after one creation" % label,
             lambda repo, kind, body=body: repo.admin("hook", "CREATE", tag, "--then", "set", tag, json.dumps({"body": body})), 1,
             ([ERROR, tag, "created", body, "this run's code is 9"], []), created(kind))
        case(kind, "retry: a version line with %s fails and changes nothing" % label,
             lambda repo, kind, body=body: (own(repo, kind, patch={"body": body}), asset(repo, kind)), 1,
             refusal(ERROR, tag, body, "this run's code is 9"), "")
    for label, patch, detail in (("a draft that is not a boolean", '{"draft": null}', "draft is null"),
                                 ("notes that are not text", '{"body": 5}', "body is int"),
                                 ("an asset that is not an object", '{"assets": [null]}', "asset 1 is null")):
        case(kind, "retry: a record with %s fails with a tagged error and no removal advice" % label,
             lambda repo, kind, patch=patch: (complete(repo, kind), repo.admin("set", tag, patch)), 1,
             refusal(ERROR, tag, "not a release record", detail), "")
    case(kind, "retry: a record with an asset size that is not a number fails with a tagged error and no removal advice",
         lambda repo, kind: (complete(repo, kind), repo.admin("patch-asset", tag, '{"size": "3000"}')), 1,
         refusal(ERROR, tag, "not a release record", "size is str"), "")

    ### Review fix 2: response identity, real publication times, complete records and safe compound recovery
    # Each assertion combines status, message, exact write history and preservation. Every negative case is red on
    # the pinned production; the three controls per channel stay green there and on the corrected production.
    def wrong_ref(repo, kind):
        if kind == "main":
            repo.admin("ref", "refs/tags/" + tag, SHA, "commit")
        repo.admin("patch-ref", "tags/" + tag, json.dumps({"ref": "refs/tags/" + ("pre-8" if is_main else "v0.2.0")}))

    audited(kind, "ownership: a returned full ref mismatch refuses before create", wrong_ref, 1,
            [ERROR, tag, LOCAL, "returned ref", "refs/tags/" + tag], "")
    audited(kind, "ownership: a returned full ref mismatch refuses before skip",
            lambda repo, kind: (wrong_ref(repo, kind), newer(repo, kind)), 1,
            [ERROR, tag, LOCAL, "returned ref", "nothing was skipped"], "")
    if not is_main:
        wrong_hop = lambda repo, kind: repo.admin("patch-tag", TAG_OBJECT, json.dumps({"sha": OTHER}))
        audited("tag", "ownership: an annotated answer with the wrong object SHA refuses before create", wrong_hop, 1,
                [ERROR, tag, LOCAL, "annotated tag", "returned sha", TAG_OBJECT], "")
        audited("tag", "ownership: an annotated answer with the wrong object SHA refuses before skip",
                lambda repo, kind: (wrong_hop(repo, kind), newer(repo, kind)), 1,
                [ERROR, tag, LOCAL, "annotated tag", "returned sha", "nothing was skipped"], "")

    bad_times = (
        ("blank", " "),
        ("not a date", "yesterday"),
        ("an impossible calendar day", "2026-02-30T00:00:00Z"),
        ("a missing offset", "2026-12-01T00:00:00"),
        ("an unknown offset", "2026-12-01T00:00:00-00:00"),
        ("an impossible offset", "2026-12-01T00:00:00+24:00"),
        ("positive offset minute 60", "2026-12-01T00:00:00+00:60"),
        ("negative offset minute 60", "2026-12-01T00:00:00-00:60"),
    )
    for label, value in bad_times:
        audited(kind, "supersession: %s publication time refuses before create or skip" % label,
                lambda repo, kind, value=value: repo.admin("release", "pre-10", "--code", 10, "--set",
                                                           json.dumps({"published_at": value})), 1,
                [ERROR, tag, LOCAL, "pre-10", "publication time"], "")
        audited(kind, "retry: %s publication time refuses a matching own record" % label,
                lambda repo, kind, value=value: (complete(repo, kind), repo.admin("set", tag,
                                                 json.dumps({"published_at": value}))), 1,
                [ERROR, tag, LOCAL, "publication time"], "")
        audited(kind, "fresh: %s publication time refuses the readback after one creation" % label,
                lambda repo, kind, value=value: repo.admin("hook", "CREATE", tag, "--then", "set", tag,
                                                           json.dumps({"published_at": value})), 1,
                [ERROR, tag, LOCAL, "created", "publication time"], created(kind))
    for place, setup, changes in (
            ("supersession", lambda repo, kind: (repo.admin("release", "pre-10", "--code", 10),
                                                 repo.admin("unset", "pre-10", "published_at")), ""),
            ("retry", lambda repo, kind: (complete(repo, kind), repo.admin("unset", tag, "published_at")), ""),
            ("fresh readback", lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "unset", tag,
                                                             "published_at"), created(kind))):
        audited(kind, ("control: supersession" if place == "supersession" else place) +
                ": a missing publication time is a tagged refusal",
                setup, 1, [ERROR, tag, LOCAL, "publication time"], changes)
    audited(kind, "retry: a null publication time is not positive publication evidence",
            lambda repo, kind: (complete(repo, kind), repo.admin("set", tag, '{"published_at": null}')), 1,
            [ERROR, tag, LOCAL, "publication time"], "")
    audited(kind, "control: a valid numeric-offset publication time permits own retry verification",
            lambda repo, kind: (complete(repo, kind), repo.admin("set", tag,
                                json.dumps({"published_at": "2026-12-01T01:00:00+01:00"}))), 0,
            [tag, "already published and verified"], "")
    audited(kind, "control: a valid numeric-offset publication time retains stale outcomes",
            lambda repo, kind: repo.admin("release", "pre-10", "--code", 10, "--set",
                                          json.dumps({"published_at": "2026-12-01T01:00:00+01:00"})),
            0 if is_main else 1,
            ["Skipping pre-release:" if is_main else "versionCode 9 is not higher than the published 10"], "",
            unwanted=NO_DESTRUCTION)

    for place, setup, changes in (
            ("retry", lambda repo, kind: (complete(repo, kind), repo.admin("unset", tag, "body")), ""),
            ("fresh readback", lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "unset", tag,
                                                             "body"), created(kind))):
        audited(kind, place + ": an omitted body is a tagged envelope refusal", setup, 1,
                [ERROR, tag, LOCAL, "not a release record", "body"], changes)
    for field in ("name", "state", "size"):
        audited(kind, "retry: an omitted asset %s is a tagged envelope refusal" % field,
                lambda repo, kind, field=field: (complete(repo, kind), repo.admin("unset-asset", tag, field)), 1,
                [ERROR, tag, LOCAL, "not a release record", "asset 1", field], "")
        audited(kind, "fresh: an omitted asset %s refuses the readback after one creation" % field,
                lambda repo, kind, field=field: repo.admin("hook", "CREATE", tag, "--then", "unset-asset", tag,
                                                           field), 1,
                [ERROR, tag, LOCAL, "created", "not a release record", "asset 1", field], created(kind))
    for field in ("name", "state", "size"):
        audited(kind, "retry: a null asset %s is unknown, not absence or different bytes" % field,
                lambda repo, kind, field=field: (complete(repo, kind), repo.admin("patch-asset", tag,
                                                 json.dumps({field: None}))), 1,
                [ERROR, tag, LOCAL, "not a release record", "asset 1", field, "null"], "")
    audited(kind, "retry: a fractional asset size is not service metadata",
            lambda repo, kind: (complete(repo, kind), repo.admin("patch-asset", tag, '{"size": 3000.0}')), 1,
            [ERROR, tag, LOCAL, "not a release record", "size"], "")
    audited(kind, "retry: an empty asset name is not a known incomplete asset",
            lambda repo, kind: (complete(repo, kind), repo.admin("patch-asset", tag, '{"name": ""}')), 1,
            [ERROR, tag, LOCAL, "not a release record", "name"], "")
    audited(kind, "retry: an unknown asset state is not a known incomplete asset",
            lambda repo, kind: (complete(repo, kind), repo.admin("patch-asset", tag, '{"state": "mystery"}')), 1,
            [ERROR, tag, LOCAL, "not a release record", "state", "mystery"], "")

    huge = "9" * 5000
    audited(kind, "retry: a canonical version with 5000 digits is compared without integer conversion",
            lambda repo, kind: (complete(repo, kind), repo.admin("set", tag,
                                json.dumps({"body": "versionCode: " + huge}))), 1,
            [ERROR, tag, LOCAL, "versionCode"], "")
    audited(kind, "fresh: a canonical readback version with 5000 digits cannot crash verification",
            lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "set", tag,
                                          json.dumps({"body": "versionCode: " + huge})), 1,
            [ERROR, tag, LOCAL, "created", "versionCode"], created(kind))
    audited(kind, "supersession: a stable version with 5000 digits is ordered without integer conversion",
            lambda repo, kind: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set",
                                          json.dumps({"body": "versionCode: " + huge})),
            0 if is_main else 1,
            ["Skipping pre-release:" if is_main else "versionCode 9 is not higher than the published"], "",
            unwanted=NO_DESTRUCTION)
    audited(kind, "supersession: a pre-N version with 5000 digits is ordered without integer conversion",
            lambda repo, kind: repo.admin("release", "pre-" + huge, "--code", 9),
            0 if is_main else 1,
            ["Skipping pre-release:" if is_main else "versionCode 9 is not higher than the published"], "",
            unwanted=NO_DESTRUCTION)

    for ending, label in (("\r", "unpaired carriage returns at EOF"), ("\r\r", "multiple terminal carriage returns")):
        audited(kind, "retry: %s are not a canonical version line" % label,
                lambda repo, kind, ending=ending: (complete(repo, kind), repo.admin("set", tag,
                                    json.dumps({"body": "versionCode: 9" + ending}))), 1,
                [ERROR, tag, LOCAL, "not canonical"], "")
        audited(kind, "fresh: %s refuse the readback after one creation" % label,
                lambda repo, kind, ending=ending: repo.admin("hook", "CREATE", tag, "--then", "set", tag,
                                              json.dumps({"body": "versionCode: 9" + ending})), 1,
                [ERROR, tag, LOCAL, "created", "not canonical"], created(kind))
        audited(kind, "supersession: %s cannot authorize a stale outcome" % label,
                lambda repo, kind, ending=ending: repo.admin("release", "v0.2.0", "--code", 9, "--stable", "--set",
                                              json.dumps({"body": "versionCode: 9" + ending})), 1,
                [ERROR, tag, LOCAL, "v0.2.0", "not canonical"], "")
    audited(kind, "control: one CRLF version line remains canonical",
            lambda repo, kind: (complete(repo, kind), repo.admin("set", tag,
                                json.dumps({"body": "versionCode: 9\r\n"}))), 0,
            [tag, "already published and verified"], "")

    for label, value in (("null", None), ("blank", " ")):
        audited(kind, "retry: an incomplete release with %s publication time is inspection-only" % label,
                lambda repo, kind, value=value: (own(repo, kind), repo.admin("set", tag,
                                                 json.dumps({"published_at": value}))), 1,
                [ERROR, tag, LOCAL, "no asset", "publication time"], "")
    for label, value in (("blank", " "), ("a non-null timestamp", DATE)):
        audited(kind, "retry: a draft with %s is inspection-only" % label,
                lambda repo, kind, value=value: (own(repo, kind, draft=True), asset(repo, kind),
                                                 repo.admin("set", tag, json.dumps({"published_at": value}))), 1,
                [ERROR, tag, LOCAL, "draft", "publication time"], "")
    audited(kind, "retry: null asset state and a conflicting digest are inspection-only",
            lambda repo, kind: (complete(repo, kind), repo.admin("patch-asset", tag,
                                json.dumps({"state": None, "digest": OTHER_DIGEST}))), 1,
            [ERROR, tag, LOCAL, "not a release record", "state", "null"], "")
    audited(kind, "retry: an unuploaded asset with a conflicting digest is not narrowly incomplete",
            lambda repo, kind: (own(repo, kind), asset(repo, kind, "--state", "starter", "--digest", OTHER_DIGEST)), 1,
            [ERROR, tag, LOCAL, "not uploaded", OTHER_DIGEST[7:]], "")
    audited(kind, "retry: an unuploaded asset with a conflicting size is not narrowly incomplete",
            lambda repo, kind: (own(repo, kind), asset(repo, kind, "--state", "starter", "--size", "2999")), 1,
            [ERROR, tag, LOCAL, "not uploaded", "2999 bytes"], "")
    audited(kind, "retry: a wrongly named asset with conflicting bytes is inspection-only",
            lambda repo, kind: (own(repo, kind), asset(repo, kind, "--digest", OTHER_DIGEST, name="other.apk")), 1,
            [ERROR, tag, LOCAL, "other.apk", OTHER_DIGEST[7:]], "",
            unwanted=INSPECTION_ONLY + ("left as it is",))
    audited(kind, "fresh: readback with no asset and null publication time is inspection-only",
            lambda repo, kind: repo.admin("hook", "CREATE", tag, "--then", "set", tag,
                                          '{"published_at": null, "assets": []}'), 1,
            [ERROR, tag, LOCAL, "created", "no asset", "publication time"], created(kind))
    audited(kind, "creation failure: a completed command with no asset and null time is inspection-only",
            lambda repo, kind: repo.admin("fail", "CREATE", tag, "--after", "--then", "set", tag,
                                          '{"published_at": null, "assets": []}'), 1,
            [ERROR, tag, LOCAL, "was not made", "no asset", "publication time"], created(kind))
    audited(kind, "creation failure: a draft with blank publication time is inspection-only",
            failed_creation("upload", "set", tag, '{"published_at": " "}'), 1,
            [ERROR, tag, LOCAL, "was not made", "draft", "publication time"], created(kind))
    audited(kind, "creation failure: null asset state and conflicting bytes are inspection-only",
            lambda repo, kind: repo.admin("fail", "CREATE", tag, "--after", "--then", "patch-asset", tag,
                                          json.dumps({"state": None, "digest": OTHER_DIGEST})), 1,
            [ERROR, tag, LOCAL, "was not made", "not a release record", "state", "null"], created(kind))

    for suffix in ("+00:60", "-00:60"):
        audited(kind, "retry: invalid offset %s cannot justify incomplete-release recovery" % suffix,
                lambda repo, kind, suffix=suffix: own(repo, kind, patch={"published_at": "2026-12-01T00:00:00" + suffix}),
                1, [ERROR, tag, LOCAL, "publication time", "no asset"], "")

    # Report the wrong name through the API, while the actual downloadable APK keeps the expected name.
    wrong_name = dict(other, tag_name=tag, assets=[{"name": "other.apk", "state": "uploaded", "size": len(APK)}])
    wrong_list = ("answer", "GET", "releases?", json.dumps([wrong_name]))
    for place, setup, changes in (
            ("retry", lambda repo, kind: (complete(repo, kind), repo.admin(*wrong_list)), ""),
            ("fresh readback", readback_answers(json.dumps(wrong_name)), created(kind)),
            ("failed create", lambda repo, kind: repo.admin("fail", "CREATE", tag, "--after", "--then",
                                                           *wrong_list), created(kind))):
        repo, result = audited(kind, place + ": wrong asset name without digest requires inspection",
                               setup, 1, [ERROR, tag, LOCAL, "other.apk"], changes,
                               unwanted=INSPECTION_ONLY + ("repairs the release", "as a pre-release ("))
        check("%s: %s: no download of a different asset" % (kind, place), downloads(repo), 0, result)

    if not is_main:
        unknown = '{"published_at": null, "assets": []}'
        for place, setup, changes in (
                ("retry", lambda repo, kind: own(repo, kind, patch=json.loads(unknown)), ""),
                ("failed create", lambda repo, kind: repo.admin("fail", "CREATE", tag, "--after", "--then",
                                                               "set", tag, unknown), created(kind))):
            repo, result = audited(kind, place + ": unknown stable publication is preserved",
                                   setup, 1, [ERROR, tag, LOCAL, "publication time"], changes)
            lines = [line for line in result.out.splitlines() if line.startswith("Recovery:")]
            check("%s: %s: inspection is the only recovery action" % (kind, place), lines,
                  ["Recovery: the script removes nothing. Inspect the release %s, its tag and its assets. "
                   "Preserve them while the evidence is uncertain (RELEASING.md, \"Recover a failed publication\")." % tag],
                  result)

    ### The script's own inputs
    case(kind, "inputs: the release tag must match the run", None, 1, ([ERROR, "pre-8" if is_main else "v0.2.2"], []), "",
         env={"RELEASE_TAG": "pre-8" if is_main else "v0.2.2"})
    case(kind, "inputs: a padded version code fails", None, 1, ([ERROR], []), "", code="09")
    case(kind, "inputs: a missing APK fails", None, 1, ([ERROR], []), "", env={"APOFIS_TEST_APK": "no-such.apk"})

### RELEASING.md: one safe action for the owner, the rerun restriction before the first rerun command
with open(os.path.join(HERE, os.pardir, "RELEASING.md")) as handle:
    guide = handle.read()
TITLE = "The publish lock: the rollout boundary and the runs before it"
recovery = guide[guide.index("### Recover a failed publication"):guide.index("### " + TITLE)]
rollback = guide[guide.index("## Rollback"):]
check("RELEASING.md states the rerun restriction before its first rerun command",
      0 <= recovery.find("updated workflow") < recovery.find("gh run rerun"), True)
check("RELEASING.md says the message prints what this run built where bytes may differ",
      "prints what this run built" in recovery, True)
incomplete = next(line for line in recovery.splitlines() if line.startswith("- **A published release of the run is incomplete**"))
check("RELEASING.md keeps differing bytes out of the removal advice",
      "size or digest" not in incomplete and "never removed or replaced" in recovery, True)
check("RELEASING.md refers to the lock section by its real title",
      "The publish lock across workflow versions" not in guide and 'see "' + TITLE + '"' in rollback, True)
check("RELEASING.md applies the rerun restriction to a replacement tag", "replacement tag" in rollback, True)
lock_paragraph = next(line for line in guide.splitlines() if "bounded at 15 minutes" in line)
check("RELEASING.md qualifies the 15 minute claim",
      "does not prove that a runner stopped" in lock_paragraph and "does not bound the time between" in lock_paragraph
      and "A lock cannot be stale while" not in lock_paragraph, True)
# The ruling of the fix round: no recovery ever advises deleting or moving a tag, stable or pre-N; a draft's removal is the
# draft release alone; the creation-failure recovery says what was read again; a versionCode mention in a sentence is
# described as what the script does with it (no evidence), not as a refusal.
draft_bullet = next(line for line in recovery.splitlines() if line.startswith("- **A draft of the run's tag is left**"))
check("RELEASING.md's draft bullet advises removing the draft release alone, never a tag",
      all(part in draft_bullet for part in ("deletes the draft release by hand", "never a tag", "not rerun"))
      and "tag too" not in draft_bullet, True, draft_bullet)
owned_bullet = next(line for line in recovery.splitlines() if line.startswith("- **The tag is not this run's to publish under**"))
check("RELEASING.md's bullet on a tag the run cannot publish under never advises deleting a tag",
      not destructive(owned_bullet, TAG_WORDS) and "may be deleted" not in owned_bullet and "not rerun" in owned_bullet, True,
      owned_bullet)
not_made = next(line for line in recovery.splitlines() if line.startswith("- **The release was not made**"))
check("RELEASING.md's not-made bullet says the script read the tag again too", "the releases and the tag again" in not_made, True,
      not_made)
supersedes = next(line for line in guide.splitlines() if "A mention in a sentence" in line)
sentence = next(part for part in supersedes.replace("; ", ". ").split(". ") if "A mention in a sentence" in part)
check("RELEASING.md says a versionCode mention in a sentence is no evidence, not a refusal",
      "supersedes nothing" in sentence and "refuse" not in sentence, True, sentence)
check("RELEASING.md's recovery says which two states alone advise a removal",
      "a pre-release of the run proven incomplete" in recovery and "the draft release alone, never a tag" in recovery, True)

shutil.rmtree(WORK)
sys.exit(1 if failures else 0)
PY
