"""Tests for the apofis-media plugin. Run: python3 -I -m unittest discover -s server/apofis-media -p 'test_*.py' -v

The package is loaded the way Hermes loads a directory plugin; aiohttp and the Hermes modules are fakes.
Real files and links in a throwaway folder, no network.
"""
import asyncio
import contextvars
import importlib.util
import json
import logging
import os
import shutil
import stat
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
NAME = "hermes_plugins.apofis_media"
PING = "/apofis-media/v1/ping"
FILE = "/apofis-media/v1/file"
SPEECH = "/apofis-media/v1/transcribe"
VOICE = "/apofis-media/v1/speak"
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 8
KEY = "k" * 40


class Response:
    def __init__(self, *, body=None, status=200, content_type=None, headers=None):
        self.body, self.status, self.content_type, self.headers = body, status, content_type, headers


class Application:
    def __init__(self, frozen=False):
        self.routes, self.frozen = {}, frozen
        self.router = types.SimpleNamespace(add_route=lambda method, path, handler: self.routes.update(
            {path: (method, handler)}))


def validate_media_delivery_path(path, session_key=""):
    return os.path.realpath(path)


def fake_modules(validate, home):
    web = types.ModuleType("aiohttp.web")
    web.Application, web.Response, web.StreamResponse = Application, Response, Response
    names = ("aiohttp", "gateway", "gateway.platforms", "gateway.platforms.base", "hermes_constants")
    mods = {name: types.ModuleType(name) for name in names}
    mods["aiohttp"].web, mods["aiohttp.web"] = web, web
    if validate:
        mods["gateway.platforms.base"].validate_media_delivery_path = validate
    mods["hermes_constants"].get_hermes_home = home
    return mods


def load():
    """As hermes_cli/plugins_loader.py does: a synthetic package from __init__.py, the folder as __path__."""
    spec = importlib.util.spec_from_file_location(NAME, os.path.join(HERE, "__init__.py"),
                                                  submodule_search_locations=[HERE])
    mod = importlib.util.module_from_spec(spec)
    parent = sys.modules.setdefault("hermes_plugins", types.ModuleType("hermes_plugins"))
    parent.__path__ = []
    for name in [n for n in sys.modules if n.startswith(NAME)]:
        del sys.modules[name]
    sys.modules[NAME] = mod
    spec.loader.exec_module(mod)
    return mod


class Media:
    """Hermes's ctx.media: what it was asked, and what it answers."""

    def __init__(self, answer="Hello there.", enabled=True, provider="own"):
        self.answer, self.heard = answer, []
        self.now = types.SimpleNamespace(transcription_enabled=enabled, transcription_provider=provider)

    def settings(self):
        return self.now

    def transcribe(self, path):
        with open(path, "rb") as f:
            self.heard.append((path, stat.S_IMODE(os.stat(path).st_mode), f.read()))
        if isinstance(self.answer, Exception):
            raise self.answer
        return types.SimpleNamespace(text=self.answer)


class Request:
    def __init__(self, path=None, body=None, key=KEY):
        self.body = json.dumps({"path": path}).encode() if body is None else body
        self.headers = {"Authorization": "Bearer " + key} if key else {}
        self.content = self
        self.reads = 0

    async def read(self, n):
        self.reads += 1
        chunk, self.body = self.body[:min(n, 100)], self.body[min(n, 100):]  # short reads, as a socket gives
        return chunk


