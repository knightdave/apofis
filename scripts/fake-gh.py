#!/usr/bin/env python3
"""fake-gh.py: a fake GitHub CLI for the self-tests of the release scripts (a fixture helper).

It answers, from one directory of state and without any network, the calls that scripts/release-lock.sh and
scripts/publish-release.sh make, and it writes every call to log.jsonl. A test puts it first on PATH under the
name `gh` (a one-line wrapper that execs this file) and names the state directory in FAKE_GH_STATE. GH_TOKEN is
never read: any nonempty value serves.

    gh api [-X METHOD] [-f k=v | -F k=v]... [--jq EXPR] [--paginate] [--include] <endpoint>, under
        repos/<owner>/<repo>, for git/commits (POST), git/commits/<sha>, git/refs (POST), git/ref/<ref>,
        git/refs/<ref> (PATCH, DELETE), git/tags/<sha>, releases (one page of the list), releases/tags/<tag>
    gh release create <tag> [<file>...] [--title T] [--notes N] [--generate-notes] [--verify-tag | --target C]
        [--prerelease] [--draft]
    gh release download <tag> [--pattern GLOB]... [--output FILE | --dir DIR]
    gh release upload <tag> <file>..., gh release edit <tag>..., gh release delete <tag>

`--jq` is evaluated by the jq on PATH. An answer that is not a success is printed as the real gh prints it
(measured on gh 2.105.0 against a loopback server): its body on stdout, one line on stderr (`gh: <message>
(HTTP <status>)` for a JSON body with a message, `gh: HTTP <status>` for any other body, `unexpected end of
JSON input` for none), exit 1. With --include the status line and the headers come first, for every status:
`HTTP/1.1 <status> <reason>`, the headers, an empty line, then the body; so a caller reads the status where
gh prints it. A ref update with force=false is refused unless it is a fast-forward, as GitHub refuses it, and
a missing ref answers 404. `gh release create` with files makes a draft, uploads each
file, then publishes, as the real command does, so a failed upload leaves the draft. Every asset gets a
`digest` of its bytes unless a fixture says otherwise. `releases/tags/<tag>` answers published releases only.
Anything else is refused: a call the scripts do not make cannot pass unheard.

Test setup, never used by the scripts under test, each as `fake-gh.py admin <command>` (state first):
    init                                   a new empty state (the call log is kept)
    commit SHA MESSAGE DATE PARENTS|- TREE a commit object (PARENTS: space separated)
    patch-commit SHA JSON                  merges the JSON into that commit object: a payload of another shape (a
                                           message with line feeds or a carriage return, parents that are not one
                                           object with a sha, an author that is null or dated in another form)
    patch-ref NAME JSON                    merges the JSON into the ref document a read of that ref answers (an
                                           object that is null, a bare string, a sha that is not a commit id)
    patch-tag SHA JSON                     merges the JSON into that tag object's document (an object that is null)
    tag-object SHA NAME TARGET             an annotated tag object on a commit
    ref NAME SHA commit|tag                a ref (NAME may omit refs/);  unref NAME removes it
    release TAG --code N [--draft] [--stable] [--target SHA] [--title T] [--id N] [--set JSON]
                                           a release with `versionCode: N` in its body (a pre-release unless
                                           --stable), newest first
    asset TAG NAME FILE [--no-digest | --digest D] [--size N] [--state S]
    patch-asset TAG JSON                   merges the JSON into every asset of that release (a digest of another
                                           shape, a null digest)
    fillers N --code K [--up]              N published pre-releases, codes K-1 down to K-N, or with --up
                                           K+1 up to K+N (all positive), tags pre-<code>, older ones on later pages
    drop TAG                               removes the release with that tag
    answer METHOD PATHPREFIX [--times N] [--status S] JSON
                                           the next N matching calls answer that status (200 unless said) with
                                           this text instead of what the route would answer (a body of another
                                           shape: null, an array, a record of another tag)
    unanswer                               removes every scripted answer
    fail METHOD PATHPREFIX [--times N] [--status S] [--empty] [--after] [--then COMMAND...]
                                           the next N matching calls fail with that status, or answer nothing
                                           with status 0 (--empty); PATHPREFIX is the path after
                                           repos/<owner>/<repo>/ with its query string (git/ref/locks/publish,
                                           releases?per_page=100&page=2); METHOD ANY matches every method, UPLOAD
                                           with PATHPREFIX TAG an asset upload, CREATE its creation; --after (CREATE
                                           alone) lets the creation do all its work before the command reports the
                                           failure (the service finished, the CLI did not say so); --then runs an
                                           admin command once the failing call is made, before it answers
    hook METHOD PATHPREFIX SHA [--times N] before each of the next N matching calls the lock ref moves to SHA
                                           (a takeover that lands first);  hook METHOD PATHPREFIX --then COMMAND...
                                           runs that admin command once the next matching call has succeeded
    set TAG JSON                          merges the JSON into the release with that tag
    unset TAG FIELD...                    removes those release fields, for a partial envelope (null is not omission)
    unset-asset TAG FIELD...              removes those fields from every asset of that release
    show commits|tags|refs|releases|control|log [KEY]
    calls METHOD [PATHPREFIX]              how many calls with that method (ANY: every method) and path prefix
                                           were logged
    ref-value NAME | parent SHA | message SHA | deref TAG
                                           the sha a ref names (none when it does not exist), the parents of a
                                           commit, its message, or the commit a tag names
    unfail | unhook                        removes every scripted failure | hook
"""
import fnmatch
import hashlib
import json
import os
import re
import subprocess
import sys

