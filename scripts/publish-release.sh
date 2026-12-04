#!/bin/sh
# Usage: publish-release.sh <apk>   (run while holding the publish lock)
# Publishes only if no published release carries a versionCode as high as this run's. pre-N
# tags carry the code in their name, other releases in one canonical "versionCode: N" line of their notes.
# A stale main pre-release is skipped; a stale tag release fails.
# Under the lock, in this order. Every release is read page by page, so the repository is known to be visible
# to this token. Then the run's own tag is read by the service's own status (gh api --include): 404 is a
# confirmed absence, 200 a document whose object is followed to a commit, anything else a failed read, never
# an absence. A main run whose pre-N tag already exists is refused, whatever commit it names: without a release
# of that tag nothing explains the tag (which run or hand made it, and whether a release of it was ever published,
# the tag and the list do not tell), with a release the run verifies that release. A release whose tag is gone
# and a tag run without its tag are refused too; a tag run needs its tag on this run's commit. Only then is the
# run skipped as stale, or its release made once and read back. What supersedes a run is positive evidence only:
# another release that is published (not a draft, with a real RFC 3339 publication time and known offset) and
# carries its code in its pre-N name or in exactly one canonical versionCode line. A mention in a sentence is no
# evidence (such a release supersedes nothing); a padded or signed number, two lines or notes that are not text
# refuse the run.
# A release that already carries this run's tag is never made again and never changed. It is
# verified as this run's release: a record of that tag, published, of the run's channel, its tag on the run's
# commit, exactly one canonical versionCode line with the run's code, and exactly one asset with the built
# APK's name, size and SHA-256 (fetched and hashed when the API gives no digest; a digest of another shape
# fails the run). Then the run succeeds, whatever newer releases exist. The same is verified after a creation,
# so an incomplete release never reads as the stale-main skip. A failed creation proves nothing by itself: the
# releases and then the tag are read again, and only what that read proves is advised. Anything else fails the
# run, names the tag, prints what this run built and gives one recovery line by what is known: removal is
# advised in two states only, both proven by what the run read (a pre-release of the run proven incomplete, and
# a draft release proven to be the run's own); outside the narrow incomplete pre-release exception no tag is
# advised deleted, moved or made again, a stable tag never is, and where a rerun could not publish the owner is
# told so. Draft status alone decides nothing: a record that conflicts with this run (the commit of its tag, its
# channel, its version code), an unknown time or state, or conflicting byte evidence is never advised removed.
# No release is ever edited or deleted. RELEASING.md, "Recover a failed publication", says what the owner does.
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
from datetime import datetime, timedelta, timezone

PER_PAGE = 100
MAX_PAGES = 50
READBACK_ATTEMPTS = max(1, int(os.environ.get("PUBLISH_READBACK_ATTEMPTS", "3")))
READBACK_PAUSE = float(os.environ.get("PUBLISH_READBACK_PAUSE", "5"))
RECOVERY = 'RELEASING.md, "Recover a failed publication"'
PRE_TAG = re.compile(r"^pre-([0-9]+)$")
RELEASE_TAG = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+$")
COMMIT_ID = re.compile(r"[0-9a-f]{40}")
STATUS_LINE = re.compile(r"\AHTTP/\d(?:\.\d)? (\d{3})(?: [^\n]*)?(?:\n|\Z)")
VERSION_LINE = re.compile(r"versionCode: ([1-9][0-9]*)")
PUBLICATION_TIME = re.compile(
    r"\A([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})"
    r"(?:Z|([+-])([0-9]{2}):([0-9]{2}))\Z")
COUNTS = {2: "two", 3: "three", 4: "four"}
# The kinds of recovery, by what is known of the release when the run fails (RELEASING.md, "Recover a failed
# publication"): a draft proven to be this run's own; a published APK of other bytes; a release proven incomplete
# (its asset missing, unuploaded or wrongly named, and nothing else wrong); a pre-N tag without any release;
# nothing of the tag; a tag that is not this run's to publish under (on another commit); anything else.
DRAFT, DIFFERENT, INCOMPLETE, ORPHAN, OTHER, NOTHING, FOREIGN = (
    "draft", "different", "incomplete", "orphan", "other", "nothing", "foreign")
