"""Opt-in check: the README's hook command, run by Hermes' own shell-hook runner for each of its events,
with a throwaway home, a private database and a fake ntfy on 127.0.0.1.

  python3 -I server/apofis-push/hermes_wire_check.py [HERMES_SOURCE]

HERMES_SOURCE (default ~/.hermes/hermes-agent) is only imported from, with its own venv/bin/python; the
child's HOME and HERMES_HOME are the throwaway folder, which is removed afterwards.
"""
import fcntl
import http.server
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
APP = "apofis-1b4e28ba-2fa1-11d2-883f-0016d3cca427"
RECORD = "apofis-push-0f8fad5b-d9cb-469f-a165-70867728950e-1"
CHILD = """
import json, sys
sys.path.insert(0, sys.argv[1])
from agent.shell_hooks import ShellHookSpec, run_once
r = run_once(ShellHookSpec(event=sys.argv[2], command=sys.argv[3], timeout=5), json.loads(sys.argv[4]))
print("WIRE:" + json.dumps({k: r[k] for k in ("returncode", "timed_out", "error", "stdout", "stderr")}))
"""
EVENTS = [
    ("on_session_end", {"session_id": APP, "completed": True, "failed": False, "platform": "api_server"}, "finished"),
    ("on_human_input_request", {"kind": "approval", "session_id": APP, "platform": "api_server"}, "needs_input"),
    ("on_session_open", {"session_id": APP, "platform": "api_server", "reason": "cron_delivery"}, "posted"),
]
posts = []


class Fake(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        posts.append((self.path, self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *a):
        pass


def wait(cond, what):
    end = time.monotonic() + 30
    while not cond():
        if time.monotonic() > end:
            raise SystemExit("FAIL: timed out waiting for " + what)
        time.sleep(0.05)


def slots_free(state):
    for name in ("apofis-push.slot0.lock", "apofis-push.slot1.lock"):
        with open(os.path.join(state, name), "a") as f:
            try:
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                return False
    return True


def main():
    agent = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser("~/.hermes/hermes-agent"))
    python = os.path.join(agent, "venv", "bin", "python")
    with open(os.path.join(HERE, "README.md"), encoding="utf-8") as f:
        commands = re.findall(r'- command: "([^"]+)"', f.read())
    assert len(commands) == 3 and len(set(commands)) == 1, commands
    top = tempfile.mkdtemp(prefix="apofis-wire-")
    home = os.path.join(top, ".hermes")
    state = os.path.join(home, "agent-hooks")
    os.makedirs(state)
    shutil.copy(os.path.join(HERE, "apofis_push.py"), state)
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Fake)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    origin = "http://127.0.0.1:%d" % httpd.server_address[1]
    try:
        db = sqlite3.connect(os.path.join(home, "state.db"), isolation_level=None)
        db.executescript("""
            PRAGMA journal_mode=WAL;
            CREATE TABLE system_prompts (hash TEXT PRIMARY KEY, prompt TEXT NOT NULL);
            CREATE TABLE sessions (id TEXT PRIMARY KEY, source TEXT NOT NULL, system_prompt TEXT,
                system_prompt_hash TEXT, started_at REAL NOT NULL, hidden INTEGER NOT NULL DEFAULT 0);
        """)
        db.execute("INSERT INTO sessions VALUES (?, 'api_server', NULL, NULL, ?, 0)", (APP, time.time()))
        db.execute("INSERT INTO sessions VALUES (?, 'api_server', ?, NULL, ?, 1)",
                   (RECORD, json.dumps({"v": 1, "endpoint": origin + "/upWIRECHECK012?up=1"}), time.time()))
        command = commands[0].replace("/path/to/hermes-home", home).replace(
            "--allow-origin https://ntfy.sh", "--allow-http-origin %s --delay 0" % origin)
        assert origin in command and home in command, command
        env = {"HOME": top, "HERMES_HOME": home, "PATH": os.environ.get("PATH", os.defpath)}
        for event, kwargs, kind in EVENTS:
            n = len(posts)
            p = subprocess.run([python, "-I", "-B", "-c", CHILD, agent, event, command, json.dumps(kwargs)],
                               env=env, cwd=top, capture_output=True, text=True, timeout=120)
            lines = [line for line in p.stdout.splitlines() if line.startswith("WIRE:")]
            assert p.returncode == 0 and lines, p.stderr[-2000:]
            result = json.loads(lines[-1][5:])
            assert result == {"returncode": 0, "timed_out": False, "error": None, "stdout": "", "stderr": ""}, result
            wait(lambda: len(posts) > n, "the POST for " + event)
            wait(lambda: slots_free(state), "the child to end")
            assert posts[n:] == [("/upWIRECHECK012?up=1", json.dumps({"kind": kind}, separators=(",", ":")).encode())], posts
            print("ok", event, kind)
        with open(os.path.join(state, "apofis-push.log")) as f:
            print(f.read().replace(origin, "<fake>"), end="")
        db.close()
    finally:
        httpd.shutdown()
        shutil.rmtree(top, True)
    print("PASS")


if __name__ == "__main__":
    main()
