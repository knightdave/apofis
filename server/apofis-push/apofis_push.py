#!/usr/bin/env python3
"""Apofis push hook for Hermes: a wake that carries only its kind, sent through ntfy. See README.md.

`hook` (run by Hermes from its hooks: block) takes one of two slots, starts a detached `send` child and
returns at once. The child reads the app's registration records read-only, closes the database and POSTs
{"kind"} to each allowed endpoint; the kernel ends it at CHILD_HARD seconds whatever it is doing. `check`
lists the records and makes no network request. Python 3.9+ standard library, Linux.
"""
from __future__ import annotations

import signal
import sys

CHILD_HARD = 25  # seconds; the kernel ends a `send` child here (default SIGALRM action, no Python code)


def arm_hard_deadline() -> None:
    signal.signal(signal.SIGALRM, signal.SIG_DFL)
    signal.alarm(CHILD_HARD)
    signal.pthread_sigmask(signal.SIG_UNBLOCK, {signal.SIGALRM})  # an inherited blocked mask must not defeat it


if __name__ == "__main__" and sys.argv[1:2] == ["send"]:
    arm_hard_deadline()  # first, before any other import or work

import concurrent.futures  # noqa: E402
import contextlib  # noqa: E402
import fcntl  # noqa: E402
import json  # noqa: E402
import os  # noqa: E402
import re  # noqa: E402
import sqlite3  # noqa: E402
import subprocess  # noqa: E402
import time  # noqa: E402
import urllib.error  # noqa: E402
import urllib.parse  # noqa: E402
import urllib.request  # noqa: E402

RECORD_RE = re.compile(r"apofis-push-([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})-([1-9][0-9]{0,5})")
RESERVED = ("apofis-push-", "apofis-probe-")
HTTPS_ORIGIN_RE = re.compile(r"https://[a-z0-9-]+(?:\.[a-z0-9-]+)*")
HTTP_ORIGIN_RE = re.compile(r"http://127\.0\.0\.1:[1-9][0-9]{0,4}")  # plain http: loopback only
PATH_RE = re.compile(r"/up[A-Za-z0-9_-]{12}")
URL_CHARS_RE = re.compile(r"[!#-\[\]-~]*")  # printable ASCII without space, quote or backslash

TTL = 90 * 86400
MAX_REGS = 32
MAX_URL = 512
MAX_PROMPT = 1024
MAX_SESSION_ID = 256
STDIN_MAX = 1 << 20
TIMEOUT = 5  # seconds, per request
LOG_MAX = 256 * 1024
HOOKS = {"finished": "on_session_end", "needs_input": "on_human_input_request", "posted": "on_session_open"}
CHILD_ENV = ("PATH", "SSL_CERT_FILE", "LANG")
SLOTS = ("apofis-push.slot0.lock", "apofis-push.slot1.lock")  # in $HERMES_HOME/agent-hooks

# shortcut: only the newest 200 records are looked at; the app adds a few per phone in the 90 days they count.
RECORDS_SQL = ("SELECT s.id, substr(CAST(COALESCE(sp.prompt, s.system_prompt) AS BLOB), 1, %d) FROM sessions s "
               "LEFT JOIN system_prompts sp ON sp.hash = s.system_prompt_hash "
               "WHERE s.id >= 'apofis-push-' AND s.id < 'apofis-push.' AND s.source = 'api_server' AND s.hidden = 1 "
               "AND s.started_at >= ? ORDER BY s.started_at DESC LIMIT 200" % (MAX_PROMPT + 1))


def parse_args(argv: list[str]) -> dict:
    cmd, rest = argv[0], argv[1:]
    if cmd not in ("hook", "send", "check") or len(rest) % 2:
        raise ValueError("usage")
    o: dict = {"cmd": cmd, "forward": rest, "--allow-origin": [], "--allow-http-origin": [],
               "--state-db": None, "--delay": "2", "--session": None, "--kind": None}
    for name, value in zip(rest[::2], rest[1::2]):
        if name in ("--allow-origin", "--allow-http-origin"):
            if not (HTTPS_ORIGIN_RE if name == "--allow-origin" else HTTP_ORIGIN_RE).fullmatch(value):
                raise ValueError("origin")
            o[name].append(value)
        elif name in o and name.startswith("--"):
            o[name] = value
        else:
            raise ValueError("usage")
    # Only needs_input may name no chat: every other wake is about one, which is checked before sending.
    if cmd == "send" and (o["--kind"] not in HOOKS or o["--session"] is None
                          or (o["--kind"] != "needs_input" and not o["--session"])):
        raise ValueError("usage")
    return o


# --- Parent: Hermes' hook -------------------------------------------------------------------------