NOW = "2026-12-04T00:00:00Z"
INCLUDE = {"on": False}
USER = {"login": "apofis-ci", "id": 1, "type": "User"}
API = "https://api.github.com/repos/o/r"
REASONS = {401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 422: "Unprocessable Entity",
           429: "Too Many Requests", 500: "Internal Server Error", 502: "Bad Gateway", 503: "Service Unavailable"}


def fail(message, status=1):
    sys.stderr.write("fake gh: %s\n" % message)
    sys.exit(status)


def error_body(status):
    return json.dumps({"message": REASONS.get(status, "Error"), "documentation_url": "https://docs.github.com/rest",
                       "status": str(status)}) + "\n"


def head(status, body):
    """The status line and the headers gh prints before a body under --include."""
    return ("HTTP/1.1 %d %s\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: %d\r\n"
            "X-GitHub-Media-Type: github.v3; format=json\r\n\r\n"
            % (status, REASONS.get(status, "OK" if status == 200 else "Error"), len(body.encode())))


def emit(status, body):
    """One answer as the real gh prints it: the body on stdout (the status line and the headers first under
    --include), one diagnostic line on stderr, exit 1 unless it is a success."""
    sys.stdout.write((head(status, body) if INCLUDE["on"] else "") + body)
    if status < 300:
        return
    try:
        words = json.loads(body).get("message") if body.strip() else None
    except (ValueError, AttributeError):
        words = None
    if not words:
        sys.stderr.write("unexpected end of JSON input\n" if not body.strip() else "gh: HTTP %d\n" % status)
    else:
        sys.stderr.write("gh: %s (HTTP %d)\n" % (words, status))
    sys.exit(1)


def http_error(status, url):
    emit(status, error_body(status))


class Options:
    """Long flags: `--name value`, `--name=value`, and booleans bare or as `--name[=true|false]`."""

    def __init__(self, args, values, booleans):
        self.positionals = []
        self.values = {}
        self.flags = {}
        rest = list(args)
        while rest:
            arg = rest.pop(0)
            if arg == "--":
                self.positionals.extend(rest)
                break
            if not arg.startswith("-") or arg == "-":
                self.positionals.append(arg)
            elif not arg.startswith("--"):
                fail("unsupported flag %s (long flags only)" % arg)
            else:
                name, sep, inline = arg.partition("=")
                if name in values:
                    if not sep:
                        if not rest:
                            fail("%s needs a value" % name)
                        inline = rest.pop(0)
                    self.values.setdefault(name, []).append(inline)
                elif name in booleans:
                    self.flags[name] = not sep or inline == "true"
                else:
                    fail("unsupported flag %s" % arg)

    def value(self, name, default=None):
        return self.values[name][-1] if name in self.values else default

    def on(self, name):
        return self.flags.get(name, False)


def nested(pairs):
    """[(key, value)] with `key[sub]=v` and `key[]=v` forms into one nested object."""
    body = {}
    for key, value in pairs:
        many = re.fullmatch(r"([^[\]]+)\[\]", key)
        one = re.fullmatch(r"([^[\]]+)\[([^[\]]+)\]", key)
        if many:
            body.setdefault(many.group(1), []).append(value)
        elif one:
            body.setdefault(one.group(1), {})[one.group(2)] = value
        elif "[" in key or "]" in key:
            fail("unsupported field %s" % key)
        else:
            body[key] = value
    return body


