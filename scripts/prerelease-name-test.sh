#!/bin/sh
# Self-test for prerelease-name.sh in temporary Git repositories of its own: no signing, a fixed
# identity, no host configuration, no network. With the argument "nested" it leaves out the check
# that runs the test a second time.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/prerelease-name.sh"
tmp="$(mktemp -d)"
trap 'find "$tmp" -delete' EXIT
mkdir "$tmp/tmp"

# clean [name=value...] <command...>: runs it with an environment made here, nothing inherited but
# PATH. Every Git call goes through it, also the first: an inherited GIT_TRACE*, GIT_DIR or
# GIT_CONFIG* could write, read or connect outside this directory. Only file:// may be fetched.
clean() {
    env -i PATH="$PATH" HOME="$tmp" TMPDIR="$tmp/tmp" GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 \
        GIT_CEILING_DIRECTORIES="$tmp" GIT_ALLOW_PROTOCOL=file \
        GIT_AUTHOR_NAME=T GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=T GIT_COMMITTER_EMAIL=t@example.org "$@"
}
git() { clean git "$@"; }

# commit: an empty commit in the repository $r, each one a second newer than the one before.
n=0
commit() { n=$((n + 1)); clean GIT_COMMITTER_DATE="@$((1700000000 + n)) +0000" git -C "$r" commit -q --allow-empty -m "c$n"; }
# repo <name>: makes $r a new repository whose branch main has one commit.
repo() { r="$tmp/$1"; git init -q -b main "$r"; commit; }
tag() { git -C "$r" tag "$@"; }

fail=0
ok() { echo "ok   $1"; }
# run [argument...]: the script in $r; its status in st, its output in out and err.
run() { st=0; (cd "$r" && clean "$script" "$@") > "$tmp/out" 2> "$tmp/err" || st=$?; }
bad() { echo "FAIL $1 (status $st, want $2)"; sed 's/^/     out: /' "$tmp/out"; sed 's/^/     err: /' "$tmp/err"; fail=1; }
# gives <check> <name> [argument...]: status 0 and exactly that one line on stdout.
gives() {
    c=$1 want=$2; shift 2; run "$@"
    if [ "$st" -eq 0 ] && printf '%s\n' "$want" | cmp -s - "$tmp/out"; then ok "$c"; else bad "$c" "$want"; fi
}
# refuses <check> <reason> [argument...]: a failure status, nothing on stdout, the reason on stderr.
refuses() {
    c=$1 why=$2; shift 2; run "$@"
    if [ "$st" -ne 0 ] && [ ! -s "$tmp/out" ] && grep -qF -- "$why" "$tmp/err"; then ok "$c"; else bad "$c" "a refusal saying '$why'"; fi
}

repo none
gives "no tags: the bootstrap name" 0.1.0-pre.194 194
tag pre-193
gives "only pre-193: the bootstrap name" 0.1.0-pre.194 194
tag dev-1
gives "an unrelated tag with a v in it: the bootstrap name" 0.1.0-pre.194 194

repo release
tag -a -m release v0.2.0
gives "annotated v0.2.0 on HEAD" 0.2.1-pre.194 194
commit
gives "annotated v0.2.0 on the parent" 0.2.1-pre.194 194
tag pre-193; tag v0.3.0-rc.1
gives "pre-193 and a closer v0.3.0-rc.1 change nothing" 0.2.1-pre.194 194
gives "run 195 changes only the suffix" 0.2.1-pre.195 195
git -C "$r" branch v0.2.0
gives "a branch named like the tag changes nothing" 0.2.1-pre.194 194

# In the same repository, where a good run number succeeds.
refuses "no run number" "run number"
refuses "an extra argument" "run number" 194 195
refuses "an empty run number" "run number" ""
refuses "run number zero" "run number" 0
refuses "a padded run number" "run number" 0194
refuses "a negative run number" "run number" -1
refuses "a nonnumeric run number" "run number" 19a

repo order
tag v0.10.9
git -C "$r" checkout -q -b side; commit; tag v1.0.0
git -C "$r" checkout -q main; commit; tag v0.9.99; commit
gives "v0.10.9 beats a closer v0.9.99, an unmerged v1.0.0 is not seen" 0.10.10-pre.194 194
git -C "$r" merge -q --no-ff -m merge side
gives "after the merge v1.0.0 counts" 1.0.1-pre.194 194

repo major
tag v10.0.0; commit; tag v9.0.0
gives "v10.0.0 is above a closer v9.0.0" 10.0.1-pre.194 194

repo patch
commit; tag v0.2.09
gives "v0.2.09: the patch goes up as a decimal" 0.2.10-pre.194 194
tag v0.2.10 HEAD~1
gives "v0.2.10 is above v0.2.09" 0.2.11-pre.194 194

repo ninth
tag v0.2.10; commit; tag v0.2.9
gives "v0.2.10 is above a closer v0.2.9" 0.2.11-pre.194 194

repo zeroes
tag v01.002.3
gives "the name has no leading zeroes" 1.2.4-pre.194 194

repo zero
tag v00.0.00
gives "a component of only zeroes is one zero" 0.0.1-pre.194 194

repo malformed
tag v0.2; tag v0.3.0-rc.1
refuses "only malformed v tags: no bootstrap" "none named vX.Y.Z" 194

mkdir "$tmp/plain"; r="$tmp/plain"
refuses "outside a repository: no bootstrap" "not a git repository" 194

git init -q -b main "$tmp/unborn"; r="$tmp/unborn"
refuses "a Git error (HEAD has no commit): no bootstrap" "could not list the tags" 194

repo full
tag v0.2.0; commit
git clone -q --depth 1 "file://$tmp/full" "$tmp/depth1"; r="$tmp/depth1"
refuses "a shallow checkout with no visible tag: no bootstrap" "shallow checkout" 194

# This test again, started where Git's tracing, redirection and configuration all point outside
# the directory it makes for itself: it passes and writes nothing there.
if [ "${1-}" != nested ]; then
    mkdir "$tmp/outside" "$tmp/hostile"
    printf '[trace2]\n\tnormalTarget = %s\n' "$tmp/outside/from-config" > "$tmp/hostile/.gitconfig"
    st=0
    env HOME="$tmp/hostile" TMPDIR="$tmp/tmp" GIT_CONFIG_GLOBAL="$tmp/hostile/.gitconfig" GIT_DIR="$tmp/outside/repository" \
        GIT_TRACE="$tmp/outside/trace" GIT_TRACE_SETUP="$tmp/outside/setup" GIT_TRACE2="$tmp/outside/trace2" \
        GIT_TRACE2_EVENT="$tmp/outside/event" GIT_TRACE2_PERF="$tmp/outside/perf" \
        "$here/$(basename "$0")" nested > "$tmp/out" 2> "$tmp/err" || st=$?
    c="a run with tracing, GIT_DIR and configuration pointing outside writes nothing there"
    written=$(find "$tmp/outside" -mindepth 1)
    if [ "$st" -eq 0 ] && [ -z "$written" ]; then ok "$c"; else
        bad "$c" "status 0 and nothing written"; printf '%s\n' "$written" | sed 's/^/     written: /'
    fi
fi

exit "$fail"