def hook_target(event: dict) -> tuple[str, str] | None:
    """(session id or "" for an anonymous approval, kind) to push, or None. A present but invalid
    session id drops the event; only an absent or empty one can become an anonymous approval."""
    if not isinstance(event, dict):
        return None
    extra = event.get("extra")
    extra = extra if isinstance(extra, dict) else {}
    platform = extra.get("platform")
    platform = platform if isinstance(platform, str) else ""
    if platform and platform != "api_server":
        return None
    sid = event.get("session_id", "")  # missing is anonymous; a present null is invalid
    if not isinstance(sid, str) or len(sid) > MAX_SESSION_ID or "\x00" in sid:
        return None
    name = event.get("hook_event_name")
    if name == "on_session_end":
        if sid and (extra.get("completed") is True or extra.get("failed") is True):
            return sid, "finished"
    elif name == "on_human_input_request":
        kind = extra.get("kind")
        if kind == "approval" and (sid or platform == "api_server"):
            return sid, "needs_input"
        if kind == "clarify" and sid:
            return sid, "needs_input"
    elif name == "on_session_open":  # a scheduled job's result, posted as a new chat; no turn ends for it
        if sid and platform == "api_server" and extra.get("reason") == "cron_delivery":
            return sid, "posted"
    return None


def reserve_slot(home: str) -> int | None:
    """A locked descriptor, which the child inherits and holds until it ends: at most two at a time."""
    for name in SLOTS:
        fd = os.open(os.path.join(home, "agent-hooks", name), os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return fd
        except OSError:
            os.close(fd)
    return None


def run_hook(o: dict, home: str, stdin, env, spawn) -> int:
    try:
        data = stdin.read(STDIN_MAX + 1)
        target = hook_target(json.loads(data)) if len(data) <= STDIN_MAX else None
        fd = reserve_slot(home) if target else None
        if fd is not None:
            child_env = {k: env[k] for k in CHILD_ENV if k in env}
            child_env["HERMES_HOME"] = home
            try:
                spawn([sys.executable, "-I", os.path.abspath(__file__), "send", "--session", target[0],
                       "--kind", target[1], *o["forward"]],
                      stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                      start_new_session=True, close_fds=True, pass_fds=(fd,), env=child_env)
            finally:
                os.close(fd)
    except BaseException:  # never break or slow a Hermes run
        pass
    return 0


# --- Database -------------------------------------------------------------------------------------

def connect_ro(db: str) -> sqlite3.Connection:
    """The only way the script opens the database: read-only URI (never creates, never writable), and
    query_only on top."""
    conn = sqlite3.connect("file:%s?mode=ro" % urllib.parse.quote(db), uri=True, timeout=0.5,
                           isolation_level=None)
    conn.execute("PRAGMA query_only=1")
    return conn


def is_app_session(conn, session_id: str) -> bool:
    """A visible chat of the API server, whichever client started it."""
    return not session_id.startswith(RESERVED) and conn.execute(
        "SELECT 1 FROM sessions WHERE id = ? AND source = 'api_server' AND hidden = 0",
        (session_id,)).fetchone() is not None


def parse_prompt(raw) -> str | None:
    """The endpoint of a record's prompt `{"v":1,"endpoint":"<url>"}`, or None."""
    if not isinstance(raw, bytes) or len(raw) > MAX_PROMPT:
        return None
    try:
        obj = json.loads(raw.decode("utf-8"))
    except (ValueError, RecursionError):  # one hostile record must not stop the others
        return None
    if isinstance(obj, dict) and obj.get("v") == 1 and isinstance(obj.get("endpoint"), str):
        return obj["endpoint"]
    return None


def registrations(conn, now: float) -> list[tuple[str, str | None]]:
    """(record id, endpoint or None) for the highest-numbered record of each install, newest installs first."""
    best: dict = {}
    for rid, raw in conn.execute(RECORDS_SQL, (now - TTL,)):
        m = RECORD_RE.fullmatch(rid)
        if m and int(m[2]) > best.get(m[1], (0,))[0]:
            best[m[1]] = (int(m[2]), rid, parse_prompt(raw))
    return [(rid, endpoint) for _seq, rid, endpoint in best.values()]


# --- Endpoint rule and sending --------------------------------------------------------------------

def validate_endpoint(url: str, origins: list[str], http_origins: list[str]) -> tuple[str, str] | str:
    """(origin label, rebuilt URL) or a reason code. One rule shared with the app (vectors.json)."""
    if not isinstance(url, str) or len(url) > MAX_URL:
        return "length"
    if not URL_CHARS_RE.fullmatch(url):
        return "parse"
    scheme, sep, rest = url.partition("://")
    if not sep or scheme not in ("https", "http") or (scheme == "http" and not http_origins):
        return "scheme"
    authority = re.match(r"[^/?#]*", rest).group(0)
    if "@" in authority:
        return "userinfo"
    origin = "%s://%s" % (scheme, authority)
    if origin not in (origins if scheme == "https" else http_origins):
        return "origin"
    tail = rest[len(authority):]
    if "#" in tail:
        return "fragment"
    path, q, query = tail.partition("?")
    if not PATH_RE.fullmatch(path):
        return "path"
    if q and query != "up=1":
        return "query"
    return origin, origin + path + ("?up=1" if q else "")


def judge(o: dict, endpoint: str | None) -> tuple[str, str] | str:
    if endpoint is None:
        return "prompt"
    return validate_endpoint(endpoint, o["--allow-origin"], o["--allow-http-origin"])


def push_body(kind: str) -> bytes:
    """Names no chat: another client chose its id, which may say something about its user, and the app reads nothing here."""
    return json.dumps({"kind": kind}, separators=(",", ":")).encode()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None  # urllib then raises HTTPError with the 3xx code: never followed


def build_opener():
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())  # no environment proxy