def typed(value):
    """The `-F` conversion: true, false, null and integers become JSON types; @file reads a file."""
    if value in ("true", "false", "null"):
        return {"true": True, "false": False, "null": None}[value]
    if re.fullmatch(r"-?[0-9]+", value):
        return int(value)
    if value.startswith("@"):
        with open(value[1:]) as handle:
            return handle.read()
    return value


def print_json(value, jq=None):
    text = json.dumps(value, indent=2) + "\n"
    if jq is not None:
        done = subprocess.run(["jq", "-r", jq], input=text, capture_output=True, text=True)
        if done.returncode != 0:
            fail("--jq could not be evaluated: %s" % done.stderr.strip())
        text = done.stdout
    sys.stdout.write((head(200, text) if INCLUDE["on"] else "") + text)


class Store:
    def __init__(self, root):
        self.root = root
        os.makedirs(os.path.join(root, "blobs"), exist_ok=True)
        self.state_file = os.path.join(root, "state.json")
        self.control_file = os.path.join(root, "control.json")
        self.log_file = os.path.join(root, "log.jsonl")

    def load(self):
        if not os.path.exists(self.state_file):
            return {"commits": {}, "tags": {}, "refs": {}, "releases": [], "next_id": 100}
        with open(self.state_file) as handle:
            return json.load(handle)

    def save(self, state):
        with open(self.state_file, "w") as handle:
            json.dump(state, handle, indent=1, sort_keys=True)
            handle.write("\n")

    def control(self):
        if not os.path.exists(self.control_file):
            return {"fail": [], "hooks": []}
        with open(self.control_file) as handle:
            return json.load(handle)

    def save_control(self, control):
        with open(self.control_file, "w") as handle:
            json.dump(control, handle, indent=1)
            handle.write("\n")

    def log(self, record):
        with open(self.log_file, "a") as handle:
            handle.write(json.dumps(record, sort_keys=True) + "\n")

    def blob_path(self, asset_id):
        return os.path.join(self.root, "blobs", str(asset_id))


def next_id(state):
    state["next_id"] += 1
    return state["next_id"]


def full_ref(name):
    return name if name.startswith("refs/") else "refs/" + name


def object_sha(state, ident):
    """The sha and type of the object a ref names, or None."""
    if ident in state["commits"]:
        return {"sha": ident, "type": "commit"}
    if ident in state["tags"]:
        return {"sha": ident, "type": "tag"}
    return None


def deref(state, sha):
    """The commit an object id leads to, through annotated tags; None when it leads to none."""
    for _ in range(8):
        if sha in state["commits"]:
            return sha
        tag = state["tags"].get(sha)
        if tag is None:
            return None
        sha = tag["object"]["sha"]
    return None


def leads_to(state, new, old):
    """True when old is new or one of its ancestors."""
    seen = set()
    pending = [new]
    while pending:
        sha = pending.pop()
        if sha == old:
            return True
        if sha not in seen:
            seen.add(sha)
            pending.extend(parent["sha"] for parent in state["commits"].get(sha, {}).get("parents", []))
    return False


def injected(store, method, path, after=False):
    """The scripted failures: True when the call must answer nothing with status 0. `after` selects the entries that
    fail a call only once it has done its work; the others are never spent on such a call."""
    control = store.control()
    for entry in control["fail"]:
        if (entry["remaining"] > 0 and bool(entry.get("after")) == after
                and entry["method"] in ("ANY", method) and path.startswith(entry["path"])):
            entry["remaining"] -= 1
            store.save_control(control)
            if "then" in entry:
                apply_hook(store, entry)
            if entry.get("empty"):
                return True
            http_error(entry["status"], API + "/" + path)
    return False


def answered(store, method, path):
    """The scripted answers: the text of the first armed one for this call (its count is spent), else None."""
    control = store.control()
    for entry in control.get("answer", []):
        if entry["remaining"] > 0 and entry["method"] in ("ANY", method) and path.startswith(entry["path"]):
            entry["remaining"] -= 1
            store.save_control(control)
            return entry
    return None