class Base(unittest.TestCase):
    def setUp(self):
        self.top = tempfile.mkdtemp(prefix="apofis-media-test-")
        self.addCleanup(shutil.rmtree, self.top, True)
        self.home = os.path.join(self.top, "home")
        for folder in ("cache/images", "cache/generated/images"):
            os.makedirs(os.path.join(self.home, folder))
        saved = dict(sys.modules)
        self.addCleanup(lambda: [sys.modules.pop(k, None) for k in set(sys.modules) - set(saved)])
        self.wire()

    def wire(self, validate=validate_media_delivery_path, app=None, adapter=None, media=None):
        sys.modules.update(fake_modules(validate, lambda: self.home))
        self.mod = load()
        self.core = self.mod.media_core
        self.app = app or Application()

        def check(request):
            if request.headers.get("Authorization") != "Bearer " + KEY:
                return Response(status=401, body=b"gateway_auth_failed")
        self.ctx = types.SimpleNamespace(media=media) if media else types.SimpleNamespace()
        self.mod.factory(self.ctx, self.app, adapter or types.SimpleNamespace(_check_auth=check))

    def put(self, name, data=PNG, top=None):
        path = os.path.join(top or self.home, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data)
        return path

    def ask(self, route, request):
        return asyncio.run(self.app.routes[route][1](request))

    def get(self, path, **kw):
        return self.ask(FILE, Request(path, **kw))

    def assertRefused(self, r, status, code):
        self.assertEqual((r.status, r.content_type), (status, "application/json"))
        self.assertEqual(json.loads(r.body)["error"]["code"], code)
        self.assertNotIn(self.top.encode(), r.body)


class FenceTest(Base):
    def test_pictures_of_both_folders(self):
        for name, data, kind in (("cache/images/a.png", PNG, "image/png"),
                                 ("cache/generated/images/sub/b.JPG", b"\xff\xd8\xff0", "image/jpeg"),
                                 ("cache/images/c.gif", b"GIF89a0", "image/gif"),
                                 ("cache/images/d.gif", b"GIF87a0", "image/gif"),
                                 ("cache/images/e.webp", b"RIFF0000WEBPVP8 ", "image/webp")):
            with self.subTest(name):
                r = self.get(self.put(name, data))
                self.assertEqual((r.status, r.body, r.content_type), (200, data, kind))
                self.assertEqual(r.headers, {"Cache-Control": "no-store"})

    def test_nothing_outside_the_two_folders(self):
        self.wire(lambda path: path)  # a Hermes that resolves nothing: the fence stands on its own
        inside = os.path.join(self.home, "cache", "images")
        outside = [self.put("x.png"), self.put("cache/x.png"), self.put("cache/imagesX/x.png"),
                   self.put("x.png", top=self.top), self.put("cache/images/x.png", top=self.top + "/other")]
        os.symlink(outside[3], os.path.join(inside, "link.png"))
        os.symlink(self.top, os.path.join(inside, "linkdir"))
        os.mkfifo(os.path.join(inside, "fifo.png"))
        os.mkdir(os.path.join(inside, "dir.png"))
        os.symlink(self.put("cache/images/notes.txt"), os.path.join(inside, "alias.png"))  # resolved name counts
        for path in outside + [os.path.join(inside, n) for n in (
                "../../x.png", "link.png", "linkdir/x.png", "fifo.png", "dir.png", "alias.png", "missing.png")]:
            with self.subTest(path):
                self.assertRefused(self.get(path), 404, "file_unavailable")

    def test_a_linked_picture_folder_serves_nothing(self):
        for link in ("cache/images", "cache"):
            with self.subTest(link):
                real = os.path.join(self.top, "elsewhere-" + link.replace("/", "-"))
                path = os.path.join(self.home, link)
                os.rename(path, real)
                os.symlink(real, path)
                self.assertRefused(self.get(self.put("cache/images/a.png")), 404, "file_unavailable")
                os.unlink(path)
                os.rename(real, path)

    def test_hermes_policy_comes_first(self):
        path = self.put("cache/images/a.png")

        def old_api(path, session_key=""):
            raise TypeError("changed")
        for validate, status, code in ((lambda path: None, 404, "file_unavailable"), (old_api, 503, "hermes_incompatible"),
                                       (lambda path: 5, 503, "hermes_incompatible")):
            with self.subTest(code):
                self.wire(validate)
                self.assertRefused(self.get(path), status, code)

    def test_size_and_signature(self):
        cap = self.core.MAX_BYTES
        self.assertEqual(cap, 10 * 1024 * 1024)
        self.assertEqual(len(self.get(self.put("cache/images/a.png", PNG.ljust(cap, b"0"))).body), cap)
        self.assertRefused(self.get(self.put("cache/images/a.png", PNG.ljust(cap + 1, b"0"))), 413, "too_large")
        self.assertRefused(self.get(self.put("cache/images/b.png", b"<svg/>")), 415, "not_a_picture")

    def test_no_more_than_the_limits_is_read(self):
        asked = []

        class Counted:
            def __init__(self, *args, **kw):
                self.file = open(*args, **kw)

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                self.file.close()

            def read(self, n=-1):
                asked.append(n)
                return self.file.read(n)
        self.core.open = Counted
        self.get(self.put("cache/images/a.png"))
        self.assertEqual(asked, [self.core.MAX_BYTES + 1])
        request = Request(body=b" " * 100000)
        self.ask(FILE, request)
        self.assertEqual(len(request.body), 100000 - self.core.BODY_LIMIT - 1)

    def test_a_hermes_home_behind_a_link(self):
        path, real = self.put("cache/images/a.png"), self.home
        self.home = os.path.join(self.top, "link")
        os.symlink(real, self.home)
        self.wire()
        self.assertEqual(self.get(path).status, 200)

    def test_request_body(self):
        good = self.put("cache/images/a.png")
        pad = b" " * self.core.BODY_LIMIT
        for body, status, code in (
                (b"not json", 400, "bad_request"), (b"[" * 5000, 400, "bad_request"), (b"[]", 400, "bad_request"),
                (b'{"path":5}', 400, "bad_request"), (b'{"path":"a.png"}', 400, "bad_request"),
                (json.dumps({"path": good, "x": 1}).encode(), 400, "bad_request"),
                (json.dumps({"path": "/" + "a" * 1024 + ".png"}).encode(), 400, "bad_request"),
                (json.dumps({"path": good}).encode() + pad, 400, "bad_request"),
                (b'{"path":"/srv/report.pdf"}', 415, "not_a_picture")):
            with self.subTest(body=body[:40]):
                self.assertRefused(self.ask(FILE, Request(body=body)), status, code)


