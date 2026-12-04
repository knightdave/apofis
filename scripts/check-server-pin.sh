#!/bin/sh
# Pin a release install command only to a commit with the matching plugin and protocol.
# This guards packaging mistakes, not a forged build.
set -u

LC_ALL=C
GIT_NO_REPLACE_OBJECTS=1
# No Git call may fetch a missing object from a remote: lazy fetching is switched off on a Git
# that supports the setting, and the empty allow list forbids every transport on any Git.
GIT_NO_LAZY_FETCH=1
GIT_ALLOW_PROTOCOL=
export LC_ALL GIT_NO_REPLACE_OBJECTS GIT_NO_LAZY_FETCH GIT_ALLOW_PROTOCOL

canonical=knightdave/apofis
strings_path=app/src/main/res/values/strings.xml
manifest_path=server/apofis-media/plugin.yaml
init_path=server/apofis-media/__init__.py
core_path=server/apofis-media/media_core.py
kotlin_path=app/src/main/kotlin/xyz/rycerz/apofis/media/AddonStatus.kt
warning=
sha=${GITHUB_SHA-}

valid_sha() {
    [ "${#sha}" -eq 40 ] || return 1
    case $sha in
        *[!0-9a-f]*) return 1 ;;
    esac
    return 0
}

inspect() {
    python3 -I - "$@" 2>/dev/null <<'PY'
import ast
import io
import re
import subprocess
import symtable
import sys
import tokenize
import xml.etree.ElementTree as ET


def read_blob(sha, path):
    listed = subprocess.run(
        ["git", "ls-tree", "-z", "--full-tree", "--full-name", sha, "--", path],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if listed.returncode != 0:
        raise ValueError("ls-tree failed")
    entries = listed.stdout.split(b"\0")
    if len(entries) != 2 or entries[1] != b"":
        raise ValueError("not one tree entry")
    metadata, separator, name = entries[0].partition(b"\t")
    fields = metadata.split(b" ")
    if (not separator or len(fields) != 3 or
            fields[0] not in (b"100644", b"100755") or fields[1] != b"blob" or
            name != path.encode("ascii")):
        raise ValueError("not a regular file")
    produced = subprocess.run(
        ["git", "show", sha + ":" + path],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if produced.returncode != 0:
        raise ValueError("show failed")
    return produced.stdout


def text_transport(data, core=False):
    if b"\0" in data:
        raise ValueError("NUL")
    if core:
        encoding, unused_lines = tokenize.detect_encoding(io.BytesIO(data).readline)
        if encoding not in ("utf-8", "utf-8-sig"):
            raise ValueError("source encoding")
    if data.startswith(b"\xef\xbb\xbf"):
        data = data[3:]
    text = data.decode("utf-8", "strict")
    if "\ufeff" in text:
        raise ValueError("interior BOM")
    text = text.replace("\r\n", "\n")
    if "\r" in text:
        raise ValueError("bare CR")
    return text


class ResourceTreeBuilder(ET.TreeBuilder):
    def doctype(self, name, pubid, system):
        raise ValueError("DOCTYPE")


def check_url(text, canonical):
    parser = ET.XMLParser(target=ResourceTreeBuilder())
    root = ET.fromstring(text, parser=parser)
    if root.tag != "resources":
        raise ValueError("root")
    selected = [child for child in list(root)
                if child.attrib.get("name") == "settings_source_url"]
    if len(selected) != 1:
        raise ValueError("resource count")
    child = selected[0]
    if child.tag != "string" or set(child.attrib) - {"name", "translatable"}:
        raise ValueError("resource element")
    if child.attrib.get("translatable") not in (None, "true", "false"):
        raise ValueError("translatable")
    if list(child):
        raise ValueError("child markup")
    if child.text != "https://github.com/" + canonical:
        raise ValueError("URL")


def check_manifest(text):
    lines = text.split("\n")
    if "name: apofis-media" not in lines or "kind: standalone" not in lines:
        raise ValueError("manifest")


def check_register(text):
    if not any(line.startswith("def register(ctx") for line in text.split("\n")):
        raise ValueError("register")


def no_protocol_symbol(table):
    if "PROTOCOL" in table.get_identifiers():
        return False
    return all(no_protocol_symbol(child) for child in table.get_children())


def core_protocol(text):
    tree = ast.parse(text, mode="exec")
    for node in ast.walk(tree):
        if isinstance(node, ast.ImportFrom) and any(alias.name == "*" for alias in node.names):
            raise ValueError("star import")
    lines = text.split("\n")
    found = []
    for node in tree.body:
        if not isinstance(node, ast.Assign) or len(node.targets) != 1:
            continue
        target = node.targets[0]
        if not isinstance(target, ast.Name) or target.id != "PROTOCOL":
            continue
        if not isinstance(node.value, ast.Constant) or type(node.value.value) is not int:
            continue
        if node.col_offset != 0 or node.lineno != node.end_lineno:
            continue
        match = re.fullmatch(r"PROTOCOL = (0|[1-9][0-9]*)", lines[node.lineno - 1], re.ASCII)
        if match is not None:
            found.append((node, match.group(1)))
    if len(found) != 1:
        raise ValueError("declaration count")
    node, digits = found[0]
    lines[node.lineno - 1] = "pass"
    table = symtable.symtable("\n".join(lines), "<pin>", "exec")
    if not no_protocol_symbol(table):
        raise ValueError("remaining symbol")
    return digits


def kotlin_trivia(line):
    stripped = line.strip(" \t")
    if not stripped or stripped.startswith("//"):
        return True
    if not stripped.startswith("/*") or not stripped.endswith("*/"):
        return False
    # Kotlin block comments nest and their delimiters may overlap (/*/*/ opens two), so
    # reading on from just after the opener, the first delimiter met must be the closer
    # at the very end of the line.
    delimiter = re.compile(r"/\*|\*/").search(stripped, 2)
    return (delimiter is not None and delimiter.group() == "*/"
            and delimiter.end() == len(stripped))


def kotlin_protocol(text):
    directive = re.compile(
        r"(package|import) [A-Za-z_][A-Za-z0-9_]*([.][A-Za-z_][A-Za-z0-9_]*)*",
        re.ASCII)
    constant = re.compile(r"const val APP_PROTOCOL = (0|[1-9][0-9]*)", re.ASCII)
    following = re.compile(
        r"(enum class|data class|class|object|interface|fun|val|var|const val) [A-Za-z_]",
        re.ASCII)
    lines = text.split("\n")
    package_seen = False
    import_seen = False
    declaration = None
    for index, line in enumerate(lines):
        if kotlin_trivia(line):
            continue
        matched_directive = directive.fullmatch(line)
        if matched_directive is not None:
            if "APP_PROTOCOL" in line:
                raise ValueError("name in directive")
            if matched_directive.group(1) == "package":
                if package_seen or import_seen:
                    raise ValueError("package order")
                package_seen = True
            else:
                import_seen = True
            continue
        matched_constant = constant.fullmatch(line)
        if matched_constant is None:
            raise ValueError("header")
        declaration = (index, matched_constant.group(1))
        break
    if declaration is None:
        raise ValueError("no declaration")
    index, digits = declaration
    if any("APP_PROTOCOL" in line for line in lines[index + 1:]):
        raise ValueError("suffix name")
    following_index = index + 1
    while following_index < len(lines) and kotlin_trivia(lines[following_index]):
        following_index += 1
    if following_index < len(lines) and following.match(lines[following_index]) is None:
        raise ValueError("suffix boundary")
    return digits


def main():
    selector = sys.argv[1]
    sha = sys.argv[2]
    path = sys.argv[3]
    text = text_transport(read_blob(sha, path), core=(selector == "core"))
    if selector == "url":
        check_url(text, sys.argv[4])
    elif selector == "manifest":
        check_manifest(text)
    elif selector == "register":
        check_register(text)
    elif selector == "core":
        sys.stdout.write(core_protocol(text) + "\n")
    elif selector == "kotlin":
        sys.stdout.write(kotlin_protocol(text) + "\n")
    elif selector == "exists":
        pass
    else:
        raise ValueError("selector")


try:
    main()
except Exception:
    sys.exit(1)
PY
}

check_pin() {
    [ "${GITHUB_REPOSITORY-}" = "$canonical" ] || {
        warning="repository check failed"
        return 1
    }
    valid_sha || {
        warning="SHA syntax check failed"
        return 1
    }
    head=$(git rev-parse HEAD 2>/dev/null) || head=
    [ "$head" = "$sha" ] || {
        warning="HEAD check failed"
        return 1
    }

    # The checks that return only a status discard the checker's standard output.
    inspect url "$sha" "$strings_path" "$canonical" >/dev/null || {
        warning="settings_source_url check failed"
        return 1
    }
    inspect manifest "$sha" "$manifest_path" >/dev/null || {
        warning="plugin manifest check failed"
        return 1
    }
    inspect register "$sha" "$init_path" >/dev/null || {
        warning="register check failed"
        return 1
    }
    protocol=$(inspect core "$sha" "$core_path") || {
        warning="protocol check failed"
        return 1
    }
    app_protocol=$(inspect kotlin "$sha" "$kotlin_path") || {
        warning="protocol check failed"
        return 1
    }
    [ "$protocol" = "$app_protocol" ] || {
        warning="protocol check failed"
        return 1
    }
    return 0
}

# PR guard (W21): every path the pin reads must be a regular text file at HEAD, so a moved file fails
# the pull request check instead of clearing the pin at release. It never reads or writes GITHUB_ENV.
if [ "${1-}" = --check-paths ]; then
    head=$(git rev-parse --verify HEAD 2>/dev/null) || {
        printf '%s\n' '::error::pin inputs: HEAD cannot be read'
        exit 1
    }
    for path in "$strings_path" "$manifest_path" "$init_path" "$core_path" "$kotlin_path"; do
        inspect exists "$head" "$path" >/dev/null || {
            printf '::error::pin input missing at HEAD: %s\n' "$path"
            exit 1
        }
    done
    printf '%s\n' 'pin inputs present at HEAD'
    exit 0
fi

write_error() {
    printf '%s\n' '::error::APOFIS_COMMIT could not be written'
    exit 1
}

if [ -z "${GITHUB_ENV:-}" ]; then
    write_error
fi

value=
if check_pin; then
    value=$sha
fi

if [ -e "$GITHUB_ENV" ]; then
    # Only a regular file is opened: a FIFO would block and a directory cannot hold records.
    [ -f "$GITHUB_ENV" ] || write_error
    # Standard error goes first: the file is opened after that, with no shell diagnostic.
    size=$(wc -c 2>/dev/null < "$GITHUB_ENV") || write_error
    # Split the numeric wc output into one validated field.
    # shellcheck disable=SC2086
    set -- $size
    [ "$#" -eq 1 ] || write_error
    case $1 in ''|*[!0-9]*) write_error ;; esac
    size=$1
    if [ "$size" -gt 0 ]; then
        # The file is read by redirection, never named as an operand: a file named - is
        # the file itself, not standard input.
        last=$(od -An -tu1 -j "$((size - 1))" -N 1 2>/dev/null < "$GITHUB_ENV") || write_error
        # Split the numeric od output into one validated field.
        # shellcheck disable=SC2086
        set -- $last
        [ "$#" -eq 1 ] || write_error
        case $1 in ''|*[!0-9]*) write_error ;; esac
        if [ "$1" -ne 10 ]; then
            if ! { printf '\n' >> "$GITHUB_ENV"; } 2>/dev/null; then write_error; fi
        fi
    fi
fi
if ! { printf 'APOFIS_COMMIT=%s\n' "$value" >> "$GITHUB_ENV"; } 2>/dev/null; then
    write_error
fi
if [ -n "$warning" ]; then
    printf '::warning::APOFIS_COMMIT cleared: %s\n' "$warning"
else
    printf '::notice::APOFIS_COMMIT pinned to %s\n' "$value"
fi
exit 0
