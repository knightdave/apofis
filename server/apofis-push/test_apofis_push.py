"""Tests for apofis_push.py. Run: python3 -I -m unittest discover -s server/apofis-push -p 'test_*.py' -v

Offline: fake openers, or HTTP servers on 127.0.0.1; a private database in a throwaway home.
"""
import fcntl
import http.server
import io
import json
import os
import shutil
import signal
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # -I leaves the script's folder out
import apofis_push as ap  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "apofis_push.py")
with open(os.path.join(HERE, "vectors.json"), encoding="utf-8") as f:
    VEC = json.load(f)
ENDPOINT = "https://ntfy.sh/upAbCdEf123456?up=1"
TOPIC = "upAbCdEf123456"
INSTALL = "0f8fad5b-d9cb-469f-a165-70867728950e"
APP = "apofis-1b4e28ba-2fa1-11d2-883f-0016d3cca427"
ORIGIN = ["--allow-origin", "https://ntfy.sh"]
# The Hermes columns the script reads.
SCHEMA = """
CREATE TABLE system_prompts (hash TEXT PRIMARY KEY, prompt TEXT NOT NULL);
CREATE TABLE sessions (id TEXT PRIMARY KEY, source TEXT NOT NULL, title TEXT, system_prompt TEXT,
    system_prompt_hash TEXT, started_at REAL NOT NULL, hidden INTEGER NOT NULL DEFAULT 0);
"""


class Resp:
    status = 200

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class Opener:
    def __init__(self, error=None):
        self.calls, self.error = [], error

    def open(self, req, timeout=None):
        self.calls.append((req, timeout))
        if self.error:
            raise self.error
        return Resp()

    def urls(self):
        return sorted(req.full_url for req, _ in self.calls)


class Server:
    """A loopback fake ntfy. With `hold`, every request waits for `release`."""

    def __init__(self, tc, hold=False, location=None):
        self.requests, self.release = [], threading.Event()
        if not hold:
            self.release.set()
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                outer.requests.append((self.path, dict(self.headers),
                                       self.rfile.read(int(self.headers["Content-Length"]))))
                outer.release.wait(10)
                self.send_response(302 if location else 200)
                if location:
                    self.send_header("Location", location)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *a):
                pass

        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        httpd.handle_error = lambda *a: None  # a child that gave up closes its connection
        self.origin = "http://127.0.0.1:%d" % httpd.server_address[1]
        self.endpoint = "%s/%s?up=1" % (self.origin, TOPIC)
        threading.Thread(target=httpd.serve_forever, args=(0.01,), daemon=True).start()
        tc.addCleanup(httpd.server_close)
        tc.addCleanup(httpd.shutdown)
        tc.addCleanup(self.release.set)