class RoutesTest(Base):
    def test_no_key_or_a_wrong_one_reads_nothing(self):
        self.wire(media=Media())
        for key in (None, "w" * 40):
            for route in (PING, FILE, SPEECH, VOICE):
                with self.subTest(key=key, route=route):
                    request = Request(self.put("cache/images/a.png"), key=key)
                    r = self.ask(route, request)
                    self.assertEqual((r.status, r.body, request.reads), (401, b"gateway_auth_failed", 0))
        self.wire(adapter=types.SimpleNamespace(_check_auth=lambda request: False))  # not an answer of Hermes
        self.assertRefused(self.get(self.put("cache/images/a.png")), 503, "hermes_incompatible")

    def test_ping_and_registration(self):
        got = []
        ctx = types.SimpleNamespace(register_platform_handler=lambda *a: got.append(a), media=Media())
        self.mod.register(ctx)
        [(platform, factory)] = got
        self.app = Application()
        factory(self.app, types.SimpleNamespace(_check_auth=lambda request: None))  # as Hermes calls it
        self.assertEqual(platform, "api_server")
        self.assertEqual({path: method for path, (method, _) in self.app.routes.items()},
                         {PING: "GET", FILE: "POST", SPEECH: "POST", VOICE: "POST"})
        self.assertEqual(self.ask(PING, Request()).body, b'{"name":"apofis-media","protocol":1,"ready":true,'
                         b'"max_bytes":10485760,"types":["png","jpeg","gif","webp"],"speech":true,"voice":true}')

    def test_not_ready(self):
        with self.assertLogs(NAME, logging.WARNING) as logs:
            self.wire(validate=None)
            self.assertEqual(list(self.app.routes), [PING])
            self.assertEqual(self.ask(PING, Request()).body,
                             b'{"name":"apofis-media","protocol":1,"ready":false,"reason":"hermes_incompatible"}')
            self.wire(app=Application(frozen=True))
            self.assertEqual(self.app.routes, {})
            self.wire(adapter=object())
            self.assertEqual(self.app.routes, {})
            self.mod.register(types.SimpleNamespace())
        self.assertEqual([r.getMessage() for r in logs.records], ["apofis-media: not ready (%s)" % reason for reason in
                         ("hermes_incompatible", "restart_needed", "hermes_incompatible", "no_platform_handler")])

    def test_a_failure_tells_nothing_of_the_request(self):
        def fail(path):
            raise RuntimeError(path)
        self.wire(fail)
        with self.assertNoLogs(level=logging.DEBUG):
            with self.assertNoLogs("asyncio"):
                self.assertRefused(self.get(self.put("cache/images/a.png")), 500, "internal")

    def test_two_reads_at_a_time_in_the_requests_context(self):
        profile = contextvars.ContextVar("profile", default="none")
        lock, gate, seen = threading.Lock(), threading.Event(), []

        def validate(path):
            with lock:
                seen.append(profile.get())
            gate.wait(10)
        self.wire(validate)

        async def main():
            profile.set("second")
            tasks = [asyncio.ensure_future(self.app.routes[FILE][1](Request("/x/a.png"))) for _ in range(3)]
            for _ in range(2000):
                if len(seen) >= 2:
                    break
                await asyncio.sleep(0.001)
            await asyncio.sleep(0.05)
            started = len(seen)
            gate.set()
            await asyncio.gather(*tasks)
            return started
        self.assertEqual(asyncio.run(main()), 2)
        self.assertEqual(seen, ["second"] * 3)