def take_hook(store, method, path):
    """The first armed hook for this call, as armed (its count is spent)."""
    control = store.control()
    for hook in control["hooks"]:
        if hook["remaining"] > 0 and hook["method"] in ("ANY", method) and path.startswith(hook["path"]):
            hook["remaining"] -= 1
            store.save_control(control)
            return hook
    return None


def apply_hook(store, hook):
    """A takeover hook moves the lock ref before the call; a `then` hook runs an admin command after it."""
    if hook is None:
        return
    if "sha" in hook:
        state = store.load()
        state["refs"]["refs/locks/publish"] = {"object": {"sha": hook["sha"], "type": "commit"}}
        store.save(state)
    if "then" in hook:
        admin(store, hook["then"])


def commit_object(ident, message, tree, parents, author):
    return {
        "sha": ident, "url": API + "/git/commits/" + ident,
        "html_url": "https://github.com/o/r/commit/" + ident,
        "author": author, "committer": author, "message": message,
        "parents": [{"sha": parent, "url": API + "/git/commits/" + parent} for parent in parents],
        "tree": {"sha": tree, "url": API + "/git/trees/" + tree}}


def api(store, args):
    short = {"-X": "--method", "-f": "--raw-field", "-F": "--field", "-q": "--jq", "-H": "--header", "-i": "--include"}
    opts = Options([short.get(arg, arg) for arg in args], {"--method", "--raw-field", "--field", "--jq"},
                   {"--paginate", "--include"})
    INCLUDE["on"] = opts.on("--include")
    fields = opts.values.get("--raw-field", []) + opts.values.get("--field", [])
    method = opts.value("--method") or ("POST" if fields else "GET")
    if not opts.positionals:
        fail("api needs an endpoint")
    path, _, query = opts.positionals[0].lstrip("/").partition("?")
    params = dict(pair.split("=", 1) for pair in query.split("&") if pair)
    matched = re.fullmatch(r"repos/([^/]+)/([^/]+)/(.+)", path)
    if matched is None:
        fail("unhandled %s %s" % (method, path))
    route = matched.group(3)
    lookup = route + ("?" + query if query else "")
    hook = take_hook(store, method, lookup)
    apply_hook(store, hook if hook and "sha" in hook else None)
    state = store.load()
    body = nested([pair.split("=", 1) for pair in opts.values.get("--raw-field", [])])
    body.update(nested([(key, typed(value)) for key, value in
                        (pair.split("=", 1) for pair in opts.values.get("--field", []))]))
    store.log({"kind": "api", "method": method, "path": lookup, "body": body})
    entry = answered(store, method, lookup)
    if entry is not None:
        emit(entry["status"], entry["body"])
        return
    if injected(store, method, lookup):
        return
    handle(store, state, method, route, params, body, opts.value("--jq"), opts.on("--paginate"))
    apply_hook(store, hook if hook and "then" in hook else None)


