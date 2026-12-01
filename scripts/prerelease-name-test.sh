#!/bin/sh
# Self-test for prerelease-name.sh in temporary Git repositories of its own: no signing, a fixed
# identity, no host configuration, no network. It runs itself again for two checks: with the
# argument "nested" it makes no further run, with "odd" only the first of the two.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/prerelease-name.sh"
tmp="$(mktemp -d)"
trap 'find "$tmp" -delete' EXIT
mkdir "$tmp/tmp" "$tmp/stubs"

# clean [name=value...] <command...>: runs it with an environment made here, nothing inherited but
# PATH. Every Git call goes through it, also the first: an inherited GIT_TRACE*, GIT_DIR or
# GIT_CONFIG* could write, read or connect outside this directory. Only file:// may be fetched.
# The object and ref formats are set, whatever Git's default: broken refs are written here by hand.
# No path is written into a script made here: it reads HOME, or TOOL_PATH, when it runs.
clean() {
    env -i PATH="$PATH" TOOL_PATH="$PATH" HOME="$tmp" TMPDIR="$tmp/tmp" GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 \
        GIT_CEILING_DIRECTORIES="$tmp" GIT_ALLOW_PROTOCOL=file GIT_DEFAULT_HASH=sha1 GIT_DEFAULT_REF_FORMAT=files \
        GIT_AUTHOR_NAME=T GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=T GIT_COMMITTER_EMAIL=t@example.org "$@"
}
git() { clean git "$@"; }

