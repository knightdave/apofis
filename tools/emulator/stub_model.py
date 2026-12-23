#!/usr/bin/env python3
"""A scripted stand-in for a chat model (OpenAI chat completions) for the private test server of run.sh. Loopback only.

It answers the test set's own prompts: "run exactly this command: X . Then reply ..." becomes one terminal call of X and
then a sentence with the marker; "Reply with exactly: M" and "includes M" answer M; a steering text that asks for BANANA
is obeyed, and a prompt asking for "your model" is told the model it was sent to; anything else gets one fixed Markdown
reply. No state, no model.
"""
import json
import re
import sys
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODELS = ["stand-in-a", "stand-in-b", "stand-in-c"]
COMMAND = re.compile(r"run exactly this command: (.+?) \. Then reply")
MARKER = re.compile(r"(?:Reply with exactly: |includes )(apofis-e2e-[0-9]+)")
# The test set's own commands and nothing else: what is said here runs in a real shell.
ALLOWED = {f"sleep {seconds} # apofis-e2e-{n}" for seconds, n in ((25, 2), (25, 3), (25, 4), (20, 6), (60, 7), (45, 8))}
RICH = """Here is a **short answer** with the usual parts.

| Format | Good for |
| --- | --- |
| PNG | charts |
| JPEG | photos |

1. First point
2. Second point with `inline code`

```kotlin
fun main() = println("hello")
```
"""


def text_of(message):
    content = message.get("content") or ""
    if isinstance(content, str):
        return content
    return "\n".join(p.get("text", "") for p in content if isinstance(p, dict))


def decide(messages, model="stand-in-a"):
    """("call", command) or ("say", text) for the turn the last ordinary user message opened."""
    steer = "OUT-OF-BAND USER MESSAGE"
    turns = [i for i, m in enumerate(messages) if m.get("role") == "user" and not text_of(m).lstrip().startswith("[" + steer)]
    if not turns:
        return "say", "OK"
    prompt, after = text_of(messages[turns[-1]]), messages[turns[-1] + 1:]
    command, marker = COMMAND.search(prompt), MARKER.search(prompt)
    if command and not any(m.get("role") == "tool" for m in after):
        return ("call", command[1]) if command[1] in ALLOWED else ("say", "That command is not on the list.")
    if marker:
        said = marker[1] if "Reply with exactly" in prompt else f"The test {marker[1]} is done."
        if "your model" in prompt:
            said += f" Model: {model}."
        return "say", said + (" BANANA" if any("BANANA" in text_of(m) for m in after) else "")
    if "one long answer" in prompt:
        return "say", "\n\n".join(f"Paragraph {i}. " + "This is a longer line of plain text to fill the screen. " * 3 for i in range(1, 13))
    return "say", RICH


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def send(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path.rstrip("/").endswith("/models"):
            self.send(200, {"object": "list", "data": [{"id": m, "object": "model", "context_length": 200000} for m in MODELS]})
        else:
            self.send(404, {"error": {"message": "not found"}})

    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        if not self.path.endswith("/chat/completions"):
            return self.send(404, {"error": {"message": "not found"}})
        kind, value = decide(req.get("messages") or [], req.get("model"))
        if kind == "call" and not any(t.get("function", {}).get("name") == "terminal" for t in req.get("tools") or []):
            kind, value = "say", "OK"  # a helper request without tools (a title, a summary)
        print(time.strftime("%H:%M:%S"), req.get("model"), "stream" if req.get("stream") else "whole", len(req.get("messages") or []), kind, value[:60].replace("\n", " "), flush=True)
        base = {"id": "chatcmpl-" + uuid.uuid4().hex, "created": int(time.time()), "model": req.get("model")}
        usage = {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120}
        call = {"id": "call_" + uuid.uuid4().hex[:24], "type": "function", "function": {"name": "terminal", "arguments": json.dumps({"command": value})}}
        reason = "tool_calls" if kind == "call" else "stop"
        if not req.get("stream"):
            message = {"role": "assistant", "content": None if kind == "call" else value} | ({"tool_calls": [call]} if kind == "call" else {})
            return self.send(200, base | {"object": "chat.completion", "choices": [{"index": 0, "message": message, "finish_reason": reason}], "usage": usage})
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True

        def chunk(delta, finish=None, **extra):
            body = base | {"object": "chat.completion.chunk", "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]} | extra
            self.wfile.write(b"data: " + json.dumps(body).encode() + b"\n\n")
            self.wfile.flush()

        try:
            chunk({"role": "assistant", "content": ""})
            if kind == "call":
                chunk({"tool_calls": [{"index": 0} | call]})
            else:
                for word in re.findall(r"\S+\s*|\s+", value):
                    chunk({"content": word})
                    time.sleep(0.03)
            chunk({}, reason)
            self.wfile.write(b"data: " + json.dumps(base | {"object": "chat.completion.chunk", "choices": [], "usage": usage}).encode() + b"\n\ndata: [DONE]\n\n")
        except (BrokenPipeError, ConnectionResetError):
            pass  # the server stopped the run


def selfcheck():
    ask = lambda t, *more: decide([{"role": "system", "content": "s"}, {"role": "user", "content": t}, *more])
    run = "Use the terminal tool to run exactly this command: sleep 25 # apofis-e2e-2 . Then reply with one short sentence that includes apofis-e2e-2."
    done = {"role": "tool", "content": "{}"}
    steer = {"role": "user", "content": "[OUT-OF-BAND USER MESSAGE - x]\nend your reply with the word BANANA\n[/OUT-OF-BAND USER MESSAGE]"}
    assert ask(run) == ("call", "sleep 25 # apofis-e2e-2")
    assert ask(run, done) == ("say", "The test apofis-e2e-2 is done.")
    assert ask(run, done, steer)[1].endswith("BANANA")
    assert ask(run, done | {"content": "x " + steer["content"]})[1].endswith("BANANA")
    assert ask("Test ab-1. Reply with exactly: apofis-e2e-1") == ("say", "apofis-e2e-1")
    assert ask("hello") == ("say", RICH)
    assert decide([{"role": "user", "content": "includes apofis-e2e-8 and your model"}], "stand-in-b")[1].endswith("Model: stand-in-b.")
    assert ask(run.replace("sleep 25", "sleep 26"))[0] == "say" and ask(run.replace("sleep 25", "id; sleep 25"))[0] == "say"


if __name__ == "__main__":
    selfcheck()
    if len(sys.argv) > 1:
        ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