def handle(store, state, method, route, params, body, jq, paginate):
    url = API + "/" + route
    commit_path = re.fullmatch(r"git/commits/([0-9a-f]{40})", route)
    ref_read = re.fullmatch(r"git/ref/(.+)", route)
    ref_write = re.fullmatch(r"git/refs/(.+)", route)
    tag_path = re.fullmatch(r"git/tags/([0-9a-f]{40})", route)
    release_path = re.fullmatch(r"releases/tags/([^/]+)", route)

    def ref_json(name):
        document = {"ref": name, "node_id": "R_" + name, "url": API + "/git/" + name,
                    "object": dict(state["refs"][name]["object"])}
        document.update(state["refs"][name].get("document", {}))
        return document

    if route == "git/commits" and method == "POST":
        if "message" not in body or "tree" not in body:
            http_error(422, url)
        parents = [p["sha"] if isinstance(p, dict) else p for p in body.get("parents", [])]
        if not re.fullmatch(r"[0-9a-f]{40}", body["tree"]) or any(p not in state["commits"] for p in parents):
            http_error(422, url)
        author = body.get("author") or {}
        record = {"name": author.get("name", "apofis-ci"), "email": author.get("email", "ci@invalid.example"),
                  "date": author.get("date", NOW)}
        # The counter keeps two objects with the same content apart, which GitHub's ids would not.
        ident = hashlib.sha1(json.dumps([body["message"], body["tree"], parents, record, state["next_id"]]).encode()).hexdigest()
        state["next_id"] += 1
        state["commits"][ident] = commit_object(ident, body["message"], body["tree"], parents, record)
        store.save(state)
        print_json(state["commits"][ident], jq)
    elif commit_path and method == "GET":
        commit = state["commits"].get(commit_path.group(1))
        if commit is None:
            http_error(404, url)
        print_json(commit, jq)
    elif route == "git/refs" and method == "POST":
        name = full_ref(body.get("ref", ""))
        target = object_sha(state, body.get("sha", ""))
        if target is None or not (name.startswith("refs/tags/") or name == "refs/locks/publish"):
            http_error(422, url)
        if name in state["refs"]:
            http_error(422, url)
        state["refs"][name] = {"object": target}
        store.save(state)
        print_json(ref_json(name), jq)
    elif ref_read and method == "GET":
        name = "refs/" + ref_read.group(1)
        if name not in state["refs"]:
            http_error(404, url)
        print_json(ref_json(name), jq)
    elif ref_write and method == "PATCH":
        name = full_ref(ref_write.group(1))
        if name not in state["refs"]:
            http_error(422, url)
        target = object_sha(state, body.get("sha", ""))
        if target is None:
            http_error(422, url)
        if not body.get("force", False) and not leads_to(state, target["sha"], state["refs"][name]["object"]["sha"]):
            http_error(422, url)
        state["refs"][name] = {"object": target}
        store.save(state)
        print_json(ref_json(name), jq)
    elif ref_write and method == "DELETE":
        name = full_ref(ref_write.group(1))
        if name not in state["refs"]:
            http_error(422, url)
        del state["refs"][name]
        store.save(state)
    elif tag_path and method == "GET":
        tag = state["tags"].get(tag_path.group(1))
        if tag is None:
            http_error(404, url)
        print_json(tag, jq)
    elif route == "releases" and method == "GET":
        per_page = min(int(params.get("per_page", 30)), 100)
        start = (int(params.get("page", 1)) - 1) * per_page
        ordered = sorted(state["releases"], key=lambda release: -release["id"])
        while True:
            page = ordered[start:start + per_page]
            print_json(page, jq)
            if len(page) < per_page or not paginate:
                break
            start += per_page
    elif release_path and method == "GET":
        for release in state["releases"]:
            if release["tag_name"] == release_path.group(1) and not release["draft"]:
                print_json(release, jq)
                return
        http_error(404, url)
    else:
        fail("unhandled %s %s" % (method, route))


def new_asset(store, state, name, data, digest=True, size=None, asset_state="uploaded"):
    asset_id = next_id(state)
    with open(store.blob_path(asset_id), "wb") as handle:
        handle.write(data)
    asset = {
        "id": asset_id, "node_id": "A_%d" % asset_id, "name": name, "label": None, "uploader": USER,
        "content_type": "application/vnd.android.package-archive", "state": asset_state,
        "size": len(data) if size is None else size, "download_count": 0, "created_at": NOW, "updated_at": NOW,
        "browser_download_url": "https://github.com/o/r/releases/download/X/" + name,
        "url": API + "/releases/assets/%d" % asset_id,
    }
    if digest:
        asset["digest"] = digest if isinstance(digest, str) else "sha256:" + hashlib.sha256(data).hexdigest()
    return asset


def release_of(state, tag):
    for release in state["releases"]:
        if release["tag_name"] == tag:
            return release
    return None


find_release = release_of