class SpeechTest(Base):
    OGG = b"OggS" + b"\x01" * 300

    def say(self, media, body=OGG):
        self.wire(media=media)
        return self.ask(SPEECH, Request(body=body))

    def test_a_recording_gives_its_words_and_leaves_no_file(self):
        media = Media("Usuń stare pliki.")
        r = self.say(media)
        self.assertEqual((r.status, r.content_type, r.headers), (200, "application/json", {"Cache-Control": "no-store"}))
        self.assertEqual(json.loads(r.body), {"text": "Usuń stare pliki."})
        [(path, mode, data)] = media.heard
        self.assertEqual((mode, data, path.endswith(".ogg"), os.path.exists(path)), (0o600, self.OGG, True, False))

    def test_silence_is_no_failure(self):
        for said in ("", ValueError("OpenAI returned empty transcript"),
                     ValueError("Command STT provider wrote no output file at /tmp/x and produced no stdout"),
                     ValueError("STT command provider 'own' exited with code 2: stderr: usage: own.py [-h] in out\n"
                                "own.py: error: No speech recognized")):
            self.assertEqual(json.loads(self.say(Media(said)).body), {"text": ""})

    def test_what_is_refused(self):
        broken = ValueError("STT failed at /srv/secret")
        for media, body, status, code in ((Media(), b"RIFF0000WAVE", 415, "not_a_recording"), (Media(), b"", 415, "not_a_recording"),
                                          (Media(), b"OggS".ljust(self.core.MAX_AUDIO + 1, b"0"), 413, "too_large"),
                                          (Media(broken), self.OGG, 502, "speech_failed"),
                                          (Media(broken, enabled=False), self.OGG, 501, "speech_off"),
                                          (Media(PermissionError("other profile")), self.OGG, 500, "internal")):
            with self.subTest(code):
                r = self.say(media, body)
                self.assertRefused(r, status, code)
                self.assertNotIn(b"secret", r.body)
                self.assertEqual(len(media.heard), 0 if status in (413, 415) else 1)

    def test_the_ping_says_whether_speech_is_on(self):
        class Broken(Media):
            def settings(self):
                raise RuntimeError("no config")
        for media, on in ((Media(), True), (Media(enabled=False), False), (Media(provider="none"), False), (Broken(), False), (None, False)):
            self.wire(media=media)
            self.assertIs(json.loads(self.ask(PING, Request()).body)["speech"], on)
            self.assertIs(json.loads(self.ask(PING, Request()).body)["voice"], media is not None)
        self.assertEqual([r for r in self.app.routes if r in (SPEECH, VOICE)], [])  # a Hermes without the service

        class Changed:
            @property
            def media(self):
                raise ImportError("moved")
        self.app = Application()
        self.mod.factory(Changed(), self.app, types.SimpleNamespace(_check_auth=lambda request: None))
        body = json.loads(self.ask(PING, Request()).body)
        self.assertEqual((body["ready"], body["speech"]), (True, False))  # pictures go on

    def test_one_recording_at_a_time(self):
        running, most = [0], [0]

        class Slow(Media):
            def transcribe(self, path):
                running[0] += 1
                most[0] = max(most[0], running[0])
                time.sleep(0.05)
                running[0] -= 1
                return super().transcribe(path)
        media = Slow()
        self.wire(media=media)

        async def main():
            return await asyncio.gather(*(self.app.routes[SPEECH][1](Request(body=self.OGG)) for _ in range(3)))
        self.assertEqual([r.status for r in asyncio.run(main())], [200] * 3)
        self.assertEqual((most[0], len(media.heard)), (1, 3))


