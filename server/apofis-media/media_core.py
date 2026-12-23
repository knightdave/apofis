"""Pure logic of the apofis-media plugin: the request body, the fence and the bounded read, and the fixed
error bodies. Standard library only. It never logs and never puts input or exception text into an answer.
"""
import json
import os
import stat

PROTOCOL = 1
MAX_BYTES = 10485760
TYPES = ("png", "jpeg", "gif", "webp")

BODY_LIMIT = 8192
PATH_MAX = 1024
SUFFIXES = (".png", ".jpg", ".jpeg", ".gif", ".webp")
ROOTS = (("cache", "generated", "images"), ("cache", "images"))
SIGNATURES = ((b"\x89PNG\r\n\x1a\n", "image/png"), (b"\xff\xd8\xff", "image/jpeg"),
              (b"GIF87a", "image/gif"), (b"GIF89a", "image/gif"))

_ERRORS = {
    "bad_request": (400, "The request is not valid."),
    "file_unavailable": (404, "The file is not available."),
    "too_large": (413, "The file is too large."),
    "not_a_picture": (415, "The file is not a supported picture."),
    "internal": (500, "The plugin hit an internal error."),
    "hermes_incompatible": (503, "This Hermes version does not fit the plugin."),
}


class Refused(Exception):
    """A refused request. Carries only an error code, never input."""


def error(code):
    """(status, body) of a code of the protocol."""
    status, message = _ERRORS[code]
    return status, json.dumps({"error": {"code": code, "message": message}}, separators=(",", ":")).encode("utf-8")


async def parse_body(read):
    """The path of a file request {"path": "<absolute path>"}. Reads at most BODY_LIMIT + 1 bytes."""
    raw = b""
    while len(raw) <= BODY_LIMIT:
        chunk = await read(BODY_LIMIT + 1 - len(raw))
        if not chunk:
            break
        raw += chunk
    try:
        obj = json.loads(raw.decode("utf-8")) if len(raw) <= BODY_LIMIT else None
    except (ValueError, RecursionError):
        obj = None
    path = obj.get("path") if isinstance(obj, dict) and len(obj) == 1 else None
    if not isinstance(path, str) or len(path) > PATH_MAX or not path.startswith("/"):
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
