#!/bin/sh
# Usage: prerelease-name.sh <run number>
# Prints the name of a pre-release built from HEAD: the patch after the highest reachable tag
# named vX.Y.Z, then -pre.<run number>. With no reachable v tag: 0.1.0-pre.<run number>.
# Needs the full history and the local tags; only reads and never fetches. A v tag that Git
# lists but cannot resolve here, a history it cannot read in full or a failed step stops it. A
# failure prints nothing on stdout.
set -euf
LC_ALL=C
# As in check-server-pin.sh, no Git call may fetch a missing object: lazy fetching is switched
# off on a Git that knows the setting, and the empty allow list forbids every transport.
GIT_NO_LAZY_FETCH=1
GIT_ALLOW_PROTOCOL=
# History is read as the build commit records it, not through the checkout's replacement objects.
GIT_NO_REPLACE_OBJECTS=1
# Nor through its grafts file: no file can be below /dev/null, so Git reads none and says nothing.
GIT_GRAFT_FILE=/dev/null/none
# A broken ref is listed, and so refused below, whatever the caller has set.
GIT_REF_PARANOIA=1
export LC_ALL GIT_NO_LAZY_FETCH GIT_ALLOW_PROTOCOL GIT_NO_REPLACE_OBJECTS GIT_GRAFT_FILE GIT_REF_PARANOIA
die() { echo "::error::No pre-release name: $*" >&2; exit 1; }
# feed <text> <command...>: the text on the command's input, without a pipeline, which would
# hide a failure.
feed() {
    text=$1
    shift
    "$@" <<END
$text
END
}
[ $# -eq 1 ] || die "usage: prerelease-name.sh <run number>"
case $1 in ''|0*|*[!0-9]*) die "the run number must be a positive decimal number without padding" ;; esac

shallow=$(git rev-parse --is-shallow-repository) || die "git rev-parse failed"
[ "$shallow" = false ] || die "this is a shallow checkout, and the tags need the full history (fetch-depth: 0)"

# The listing of reachable tags below leaves a broken tag out without failing, and a lower
# release or the bootstrap would stand in for it. So first every v tag Git lists must resolve.
names=$(git rev-parse --symbolic --tags) || die "could not list the tag refs"
for tag in $names; do
    case $tag in
        v*)
            # show-ref reads this ref and no other (rev-parse would try a branch of that name);
            # ^{} follows a tag to its end.
            oid=$(git show-ref --verify --hash "refs/tags/$tag") || die "the tag $tag cannot be read, or its object is not here"
            git rev-parse --quiet --verify "$oid^{}" >/dev/null || die "the tag $tag leads to an object that is not here"
            ;;
    esac
done

# lstrip, not short: a branch of the same name would turn the short name into tags/<name>.
tags=$(git for-each-ref --merged=HEAD --format='%(refname:lstrip=2)' refs/tags) || die "could not list the tags reachable from HEAD"
# For a commit it cannot read, that listing only prints an error and leaves tags out. This fails.
git rev-list --quiet HEAD || die "could not read the whole history of HEAD"

# sed, not grep: it succeeds when nothing matches, so any failure status is a failure.
releases=$(feed "$tags" sed -nE 's/^v0*([0-9]+)\.0*([0-9]+)\.0*([0-9]+)$/\1.\2.\3/p') || die "could not pick the release tags"
if [ -n "$releases" ]; then
    # By number, so the highest is the last line.
    sorted=$(feed "$releases" sort -t. -k1,1n -k2,2n -k3,3n) || die "could not sort the release tags"
    highest=${sorted##*"
"}
    # expr, because $(( )) silently overflows on a very long patch.
    # shellcheck disable=SC2003
    patch=$(expr "${highest##*.}" + 1) || die "could not raise the patch number"
    base=${highest%.*}.$patch
else
    others=$(feed "$tags" sed -n '/^v/p') || die "could not look for other v tags"
    # shellcheck disable=SC2086 # one word per tag, so that they print on one line
    [ -z "$others" ] || die "reachable v tags, none named vX.Y.Z:" $others
    base=0.1.0
fi
echo "$base-pre.$1"
