#!/bin/sh
# Usage: release-lock.sh acquire|release
# A repository-wide publish lock: the git ref refs/locks/publish. Creating a ref
# through the API is atomic and fails if it already exists. The ref points to a
# lock commit whose author date records when the lock was taken, so a lock left by
# a crashed run can be broken after LOCK_STALE_SECONDS.
# Every attempt makes a fresh lock commit, so time spent queueing never counts
# against the holder's lease. A stale lock is taken over with a non-forced ref
# update to a child of the stale commit: that is a fast-forward only while the ref
# still points to the stale commit, so two breakers cannot both win.
# The ref is never deleted. release moves it, again by a non-forced fast-forward, to a
# released marker: a commit with the message below and the held lock as its only parent.
# That update succeeds only while the ref still points to the held lock, so a holder that
# was taken over cannot remove the replacement's lock, and no third run slips in behind it.
# acquire takes a ref that points to such a marker at once, by the same update to a child of
# the marker. The marker is recognized by its payload exactly: the message below, or that message ended by the
# single line feed the Git command line gives a commit message (git stripspace adds a missing one), and one
# parent that is a commit id. Any other commit at the ref is an active lock, taken over only when its author
# date, in the service's form YYYY-MM-DDTHH:MM:SSZ, is older than LOCK_STALE_SECONDS. A ref or a commit that
# cannot be read, a marker of another shape and a commit without such a date (GNU date would read much else
# as long ago) never authorize that immediate takeover: they are waited for and named in a warning.
# A job of the workflow from before the marker existed deletes the ref when it releases, so
# none of those may still run when the first user of the marker starts (RELEASING.md).
# acquire writes LOCK_SHA and LOCK_TREE to $GITHUB_ENV; release updates the ref
# only if it still points to that LOCK_SHA.
set -eu
repo="repos/$GITHUB_REPOSITORY"
stale="${LOCK_STALE_SECONDS:-1200}"
wait="${LOCK_WAIT_SECONDS:-2400}"
poll="${LOCK_POLL_SECONDS:-15}"
marker='apofis publish lock released v1'

held() { gh api "$repo/git/ref/locks/publish" --jq .object.sha 2>/dev/null; }

# is_commit_id <text>: true when the text is 40 lower-case hex digits, the id of a commit object.
is_commit_id() { case "${1:-}" in ''|*[!0-9a-f]*) return 1 ;; esac; [ "${#1}" -eq 40 ]; }