UNCERTAIN = "uncertain"
# What a record says that is not this run's: the commit of its tag, its channel, its version code line. A conflict
# is never outweighed, by a draft status least of all.
OWNER, CHANNEL, CODE = "owner", "channel", "code"
CONFLICTS = {OWNER, CHANNEL, CODE}


class Refused(Exception):
    """A read or a change that did not answer as it must."""


class CannotTell(Exception):
    """A record of another release that is no evidence of whether this run is superseded."""


def say(line):
    sys.stdout.write(line + "\n")


def stop(reason, lines):
    say("::error::publish-release: " + reason)
    for line in lines:
        say(line)
    sys.exit(1)


def shape(value):
    return "null" if value is None else type(value).__name__


def version_lines(body):
    """The versionCode lines of a release's notes: (the canonical ones, as written; the others).

    A versionCode line is a line that starts with `versionCode:` once leading blanks are dropped. A canonical
    one starts at the first character of its line and holds nothing else: the word, one space, a decimal number
    without padding or sign, and the end of the line. A mention inside a sentence (`Fixed parsing versionCode:
    100`) is not a line and is no evidence of anything.
    """
    codes, others = [], []
    for line in (body or "").split("\n"):
        text = line[:-1] if line.endswith("\r") else line
        if not text.lstrip(" \t").startswith("versionCode:"):
            continue
        matched = VERSION_LINE.fullmatch(text)
        if matched:
            codes.append(matched.group(1))
        else:
            others.append(text)
    return codes, others


def usable_publication_time(value):
    """Whether value is a real RFC 3339 service timestamp with a known offset.

    The service's usual Z form and explicit numeric offsets are accepted. The date and time are constructed so
    impossible days and times fail. RFC 3339's -00:00 means an unknown local offset and is not positive evidence.
    """
    if not isinstance(value, str):
        return False
    matched = PUBLICATION_TIME.fullmatch(value)
    if matched is None:
        return False
    try:
        if matched.group(7) is None:
            zone = timezone.utc
        else:
            sign, hours, minutes = matched.group(7), int(matched.group(8)), int(matched.group(9))
            if sign == "-" and hours == 0 and minutes == 0:
                return False
            offset = timedelta(hours=hours, minutes=minutes)
            zone = timezone(offset if sign == "+" else -offset)
        datetime(*(int(matched.group(index)) for index in range(1, 7)), tzinfo=zone)
    except (OverflowError, ValueError):
        return False
    return True


def decimal_text(value):
    """An unsigned decimal's canonical comparison form, without converting it to an integer."""
    return value.lstrip("0") or "0"


def decimal_key(value):
    canonical = decimal_text(value)
    return len(canonical), canonical


