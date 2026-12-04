#!/bin/sh
# Self-test for release-lock.sh with the fake GitHub CLI of scripts/fake-gh.py and a virtual clock: date reads
# it, sleep advances it by 60 s and, at a set time, runs what a job of the workflow before W22 did on release
# (it deleted the ref). The fake's hook moves the ref just before a chosen update, a takeover that lands first.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
lock="$here/release-lock.sh"
fake_gh="$here/fake-gh.py"
tmp="$(mktemp -d)"
trap 'rm -f "$tmp"/bin/* "$tmp"/state/*.json "$tmp"/state/*.jsonl "$tmp"/state/blobs/*; rmdir "$tmp"/state/blobs "$tmp"/state "$tmp"/bin; rm -f "$tmp"/*; rmdir "$tmp"' EXIT
mkdir "$tmp/bin" "$tmp/state"
REAL_DATE="$(command -v date)"
export FAKE="$tmp" FAKE_GH_STATE="$tmp/state" REAL_DATE PATH="$tmp/bin:$PATH"

cat > "$tmp/bin/gh" <<END
#!/bin/sh
exec python3 -I "$fake_gh" "\$@"
END
cat > "$tmp/bin/date" <<'END'
#!/bin/sh
for a; do [ "$a" = -d ] && exec "$REAL_DATE" "$@"; done
exec "$REAL_DATE" -d "@$(cat "$FAKE/clock")" "$@"
END
cat > "$tmp/bin/sleep" <<END
#!/bin/sh
now=\$(( \$(cat "\$FAKE/clock") + 60 )); echo "\$now" > "\$FAKE/clock"
if [ -f "\$FAKE/release_at" ] && [ "\$now" -ge "\$(cat "\$FAKE/release_at")" ]; then
    rm -f "\$FAKE/release_at"
    python3 -I "$fake_gh" admin unref locks/publish
fi
END
chmod +x "$tmp/bin/"*
echo 0 > "$tmp/clock"

fail=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; fail=1; fi; }
fake() { python3 -I "$fake_gh" admin "$@"; }
calls() { fake calls "$@"; }
ref() { fake ref-value locks/publish; }
parent() { fake parent "$1"; }
message() { fake message "$1"; }
now() { "$REAL_DATE" -u -d "@$(cat "$tmp/clock")" +%Y-%m-%dT%H:%M:%SZ; }
at() { echo "$1" > "$tmp/clock"; }
base=1111111111111111111111111111111111111111
tree=2222222222222222222222222222222222222222
# fresh: a new repository state with only the build commit, no scripted failure and no hook; the call log is kept
# to the end.
fresh() {
    fake init
    fake unfail
    fake unhook
    fake commit "$base" "the build commit" 2026-12-01T00:00:00Z - "$tree"
}
export GITHUB_REPOSITORY=o/r GITHUB_SHA="$base" LOCK_POLL_SECONDS=60

# run <name> acquire|release [VAR=value...]: the script as run <name>; LOCK_SHA and LOCK_TREE are the last lines
# it wrote to its own env file, as a later step of the same job would read them.
run() {
    n=$1 a=$2; shift 2
    : >> "$tmp/env.$n"
    if env GH_TOKEN=dummy GITHUB_RUN_ID="$n" GITHUB_REF_TYPE="${REF_TYPE:-branch}" GITHUB_ENV="$tmp/env.$n" \
        LOCK_SHA="$(sha "$n")" LOCK_TREE="$(tree "$n")" "$@" sh "$lock" "$a" > "$tmp/out.$n" 2>&1
    then echo 0; else echo 1; fi
}
sha() { sed -n 's/^LOCK_SHA=//p' "$tmp/env.$1" 2>/dev/null | tail -1; }
tree() { sed -n 's/^LOCK_TREE=//p' "$tmp/env.$1" 2>/dev/null | tail -1; }
said() { grep -c -- "$2" "$tmp/out.$1" 2>/dev/null || true; }
# said_any <run> <text>: 1 when the run's output holds the text at least once (a line a waiting lock prints on every poll)
said_any() { [ "$(said "$@")" -ge 1 ] && echo 1 || echo 0; }

### A free lock is taken, and released into a marker that stays
at 0
fresh
check "free lock acquired" "$(run a acquire)" 0
check "ref is ours" "$(ref)" "$(sha a)"
check "release" "$(run a release)" 0
marker=$(ref)
check "release left a released marker" "$(if [ "$marker" != none ]; then echo 0; else echo 1; fi)" 0
check "the released marker carries the exact message" "$(message "$marker")" 'apofis publish lock released v1'
check "the released marker has the held lock as its only parent" "$(parent "$marker")" "$(sha a)"
check "release did not delete the ref" "$(calls DELETE)" 0