# commit: an empty commit in the repository $r, each one a second newer than the one before.
n=0
commit() { n=$((n + 1)); clean GIT_COMMITTER_DATE="@$((1700000000 + n)) +0000" git -C "$r" commit -q --allow-empty -m "c$n"; }
# repo <name>: makes $r a new repository whose branch main has one commit.
repo() { r="$tmp/$1"; git init -q -b main "$r"; commit; }
tag() { git -C "$r" tag "$@"; }
# lose <object id>: removes that loose object from $r.
lose() { find "$r/.git/objects/${1%"${1#??}"}/${1#??}" -delete; }

fail=0
ok() { echo "ok   $1"; }
# run [argument...]: the script in $r, with $path as its PATH and the settings in $with added
# (name=value words without spaces); its status in st, its output in out and err.
path=$PATH
with=
# shellcheck disable=SC2086 # $with is a list of settings
run() { st=0; (cd "$r" && clean PATH="$path" $with "$script" "$@") > "$tmp/out" 2> "$tmp/err" || st=$?; }
bad() { echo "FAIL $1 (status $st, want $2)"; sed 's/^/     out: /' "$tmp/out"; sed 's/^/     err: /' "$tmp/err"; fail=1; }
# gives <check> <name> [argument...]: status 0, exactly that one line on stdout and an empty stderr.
gives() {
    c=$1 want=$2; shift 2; run "$@"
    if [ "$st" -eq 0 ] && [ ! -s "$tmp/err" ] && printf '%s\n' "$want" | cmp -s - "$tmp/out"; then ok "$c"; else
        bad "$c" "$want and an empty stderr"
    fi
}
# refuses <check> <reason> [argument...]: a failure status, nothing on stdout, the reason on stderr.
refuses() {
    c=$1 why=$2; shift 2; run "$@"
    if [ "$st" -ne 0 ] && [ ! -s "$tmp/out" ] && grep -qF -- "$why" "$tmp/err"; then ok "$c"; else bad "$c" "a refusal saying '$why'"; fi
}
# stub <tool> <argument pattern> [output]: puts a stand-in for the tool first in the script's PATH.
# A call whose arguments match the pattern prints the output and fails; any other runs the tool.
stub() {
    cat > "$tmp/stubs/$1" <<END
#!/bin/sh
case "\$*" in $2) printf '%s' '${3-}'; echo 'stand-in $1 failed' >&2; exit 2 ;; esac
PATH=\$TOOL_PATH; exec $1 "\$@"
END
    chmod +x "$tmp/stubs/$1"
    path="$tmp/stubs:$PATH"
}
unstub() { find "$tmp/stubs" -type f -delete; path=$PATH; }

repo none
# clean fixes both formats: a Git with another default must not change what is tested.
# Asking for the ref format takes Git 2.45 or later: this self-test requires it, the script does not.
c="a repository made here has the object format sha1 and the ref format files"
format=$(git -C "$r" rev-parse --show-object-format --show-ref-format | tr '\n' ' ')
if [ "$format" = "sha1 files " ]; then ok "$c"; else
    echo "FAIL $c (got: $format; this self-test needs Git 2.45 or later)"; fail=1
fi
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
refuses "a Git error (HEAD has no commit): no bootstrap" "could not list the tags reachable" 194

repo full
tag v0.2.0; commit
git clone -q --depth 1 "file://$tmp/full" "$tmp/depth1"; r="$tmp/depth1"
refuses "a shallow checkout with no visible tag: no bootstrap" "shallow checkout" 194

# A failed step stops the script. In this repository the right name is 0.2.1.
repo steps
tag v0.1.0; commit; tag v0.2.0
stub grep '*'; stub sed "'-nE '*" 0.1.0
refuses "a failing release filter: no name" "could not pick the release tags" 194
unstub; stub sort '*' 0.1.0
refuses "a sort that prints the lower release and fails: no name" "could not sort" 194
unstub; stub expr '*' 1
refuses "a failing patch increment: no name" "could not raise the patch" 194
unstub; stub git "'rev-parse --is-shallow-repository'" false
refuses "a failing shallow query: no name" "git rev-parse failed" 194
unstub; stub git "'rev-parse --symbolic '*"
refuses "a failing tag ref listing: no name" "could not list the tag refs" 194
unstub; stub git "'show-ref '*"
refuses "a failing read of a tag ref: no name" "the tag v0.1.0 cannot be read" 194
unstub; stub git "'rev-parse --quiet --verify '*"
refuses "a failing resolution of a tag: no name" "the tag v0.1.0 leads to" 194
unstub; stub git "'for-each-ref '*" v0.1.0
refuses "a failing reachability listing: no name" "could not list the tags reachable" 194
unstub; stub git "'rev-list '*"
refuses "a failing history walk: no name" "history of HEAD" 194
unstub; r="$tmp/malformed"
stub grep '*'; stub sed "'-n '*"
refuses "a failing look for other v tags: no bootstrap" "could not look for other v tags" 194
unstub

# A v tag that is there but does not resolve is not a missing tag.
repo lost
tag v0.1.0; commit; tag -a -m release v0.2.0
lose "$(git -C "$r" rev-parse refs/tags/v0.2.0)"
refuses "a release tag whose tag object is missing: no lower release" "the tag v0.2.0 " 194

repo absent
echo 1111111111111111111111111111111111111111 > "$r/.git/refs/tags/v0.2.0"
refuses "a release tag on an object that is not there: no bootstrap" "the tag v0.2.0 " 194

repo behind
tag v0.1.0
git -C "$r" checkout -q -b side; commit; tag -a -m release v0.2.0; side=$(git -C "$r" rev-parse HEAD)
git -C "$r" checkout -q main; git -C "$r" branch -q -D side; lose "$side"
refuses "a release tag whose commit is gone behind its tag object: no lower release" "the tag v0.2.0 " 194

repo garbled
tag v0.1.0
echo garbage > "$r/.git/refs/tags/v0.2.0"
refuses "a tag ref file without an object id: no lower release" "the tag v0.2.0 " 194
with=GIT_REF_PARANOIA=0
refuses "an inherited GIT_REF_PARANOIA=0 hides no broken tag" "the tag v0.2.0 " 194
with=
git -C "$r" update-ref refs/heads/refs/tags/v0.2.0 HEAD
refuses "a branch with the tag's full ref name does not stand in for it" "the tag v0.2.0 " 194

repo others
tag v0.1.0
tag v9.0.0 "$(echo x | git -C "$r" hash-object -w --stdin)"
gives "a v tag on a blob changes nothing" 0.1.1-pre.194 194
echo 1111111111111111111111111111111111111111 > "$r/.git/refs/tags/dev-gone"
gives "a broken tag that is no v tag changes nothing" 0.1.1-pre.194 194

repo gap
tag v0.1.0; commit; middle=$(git -C "$r" rev-parse HEAD); commit; lose "$middle"
refuses "a commit missing from the history of HEAD: no bootstrap" "history of HEAD" 194

# A replacement object changes what Git shows, not the history of the build commit.
repo replaced
tag v0.5.0; commit
git -C "$r" replace --graft HEAD
c="control: Git alone sees HEAD without its parent"
if [ "$(git -C "$r" rev-list --count HEAD)" = 1 ]; then ok "$c"; else echo "FAIL $c"; fail=1; fi
gives "a replacement that makes HEAD a root hides no release" 0.5.1-pre.194 194

# Nor does a grafts file: a line with a commit alone gives it no parent.
repo grafted
tag v0.5.0; commit
git -C "$r" rev-parse HEAD > "$r/.git/info/grafts"
gives "a grafts file that makes HEAD a root hides no release" 0.5.1-pre.194 194

# Partial clones (not shallow) of a repository made here. Their upload-pack leaves a mark, so every
# fetch shows.
repo source
tag -a -m release v0.1.0; commit; commit
git -C "$r" checkout -q -b side; commit; side=$(git -C "$r" rev-parse HEAD); git -C "$r" checkout -q main
git -C "$r" config uploadpack.allowFilter true
cat > "$tmp/upload-pack" <<'END'
#!/bin/sh
: > "$HOME/fetched"
exec git upload-pack "$@"
END
chmod +x "$tmp/upload-pack"
# partial <name> <clone option...>: makes $r a partial clone of source.
partial() {
    r="$tmp/$1"; shift
    git clone -q --no-checkout "$@" "file://$tmp/source" "$r"
    # shellcheck disable=SC2016 # the shell Git starts the command with expands it
    git -C "$r" config remote.origin.uploadpack '"$HOME/upload-pack"'
}
# unfetched <check>: the remote's side has not been started.
unfetched() {
    if [ ! -e "$tmp/fetched" ]; then ok "$1"; else echo "FAIL $1 (upload-pack ran)"; fail=1; find "$tmp/fetched" -delete; fi
}

partial trees --filter=tree:0
gives "a partial clone with the whole history: the name" 0.1.1-pre.194 194
unfetched "a partial clone with the whole history: nothing is fetched"

partial commits --filter=object:type=tag
refuses "a partial clone without an older commit: no bootstrap" "history of HEAD" 194
unfetched "a partial clone without an older commit: nothing is fetched"

partial narrow --filter=blob:none --single-branch
echo "$side" > "$r/.git/refs/tags/v0.9.0"
refuses "a release tag on a commit only the remote has: no lower release" "the tag v0.9.0 " 194
unfetched "a release tag on a commit only the remote has: nothing is fetched"
# Without the script's own settings Git does fetch it, so the marks above could have appeared.
partial control --filter=blob:none --single-branch
git -C "$r" cat-file -e "$side" || :
if [ -e "$tmp/fetched" ]; then ok "control: Git alone fetches such a commit"; else echo "FAIL control: Git alone fetches such a commit (no mark)"; fail=1; fi

# What the script hands to each of its Git calls, when its caller allows fetching, sets the
# replacement setting to 0 and names a grafts file.
r="$tmp/release"
cat > "$tmp/stubs/git" <<'END'
#!/bin/sh
echo "lazy=${GIT_NO_LAZY_FETCH-unset} protocols=${GIT_ALLOW_PROTOCOL-unset} no_replace=${GIT_NO_REPLACE_OBJECTS-unset} grafts=${GIT_GRAFT_FILE-unset}" >> "$HOME/calls"
PATH=$TOOL_PATH; exec git "$@"
END
chmod +x "$tmp/stubs/git"
path="$tmp/stubs:$PATH" with="GIT_NO_LAZY_FETCH=0 GIT_NO_REPLACE_OBJECTS=0 GIT_GRAFT_FILE=callers-grafts"
run 194
c="every Git call has lazy fetching off, no transport allowed, replacement objects off and no grafts file"
want='lazy=1 protocols= no_replace=1 grafts=/dev/null/none'
if [ "$st" -eq 0 ] && [ -s "$tmp/calls" ] && ! grep -qvx "$want" "$tmp/calls"; then ok "$c"; else
    bad "$c" "status 0 and only '$want'"; if [ -f "$tmp/calls" ]; then sort "$tmp/calls" | uniq -c; fi
fi
unstub; with=

# The further runs of this test.
mode=${1-}
if [ "$mode" != nested ]; then
    self="$here/$(basename "$0")"
    # Run them with the shell of this run, where the system shows it (Linux) and that program takes
    # a script (BusyBox under its own name does not), else with sh. No executable bit is needed.
    shell=$(readlink "/proc/$$/exe") || shell='sh'
    "$shell" -c : 2>/dev/null || shell='sh'

    # First where Git's tracing, redirection and configuration all point outside the directory a run
    # makes for itself: it passes and writes nothing there.
    mkdir "$tmp/outside" "$tmp/hostile"
    git config --file "$tmp/hostile/.gitconfig" trace2.normalTarget "$tmp/outside/from-config"
    set -- HOME="$tmp/hostile" GIT_CONFIG_GLOBAL="$tmp/hostile/.gitconfig" GIT_DIR="$tmp/outside/repository" \
        GIT_TRACE="$tmp/outside/trace" GIT_TRACE_SETUP="$tmp/outside/setup" GIT_TRACE2="$tmp/outside/trace2" \
        GIT_TRACE2_EVENT="$tmp/outside/event" GIT_TRACE2_PERF="$tmp/outside/perf"
    # Control: Git given one of these settings alone, on purpose, writes there. A misspelled one
    # would not, and the run could not show a leak through it. init writes at GIT_DIR; for-each-ref
    # sets a repository up, which GIT_TRACE_SETUP records.
    silent=
    for setting; do
        env -i PATH="$PATH" GIT_CONFIG_NOSYSTEM=1 "$setting" git init -q "$tmp/probe" || :
        env -i PATH="$PATH" GIT_CONFIG_NOSYSTEM=1 "$setting" git -C "$tmp/probe" for-each-ref || :
        [ -n "$(ls -A "$tmp/outside")" ] || silent="$silent ${setting%%=*}"
        find "$tmp/outside" -mindepth 1 -delete
    done
    c="control: Git given any one of those outside settings writes there"
    if [ -z "$silent" ]; then ok "$c"; else echo "FAIL $c (nothing written for:$silent)"; fail=1; fi
    st=0
    env TMPDIR="$tmp/tmp" "$@" "$shell" "$self" nested > "$tmp/out" 2> "$tmp/err" || st=$?
    c="a run with tracing, GIT_DIR and configuration pointing outside writes nothing there"
    written=$(ls -A "$tmp/outside")
    if [ "$st" -eq 0 ] && [ -z "$written" ]; then ok "$c"; else
        bad "$c" "status 0 and nothing written; written there: $(printf '%s' "${written:-nothing}" | tr '\n' ' ')"
    fi

    # Then all of it but this run, with its directory, and the tools it stands in for, under a name
    # that means something to a shell: every path is data.
    if [ "$mode" != odd ]; then
        odd="$tmp/a'b c\$d\`e\"f"
        mkdir -p "$odd/bin"
        for tool in git grep sed sort expr; do ln -s "$(unset -f git; command -v "$tool")" "$odd/bin/$tool"; done
        st=0
        env TMPDIR="$odd" PATH="$odd/bin:$PATH" "$shell" "$self" odd > "$tmp/out" 2> "$tmp/err" || st=$?
        c="a run under a path with both quotes, a space, a dollar sign and a backquote passes"
        if [ "$st" -eq 0 ]; then ok "$c"; else bad "$c" "status 0"; fi
    fi
fi

exit "$fail"
