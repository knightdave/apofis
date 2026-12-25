"""Pure logic of the apofis-media plugin: the request body, the fence and the bounded read, a recording and
its words, a text and its sound, and the fixed error bodies. Standard library only. It never logs and never puts input or exception
text into an answer.
"""
import json
import os
import re
import stat
import tempfile

PROTOCOL = 1
MAX_BYTES = 10485760
MAX_AUDIO = 2097152  # the app stops at three minutes, about 0.5 MB
MAX_TEXT = 2000  # characters; the app has a reply read in pieces of at most 1500
MAX_SOUND = 10485760  # of such a piece
TYPES = ("png", "jpeg", "gif", "webp")

BODY_LIMIT = 8192
TEXT_LIMIT = 16384
PATH_MAX = 1024
SUFFIXES = (".png", ".jpg", ".jpeg", ".gif", ".webp")
ROOTS = (("cache", "generated", "images"), ("cache", "images"))
# How Hermes tells of a recording without words: an online provider, a command without output, a command that says so.
SILENCE = re.compile(r"empty transcript|produced no stdout|no speech (was )?(recogni[sz]ed|detected|found)", re.IGNORECASE)
SOUNDS = (("audio/ogg", 0, b"OggS"), ("audio/flac", 0, b"fLaC"), ("audio/mpeg", 0, b"ID3"), ("audio/wav", 8, b"WAVE"), ("audio/mp4", 4, b"ftyp"))
SIGNATURES = ((b"\x89PNG\r\n\x1a\n", "image/png"), (b"\xff\xd8\xff", "image/jpeg"),
              (b"GIF87a", "image/gif"), (b"GIF89a", "image/gif"))

_ERRORS = {
    "bad_request": (400, "The request is not valid."),
    "file_unavailable": (404, "The file is not available."),
    "too_large": (413, "The file is too large."),
    "not_a_picture": (415, "The file is not a supported picture."),
    "not_a_recording": (415, "The body is not an Ogg recording."),
    "speech_off": (501, "Speech to text is off on this server."),
    "speech_failed": (502, "The recording could not be turned into text."),
    "voice_failed": (502, "The text could not be read aloud."),
    "internal": (500, "The plugin hit an internal error."),
    "hermes_incompatible": (503, "This Hermes version does not fit the plugin."),
}


class Refused(Exception):
    """A refused request. Carries only an error code, never input."""


def error(code):
    """(status, body) of a code of the protocol."""
    status, message = _ERRORS[code]
    return status, json.dumps({"error": {"code": code, "message": message}}, separators=(",", ":")).encode("utf-8")


async def read_body(read, limit):
    """The body of a request, at most limit + 1 bytes of it."""
    raw = bytearray()
    while len(raw) <= limit:
        chunk = await read(limit + 1 - len(raw))
        if not chunk:
            break
        raw += chunk
    return bytes(raw)


async def _only_field(read, limit, name):
    """The string of a request {name: "<string>"}. Reads at most limit + 1 bytes."""
    raw = await read_body(read, limit)
    try:
        obj = json.loads(raw.decode("utf-8")) if len(raw) <= limit else None
    except (ValueError, RecursionError):
        obj = None
    value = obj.get(name) if isinstance(obj, dict) and len(obj) == 1 else None
    if not isinstance(value, str):
        raise Refused("bad_request")
    return value


async def parse_text(read):
    """The text of a request {"text": "<what to read aloud>"}."""
    text = await _only_field(read, TEXT_LIMIT, "text")
    if len(text) > MAX_TEXT:
        raise Refused("bad_request")
    return text


async def parse_body(read):
    """The path of a file request {"path": "<absolute path>"}."""
    path = await _only_field(read, BODY_LIMIT, "path")
    if len(path) > PATH_MAX or not path.startswith("/"):
        raise Refused("bad_request")
    if not path.lower().endswith(SUFFIXES):
        raise Refused("not_a_picture")
    return path


def serve(path, home, validate, cap):
    """(content type, bytes) of the picture validate(path) names, if after every link is resolved it lies
    beneath one of the two real picture folders of home. Refused otherwise."""
    try:
        name = validate(path)  # Hermes's media delivery policy, first
    except (AttributeError, TypeError):
        raise Refused("hermes_incompatible") from None
    if name is None:
        raise Refused("file_unavailable")
    if not isinstance(name, str):
        raise Refused("hermes_incompatible")
    real = os.path.realpath(name)
    # Only the home is resolved: a picture folder that is itself a link serves nothing.
    folders = tuple(os.path.join(os.path.realpath(home), *root, "") for root in ROOTS)
    if not real.startswith(folders) or not real.lower().endswith(SUFFIXES):
        raise Refused("file_unavailable")
    try:
        fd = os.open(real, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)  # a FIFO must not block
    except OSError:
        raise Refused("file_unavailable") from None
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise Refused("file_unavailable")
        with open(fd, "rb", closefd=False) as f:
            data = f.read(cap + 1)
    finally:
        os.close(fd)
    if len(data) > cap:
        raise Refused("too_large")
    for signature, content_type in SIGNATURES:
        if data.startswith(signature):
            return content_type, data
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp", data
    raise Refused("not_a_picture")


def speech_on(media):
    """Whether Hermes can turn speech into text, by its own settings; media is its plugin service (ctx.media)."""
    settings = media.settings()
    return bool(settings.transcription_enabled) and settings.transcription_provider != "none"


def transcribe(data, media):
    """The words of an Ogg recording through Hermes's own speech to text, empty when it heard none. The recording
    is on the disk only meanwhile, readable by this account alone."""
    if len(data) > MAX_AUDIO:
        raise Refused("too_large")
    if not data.startswith(b"OggS"):
        raise Refused("not_a_recording")
    with tempfile.NamedTemporaryFile(prefix="apofis-speech-", suffix=".ogg") as f:
        f.write(data)
        f.flush()
        try:
            return media.transcribe(f.name).text
        except ValueError as e:
            if SILENCE.search(str(e)):
                return ""
            raise Refused("speech_failed" if speech_on(media) else "speech_off") from None


def _has_words(text):
    """Whether Hermes finds words in text. It leaves out addresses, file names and the like, and an online voice
    refuses the commas between them, so a list of files would end the reading."""
    try:
        from speech.synthesis.text_normalize import prepare_spoken_text
        text = prepare_spoken_text(text, max_chars=None)
    except Exception:
        pass  # another Hermes: as it is
    return any(c.isalnum() for c in text)


def speak(text, media):
    """(content type, bytes) of text read by Hermes's own voice; no bytes when there is nothing in it to say. Hermes
    keeps the file for a day in its audio cache, like that of any voice message."""
    if not _has_words(text):
        return "application/octet-stream", b""
    try:
        paths = media.synthesize(text).paths
    except ValueError:
        raise Refused("voice_failed") from None
    if len(paths) != 1:  # only a long text becomes several
        raise Refused("voice_failed")
    try:
        with open(paths[0], "rb") as f:
            data = f.read(MAX_SOUND + 1)
    except OSError:
        raise Refused("voice_failed") from None
    if len(data) > MAX_SOUND:
        raise Refused("voice_failed")
    for content_type, at, signature in SOUNDS:
        if data[at:].startswith(signature):
            return content_type, data
    if data[:1] == b"\xff" and data[1:2] >= b"\xe0":  # MP3 without a tag
        return "audio/mpeg", data
    raise Refused("voice_failed")