### A waiter behind a legacy holder, whose cleanup deletes the ref (the rollout boundary)
at 0
fresh
run h acquire > /dev/null
echo 720 > "$tmp/release_at"
check "waiter acquires after the holder releases" "$(run w acquire)" 0
check "waiter holds the ref" "$(ref)" "$(sha w)"
check "waiter queued 12 min" "$(cat "$tmp/clock")" 720
check "the waiter's lock is a first acquisition, not a takeover" "$(parent "$(sha w)")" "$base"
check "no stale warning for a first acquisition" "$(said w 'Breaking publish lock')" 0
at 1260
check "live lock after a long queue is not broken" "$(run x acquire LOCK_WAIT_SECONDS=120)" 1
check "waiter still holds the ref" "$(ref)" "$(sha w)"
check "waiter releases its lock" "$(run w release)" 0
check "ref is the waiter's released marker" "$(parent "$(ref)")" "$(sha w)"

### A stale lock left by a crashed job is taken over
at 6000
fresh
run s acquire > /dev/null
at 7900
check "stale lock taken over" "$(run y acquire)" 0
check "taker holds the ref" "$(ref)" "$(sha y)"
check "the taker's lock is a child of the stale lock" "$(parent "$(sha y)")" "$(sha s)"
check "the stale warning names the stale lock" "$(said y "Breaking publish lock $(sha s) ")" 1
check "crashed holder's release leaves it" "$(run s release)" 0
check "taker still holds the ref" "$(ref)" "$(sha y)"
run y release > /dev/null

### Losing a takeover race: another breaker's update lands just before this one
at 10000
fresh
run s2 acquire > /dev/null
at 11900
winner=3333333333333333333333333333333333333333
fake commit "$winner" "publish lock for run 9" "$(now)" "$(sha s2)" "$tree"
fake hook PATCH git/refs/locks/publish "$winner"
check "losing a takeover race does not acquire" "$(run z acquire LOCK_WAIT_SECONDS=120)" 1
check "race winner keeps the ref" "$(ref)" "$winner"

### A released marker is free: acquired at once, by a non-forced fast-forward
at 20000
fresh
run m acquire > /dev/null
run m release > /dev/null
marker=$(ref)
check "a released marker is acquired at once" "$(run n acquire LOCK_WAIT_SECONDS=120)" 0
check "without waiting" "$(cat "$tmp/clock")" 20000
check "its lock is a child of the marker" "$(parent "$(sha n)")" "$marker"
check "no stale warning for a released marker" "$(said n 'Breaking publish lock')" 0
run n release > /dev/null

### A fresh takeover child is an active lock
at 30000
fresh
run t0 acquire > /dev/null
at 31900
check "a second run takes the stale lock over" "$(run t1 acquire)" 0
check "a fresh takeover child is an active lock" "$(run t2 acquire LOCK_WAIT_SECONDS=120)" 1
check "the active holder excludes a third acquirer" "$(ref)" "$(sha t1)"
run t1 release > /dev/null

### Two acquirers of one released marker: the one whose update lands second keeps waiting
at 40000
fresh
run c0 acquire > /dev/null
run c0 release > /dev/null
marker=$(ref)
first=4444444444444444444444444444444444444444
fake commit "$first" "publish lock for run c1" "$(now)" "$marker" "$tree"
fake hook PATCH git/refs/locks/publish "$first"
check "two acquirers of one released marker: the loser keeps waiting" "$(run c2 acquire LOCK_WAIT_SECONDS=120)" 1
check "the winner keeps the ref" "$(ref)" "$first"

### A commit of another shape at the ref is an active lock: not acquired at once, broken only when stale
at 50000
fresh
other=5555555555555555555555555555555555555555
fake commit "$other" 'apofis publish lock released v1, v2' "$(now)" "$base" "$tree"
fake ref locks/publish "$other" commit
check "a marker with another message is not acquired at once" "$(run o acquire LOCK_WAIT_SECONDS=120)" 1
at 51900
check "a marker with another message is broken only when stale" "$(run o2 acquire)" 0
check "  after the stale warning" "$(said o2 'Breaking publish lock')" 1
run o2 release > /dev/null
two=6666666666666666666666666666666666666666
fake commit 7777777777777777777777777777777777777777 "another parent" "$(now)" - "$tree"
fake commit "$two" 'apofis publish lock released v1' "$(now)" "$base 7777777777777777777777777777777777777777" "$tree"
fake ref locks/publish "$two" commit
check "a marker with two parents is not acquired at once" "$(run p acquire LOCK_WAIT_SECONDS=120)" 1

