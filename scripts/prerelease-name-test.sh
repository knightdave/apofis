#!/bin/sh
# Self-test for prerelease-name.sh in temporary Git repositories of its own: no signing, a fixed
# identity, the global and system Git configuration off, no network.
set -eu
script="$(cd "$(dirname "$0")" && pwd)/prerelease-name.sh"
tmp="$(mktemp -d)"
trap 'find "$tmp" -delete' EXIT
# Nothing of the host takes part, also no inherited repository (a Git hook sets one).
# shellcheck disable=SC2046 # one variable name per word
unset $(git rev-parse --local-env-vars) GIT_NAMESPACE GIT_TEMPLATE_DIR
export HOME="$tmp" GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_CEILING_DIRECTORIES="$tmp"
export GIT_AUTHOR_NAME=T GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=T GIT_COMMITTER_EMAIL=t@example.org

# commit: an empty commit in the repository $r, each one a second newer than the one before.
n=0
commit() { n=$((n + 1)); GIT_COMMITTER_DATE="@$((1700000000 + n)) +0000" git -C "$r" commit -q --allow-empty -m "c$n"; }
# repo <name>: makes $r a new repository whose branch main has one commit.
repo() { r="$tmp/$1"; git init -q -b main "$r"; commit; }
tag() { git -C "$r" tag "$@"; }

fail=0
# run [argument...]: the script in $r; its status in st, its output in out and err.
run() { st=0; (cd "$r" && "$script" "$@") > "$tmp/out" 2> "$tmp/err" || st=$?; }
bad() { echo "FAIL $1 (status $st, want $2)"; sed 's/^/     out: /' "$tmp/out"; sed 's/^/     err: /' "$tmp/err"; fail=1; }
# gives <check> <name> [argument...]: status 0 and exactly that one line on stdout.
gives() {
    c=$1 want=$2; shift 2; run "$@"
    if [ "$st" -eq 0 ] && printf '%s\n' "$want" | cmp -s - "$tmp/out"; then echo "ok   $c"; else bad "$c" "$want"; fi
}
# refuses <check> <reason> [argument...]: a failure status, nothing on stdout, the reason on stderr.
refuses() {
    c=$1 why=$2; shift 2; run "$@"
    if [ "$st" -ne 0 ] && [ ! -s "$tmp/out" ] && grep -qF -- "$why" "$tmp/err"; then echo "ok   $c"; else bad "$c" "a refusal saying '$why'"; fi
}

repo none
gives "no tags: the bootstrap name" 0.1.0-pre.194 194
tag pre-193
gives "only pre-193: the bootstrap name" 0.1.0-pre.194 194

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

repo patch
commit; tag v0.2.09
gives "v0.2.09: the patch goes up as a decimal" 0.2.10-pre.194 194
tag v0.2.10 HEAD~1
gives "v0.2.10 is above v0.2.09" 0.2.11-pre.194 194

repo zeroes
tag v01.002.3
gives "the name has no leading zeroes" 1.2.4-pre.194 194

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

exit "$fail"