# shape_filter: read in one request, for the commit a ref names, one line of three fields: `marker` when its
# message is the marker's (or the marker's ended by one line feed), else `other`; the commit id of its one
# parent, else nothing; its author date when it is a string in the service's form, else nothing. Nothing is
# normalized: the message is compared as it is.
shape_filter=$(printf '
    [ (if .message == "%s" or .message == "%s\\n" then "marker" else "other" end),
      (if (.parents | type) == "array" and (.parents | length) == 1 and (.parents[0] | type) == "object"
           and (.parents[0].sha | type) == "string" and (.parents[0].sha | test("^[0-9a-f]{40}$"))
       then .parents[0].sha else "" end),
      (if (.author | type) == "object" and (.author.date | type) == "string"
           and (.author.date | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$"))
       then .author.date else "" end)
    ] | @tsv' "$marker" "$marker")

# take_over: the non-forced update to $mine, which succeeds only while the ref still names
# the commit $mine was made a child of.
take_over() { gh api -X PATCH "$repo/git/refs/locks/publish" -f sha="$mine" -F force=false > /dev/null 2>&1; }

# make_commit <message> <parent>: a commit over the build's tree, dated now, with <parent> as
# its only parent. Its id is printed.
make_commit() {
    gh api "$repo/git/commits" -f message="$1" -f tree="$tree" -f "parents[]=$2" \
        -f "author[name]=apofis-ci" -f "author[email]=ci@invalid.example" \
        -f "author[date]=$(date -u +%Y-%m-%dT%H:%M:%SZ)" --jq .sha
}

# new_lock <parent>: a lock commit. Recorded before use, so release can clean up even if this
# step is cancelled right after taking the ref; release only touches the ref while it holds
# this sha. The last LOCK_SHA line wins.
new_lock() {
    mine=$(make_commit "publish lock for run $GITHUB_RUN_ID" "$1")
    echo "LOCK_SHA=$mine" >> "$GITHUB_ENV"
}

acquired() { echo "Publish lock acquired ($mine)"; exit 0; }

case "$1" in
acquire)
    tree=$(gh api "$repo/git/commits/$GITHUB_SHA" --jq .tree.sha) || {
        echo "::error::The build commit $GITHUB_SHA cannot be read, so no lock was attempted"
        exit 1
    }
    echo "LOCK_TREE=$tree" >> "$GITHUB_ENV"
    deadline=$(( $(date +%s) + wait ))
    while [ "$(date +%s)" -lt "$deadline" ]; do
        # A ref that can be read and names a commit id, and whose commit can be read, says which of three it is.
        if other=$(held) && is_commit_id "$other" &&
            facts=$(gh api "$repo/git/commits/$other" --jq "$shape_filter"); then
            shape=$(printf '%s\n' "$facts" | cut -f1)
            parent=$(printf '%s\n' "$facts" | cut -f2)
            taken=$(printf '%s\n' "$facts" | cut -f3)
            # A date in the service's form is a moment; the read-back guards against a date GNU date would
            # accept and move (another calendar day). Anything else is no date.
            taken_s=""
            if [ -n "$taken" ] && taken_s=$(date -u -d "$taken" +%s 2>/dev/null) && [ -n "$taken_s" ] &&
                [ "$(date -u -d "@$taken_s" +%Y-%m-%dT%H:%M:%SZ)" = "$taken" ]; then
                age=$(( $(date +%s) - taken_s ))
            else
                taken_s=""
            fi
            if [ "$shape" = marker ] && [ -n "$parent" ]; then
                # A released marker: free at once, whatever its age.
                new_lock "$other"
                take_over && acquired
            elif [ -z "$taken_s" ]; then
                # Neither a released marker nor a lock dated in the service's form: never taken over.
                echo "::warning::The commit $other at refs/locks/publish is neither a released marker nor a lock with a valid author date; not taken over"
            elif [ "$age" -gt "$stale" ]; then
                echo "::warning::Breaking publish lock $other taken $age s ago"
                new_lock "$other"
                take_over && acquired
            else
                echo "Publish lock held by $other for $age s; waiting"
            fi
        else
            # No ref, or none that can be read just now: only the atomic creation is left to try.
            new_lock "$GITHUB_SHA"
            if gh api "$repo/git/refs" -f ref=refs/locks/publish -f sha="$mine" > /dev/null 2>&1; then
                acquired
            fi
        fi
        sleep "$poll"
    done
    echo "::error::Could not acquire the publish lock within $wait s"
    exit 1
    ;;
release)
    [ -n "${LOCK_SHA:-}" ] || { echo "No lock held"; exit 0; }
    if ! other=$(held) || [ -z "$other" ]; then
        echo "::warning::Publish lock could not be read; not updating"
        exit 0
    fi
    if [ "$other" != "$LOCK_SHA" ]; then
        echo "::warning::Publish lock no longer ours; not updating"
        exit 0
    fi
    if [ -z "${LOCK_TREE:-}" ] && ! LOCK_TREE=$(gh api "$repo/git/commits/$LOCK_SHA" --jq .tree.sha); then
        echo "::error::The tree of lock $LOCK_SHA could not be read; the lock stays and can be taken over as stale after $stale s"
        exit 1
    fi
    tree=$LOCK_TREE
    if ! mine=$(make_commit "$marker" "$LOCK_SHA"); then
        echo "::error::The released marker for lock $LOCK_SHA could not be recorded; the lock stays and can be taken over as stale after $stale s"
        exit 1
    fi
    if take_over; then
        echo "Publish lock released ($mine)"
    elif ! other=$(held) || ! is_commit_id "$other"; then
        echo "::warning::Publish lock ownership could not be confirmed after the failed update; not updating again"
    elif [ "$other" = "$LOCK_SHA" ]; then
        echo "::error::Publish lock $LOCK_SHA could not be released; it can be taken over as stale after $stale s"
        exit 1
    else
        echo "::warning::Publish lock no longer ours; not updating"
    fi
    ;;
*)
    echo "usage: $0 acquire|release" >&2
    exit 2
    ;;
esac