def post(url: str, body: bytes, opener) -> str:
    """The HTTP status, or the class name of the error: exception text can hold the address."""
    req = urllib.request.Request(url, data=body, method="POST",
                                 headers={"Content-Type": "application/json", "X-UnifiedPush": "1"})
    try:
        with opener.open(req, timeout=TIMEOUT) as resp:
            return str(resp.status)
    except urllib.error.HTTPError as e:
        e.close()
        return str(e.code)
    except Exception as e:
        return type(getattr(e, "reason", e)).__name__


# --- Child and check ------------------------------------------------------------------------------

def write_log(home: str, line: str) -> None:
    """One line, one append. Past LOG_MAX the file becomes .1 first. Never raises."""
    path = os.path.join(home, "agent-hooks", "apofis-push.log")
    try:
        if os.path.exists(path) and os.path.getsize(path) > LOG_MAX:
            os.replace(path, path + ".1")
        fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        try:
            os.write(fd, (line + "\n").encode())
        finally:
            os.close(fd)
    except OSError:
        pass


def database(o: dict, home: str):
    return contextlib.closing(connect_ro(os.path.abspath(o["--state-db"] or os.path.join(home, "state.db"))))


def deliver(o: dict, home: str, opener) -> str:
    session, kind = o["--session"], o["--kind"]
    with database(o, home) as conn:  # closed before any network
        if session and not is_app_session(conn, session):
            return "skipped session"
        regs = registrations(conn, time.time())
    if kind == "finished":
        time.sleep(float(o["--delay"]))  # lets the reply reach the database before the app looks
    opener = opener or build_opener()

    def send(reg):
        verdict = judge(o, reg[1])
        if isinstance(verdict, str):
            return "refused:%s=skipped" % verdict
        return "%s=%s" % (verdict[0], post(verdict[1], push_body(kind), opener))

    with concurrent.futures.ThreadPoolExecutor(MAX_REGS) as pool:
        sent = list(pool.map(send, regs[:MAX_REGS]))
    return " ".join(["matched regs=%d%s" % (len(sent), "+" if len(regs) > MAX_REGS else "")] + sent)


def run_send(o: dict, home: str, opener) -> int:
    try:
        line = deliver(o, home, opener)
    except sqlite3.Error:
        line = "skipped db"
    except Exception:
        line = "skipped error"
    write_log(home, "%s %s %s" % (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), HOOKS[o["--kind"]], line))
    return 0


def run_check(o: dict, home: str, out) -> int:
    """One line per phone, without its address's path. Exit 3 when the database cannot be read."""
    try:
        with database(o, home) as conn:
            regs = registrations(conn, time.time())
    except sqlite3.Error:
        out.write("skipped db\n")
        return 3
    for rid, endpoint in regs[:MAX_REGS]:
        install, seq = RECORD_RE.fullmatch(rid).groups()
        verdict = judge(o, endpoint)
        state = "refused %s" % verdict if isinstance(verdict, str) else "valid %s" % verdict[0]
        out.write("apofis-push-%s...-%s %s\n" % (install[:8], seq, state))
    out.write("regs=%d%s\n" % (min(len(regs), MAX_REGS), "+" if len(regs) > MAX_REGS else ""))
    return 0


def main(argv, stdin, env, spawn=subprocess.Popen, opener=None, stdout=None) -> int:
    """Never touches the process alarm: the hard deadline belongs to the CLI process only."""
    try:
        o = parse_args(list(argv))
    except (IndexError, ValueError):
        return 2
    home = env.get("HERMES_HOME") or os.path.join(env.get("HOME") or os.path.expanduser("~"), ".hermes")
    if o["cmd"] == "hook":
        return run_hook(o, home, stdin, env, spawn)
    if o["cmd"] == "send":
        return run_send(o, home, opener)
    return run_check(o, home, stdout or sys.stdout)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], sys.stdin.buffer, os.environ))