### The marker's exact shape: one message, Git's single terminal line feed at most, and one commit as its only parent
# The Git command line ends a commit message with exactly one line feed (git stripspace adds a missing one), and the
# service may return it: so the marker ends in none or in one. A blank last line, a carriage return or a trailing space
# is another message, and a sole parent that is not a commit id (a bare string, no sha, an object in place of the list,
# a sha of another length) is not the held lock. None of them is acquired at once; each is broken only when stale.
# marker_at <clock>: a fresh state at that clock whose ref names a released marker over one lock commit, both made
# here as the service would hold them; prints the marker's sha. The release step is not used, so that these cases
# test acquire alone.
marker_at() {
    at "$1"
    fresh
    fake commit cccccccccccccccccccccccccccccccccccccccc "publish lock for run m" "$(now)" "$base" "$tree"
    fake commit dddddddddddddddddddddddddddddddddddddddd 'apofis publish lock released v1' "$(now)" cccccccccccccccccccccccccccccccccccccccc "$tree"
    fake ref locks/publish dddddddddddddddddddddddddddddddddddddddd commit
    echo dddddddddddddddddddddddddddddddddddddddd
}
marker=$(marker_at 100000)
fake patch-commit "$marker" '{"message": "apofis publish lock released v1\n"}'
check "a released marker ending in one line feed is acquired at once" "$(run f2 acquire LOCK_WAIT_SECONDS=120)" 0
check "  without waiting" "$(cat "$tmp/clock")" 100000
check "  its lock is a child of the marker" "$(parent "$(sha f2)")" "$marker"
check "  with no stale warning" "$(said f2 'Breaking publish lock')" 0

not_the_marker() {
    start=$1 label=$2 json=$3
    marker=$(marker_at "$start")
    fake patch-commit "$marker" "$json"
    check "a released marker $label is not acquired at once" "$(run w1 acquire LOCK_WAIT_SECONDS=120)" 1
    check "  the ref is unchanged" "$(ref)" "$marker"
    at $((start + 1900))
    check "  it is broken only when stale" "$(run t1 acquire)" 0
    check "  after the stale warning" "$(said t1 'Breaking publish lock')" 1
    check "  its taker holds the ref" "$(ref)" "$(sha t1)"
}
not_the_marker 101000 'with a blank last line' '{"message": "apofis publish lock released v1\n\n"}'
not_the_marker 102000 'ending in a carriage return' '{"message": "apofis publish lock released v1\r\n"}'
not_the_marker 103000 'with a trailing space' '{"message": "apofis publish lock released v1 "}'
not_the_marker 104000 'whose parent is not a commit id' '{"parents": [{"sha": "not-a-commit-id"}]}'
not_the_marker 105000 'whose parent is a bare string' '{"parents": ["3333333333333333333333333333333333333333"]}'
not_the_marker 106000 'whose parent has no sha' '{"parents": [{}]}'
not_the_marker 107000 'whose parents are an object, not a list' '{"parents": {"sha": "3333333333333333333333333333333333333333"}}'
not_the_marker 108000 'whose parent sha has another length' '{"parents": [{"sha": "33333333333333333333333333333333333333333"}]}'
not_the_marker 109000 'without a parent' '{"parents": []}'

### A commit whose author date is not the service's form is no lock to break
# Only YYYY-MM-DDTHH:MM:SSZ is read as the date a lock was taken. GNU date parses much else as long ago ("@0",
# "1970-01-01", "Jan 1 1970"), which would hand a malformed commit's ref to the first waiter, and an absent date
# reads as now. Such a commit is waited for like a live lock, a line says so, and the ref is never updated.
bad=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
no_date() {
    start=$1 label=$2 date_text=$3 who=$4
    at "$start"
    fresh
    fake commit "$bad" "publish lock for run $who" "$date_text" - "$tree"
    fake ref locks/publish "$bad" commit
    before=$(calls PATCH)
    check "a lock $label is not taken over" "$(run "$who" acquire LOCK_WAIT_SECONDS=120)" 1
    check "  no update is attempted" "$(calls PATCH)" "$before"
    check "  the ref is unchanged" "$(ref)" "$bad"
    check "  the output calls it neither a released marker nor a lock with a valid author date" \
        "$(said_any "$who" 'neither a released marker nor a lock with a valid author date')" 1
    check "  and never a lock held for some seconds" "$(said "$who" 'Publish lock held by')" 0
}
no_date 120000 'dated @0' '@0' q1
no_date 121000 'dated 1970-01-01' '1970-01-01' q2
no_date 122000 'dated Jan 1 1970' 'Jan 1 1970' q3
no_date 123000 'with an empty date' '' q4
no_date 124000 'dated with an offset, not Z' '2026-12-01T00:00:00+00:00' q5
at 125000
fresh
run n1 acquire > /dev/null
bad=$(sha n1)
fake patch-commit "$bad" '{"author": null}'
before=$(calls PATCH)
check "a lock without an author is not taken over" "$(run q6 acquire LOCK_WAIT_SECONDS=120)" 1
check "  no update is attempted" "$(calls PATCH)" "$before"
check "  the ref is unchanged" "$(ref)" "$bad"
check "  the output calls it neither a released marker nor a lock with a valid author date" \
    "$(said_any q6 'neither a released marker nor a lock with a valid author date')" 1