class Base(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp(prefix="apofis-push-test-")
        self.addCleanup(shutil.rmtree, self.home, True)
        os.mkdir(os.path.join(self.home, "agent-hooks"))
        self.db = os.path.join(self.home, "state.db")
        self.w = sqlite3.connect(self.db, isolation_level=None)
        self.addCleanup(self.w.close)
        self.w.execute("PRAGMA journal_mode=WAL")
        self.w.executescript(SCHEMA)

    def session(self, sid, source="api_server", hidden=0, title=None, system_prompt=None, prompt_hash=None,
                age=0):
        self.w.execute("INSERT INTO sessions VALUES (?,?,?,?,?,?,?)",
                       (sid, source, title, system_prompt, prompt_hash, time.time() - age, hidden))

    def record(self, install=INSTALL, seq=1, endpoint=ENDPOINT, raw=None, source="api_server", hidden=1, age=0):
        """As the app writes it: PushRegistrar's id, title, hidden flag and system prompt."""
        rid = "apofis-push-%s-%s" % (install, seq)
        self.session(rid, source, hidden, rid + " op-0123456789abcdef",
                     json.dumps({"v": 1, "endpoint": endpoint}) if raw is None else raw, age=age)
        return rid

    def send(self, session=APP, kind="finished", args=ORIGIN, opener=None):
        opener = opener or Opener()
        argv = ["send", "--session", session, "--kind", kind, "--delay", "0", *args]
        self.assertEqual(ap.main(argv, None, {"HERMES_HOME": self.home}, opener=opener), 0)
        return opener

    def check(self, args=ORIGIN):
        out = io.StringIO()
        code = ap.main(["check", *args], None, {"HERMES_HOME": self.home}, stdout=out)
        return code, out.getvalue()

    def log(self):
        with open(os.path.join(self.home, "agent-hooks", "apofis-push.log")) as f:
            return f.read()

    def busy_slots(self):
        busy = 0
        for name in ap.SLOTS:
            path = os.path.join(self.home, "agent-hooks", name)
            if os.path.exists(path):
                fd = os.open(path, os.O_RDWR)
                try:
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except OSError:
                    busy += 1
                os.close(fd)
        return busy

    def wait(self, cond):
        end = time.monotonic() + 10
        while not cond():
            self.assertLess(time.monotonic(), end, "timed out")
            time.sleep(0.01)


class RuleTest(unittest.TestCase):
    def test_vectors(self):
        origins, long, loop = [VEC["origin"]], VEC["tooLong"], VEC["loopback"]
        for url in VEC["valid"]:
            with self.subTest(url):
                self.assertEqual(ap.validate_endpoint(url, origins, []), (VEC["origin"], url))
        too_long = long["prefix"] + long["pad"] * (long["length"] - len(long["prefix"]))
        for case in VEC["negatives"] + [{"url": too_long, "reason": long["reason"]}]:
            with self.subTest(case):
                self.assertEqual(ap.validate_endpoint(case["url"], origins, []), case["reason"])

        def at(text):
            return text and text.replace("{port}", "8080").replace("{port1}", "8081")
        http = at(loop["httpOrigin"])
        self.assertEqual(ap.validate_endpoint(at(loop["valid"]), origins, [http]), (http, at(loop["valid"])))
        for case in loop["negatives"]:
            with self.subTest(case):
                allowed = [at(case["httpOrigin"])] if case["httpOrigin"] else []
                self.assertEqual(ap.validate_endpoint(at(case["url"]), origins, allowed), case["reason"])

    def test_plain_http_is_loopback_only(self):
        for name, value in (("--allow-http-origin", "http://example.com"),
                            ("--allow-http-origin", "http://127.0.0.1.example.com:80"),
                            ("--allow-origin", "http://ntfy.sh"), ("--allow-origin", "https://ntfy.sh/x")):
            with self.subTest(value):
                self.assertEqual(ap.main(["hook", name, value], None, {}), 2)

    def test_events(self):
        api = {"platform": "api_server"}
        rows = [
            ("on_session_end", APP, dict(api, completed=True), "finished"),
            ("on_session_end", APP, {"failed": True}, "finished"),
            ("on_session_end", APP, dict(api, completed=False, failed=False), None),
            ("on_session_end", APP, {"completed": True, "platform": "cli"}, None),
            ("on_session_end", "", dict(api, completed=True), None),
            ("on_human_input_request", APP, dict(api, kind="approval"), "needs_input"),
            ("on_human_input_request", "", dict(api, kind="approval"), "needs_input"),
            ("on_human_input_request", "", {"kind": "approval"}, None),
            ("on_human_input_request", APP, {"kind": "clarify"}, "needs_input"),
            ("on_human_input_request", "", dict(api, kind="clarify"), None),
            ("on_human_input_request", APP, dict(api, kind="sudo"), None),
            ("on_human_input_request", None, dict(api, kind="approval"), None),
            ("on_session_open", APP, dict(api, reason="cron_delivery"), "posted"),
            ("on_session_open", APP, dict(api, reason="create"), None),
            ("on_session_open", APP, {"reason": "cron_delivery"}, None),
            ("on_session_start", APP, dict(api, completed=True), None),
        ]
        for event, sid, extra, kind in rows:
            with self.subTest(event=event, sid=sid, extra=extra):
                got = ap.hook_target({"hook_event_name": event, "session_id": sid, "extra": extra})
                self.assertEqual(got, kind and (sid, kind))


class SendTest(Base):
    def setUp(self):
        super().setUp()
        self.session(APP)

    def test_the_apps_record_is_woken(self):
        self.record()
        opener = self.send()
        ((req, timeout),) = opener.calls
        self.assertEqual((req.full_url, req.get_method(), req.data, timeout),
                         (ENDPOINT, "POST", b'{"kind":"finished"}', 5))
        self.assertEqual(req.get_header("X-unifiedpush"), "1")
        self.assertIn("on_session_end matched regs=1 https://ntfy.sh=200", self.log())

    def test_prompt_kept_in_system_prompts(self):
        rid = "apofis-push-%s-1" % INSTALL
        self.w.execute("INSERT INTO system_prompts VALUES ('h', ?)", (json.dumps({"v": 1, "endpoint": ENDPOINT}),))
        self.session(rid, hidden=1, prompt_hash="h")
        self.assertEqual(self.send().urls(), [ENDPOINT])

    def test_highest_number_of_each_install(self):
        other = "1f8fad5b-d9cb-469f-a165-70867728950e"
        base = "https://ntfy.sh/up%012d"
        self.record(seq=9, endpoint=base % 9)  # newer in time, lower number
        self.record(seq=10, endpoint=base % 10, age=60)
        self.record(install=other, endpoint=base % 1, age=60)
        self.assertEqual(self.send().urls(), [base % 1, base % 10])

    def test_only_hidden_api_records_of_the_last_90_days(self):
        self.record(seq=1, hidden=0)
        self.record(seq=2, source="cli")
        self.record(seq=3, age=91 * 86400)
        self.session("apofis-push-x", hidden=1, system_prompt=json.dumps({"v": 1, "endpoint": ENDPOINT}))
        self.assertEqual(self.send().calls, [])

    def test_at_most_32_phones(self):
        for n in range(34):
            self.record(install="%08x-d9cb-469f-a165-70867728950e" % n)
        self.assertEqual(len(self.send().calls), 32)
        self.assertIn("regs=32+", self.log())

    def test_a_bad_record_sends_nothing_and_stops_no_other(self):
        raws = ["not json", "[" * 1024, json.dumps({"v": 2, "endpoint": ENDPOINT}), "x" * 2000]
        for n, raw in enumerate(raws):
            self.record(install="%08x-d9cb-469f-a165-70867728950e" % n, raw=raw)
        self.record(install="aaaaaaaa-d9cb-469f-a165-70867728950e", endpoint="https://evil.example/" + TOPIC)
        self.record()
        self.assertEqual(self.send().urls(), [ENDPOINT])
        log = self.log()
        self.assertEqual((log.count("refused:prompt=skipped"), log.count("refused:origin=skipped")), (4, 1))

    def test_only_a_visible_chat_of_the_api_wakes(self):
        self.record()
        self.session("hidden", hidden=1)
        self.session("from-cli", source="cli")
        self.session("apofis-probe-1")
        for sid in ("hidden", "from-cli", "apofis-probe-1", "apofis-push-%s-1" % INSTALL, "unknown"):
            with self.subTest(sid):
                self.assertEqual(self.send(sid).calls, [])
        self.assertIn("skipped session", self.log())
        self.session("20261201_101010_ab12")  # another client's id
        self.assertEqual(len(self.send("20261201_101010_ab12", "posted").calls), 1)
        self.assertEqual(self.send("", "needs_input").calls[0][0].data, b'{"kind":"needs_input"}')

    def test_the_database_is_read_only(self):
        self.record()
        conn = ap.connect_ro(self.db)
        self.addCleanup(conn.close)
        with self.assertRaises(sqlite3.OperationalError):
            conn.execute("DELETE FROM sessions")
        before = list(self.w.iterdump())
        self.send()
        self.check()
        self.assertEqual(list(self.w.iterdump()), before)
        missing = os.path.join(self.home, "none.db")
        self.assertEqual(self.send(args=ORIGIN + ["--state-db", missing]).calls, [])
        self.assertFalse(os.path.exists(missing))
        self.assertIn("skipped db", self.log())

    def test_the_log_holds_no_id_or_address_and_rotates(self):
        self.record()
        for error in (urllib.error.URLError(ConnectionRefusedError(ENDPOINT)), RuntimeError(ENDPOINT + APP)):
            self.send(opener=Opener(error))
        self.send()
        self.send("unknown-chat")
        log = self.log()
        self.assertIn("https://ntfy.sh=ConnectionRefusedError", log)
        for secret in (TOPIC, INSTALL, APP, "unknown-chat", "apofis-push-"):
            self.assertNotIn(secret, log)
        with open(os.path.join(self.home, "agent-hooks", "apofis-push.log"), "a") as f:
            f.write("x" * ap.LOG_MAX + "\n")
        self.send()
        self.assertEqual(self.log().count("\n"), 1)
        self.assertTrue(os.path.getsize(os.path.join(self.home, "agent-hooks", "apofis-push.log.1")) > ap.LOG_MAX)

    def test_check_lists_each_phone_without_its_topic(self):
        self.record()
        with mock.patch.object(ap, "build_opener", side_effect=AssertionError("check used the network")):
            code, out = self.check()
        self.assertEqual((code, out), (0, "apofis-push-0f8fad5b...-1 valid https://ntfy.sh\nregs=1\n"))
        self.assertEqual(self.check(ORIGIN + ["--state-db", "/nowhere"]), (3, "skipped db\n"))

    def test_redirects_are_not_followed(self):
        other = Server(self)
        first = Server(self, location=other.endpoint)
        self.record(endpoint=first.endpoint)
        self.send(args=["--allow-http-origin", first.origin, "--allow-http-origin", other.origin],
                  opener=ap.build_opener())
        self.assertEqual((len(first.requests), other.requests), (1, []))
        self.assertIn("=302", self.log())

    def test_the_environment_proxy_is_ignored(self):
        target, proxy = Server(self), Server(self)
        self.record(endpoint=target.endpoint)
        with mock.patch.dict(os.environ, {"http_proxy": proxy.origin, "no_proxy": ""}):
            self.send(args=["--allow-http-origin", target.origin], opener=ap.build_opener())
        self.assertEqual((len(target.requests), proxy.requests), (1, []))


class HookTest(Base):
    EVENT = json.dumps({"hook_event_name": "on_session_end", "session_id": APP,
                        "extra": {"completed": True, "platform": "api_server"}}).encode()

    def hook(self, stdin=EVENT, spawn=None):
        calls = []
        env = {"HERMES_HOME": self.home, "PATH": "/bin", "API_SERVER_KEY": "k" * 40}
        code = ap.main(["hook", *ORIGIN], io.BytesIO(stdin), env,
                       spawn=spawn or (lambda argv, **kw: calls.append((argv, kw))))
        self.assertEqual(code, 0)
        return calls

    def test_one_detached_child_with_a_bare_environment(self):
        ((argv, kw),) = self.hook()
        self.assertEqual(argv, [sys.executable, "-I", SCRIPT, "send", "--session", APP, "--kind", "finished", *ORIGIN])
        self.assertEqual((kw["stdin"], kw["stdout"], kw["stderr"]), (subprocess.DEVNULL,) * 3)
        self.assertTrue(kw["start_new_session"] and kw["close_fds"] and len(kw["pass_fds"]) == 1)
        self.assertEqual(kw["env"], {"HERMES_HOME": self.home, "PATH": "/bin"})

    def test_never_breaks_hermes(self):
        def fail(*a, **k):
            raise OSError("no")
        self.assertEqual(self.hook(b"not json"), [])
        self.assertEqual(self.hook(b"[]"), [])
        self.assertEqual(self.hook(self.EVENT + b" " * ap.STDIN_MAX), [])
        self.hook(spawn=fail)
        self.assertEqual(self.busy_slots(), 0)
        shutil.rmtree(os.path.join(self.home, "agent-hooks"))
        self.assertEqual(self.hook(), [])

    def test_returns_at_once_and_runs_two_children_at_most(self):
        server = Server(self, hold=True)
        self.session(APP)
        self.record(endpoint=server.endpoint)
        command = [sys.executable, "-I", SCRIPT, "hook", "--allow-http-origin", server.origin, "--delay", "0"]

        def hermes():  # waits for EOF on both pipes, as Hermes does
            return subprocess.run(command, input=self.EVENT, capture_output=True, timeout=4,
                                  env={"HERMES_HOME": self.home})
        for n in (1, 2):
            done = hermes()
            self.assertEqual((done.returncode, done.stdout, done.stderr), (0, b"", b""))
            self.wait(lambda: len(server.requests) == n)
        self.assertEqual(self.busy_slots(), 2)
        hermes()
        server.release.set()
        self.wait(lambda: self.busy_slots() == 0)
        self.assertEqual(len(server.requests), 2)

    def test_the_kernel_ends_a_send_child(self):
        """The CLI arms the alarm before anything else, even under an inherited blocked signal."""
        code = ("import runpy, signal, sys\n"
                "signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGALRM})\n"
                "sys.argv = [sys.argv[1], 'send']\n"
                "try:\n    runpy.run_path(sys.argv[0], run_name='__main__')\n"
                "except SystemExit:\n    pass\n"
                "print(signal.alarm(0), int(signal.getsignal(signal.SIGALRM)),"
                " signal.SIGALRM in signal.pthread_sigmask(signal.SIG_BLOCK, []))\n")
        out = subprocess.run([sys.executable, "-I", "-c", code, SCRIPT], capture_output=True, text=True, timeout=10)
        left, handler, blocked = out.stdout.split()
        self.assertTrue(0 < int(left) <= 25)
        self.assertEqual((int(handler), blocked), (int(signal.SIG_DFL), "False"))


if __name__ == "__main__":
    unittest.main()