def release_command(store, kind, args):
    opts = Options(args, {"--title", "--notes", "--notes-file", "--target", "--output", "--dir", "--pattern",
                          "--discussion-category", "--notes-start-tag"},
                   {"--generate-notes", "--verify-tag", "--notes-from-tag", "--clobber", "--skip-existing",
                    "--fail-on-no-commits", "--yes", "--cleanup-tag", "--confirm", "--prerelease", "--draft",
                    "--latest"})
    if not opts.positionals:
        fail("release %s needs a tag" % kind)
    tag, files = opts.positionals[0], opts.positionals[1:]
    hook = take_hook(store, kind.upper(), tag)
    state = store.load()
    store.log({"kind": "release " + kind, "method": "release " + kind, "tag": tag,
               "files": [os.path.basename(path) for path in files]})
    if injected(store, kind.upper(), tag):
        return
    release = release_of(state, tag)
    if kind == "create":
        if release is not None:
            http_error(422, API + "/releases")
        name = "refs/tags/" + tag
        target = opts.value("--target")
        if name not in state["refs"]:
            if opts.on("--verify-tag"):
                http_error(404, API + "/git/" + name)
            if target is None or not re.fullmatch(r"[0-9a-f]{40}", target):
                fail("the tag %s does not exist and no full commit is named with --target" % tag)
            state["refs"][name] = {"object": {"sha": target, "type": "commit"}}
            target_commitish = target
        else:
            target_commitish = "main"
        notes = opts.value("--notes") or ""
        if opts.on("--generate-notes"):
            notes += "\n\n## What's Changed\n- nothing, in a fixture\n"
        release = {
            "id": next_id(state), "node_id": "R_%d" % state["next_id"], "tag_name": tag,
            "target_commitish": target_commitish, "name": opts.value("--title") or "", "body": notes,
            "draft": True, "prerelease": opts.on("--prerelease"), "created_at": NOW, "published_at": None,
            "author": USER, "assets": [], "url": API + "/releases/%d" % state["next_id"],
            "html_url": "https://github.com/o/r/releases/tag/" + tag,
            "tarball_url": API + "/tarball/" + tag, "zipball_url": API + "/zipball/" + tag,
        }
        state["releases"].insert(0, release)
        store.save(state)
        for path in files:
            store.log({"kind": "release upload", "method": "UPLOAD", "tag": tag, "path": tag,
                       "files": [os.path.basename(path)]})
            if injected(store, "UPLOAD", tag):
                store.save(state)
                http_error(502, "https://uploads.github.com/")
            with open(path, "rb") as handle:
                data = handle.read()
            release["assets"].append(new_asset(store, state, os.path.basename(path), data))
            store.save(state)
        if not opts.on("--draft"):
            release["draft"] = False
            release["published_at"] = NOW
        store.save(state)
        if injected(store, kind.upper(), tag, after=True):
            return
        sys.stdout.write(release["html_url"] + "\n")
    elif kind == "download":
        if release is None:
            http_error(404, API + "/releases/tags/" + tag)
        patterns = opts.values.get("--pattern", [])
        chosen = [asset for asset in release["assets"]
                  if not patterns or any(fnmatch.fnmatch(asset["name"], pattern) for pattern in patterns)]
        output = opts.value("--output")
        if output is not None:
            if len(chosen) != 1:
                fail("%d assets match, one is needed for --output" % len(chosen))
            chosen = chosen[:1]
        if injected(store, "DOWNLOAD", tag):
            return
        for asset in chosen:
            with open(store.blob_path(asset["id"]), "rb") as source:
                data = source.read()
            with open(output or os.path.join(opts.value("--dir") or ".", asset["name"]), "wb") as sink:
                sink.write(data)
    elif kind == "upload":
        if release is None:
            http_error(404, API + "/releases/tags/" + tag)
        for path in files:
            with open(path, "rb") as handle:
                release["assets"].append(new_asset(store, state, os.path.basename(path), handle.read()))
        store.save(state)
    elif kind == "edit":
        if release is None:
            http_error(404, API + "/releases/tags/" + tag)
        for key, field in (("--title", "name"), ("--notes", "body"), ("--draft", "draft"),
                           ("--prerelease", "prerelease"), ("--latest", "make_latest")):
            if key in opts.values:
                release[field] = opts.value(key)
            elif key in opts.flags:
                release[field] = opts.on(key)
        store.save(state)
    elif kind == "delete":
        state["releases"] = [item for item in state["releases"] if item["tag_name"] != tag]
        store.save(state)
    else:
        fail("unhandled release %s" % kind)
    apply_hook(store, hook if hook and "then" in hook else None)