check "  and never a lock held for some seconds" "$(said q6 'Publish lock held by')" 0
at 126000
fresh
fake commit "$bad" "publish lock for run q7" '1970-01-01T00:00:00Z' - "$tree"
fake ref locks/publish "$bad" commit
check "a lock dated in the service's form is broken when stale, however old" "$(run q7 acquire)" 0
check "  after the stale warning" "$(said q7 'Breaking publish lock')" 1

### A failed read authorizes no takeover
at 60000
fresh
run r0 acquire > /dev/null
at 61900
fake fail GET "git/commits/$(sha r0)" --times 99 --status 500
check "an unreadable holder authorizes no takeover" "$(run r1 acquire LOCK_WAIT_SECONDS=120)" 1
check "  the ref is unchanged" "$(ref)" "$(sha r0)"
fake unfail
fake fail GET git/ref/locks/publish --times 99 --status 503
before=$(calls PATCH)
check "a ref that cannot be read authorizes no takeover" "$(run r2 acquire LOCK_WAIT_SECONDS=120)" 1
check "  and no update is attempted" "$(calls PATCH)" "$before"
check "  the ref is unchanged" "$(ref)" "$(sha r0)"
fake unfail

### A takeover that lands between an old holder's read and its update: for a main holder and a tag holder
race() {
    kind=$1 taken=$2
    at 70000
    fresh
    run "h$kind" acquire "REF_TYPE=$kind" > /dev/null
    at 71900
    fake commit "$taken" "publish lock for run t" "$(now)" "$(sha "h$kind")" "$tree"
    fake hook ANY git/refs/locks/publish "$taken"
    check "$kind: a takeover between the holder's read and its update survives the old holder's release" \
        "$(run "h$kind" release "REF_TYPE=$kind")" 0
    check "  the replacement holder keeps the ref" "$(ref)" "$taken"
    check "$kind: no third holder enters after the replacement" "$(run "u$kind" acquire LOCK_WAIT_SECONDS=120 "REF_TYPE=$kind")" 1
    check "  the replacement still holds it" "$(ref)" "$taken"
    fake unhook
}
race branch 8888888888888888888888888888888888888888
race tag 9999999999999999999999999999999999999999

### Release when there is nothing to release, or when the update fails
at 80000
fresh
before=$(calls ANY)
check "release without a lock held succeeds and changes nothing" "$(run q release)" 0
check "  it makes no call" "$(calls ANY)" "$before"
run p2 acquire > /dev/null
fake fail PATCH git/refs/locks/publish --status 500
check "a failed marker update leaves the lock held and says so" "$(run p2 release)" 1
check "  with an error line" "$(said p2 '^::error::')" 1
check "  and the ref unchanged" "$(ref)" "$(sha p2)"
check "a second release after the failed update succeeds" "$(run p2 release)" 0
at 81000
fresh
run s3 acquire > /dev/null
fake fail GET git/ref/locks/publish --status 503
before=$(calls ANY)
check "a holder that cannot be read is left alone" "$(run s3 release)" 0
check "  after that one read, with no update attempt" "$(calls ANY)" "$((before + 1))"
check "  and the ref unchanged" "$(ref)" "$(sha s3)"
check "a release after a failed read succeeds" "$(run s3 release)" 0
fresh
run unknown acquire > /dev/null
fake hook POST git/commits --then fail GET git/ref/locks/publish --status 503
fake fail PATCH git/refs/locks/publish --status 500
check "an unreadable ref after a failed update is left alone" "$(run unknown release)" 0
check "  ownership is reported as unknown" "$(said unknown 'ownership could not be confirmed')" 1
check "  no change of owner is reported" "$(said unknown 'no longer ours')" 0
check "  the original ref survives the failed update" "$(ref)" "$(sha unknown)"
check "no call ever deleted the lock ref" "$(calls DELETE)" 0

exit "$fail"
