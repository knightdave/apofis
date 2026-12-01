#!/bin/sh
# Usage: prerelease-name.sh <run number>
# Prints the name of a pre-release built from HEAD: the patch after the highest reachable tag
# named vX.Y.Z, then -pre.<run number>. With no reachable v tag: 0.1.0-pre.<run number>.
# Needs the full history and the local tags; only reads. A failure prints nothing on stdout.
set -eu
LC_ALL=C
export LC_ALL
die() { echo "::error::No pre-release name: $*" >&2; exit 1; }
[ $# -eq 1 ] || die "usage: prerelease-name.sh <run number>"
case $1 in ''|0*|*[!0-9]*) die "the run number must be a positive decimal number without padding" ;; esac

shallow=$(git rev-parse --is-shallow-repository) || die "git rev-parse failed"
[ "$shallow" = false ] || die "this is a shallow checkout, and the tags need the full history (fetch-depth: 0)"
# lstrip, not short: a branch of the same name would turn the short name into tags/<name>.
tags=$(git for-each-ref --merged=HEAD --format='%(refname:lstrip=2)' refs/tags) || die "could not list the tags reachable from HEAD"

releases=$(printf '%s\n' "$tags" | grep -Ex 'v[0-9]+\.[0-9]+\.[0-9]+') || releases=
if [ -n "$releases" ]; then
    # The highest by number, then without leading zeroes.
    base=$(printf '%s\n' "$releases" | sed 's/^v//' | sort -t. -k1,1n -k2,2n -k3,3n | tail -n 1 |
        sed 's/^0*\([0-9]\)/\1/; s/\.0*\([0-9]\)/.\1/g')
    # expr, because $(( )) silently overflows on a very long patch.
    # shellcheck disable=SC2003
    base=${base%.*}.$(expr "${base##*.}" + 1)
else
    others=$(printf '%s\n' "$tags" | grep '^v' | tr '\n' ' ')
    [ -z "$others" ] || die "reachable v tags, none named vX.Y.Z: $others"
    base=0.1.0
fi
echo "$base-pre.$1"