def admin(store, args):
    command, rest = (args[0], args[1:]) if args else (None, [])
    if command in ("hook", "fail") and "--then" in rest:
        # hook | fail METHOD PATH [--times N] [--status S] [--empty] [--after] --then COMMAND ARGS...: everything after
        # --then is an admin command.
        cut = rest.index("--then")
        opts = Options(rest[:cut], {"--times", "--status"}, {"--empty", "--after"})
        opts.values["--then"] = rest[cut + 1:]
    else:
        opts = Options(rest, {"--code", "--target", "--title", "--id", "--set", "--digest", "--size", "--state",
                              "--times", "--status"},
                       {"--draft", "--stable", "--no-digest", "--empty", "--up", "--after"})
    positional = opts.positionals
    state = store.load()
    if command == "init":
        store.save({"commits": {}, "tags": {}, "refs": {}, "releases": [], "next_id": 100})
        store.log({"kind": "init"})
        return
    if command == "commit":
        ident, message, date, parents, tree = positional
        author = {"name": "fixture", "email": "fixture@invalid.example", "date": date}
        state["commits"][ident] = commit_object(ident, message, tree, [] if parents == "-" else parents.split(), author)
    elif command == "patch-commit":
        commit = state["commits"].get(positional[0])
        if commit is None:
            fail("no commit %s to patch" % positional[0])
        commit.update(json.loads(positional[1]))
    elif command == "patch-ref":
        ref = state["refs"].get(full_ref(positional[0]))
        if ref is None:
            fail("no ref %s to patch" % positional[0])
        ref.setdefault("document", {}).update(json.loads(positional[1]))
    elif command == "patch-tag":
        tag = state["tags"].get(positional[0])
        if tag is None:
            fail("no tag object %s to patch" % positional[0])
        tag.update(json.loads(positional[1]))
    elif command == "tag-object":
        ident, name, target = positional
        state["tags"][ident] = {"sha": ident, "tag": name, "message": "fixture tag " + name,
                                "object": {"sha": target, "type": "commit"},
                                "tagger": {"name": "fixture", "email": "fixture@invalid.example", "date": NOW}}
    elif command == "ref":
        name, ident, kind = positional
        state["refs"][full_ref(name)] = {"object": {"sha": ident, "type": kind}}
    elif command == "unref":
        state["refs"].pop(full_ref(positional[0]), None)
    elif command == "release":
        tag = positional[0]
        code = int(opts.value("--code"))
        draft = opts.on("--draft")
        ident = int(opts.value("--id") or next_id(state))
        release = {
            "id": ident, "node_id": "R_%d" % ident, "tag_name": tag,
            "target_commitish": opts.value("--target") or "main", "name": opts.value("--title") or "",
            "body": "versionCode: %d" % code, "draft": draft, "prerelease": not opts.on("--stable"),
            "created_at": NOW, "published_at": None if draft else NOW, "author": USER, "assets": [],
            "url": API + "/releases/%d" % ident, "html_url": "https://github.com/o/r/releases/tag/" + tag,
        }
        if opts.value("--set"):
            release.update(json.loads(opts.value("--set")))
        state["releases"].insert(0, release)
    elif command == "asset":
        tag, name, path = positional[:3]
        release = find_release(state, tag)
        if release is None:
            fail("no release with tag %s" % tag)
        with open(path, "rb") as handle:
            data = handle.read()
        size = opts.value("--size")
        asset = new_asset(store, state, name, data, digest=not opts.on("--no-digest"),
                          size=int(size) if size else None, asset_state=opts.value("--state") or "uploaded")
        # A digest given on the command line is applied as given, an empty one too (a payload of another shape).
        if "--digest" in opts.values:
            asset["digest"] = opts.value("--digest")
        release["assets"].append(asset)
    elif command == "patch-asset":
        release = find_release(state, positional[0])
        if release is None or not release["assets"]:
            fail("no release with an asset under tag %s" % positional[0])
        for asset in release["assets"]:
            asset.update(json.loads(positional[1]))
    elif command == "fillers":
        count, code = int(positional[0]), int(opts.value("--code"))
        if opts.on("--up"):
            if code < 1:
                fail("--up needs a positive --code")
        elif code <= count:
            fail("%d fillers below code %d would not all be positive" % (count, code))
        for step in range(count):
            number = code + 1 + step if opts.on("--up") else code - 1 - step
            ident = next_id(state)
            state["releases"].append({
                "id": ident, "node_id": "R_%d" % ident, "tag_name": "pre-%d" % number,
                "target_commitish": "main", "name": "", "body": "versionCode: %d" % number,
                "draft": False, "prerelease": True, "created_at": NOW, "published_at": NOW, "author": USER,
                "assets": [], "url": API + "/releases/%d" % ident,
                "html_url": "https://github.com/o/r/releases/tag/pre-%d" % number})
    elif command == "drop":
        state["releases"] = [item for item in state["releases"] if item["tag_name"] != positional[0]]
    elif command == "answer":
        control = store.control()
        control.setdefault("answer", []).append({
            "method": positional[0], "path": positional[1], "remaining": int(opts.value("--times") or 1),
            "status": int(opts.value("--status") or 200), "body": positional[2]})
        store.save_control(control)
        return
    elif command == "unanswer":
        control = store.control()
        control["answer"] = []
        store.save_control(control)
        return
    elif command == "set":
        release = find_release(state, positional[0])
        if release is None:
            fail("no release with tag %s" % positional[0])
        release.update(json.loads(positional[1]))
    elif command in ("unset", "unset-asset"):
        release = find_release(state, positional[0])
        if release is None:
            fail("no release with tag %s" % positional[0])
        if not positional[1:]:
            fail("%s needs at least one field" % command)
        targets = release["assets"] if command == "unset-asset" else [release]
        if command == "unset-asset" and not targets:
            fail("no release with an asset under tag %s" % positional[0])
        for target in targets:
            for field in positional[1:]:
                target.pop(field, None)
    elif command in ("fail", "hook"):
        control = store.control()
        entry = {"method": positional[0], "path": positional[1], "remaining": int(opts.value("--times") or 1)}
        if command == "fail":
            entry["status"] = int(opts.value("--status") or 502)
            entry["empty"] = opts.on("--empty")
            entry["after"] = opts.on("--after")
            if opts.values.get("--then"):
                entry["then"] = opts.values["--then"]
            control["fail"].append(entry)
        elif opts.values.get("--then"):
            entry["then"] = opts.values["--then"]
            control["hooks"].append(entry)
        else:
            entry["sha"] = positional[2]
            control["hooks"].append(entry)
        store.save_control(control)
        return
    elif command == "unfail":
        store.save_control({"fail": [], "hooks": store.control()["hooks"]})
        return
    elif command == "unhook":
        store.save_control({"fail": store.control()["fail"], "hooks": []})
        return
    elif command == "ref-value":
        ref = state["refs"].get(full_ref(positional[0]))
        sys.stdout.write((ref["object"]["sha"] if ref else "none") + "\n")
        return
    elif command == "show":
        what = positional[0] if positional else "refs"
        if what == "log":
            if os.path.exists(store.log_file):
                with open(store.log_file) as handle:
                    sys.stdout.write(handle.read())
            return
        if what == "control":
            sys.stdout.write(json.dumps(store.control(), indent=1) + "\n")
            return
        value = state[what]
        if len(positional) > 1:
            value = value[positional[1]]
        sys.stdout.write(json.dumps(value, indent=1) + "\n")
        return
    elif command == "calls":
        prefix = positional[1] if len(positional) > 1 else ""
        if not os.path.exists(store.log_file):
            sys.stdout.write("0\n")
            return
        with open(store.log_file) as handle:
            count = sum(1 for line in handle
                        if positional[0] == "ANY" or json.loads(line).get("method") == positional[0]
                        and str(json.loads(line).get("path", "")).startswith(prefix))
        sys.stdout.write("%d\n" % count)
        return
    elif command == "parent":
        commit = state["commits"].get(positional[0])
        sys.stdout.write(" ".join(parent["sha"] for parent in commit["parents"]) + "\n" if commit else "none\n")
        return
    elif command == "message":
        commit = state["commits"].get(positional[0])
        sys.stdout.write((commit["message"] if commit else "none") + "\n")
        return
    elif command == "deref":
        ref = state["refs"].get(full_ref(positional[0]))
        commit = deref(state, ref["object"]["sha"]) if ref else None
        sys.stdout.write((commit or "none") + "\n")
        return
    else:
        fail("unknown admin command %s" % command)
    store.save(state)


def main():
    root = os.environ.get("FAKE_GH_STATE")
    if not root:
        fail("FAKE_GH_STATE is not set")
    store = Store(root)
    if len(sys.argv) > 1 and sys.argv[1] == "admin":
        admin(store, sys.argv[2:])
    elif len(sys.argv) > 1 and sys.argv[1] == "api":
        api(store, sys.argv[2:])
    elif len(sys.argv) > 2 and sys.argv[1] == "release" and sys.argv[2] in ("create", "download", "upload", "edit", "delete"):
        release_command(store, sys.argv[2], sys.argv[3:])
    else:
        fail("unhandled %s" % " ".join(sys.argv[1:]))


if __name__ == "__main__":
    main()