class VoiceTest(Base):
    MP3 = b"\xff\xf3" + b"\x01" * 300

    def read(self, text="Cześć.", sound=MP3, files=1, body=None, cleaned=None):
        """The answer to a text for which Hermes makes so many files of sound, or raises it; cleaned: what it leaves of it."""
        if cleaned is not None:
            for name in ("speech", "speech.synthesis", "speech.synthesis.text_normalize"):
                sys.modules[name] = types.ModuleType(name)
            sys.modules["speech.synthesis.text_normalize"].prepare_spoken_text = lambda said, max_chars: cleaned

        def synthesize(said):
            self.said = said
            if isinstance(sound, Exception):
                raise sound
            return types.SimpleNamespace(paths=tuple(self.put("%d.mp3" % i, sound, self.top) for i in range(files)))
        self.said = None
        self.wire(media=types.SimpleNamespace(settings=Media().settings, synthesize=synthesize))
        return self.ask(VOICE, Request(body=json.dumps({"text": text}).encode() if body is None else body))

    def test_a_text_gives_its_sound(self):
        for sound, kind in ((self.MP3, "audio/mpeg"), (b"ID3\x04", "audio/mpeg"), (b"OggS\x00", "audio/ogg"),
                            (b"RIFF\x00\x00\x00\x00WAVE", "audio/wav"), (b"fLaC", "audio/flac"), (b"\x00\x00\x00\x18ftypM4A ", "audio/mp4")):
            r = self.read(sound=sound)
            self.assertEqual((r.status, r.content_type, r.body, r.headers), (200, kind, sound, {"Cache-Control": "no-store"}))
            self.assertEqual(self.said, "Cześć.")

    def test_a_text_without_words_is_no_failure_and_not_read(self):
        for text, cleaned in (("...", None), ("main.py, utils.py.", ",,"), ("https://example.com", "")):
            r = self.read(text, cleaned=cleaned)
            self.assertEqual((r.status, r.body, self.said), (200, b"", None))
        self.assertEqual(self.read("See main.py.", cleaned="See .").body, self.MP3)

    def test_what_is_refused(self):
        for asked, status, code in (({"text": "a" * (self.core.MAX_TEXT + 1)}, 400, "bad_request"), ({"body": b'{"text": 1}'}, 400, "bad_request"),
                                    ({"body": b'{"text": "a", "voice": "b"}'}, 400, "bad_request"),
                                    ({"body": b" " * self.core.TEXT_LIMIT + b'{"text": "a"}'}, 400, "bad_request"),
                                    ({"sound": ValueError("edge refused /srv/secret")}, 502, "voice_failed"), ({"sound": b"<html>"}, 502, "voice_failed"),
                                    ({"files": 2}, 502, "voice_failed"), ({"files": 0}, 502, "voice_failed"),
                                    ({"sound": self.MP3.ljust(self.core.MAX_SOUND + 1, b"0")}, 502, "voice_failed"),
                                    ({"sound": RuntimeError("no such host")}, 500, "internal")):
            with self.subTest(code=code, asked=str(asked)[:60]):
                r = self.read(**asked)
                self.assertRefused(r, status, code)
                self.assertNotIn(b"secret", r.body)
                self.assertEqual(self.said is None, status == 400)


if __name__ == "__main__":
    unittest.main()