def gh(*args, what, verb="read"):
    """Runs gh: its output when it succeeds, a Refused carrying gh's own last words when not."""
    done = subprocess.run(["gh", *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if done.returncode != 0:
        words = " ".join(line.strip() for line in done.stderr.splitlines() if line.strip())
        raise Refused("%s could not be %s: %s" % (what, verb, words[:400] or "gh exited with %d" % done.returncode))
    return done.stdout


def json_document(text, what):
    if not text.strip():
        raise Refused("%s answered nothing" % what)
    try:
        return json.loads(text)
    except ValueError as error:
        raise Refused("%s is not JSON (%s)" % (what, error))


def read_json(path, what):
    return json_document(gh("api", path, what=what), what)


def read_status(path, what):
    """`gh api --include`: (the service's status, the body) of one answer, for every status.

    gh prints the status line, the headers, an empty line and then the body on stdout, also for an error status,
    and exits 0 for a 2xx answer and 1 for any other (measured on gh 2.105.0). The status is read where gh prints
    it, never from its diagnostic. An answer without a status line, or one whose status and exit status
    disagree, could not be read: Refused, never taken for an absence or for a document.
    """
    done = subprocess.run(["gh", "api", "--include", path], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    words = " ".join(line.strip() for line in done.stderr.splitlines() if line.strip())
    head, _, body = done.stdout.replace("\r\n", "\n").partition("\n\n")
    matched = STATUS_LINE.match(head)
    if matched is None:
        raise Refused("%s could not be read: gh printed no status line (%s)"
                      % (what, words[:400] or "gh exited with %d" % done.returncode))
    status = int(matched.group(1))
    if (done.returncode == 0) != (200 <= status < 300):
        raise Refused("%s could not be read: the status line says HTTP %d but gh exited with %d"
                      % (what, status, done.returncode))
    return status, body


def kind_of(kinds):
    """One kind of recovery from everything found wrong with a record.

    A conflict with this run (the commit of the tag, the channel, the version code) is never outweighed: the record
    is not this run's to remove, whatever else it says, and a draft is no exception. A draft whose only other problems
    are the presence of its asset is this run's own incomplete attempt; a draft with other bytes is not. Other
    is for the owner to inspect. Unknown publication or asset state dominates, as does conflicting byte evidence
    on an asset that would otherwise be incomplete: neither can authorize removal or a manual upload.
    """
    if kinds & CONFLICTS:
        return FOREIGN if kinds & CONFLICTS == {OWNER} else OTHER
    if UNCERTAIN in kinds:
        return OTHER
    if DRAFT in kinds:
        return DRAFT if kinds <= {DRAFT, INCOMPLETE} else OTHER
    if INCOMPLETE in kinds and DIFFERENT in kinds:
        return OTHER
    if DIFFERENT in kinds:
        return DIFFERENT
    return INCOMPLETE if kinds == {INCOMPLETE} else OTHER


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

    def built_line(self):
        return "This run built %s: %d bytes, sha256 %s." % (self.asset_name, len(self.built), self.local)

    def recovery(self, kind, created=False, made_by_run=False):
        """One recovery line by what is known.

        Removal is advised in two states only, both proven by what this run read: a pre-release of the run proven
        incomplete (its release and its tag), and a draft release proven to be this run's own (the draft release
        alone). Outside that one incomplete pre-release exception no tag is advised deleted, moved or made again,
        a stable tag never is, and where a rerun could not publish (the tag is not this run's to publish under,
        or it exists without a release) the owner is told so. made_by_run says that the tag was made by this run's
        own failed creation.
        """
        tag, where = self.tag, RECOVERY
        kept = "no tag is deleted or moved or made again"
        if kind == DRAFT:
            if self.kind == "tag":
                return ["Recovery: the script removes nothing. The owner inspects %s by hand and, once the draft is confirmed "
                        "to be this run's incomplete release, deletes the draft release by hand; the tag %s is never deleted or "
                        "moved and stays on this run's commit. Then the owner reruns the failed jobs of this run: a tag run "
                        "whose tag is on its commit publishes under it (%s)." % (tag, tag, where)]
            return ["Recovery: the script removes nothing. The owner inspects %s by hand and, once the draft is confirmed "
                    "to be this run's incomplete release, deletes the draft release by hand; %s. If the tag %s is then left "
                    "without a release, the failed jobs of this run are not rerun (a rerun is refused under a tag without a "
                    "release) and the next push to main publishes the next pre-release instead; if the tag went with the "
                    "draft, the owner reruns the failed jobs of this run, which publish %s (%s)."
                    % (tag, kept, tag, tag, where)]
        if kind == DIFFERENT:
            return ["Recovery: the published APK of %s is left as it is and is never removed or replaced for a rebuild. "
                    "If it is wrong, the owner publishes a newer release first and marks %s as a pre-release (Rollback) "
                    "(%s)." % (tag, tag, where)]
        if kind == INCOMPLETE:
            if self.kind == "tag":
                return ["Recovery: the tag is never deleted or moved. The owner inspects %s by hand and uploads the "
                        "retained APK by hand, or publishes a newer release first and marks %s as a pre-release (%s)."
                        % (tag, tag, where)]
            return ["Recovery: the owner inspects %s by hand. The incomplete release and its tag are removed by hand "
                    "before the failed jobs of this run are run again, or the retained APK is uploaded by hand (%s)."
                    % (tag, where)]
        if kind == NOTHING:
            if self.kind == "tag":
                return ["Recovery: no release of %s is listed and the tag %s is where it was, on this run's commit. The "
                        "owner fixes what made the creation fail and reruns the failed jobs of this run, which publish %s "
                        "under the existing tag (%s)." % (tag, tag, tag, where)]
            return ["Recovery: no release of %s is listed and the tag %s does not exist. The owner fixes what made the "
                    "creation fail and reruns the failed jobs of this run, which publish %s (%s)." % (tag, tag, tag, where)]
        if kind == ORPHAN:
            fact = ("The tag %s was made by this run's failed creation and no release of it is listed; whether an APK "
                    "went out under it cannot be told" % tag) if made_by_run else \
                   ("The tag %s exists on this run's commit and no release of it is listed; which run or hand made it, and "
                    "whether a release of it was ever published, the tag and the list do not tell" % tag)
            return ["Recovery: the script removes nothing. %s. The owner inspects the tag %s by hand. The failed jobs of this "
                    "run are not rerun under it: a rerun is refused the same way, and %s to get a rerun through. A newer "
                    "release is published instead (the next push to main) (%s)." % (fact, tag, kept, where)]
        if kind == FOREIGN:
            return ["Recovery: the script removes nothing and the tag %s is never deleted or moved. The owner settles by hand "
                    "why the tag points at another commit; while it does, the failed jobs of this run are not rerun (a rerun "
                    "is refused the same way), and %s (%s)." % (tag, kept, where)]
        if created:
            return ["Recovery: the script removes nothing. The owner inspects %s by hand, the tag and the releases, against "
                    "this run's message before any repair; a rerun of the failed jobs of this run reads the same facts first "
                    "and publishes nothing new while they are unclear (%s)." % (tag, where)]
        if self.kind == "tag":
            return ["Recovery: the script removes nothing and the tag %s is never deleted or moved. The owner inspects %s by "
                    "hand and repairs the release there, or publishes a newer release first and marks %s as a pre-release (%s)."
                    % (tag, tag, tag, where)]
        return ["Recovery: the script removes nothing. The owner inspects %s by hand against this run's message before any "
                "repair; a rerun of the failed jobs of this run decides the same (%s)." % (tag, where)]

    def refuse(self, reason, kind, created=False, made_by_run=False):
        """A run refused after its inputs: the reason, what this run built, one recovery; exit 1."""
        say("::error::publish-release: " + reason)
        say(self.built_line())
        for line in self.recovery(kind, created, made_by_run):
            say(line)
        sys.exit(1)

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

    def newest_code(self, releases):
        """The highest versionCode a published release of another tag carries; None when none carries one.

        Only positive evidence counts. A draft never supersedes. A release is published only when the service says
        so (`draft` false and a publication time); its code is in its pre-N name, or in exactly one canonical
        versionCode line of its notes. A line that is not canonical, two lines, or notes that are not text are no
        evidence: CannotTell names the release, and the run is refused rather than skipped.
        """
        codes = []
        for record in releases:
            tag = record["tag_name"]
            if tag == self.tag or record.get("draft") is True:
                continue
            if record.get("draft") is not False:
                raise CannotTell("the release %s is neither a draft nor published (draft is %s)" % (tag, shape(record.get("draft"))))
            if not usable_publication_time(record.get("published_at")):
                value = record.get("published_at")
                detail = ("missing" if "published_at" not in record else
                          "blank" if isinstance(value, str) and not value.strip() else
                          shape(value) if not isinstance(value, str) else repr(value))
                raise CannotTell("the release %s has no usable publication time (published_at is %s)" % (tag, detail))
            named = PRE_TAG.match(tag)
            if named:
                codes.append(decimal_text(named.group(1)))
                continue
            if "body" not in record:
                raise CannotTell("the release %s has no notes field (body is missing)" % tag)
            body = record["body"]
            if body is not None and not isinstance(body, str):
                raise CannotTell("the release %s has notes that are not text (body is %s)" % (tag, shape(body)))
            found, others = version_lines(body)
            if others:
                raise CannotTell('the release %s has a versionCode line that is not canonical ("%s")' % (tag, others[0]))
            if len(found) > 1:
                raise CannotTell("the release %s has %d versionCode lines" % (tag, len(found)))
            if found:
                codes.append(found[0])
        return max(codes, key=decimal_key) if codes else None

    def read_tag(self):
        """The commit the run's tag names, through annotated tags; None when the service confirms that no such
        tag exists. Refused when the answer is anything else: a status that is neither 200 nor 404, a status and
        an exit status that disagree, no status line, a 404 without the service's error document, or a document
        that names no object or no commit."""
        what = "the tag %s" % self.tag
        status, body = read_status("repos/%s/git/ref/tags/%s" % (self.repo, self.tag), what)
        if status == 404:
            # The service's own Not Found. It is an absence only because this run read the repository's releases
            # before it: to a token that cannot see the repository, every answer is this one.
            try:
                document = json_document(body, what)
            except Refused:
                document = None
            if not isinstance(document, dict) or not isinstance(document.get("message"), str):
                raise Refused("%s could not be read: the service answered 404 without its error document" % what)
            return None
        if status != 200:
            raise Refused("%s could not be read: the service answered HTTP %d" % (what, status))
        document = json_document(body, what)
        if isinstance(document, dict):
            expected = "refs/tags/" + self.tag
            returned = document.get("ref")
            if returned != expected:
                detail = returned if isinstance(returned, str) else shape(returned)
                raise Refused("%s could not be read: its returned ref is %s, expected %s"
                              % (what, detail, expected))
        return self.peel(document, what)

    def peel(self, document, what):
        """The commit a ref document names, through at most 8 annotated tag objects."""
        for _ in range(8):
            obj = document.get("object") if isinstance(document, dict) else None
            if not isinstance(document, dict):
                detail = "the answer is %s" % shape(document)
            elif not isinstance(obj, dict):
                detail = "object is %s" % shape(obj)
            elif not (isinstance(obj.get("sha"), str) and COMMIT_ID.fullmatch(obj["sha"])):
                detail = "its sha is %s" % ("not a commit id (%s)" % obj["sha"] if isinstance(obj.get("sha"), str) else shape(obj.get("sha")))
            elif not isinstance(obj.get("type"), str):
                detail = "its type is %s" % shape(obj.get("type"))
            else:
                detail = None
            if detail is not None:
                raise Refused("%s could not be read: its document names no object (%s)" % (what, detail))
            if obj["type"] == "commit":
                return obj["sha"]
            if obj["type"] != "tag":
                break
            requested = obj["sha"]
            document = read_json("repos/%s/git/tags/%s" % (self.repo, requested), "the annotated tag %s" % self.tag)
            returned = document.get("sha") if isinstance(document, dict) else None
            if returned != requested:
                detail = returned if isinstance(returned, str) else shape(returned)
                raise Refused("%s could not be read: the annotated tag answer returned sha %s, expected %s"
                              % (what, detail, requested))
        raise Refused("%s could not be read: it names no commit within %d tag objects" % (self.tag, 8))

    def establish(self, ours):
        """Before anything is skipped or made: whether the run's tag is this run's to publish under.

        The tag is read by the service's own status and is never taken for absent when it cannot be read. An
        absent tag is allowed only for a fresh main run: a release whose tag is gone, and a tag run without its
        tag, are refused. A tag on another commit is refused. A tag on this run's commit is this run's when a
        release carries it (which is then verified), and a tag run's to publish under. A main run whose pre-N tag
        exists without any release is refused: this workflow makes that tag only with its release, so the tag was
        pushed or the release of it was deleted by hand, and whether an APK went out under it cannot be told.
        """
        try:
            commit = self.read_tag()
        except Refused as error:
            self.refuse("%s. Which commit it names cannot be established, so nothing was published for %s and nothing "
                        "was skipped." % (error, self.tag), OTHER)
        if commit is None:
            if ours:
                self.refuse("the tag %s does not exist (the service answered 404 to a read of it, after this run read "
                            "the repository's releases, so the repository is visible to this token) although a release "
                            "carries it: no step of this workflow deletes a tag, so it was deleted by hand. Nothing was "
                            "changed." % self.tag, OTHER)
            if self.kind == "tag":
                self.refuse("the tag %s does not exist (the service answered 404 to a read of it, after this run read "
                            "the repository's releases, so the repository is visible to this token): a tag run publishes "
                            "under the tag that was pushed. Nothing was published for %s." % (self.tag, self.tag), OTHER)
            return
        if commit != self.sha:
            self.refuse("the tag %s points at commit %s, not this run's commit %s. Nothing was published for %s and "
                        "nothing was skipped." % (self.tag, commit, self.sha, self.tag), FOREIGN)
        if not ours and self.kind == "branch":
            self.refuse("the tag %s exists on this run's commit %s without any release: this workflow makes a pre-N tag "
                        "only with its release, and which run or hand made this one, or whether a release of it was ever "
                        "published, the tag and the list do not tell. Nothing was published for %s and "
                        "nothing was skipped." % (self.tag, self.sha, self.tag), ORPHAN)

    def envelope(self, record, what):
        """A release record of the requested tag, field by field, before anything in it is used.

        A record of another shape says nothing about what the service holds, so it is refused before any of its
        fields decides anything. Required fields must be present: null is an explicit value, never an omitted one.
        `tag_name` is this run's tag; `draft` and `prerelease` are booleans; `published_at` and `body` are text or
        null; `assets` is a list of objects. An asset has nonempty text `name`, state exactly uploaded or starter,
        and a nonnegative integer `size`. Publication time and version semantics are checked where they are used;
        the intentional absent/null digest exception is checked where bytes are compared.
        """
        if not isinstance(record, dict):
            raise Refused("%s is not a release record (%s)" % (what, shape(record)))
        for field in ("tag_name", "draft", "prerelease", "published_at", "body", "assets"):
            if field not in record:
                label = "publication time (published_at)" if field == "published_at" else field
                raise Refused("%s is not a release record of %s (%s is missing)" % (what, self.tag, label))
        named = record["tag_name"]
        if not isinstance(named, str) or named != self.tag:
            raise Refused("%s is a record of another tag (%s), not of %s" % (what, named if isinstance(named, str) else shape(named), self.tag))
        for field in ("draft", "prerelease"):
            if not isinstance(record[field], bool):
                raise Refused("%s is not a release record of %s (%s is %s)" % (what, self.tag, field, shape(record[field])))
        for field in ("published_at", "body"):
            if record[field] is not None and not isinstance(record[field], str):
                raise Refused("%s is not a release record of %s (%s is %s)" % (what, self.tag, field, shape(record[field])))
        assets = record["assets"]
        if not isinstance(assets, list):
            raise Refused("%s is not a release record of %s (assets is %s)" % (what, self.tag, shape(assets)))
        for index, asset in enumerate(assets, 1):
            if not isinstance(asset, dict):
                raise Refused("%s is not a release record of %s (asset %d is %s)" % (what, self.tag, index, shape(asset)))
            for field in ("name", "state", "size"):
                if field not in asset:
                    raise Refused("%s is not a release record of %s (asset %d %s is missing)"
                                  % (what, self.tag, index, field))
            if not isinstance(asset["name"], str) or not asset["name"]:
                detail = "empty" if asset["name"] == "" else shape(asset["name"])
                raise Refused("%s is not a release record of %s (asset %d name is %s)"
                              % (what, self.tag, index, detail))
            state = asset["state"]
            if not isinstance(state, str) or state not in ("uploaded", "starter"):
                detail = repr(state) if isinstance(state, str) else shape(state)
                raise Refused("%s is not a release record of %s (asset %d state is %s)"
                              % (what, self.tag, index, detail))
            size = asset["size"]
            if isinstance(size, bool) or not isinstance(size, int) or size < 0:
                detail = "negative" if isinstance(size, int) and not isinstance(size, bool) and size < 0 else shape(size)
                raise Refused("%s is not a release record of %s (asset %d size is %s)"
                              % (what, self.tag, index, detail))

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

    # What keeps a release record from being this run's release: (the problems, the asset's digest or None, the
    # kind of recovery). An empty list of problems means it is. A read that fails raises Refused: nothing is
    # then taken as verified.
    def verify(self, record, what):
        self.envelope(record, what)
        found, kinds = [], set()
        if record["draft"] is True:
            found.append("it is a draft, not a published release")
            kinds.add(DRAFT)
            if record["published_at"] is not None:
                found.append("its draft record has a non-null publication time, so its publication state is uncertain")
                kinds.add(UNCERTAIN)
        elif not usable_publication_time(record["published_at"]):
            found.append("it has no usable publication time (published_at must be a real RFC 3339 timestamp with a known offset)")
            kinds.add(UNCERTAIN)
        if record["prerelease"] is not self.prerelease:
            found.append("it is a pre-release" if record["prerelease"] else "it is not a pre-release")
            kinds.add(CHANNEL)
        codes, others = version_lines(record["body"])
        if others:
            found.append('its notes carry a versionCode line that is not canonical: "%s"; this run\'s code is %s'
                         % (others[0], self.code_text))
            kinds.add(CODE)
        elif not codes:
            found.append("its notes have no versionCode line")
            kinds.add(CODE)
        elif len(codes) > 1:
            found.append("its notes have %d versionCode lines" % len(codes))
            kinds.add(CODE)
        elif codes[0] != self.code_text:
            found.append("its notes say versionCode: %s, this run built %s" % (codes[0], self.code_text))
            kinds.add(CODE)
        commit = self.read_tag()
        if commit is None:
            raise Refused("the tag %s does not exist any more, although it existed when this run read it first" % self.tag)
        if commit != self.sha:
            found.append("its tag points at commit %s, not this run's commit %s" % (commit, self.sha))
            kinds.add(OWNER)
        assets = record["assets"]
        if len(assets) != 1:
            found.append("it has no asset, expected %s" % self.asset_name if not assets
                         else "it has %d assets, expected exactly one (%s)" % (len(assets), self.asset_name))
            kinds.add(INCOMPLETE if not assets else OTHER)
            return found, None, kind_of(kinds)
        asset = assets[0]
        if asset["name"] != self.asset_name:
            found.append("its asset is named %s, expected %s" % (asset["name"], self.asset_name))
            kinds.add(INCOMPLETE)
        if asset["state"] != "uploaded":
            found.append("its asset %s is not uploaded (state %s)" % (self.asset_name, asset["state"]))
            kinds.add(INCOMPLETE)
        if asset["size"] != len(self.built):
            found.append("its asset %s has %s bytes, this run built %d bytes"
                         % (self.asset_name, asset["size"], len(self.built)))
            kinds.add(DIFFERENT)
        # An unuploaded asset has no bytes to download. A supplied digest is still evidence and must be checked;
        # absent or null digest downloads remain the intentional exception for an uploaded asset.
        if asset["state"] == "uploaded" or asset.get("digest") is not None:
            digest, fetched = self.digest_of(asset)
            if digest != self.local:
                found.append("its asset %s has sha256 %s, this run built %s" % (self.asset_name, digest, self.local))
                kinds.add(DIFFERENT)
        return found, digest if asset["state"] == "uploaded" else None, kind_of(kinds)

    def create(self):
        """gh release create with the APK named as published: one call, three requests (draft, upload, publish)."""
        with tempfile.TemporaryDirectory(prefix="apofis-publish.") as folder:
            copy = os.path.join(folder, self.asset_name)
            shutil.copyfile(self.apk, copy)
            args = ["release", "create", self.tag, copy, "--title", "Apofis %s" % self.name,
                    "--notes", "versionCode: %s" % self.code_text, "--generate-notes"]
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

    def creation_failed(self, error):
        """`gh release create` failed. What exists now is read again, the releases and then the tag (reads, no change),
        and only what that read proves is advised: a failed or empty list alone proves neither that the tag is absent
        nor that nothing was made, and a tag run's tag is expected to exist whatever the list says."""
        lead = "the release %s was not made: %s" % (self.tag, error)
        listed = "The releases read again after the failure list no release of %s" % self.tag
        try:
            records = [record for record in self.list_releases() if record["tag_name"] == self.tag]
        except Refused as failure:
            self.refuse("%s; the releases read again after the failure could not be read (%s), so whether anything of %s "
                        "was left behind cannot be established. Nothing further is changed." % (lead, failure, self.tag), OTHER)
        if len(records) > 1:
            self.refuse("%s; %s releases carry the tag %s, so which one is this run's cannot be told. Nothing further is "
                        "changed." % (lead, COUNTS.get(len(records), str(len(records))), self.tag), OTHER)
        if records:
            try:
                found, digest, kind = self.verify(records[0], "the release %s read after the failed creation" % self.tag)
            except Refused as failure:
                self.refuse("%s; the release %s that exists could not be verified as this run's: %s. Nothing further is "
                            "changed." % (lead, self.tag, failure), OTHER)
            if found:
                self.refuse("%s; the release %s that exists is not this run's release: %s. Nothing further is changed."
                            % (lead, self.tag, "; ".join(found)), kind)
            # The release that the list and the tag prove to be this run's is the publication; nothing further is written
            # and nothing further is read: the run ends here with its one notice.
            say("::notice::Published %s: %s verified (the creation command had reported: %s): the release is a record of "
                "%s, published, of this run's channel, with its tag on this run's commit." % (self.tag, self.describe(digest), error, self.tag))
            sys.exit(0)
        try:
            commit = self.read_tag()
        except Refused as failure:
            self.refuse("%s. %s, but the tag %s could not be read afterwards (%s): whether it exists cannot be "
                        "established. Nothing further is changed." % (lead, listed, self.tag, failure), OTHER)
        if commit is None:
            if self.kind == "tag":
                self.refuse("%s. %s, and the service answers that the tag %s does not exist any more, although it existed "
                            "when this run first read it. Nothing further is changed." % (lead, listed, self.tag), OTHER)
            self.refuse("%s. %s, and the service answers that the tag %s does not exist. Nothing further is changed."
                        % (lead, listed, self.tag), NOTHING)
        if commit != self.sha:
            self.refuse("%s. %s, and the tag %s now points at commit %s, not this run's commit %s. Nothing further is "
                        "changed." % (lead, listed, self.tag, commit, self.sha), FOREIGN)
        if self.kind == "tag":
            self.refuse("%s. %s, and the tag %s is where it was, on this run's commit %s. Nothing further is changed."
                        % (lead, listed, self.tag, self.sha), NOTHING)
        self.refuse("%s. %s, and the tag %s now exists on this run's commit %s, although it did not exist when this run "
                    "first read it. Nothing further is changed." % (lead, listed, self.tag, self.sha), ORPHAN, made_by_run=True)

    def run(self):
        try:
            releases = self.list_releases()
        except Refused as error:
            say("::error::publish-release: the releases could not be read: %s. Nothing was published for %s (run %s)."
                % (error, self.tag, self.run_id))
            say(self.built_line())
            say("Recovery: run the failed jobs of this run again once the API answers (%s, %s)." % (RECOVERY, self.tag))
            sys.exit(1)
        ours = [record for record in releases if record["tag_name"] == self.tag]
        # Who owns the tag comes first: before any skip and before any creation.
        self.establish(ours)
        if len(ours) > 1:
            self.refuse("%s releases carry the tag %s, so which one is this run's cannot be told. Nothing was changed."
                        % (COUNTS.get(len(ours), str(len(ours))), self.tag), OTHER)
        if ours:
            # This run's own release comes before any ordering of other releases: it is verified, never skipped.
            try:
                found, digest, kind = self.verify(ours[0], "the release %s in the list" % self.tag)
            except Refused as error:
                self.refuse("%s already exists and cannot be verified as this run's release: %s. Nothing was changed."
                            % (self.tag, error), OTHER)
            if found:
                self.refuse("%s already exists and cannot be verified as this run's release: %s. Nothing was changed."
                            % (self.tag, "; ".join(found)), kind)
            say("::notice::%s is already published and verified: %s." % (self.tag, self.describe(digest)))
            return
        try:
            newest = self.newest_code(releases)
        except CannotTell as error:
            self.refuse("whether this run is superseded cannot be told: %s. Nothing was published for %s and nothing "
                        "was skipped." % (error, self.tag), OTHER)
        if newest is not None and decimal_key(newest) >= decimal_key(self.code_text):
            if self.kind == "tag":
                say("::error::versionCode %s is not higher than the published %s. Push a new tag to release."
                    % (self.code_text, newest))
                sys.exit(1)
            say("::notice::Skipping pre-release: versionCode %s is not higher than the published %s."
                % (self.code_text, newest))
            return
        try:
            self.create()
        except Refused as error:
            # Ends the run: a refusal (exit 1), or the one notice when the release is proven published (exit 0).
            self.creation_failed(error)
        try:
            found, digest, kind = self.verify(self.readback(), "the release read for %s" % self.tag)
        except Refused as error:
            self.refuse("%s was created but could not be verified: %s. Nothing further is changed: no release is "
                        "edited or deleted." % (self.tag, error), OTHER, created=True)
        if found:
            self.refuse("%s was created but could not be verified: %s. Nothing further is changed: no release is "
                        "edited or deleted." % (self.tag, "; ".join(found)), kind, created=True)
        say("::notice::Published %s: %s verified." % (self.tag, self.describe(digest)))


Publication(sys.argv[1]).run()
PY
