#!/bin/sh
# Usage: release-guards-test.sh <apksigner> <debug apk> [published apk]
# Self-tests of check-release-tag.sh, check-signing-cert.sh and tag-release.sh with
# temporary git repositories, throwaway SSH keys and keystores made here (no key is
# committed), a stub gh and a stub apksigner. Needs git, ssh-keygen, keytool, jq and bash.
# With a published APK it also checks that APK against release/signing-cert.sha256.
set -eu
[ $# -ge 2 ] || { echo "usage: release-guards-test.sh <apksigner> <debug apk> [published apk]" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
apksigner=$1 debug_apk=$2 published=${3:-}
tmp="$(mktemp -d)"
trap 'find "$tmp" -delete' EXIT
mkdir "$tmp/bin"
# Nothing of the host's git or ssh setup takes part: no inherited repository or config
# variables, own global config, own home, no agent.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_COMMON_DIR GIT_CONFIG_PARAMETERS GIT_CONFIG_COUNT GIT_NAMESPACE SSH_AUTH_SOCK
export FAKE="$tmp" HOME="$tmp" GIT_CONFIG_GLOBAL="$tmp/gitconfig" GIT_CONFIG_NOSYSTEM=1 PATH="$tmp/bin:$PATH"

ssh-keygen -q -t ed25519 -N '' -C good -f "$tmp/good"
ssh-keygen -q -t ed25519 -N '' -C wrong -f "$tmp/wrong"
good_fpr=$(ssh-keygen -lf "$tmp/good.pub" | awk '{print $2}')
wrong_fpr=$(ssh-keygen -lf "$tmp/wrong.pub" | awk '{print $2}')
signer() { printf 't@example.com namespaces="git" %s\n' "$(cut -d' ' -f1,2 "$tmp/$1.pub")"; }
cat > "$GIT_CONFIG_GLOBAL" <<END
[user]
	name = T
	email = t@example.com
	signingkey = $tmp/good
[gpg]
	format = ssh
[init]
	defaultBranch = main
[commit]
	gpgsign = false
[advice]
	detachedHead = false
END

# The stub gh answers only `gh run list` with the repository, commit, workflow, branch and
# event tag-release.sh must pass (else it fails), from runs.json; it fails when gh_fail exists.
cat > "$tmp/bin/gh" <<'END'
#!/bin/sh
[ ! -f "$FAKE/gh_fail" ] || { echo "stub gh: HTTP 502" >&2; exit 1; }
[ "$1 $2" = "run list" ] || { echo "stub gh: unhandled $*" >&2; exit 1; }
shift 2; seen=" "; expr=
while [ $# -gt 0 ]; do [ "$1" != --jq ] || expr=$2; seen="$seen$1=$2 "; shift 2; done
for a in --repo="$(cat "$FAKE/repo")" --commit="$(cat "$FAKE/commit")" --workflow=ci.yml --branch=main --event=push; do
    case $seen in *" $a "*) ;; *) echo "stub gh: missing $a" >&2; exit 1 ;; esac
done
exec jq -r "$expr" "$FAKE/runs.json"
END
chmod +x "$tmp/bin/gh"

fail=0
check() {
    if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; sed 's/^/     | /' "$tmp/out"; fail=1; fi
}
# st <command...>: 0 or 1 for the command's success, its output in out.
st() { if "$@" > "$tmp/out" 2>&1; then echo 0; else echo 1; fi; }
# said <text>: 1 when the last command's output contains the text (the reason it stopped).
said() { if grep -qF -- "$1" "$tmp/out"; then echo 1; else echo 0; fi; }

# fresh: a new origin (bare) and clone w: main is c1 then c2 (= main_sha), branch pr holds side.
n=0
fresh() {
    n=$((n + 1)); o="$tmp/o$n.git"; w="$tmp/w$n"
    git init -q --bare "$o"
    git init -q "$w"
    mkdir "$w/release"; signer good > "$w/release/allowed-signers"
    git -C "$w" add release; git -C "$w" commit -q -m c1; c1=$(git -C "$w" rev-parse HEAD)
    git -C "$w" commit -q --allow-empty -m c2; main_sha=$(git -C "$w" rev-parse HEAD)
    git -C "$w" checkout -q -b pr; git -C "$w" commit -q --allow-empty -m side; side=$(git -C "$w" rev-parse HEAD)
    git -C "$w" checkout -q main
    git -C "$w" remote add origin "$o"
    git -C "$w" push -q origin main pr 2> /dev/null
    git -C "$w" fetch -q origin
    printf 'Candidate passed: %s\n' "$main_sha" > "$tmp/ledger"
    printf '%s\n' "$o" > "$tmp/repo"; printf '%s\n' "$main_sha" > "$tmp/commit"
    runs "$(run "$main_sha" main push success)"
    rm -f "$tmp/gh_fail"
}
run() { printf '{"headSha":"%s","headBranch":"%s","event":"%s","status":"completed","conclusion":"%s"}' "$@"; }
runs() { printf '[%s]\n' "$1" > "$tmp/runs.json"; }
origin_tag() { git -C "$o" rev-parse -q --verify "refs/tags/${1:-v0.1.0}" || echo none; }
local_tag() { git -C "$w" rev-parse -q --verify "refs/tags/${1:-v0.1.0}" || echo none; }

### check-release-tag.sh
fresh
guard() { (cd "$w" && sh "$here/check-release-tag.sh" "$@"); }
git -C "$w" tag -s v0.1.0 "$side" -m t
git -C "$w" tag v0.2.0 "$main_sha"
git -C "$w" -c user.signingkey="$tmp/wrong" tag -s v0.3.0 "$main_sha" -m t
git -C "$w" tag -s v0.4.0 "$c1" -m t
git -C "$w" tag -s v0.5.0 "$main_sha" -m t
git -C "$w" tag -s v0.1 "$main_sha" -m t
git -C "$w" tag -s x0.1.0 "$main_sha" -m t
git -C "$w" update-ref refs/tags/v0.1.1 "$(git -C "$w" rev-parse v0.5.0)"
git -C "$w" tag -s v0.6.0 "$c1" -m t
check "guard refuses v0.1" "$(st guard v0.1 "$main_sha")" 1
check "guard refuses x0.1.0" "$(st guard x0.1.0 "$main_sha")" 1
check "guard refuses a commit not on origin/main" "$(st guard v0.1.0 "$side")" 1
check "guard refuses a lightweight tag" "$(st guard v0.2.0 "$main_sha")" 1
check "guard refuses a tag signed by another key" "$(st guard v0.3.0 "$main_sha")" 1
check "guard refuses a tag on another commit than the run's" "$(st guard v0.4.0 "$main_sha")" 1
check "guard refuses v0.1.1 pointing at the signed object of v0.5.0" "$(st guard v0.1.1 "$main_sha")" 1
check "guard accepts a signed vX.Y.Z on a main commit" "$(st guard v0.5.0 "$main_sha")" 0
check "guard accepts a signed vX.Y.Z on an older ancestor of origin/main" "$(st guard v0.6.0 "$c1")" 0
signer wrong >> "$w/release/allowed-signers" # uncommitted: only the working tree trusts it
check "guard refuses a key only in the working tree's allowed-signers" "$(st guard v0.3.0 "$main_sha")" 1

### check-signing-cert.sh
key() { keytool -genkeypair -keystore "$tmp/$1.jks" -storepass password -alias "$1" -keyalg RSA -keysize 2048 -validity 2 -dname "CN=$1" > /dev/null 2>&1; }
digest() { keytool -exportcert -keystore "$tmp/$1.jks" -storepass password -alias "$1" | sha256sum | cut -c1-64; }
key k1; key k2
cp "$debug_apk" "$tmp/one.apk"
"$apksigner" sign --ks "$tmp/k1.jks" --ks-pass pass:password "$tmp/one.apk"
cp "$debug_apk" "$tmp/two.apk"
"$apksigner" sign --v3-signing-enabled false --v4-signing-enabled false \
    --ks "$tmp/k1.jks" --ks-pass pass:password --next-signer --ks "$tmp/k2.jks" --ks-pass pass:password "$tmp/two.apk"
d=$(digest k1) d2=$(digest k2)
printf '%s\n' "$d" > "$tmp/k1.sha256"
case $d in 0*) flip=1 ;; *) flip=0 ;; esac
printf '%s%s\n' "$flip" "${d#?}" > "$tmp/flipped.sha256"
# A verifying APK whose compatibility record is the pinned signer and whose hybrid record is not.
cat > "$tmp/bin/hybrid-apksigner" <<END
#!/bin/sh
printf 'Verifies\nNumber of signers: 1\nV3.0 Signer: certificate SHA-256 digest: $d\nV3.2 Hybrid PQC Signer: certificate SHA-256 digest: $d2\n'
END
chmod +x "$tmp/bin/hybrid-apksigner"
cert() { sh "$here/check-signing-cert.sh" "$apksigner" "$@"; }
check "cert check passes the recorded signer" "$(st cert "$tmp/one.apk" "$tmp/k1.sha256")" 0
check "cert check refuses one hex digit changed" "$(st cert "$tmp/one.apk" "$tmp/flipped.sha256")" 1
check "  at the digest compare" "$(said 'is signed by')" 1
check "cert check refuses two signers (first recorded)" "$(st cert "$tmp/two.apk" "$tmp/k1.sha256")" 1
check "cert check refuses another certificate on a hybrid record" "$(st sh "$here/check-signing-cert.sh" hybrid-apksigner x.apk "$tmp/k1.sha256")" 1
check "  at the digest compare" "$(said 'is signed by')" 1
check "cert check refuses a file apksigner cannot verify" "$(st cert "$tmp/k1.sha256" "$tmp/k1.sha256")" 1
check "cert check refuses the debug APK against the release certificate" "$(st cert "$debug_apk" "$here/../release/signing-cert.sha256")" 1
check "  at the digest compare" "$(said 'is signed by')" 1
for pin in crlf noeol twice nul; do
    case $pin in
    crlf) printf '%s\r\n' "$d" ;;
    noeol) printf '%s' "$d" ;;
    twice) printf '%s\n%s\n' "$d" "$d" ;;
    nul) printf '%s\000\n' "$d" ;;
    esac > "$tmp/$pin.sha256"
    check "cert check refuses a pin file with $pin" "$(st cert "$tmp/one.apk" "$tmp/$pin.sha256")" 1
    check "  at the pin check" "$(said 'must be exactly one line')" 1
done
if [ -n "$published" ]; then
    check "cert check passes the published APK" "$(st cert "$published" "$here/../release/signing-cert.sha256")" 0
fi

### tag-release.sh, read from stdin as RELEASING.md runs it
tagrel() { (cd "$w" && bash -s -- "$@" < "$here/tag-release.sh"); }
# refused <name> [sha]: the run stopped, pushed nothing and created no local tag.
refused() {
    check "$1" "$(st tagrel 0.1.0 "${2:-$main_sha}" "$good_fpr" "$tmp/ledger")" 1
    check "  pushes nothing and creates no local tag" "$(origin_tag) $(local_tag)" "none none"
}

fresh; echo "no candidate yet" > "$tmp/ledger"
refused "tag-release refuses a ledger without a Candidate passed line"
fresh; printf 'Candidate passed: %s\nCandidate passed: %s\n' "$main_sha" "$side" > "$tmp/ledger"
refused "tag-release refuses when the last Candidate passed line names another SHA"
fresh; printf 'Candidate passed: %s \n' "$main_sha" > "$tmp/ledger"
refused "tag-release refuses a Candidate passed line with trailing space"
fresh; printf 'Candidate passed: %s\r\n' "$main_sha" > "$tmp/ledger"
refused "tag-release refuses a Candidate passed line ending in CRLF"
fresh; printf 'Candidate passed: %s\000\n' "$main_sha" > "$tmp/ledger"
refused "tag-release refuses a Candidate passed line with a NUL after the SHA"
fresh
check "tag-release refuses a missing ledger file named want=" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "want=")" 1
check "  pushes nothing and creates no local tag" "$(origin_tag) $(local_tag)" "none none"
fresh
check "tag-release refuses a ledger that is not a regular file" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp")" 1
check "  because it is not a regular file" "$(said "is not a regular file")" 1
check "  pushes nothing and creates no local tag" "$(origin_tag) $(local_tag)" "none none"
fresh; printf 'Candidate passed: %s\n' "$c1" > "$tmp/ledger"; runs "$(run "$c1" main push success)"; printf '%s\n' "$c1" > "$tmp/commit"
refused "tag-release refuses when main on origin is not the SHA" "$c1"
# main moved on origin while this clone's fetch refspec no longer updates its stale origin/main.
fresh; git -C "$w" commit -q --allow-empty -m c3; git -C "$w" push -q origin main; git -C "$w" update-ref refs/remotes/origin/main "$main_sha"
git -C "$w" config remote.origin.fetch +refs/heads/pr:refs/remotes/origin/pr
refused "tag-release refuses when only a stale origin/main names the SHA"
fresh
# Newest first; only the last one is the push run on main for the SHA, and it failed.
runs "$(run "$c1" main push success),$(run "$main_sha" main pull_request success),$(run "$main_sha" v0.1.0 push success),$(run "$main_sha" main push failure)"
refused "tag-release refuses without a green push run on main for the SHA"
fresh; touch "$tmp/gh_fail"
refused "tag-release refuses when gh fails"
fresh; git init -q --bare "$tmp/elsewhere$n.git"; git -C "$w" config remote.origin.pushurl "$tmp/elsewhere$n.git"
refused "tag-release refuses when origin's push URL is another repository"
check "  and that repository gains no tag" "$(git -C "$tmp/elsewhere$n.git" for-each-ref refs/tags)" ""

fresh; git -C "$w" tag -s v0.1.0 "$c1" -m t
check "tag-release refuses an existing tag on another commit" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag)" none
check "  and leaves the tag where it was" "$(git -C "$w" rev-parse 'v0.1.0^{commit}')" "$c1"

fresh; git -C "$w" tag v0.1.0 "$main_sha"
check "tag-release refuses an existing lightweight tag" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag)" none

fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m t; git -C "$w" update-ref refs/tags/v0.1.1 "$(local_tag)"
check "tag-release refuses v0.1.1 pointing at the signed object of v0.1.0" "$(st tagrel 0.1.1 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag v0.1.1)" none

fresh; signer wrong >> "$w/release/allowed-signers"; git -C "$w" config user.signingkey "$tmp/wrong"
check "tag-release refuses a key only in the working tree's allowed-signers" "$(st tagrel 0.1.0 "$main_sha" "$wrong_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag)" none

fresh
check "tag-release refuses a signature whose fingerprint is not the expected one" "$(st tagrel 0.1.0 "$main_sha" "$wrong_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag)" none

fresh; git -C "$w" tag -s v0.1.0 "$c1" -m t; git -C "$w" push -q origin v0.1.0; git -C "$w" tag -d v0.1.0 > /dev/null; bad=$(origin_tag)
check "tag-release refuses a wrong tag that exists only on origin" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and origin keeps it unchanged" "$(origin_tag)" "$bad"

fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m t; git -C "$w" push -q origin v0.1.0; git -C "$w" tag -d v0.1.0 > /dev/null; good=$(origin_tag)
check "tag-release accepts a right tag that exists only on origin" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  and creates nothing new" "$(origin_tag) $(local_tag)" "$good none"

fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m t; git -C "$w" push -q origin v0.1.0; git -C "$w" tag -d v0.1.0 > /dev/null; good=$(origin_tag)
git -C "$w" tag -s v0.1.0 "$main_sha" -m "another object"; mine=$(local_tag)
check "tag-release refuses a different local tag when origin holds the right one" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and leaves both unchanged" "$(origin_tag) $(local_tag)" "$good $mine"

fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m t; before=$(local_tag); printf 'Candidate passed: %s' "$main_sha" > "$tmp/ledger"
check "tag-release accepts an existing tag at the SHA (ledger without a final newline)" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  and pushes that tag, not a new one" "$(origin_tag)" "$before"

fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m t; before=$(local_tag); git -C "$w" update-ref "refs/heads/$before" "$c1"
check "tag-release pushes the verified object despite a ref named like its id" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  origin holds that object" "$(origin_tag)" "$before"

fresh; git -C "$w" config fetch.prune true; git -C "$w" config fetch.pruneTags true
git -C "$w" tag -s v0.1.0 "$main_sha" -m t; before=$(local_tag); git -C "$w" tag -a other "$c1" -m o; other=$(local_tag other)
check "tag-release with fetch pruning on reuses the local-only tag" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  origin holds that object" "$(origin_tag)" "$before"
check "  and the unrelated local tag is still there" "$(local_tag other)" "$other"

# An unsigned v0.1.0 replaced, for local reads only, by a signed object of the same name.
fresh; git -C "$w" tag -s v0.1.0 "$main_sha" -m good; signed=$(local_tag); git -C "$w" tag -d v0.1.0 > /dev/null
git -C "$w" tag -a v0.1.0 "$main_sha" -m unsigned; git -C "$w" replace "$(local_tag)" "$signed"
check "tag-release checks the object itself, not its replacement" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and pushes nothing" "$(origin_tag)" none

# origin accepts the push, then drops the tag: the read-back must not confirm it.
fresh; printf '#!/bin/sh\ngit update-ref -d refs/tags/v0.1.0\n' > "$o/hooks/post-receive"; chmod +x "$o/hooks/post-receive"
check "tag-release does not confirm a push origin does not hold" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 1
check "  and says so" "$(said 'failed or was not confirmed')" 1

# With push.followTags on and an unrelated annotated tag on a main ancestor.
fresh; git -C "$w" config push.followTags true; git -C "$w" tag -a other "$c1" -m o
check "tag-release creates, verifies and pushes a new tag" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  annotated" "$(git -C "$o" cat-file -t refs/tags/v0.1.0)" tag
check "  on the SHA" "$(git -C "$o" rev-parse 'refs/tags/v0.1.0^{commit}')" "$main_sha"
check "  and origin holds exactly that one tag" "$(git -C "$o" for-each-ref --format='%(refname) %(objectname)' refs/tags)" "refs/tags/v0.1.0 $(local_tag)"
pushed=$(origin_tag)
check "tag-release run again stops without a change" "$(st tagrel 0.1.0 "$main_sha" "$good_fpr" "$tmp/ledger")" 0
check "  origin keeps the same tag" "$(origin_tag)" "$pushed"

### check-server-pin.sh
pin_n=0
pin_cases=0
pin_writable_cases=0
pin_error_cases=0
pin_lines() {
    pin_target=$1
    shift
    printf '%s\n' "$@" > "$pin_target"
}
pin_fresh() {
    pin_n=$((pin_n + 1)); p="$tmp/pin$pin_n"
    git init -q "$p"
    mkdir -p "$p/app/src/main/res/values" "$p/server/apofis-media" \
        "$p/app/src/main/kotlin/xyz/rycerz/apofis/media"
    pin_xml="$p/app/src/main/res/values/strings.xml"
    pin_manifest="$p/server/apofis-media/plugin.yaml"
    pin_init="$p/server/apofis-media/__init__.py"
    pin_core="$p/server/apofis-media/media_core.py"
    pin_kotlin="$p/app/src/main/kotlin/xyz/rycerz/apofis/media/AddonStatus.kt"
    pin_lines "$pin_xml" '<resources>' \
        '    <string name="settings_source_url" translatable="false">https://github.com/knightdave/apofis</string>' \
        '</resources>'
    pin_lines "$pin_manifest" 'name: apofis-media' 'version: 1.0.0' 'kind: standalone'
    pin_lines "$pin_init" 'def register(ctx):' '    pass'
    pin_lines "$pin_core" 'PROTOCOL = 1'
    pin_lines "$pin_kotlin" 'package xyz.rycerz.apofis.media' '' \
        'import xyz.rycerz.apofis.images.ImageFormat' '' \
        '/** The protocol this app speaks. */' 'const val APP_PROTOCOL = 1' '' \
        '/** The status of the add-on. */' 'enum class AddonStatus { READY, ERROR }' \
        'data class AddonLimits(val format: ImageFormat)'
    git -C "$p" add -A; git -C "$p" commit -q -m 'valid pin inputs'
    pin_other=$(git -C "$p" rev-parse HEAD)
    git -C "$p" commit -q --allow-empty -m 'same inputs at HEAD'
    pin_sha=$(git -C "$p" rev-parse HEAD)
    pin_repo=knightdave/apofis
    pin_env="$tmp/pin$pin_n.env"; : > "$pin_env"
    pin_unfinished=0
    pin_env_absent=0
    pin_path=$PATH
}
pin_commit() {
    git -C "$p" add -A; git -C "$p" commit -q -m "$1"
    pin_sha=$(git -C "$p" rev-parse HEAD)
}
pin_run() {
    (cd "$p" && PATH="$pin_path" APOFIS_COMMIT=inherited GITHUB_REPOSITORY="$pin_repo" \
        GITHUB_SHA="$pin_sha" GITHUB_ENV="$pin_env" "$here/check-server-pin.sh")
}
pin_unset() {
    (cd "$p" && env -u GITHUB_ENV PATH="$pin_path" APOFIS_COMMIT=inherited \
        GITHUB_REPOSITORY="$pin_repo" GITHUB_SHA="$pin_sha" "$here/check-server-pin.sh")
}
pin_snapshot() {
    if [ "$pin_env_absent" = 1 ]; then
        : > "$tmp/pin-before"
    else
        command cp "$pin_env" "$tmp/pin-before"
    fi
}
pin_expected() {
    command cp "$tmp/pin-before" "$tmp/pin-expected"
    if [ "$pin_unfinished" = 1 ]; then printf '\n' >> "$tmp/pin-expected"; fi
    printf 'APOFIS_COMMIT=%s\n' "$1" >> "$tmp/pin-expected"
    if cmp -s "$tmp/pin-expected" "$pin_env"; then echo 0; else echo 1; fi
}
pin_output() {
    printf '%s\n' "$1" > "$tmp/pin-expected-out"
    if cmp -s "$tmp/pin-expected-out" "$tmp/out"; then echo 0; else echo 1; fi
}
pin_good() {
    pin_cases=$((pin_cases + 1)); pin_writable_cases=$((pin_writable_cases + 1))
    pin_snapshot
    check "$1" "$(st pin_run)" 0
    check "  $1: whole env file" "$(pin_expected "$pin_sha")" 0
    check "  $1: complete output" "$(pin_output "::notice::APOFIS_COMMIT pinned to $pin_sha")" 0
}
pin_bad() {
    pin_cases=$((pin_cases + 1)); pin_writable_cases=$((pin_writable_cases + 1))
    pin_snapshot
    check "$1" "$(st "${3:-pin_run}")" 0
    check "  $1: whole env file" "$(pin_expected "")" 0
    check "  $1: complete output" \
        "$(pin_output "::warning::APOFIS_COMMIT cleared: $2")" 0
}
pin_error() {
    pin_cases=$((pin_cases + 1)); pin_error_cases=$((pin_error_cases + 1))
    check "$1" "$(st "$2")" 1
    check "  $1: complete output" \
        "$(pin_output "::error::APOFIS_COMMIT could not be written")" 0
}
pin_bom() { sed -i '1s/^/\xef\xbb\xbf/' "$1"; }
# Every argument is recorded with a NUL byte after it, so an argument holding a line feed
# stays one record.
pin_recording_git() {
    pin_stub="$tmp/pin-git-$pin_n"; mkdir "$pin_stub"
    pin_real_git=$(command -v git)
    pin_git_log="$tmp/pin-git-log-$pin_n"
    cat > "$pin_stub/git" <<END
#!/bin/sh
for argument; do printf '%s\0' "\$argument" >> "$pin_git_log"; done
exec "$pin_real_git" "\$@"
END
    chmod +x "$pin_stub/git"
    pin_path="$pin_stub:$PATH"
}
# 1 when a recorded argument holds the candidate SHA. A call that leaves it out is allowed.
pin_git_carries_candidate() {
    [ -e "$pin_git_log" ] || { echo 0; return; }
    if bash -c 'carry=1; while IFS= read -r -d "" argument; do
            case $argument in *"$1"*) carry=0; break ;; esac
        done; exit "$carry"' pin "$pin_sha" < "$pin_git_log"; then echo 1; else echo 0; fi
}

pin_fresh
pin_good "pin: canonical repository and HEAD with real-shape fixtures"

# The runner of the two old-pin cases: the inherited variable holds the fixture's old pin, a
# valid 40-character SHA, as the environment of a run after an earlier release holds it.
pin_run_old_pin() {
    (cd "$p" && PATH="$pin_path" APOFIS_COMMIT="$pin_other" GITHUB_REPOSITORY="$pin_repo" \
        GITHUB_SHA="$pin_sha" GITHUB_ENV="$pin_env" "$here/check-server-pin.sh")
}
pin_fresh; pin_repo=example/apofis
printf 'APOFIS_COMMIT=%s\n' "$pin_other" > "$pin_env"
pin_bad "pin: wrong repository with exported and recorded old pin" "repository check failed" pin_run_old_pin

pin_fresh; pin_repo=example/apofis
printf 'APOFIS_COMMIT=%s\nOTHER=one' "$pin_other" > "$pin_env"
pin_unfinished=1
pin_bad "pin: wrong repository, inherited old pin and unfinished OTHER record" "repository check failed" \
    pin_run_old_pin

pin_fresh; pin_sha=$pin_other
pin_bad "pin: other valid commit with identical tree is not HEAD" "HEAD check failed"

pin_fresh; pin_recording_git; pin_sha=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
pin_bad "pin: uppercase SHA" "SHA syntax check failed"
check "  pin: uppercase SHA never reaches Git" "$(pin_git_carries_candidate)" 0
pin_fresh; pin_recording_git; pin_sha=HEAD
pin_bad "pin: symbolic HEAD as candidate SHA" "SHA syntax check failed"
check "  pin: symbolic HEAD never reaches Git" "$(pin_git_carries_candidate)" 0
pin_fresh; pin_recording_git
pin_sha="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
"
pin_bad "pin: forty characters containing a newline" "SHA syntax check failed"
check "  pin: newline SHA never reaches Git" "$(pin_git_carries_candidate)" 0
pin_fresh; pin_recording_git; pin_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaag
pin_bad "pin: forty characters containing a nonhex character" "SHA syntax check failed"
check "  pin: nonhex SHA never reaches Git" "$(pin_git_carries_candidate)" 0

pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 2'
pin_good "pin: working copy dirtied only: core"
pin_fresh; pin_lines "$pin_xml" '<resources></resources>'
pin_good "pin: working copy dirtied only: XML"
pin_fresh; pin_lines "$pin_manifest" 'name: wrong'
pin_good "pin: working copy dirtied only: manifest"
pin_fresh; pin_lines "$pin_init" 'def other(ctx):' '    pass'
pin_good "pin: working copy dirtied only: init"
pin_fresh; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 2'
pin_good "pin: working copy dirtied only: Kotlin"

pin_fresh; git -C "$p" rm -q --cached server/apofis-media/__init__.py
git -C "$p" commit -q -m 'entry point absent at the commit'
pin_sha=$(git -C "$p" rev-parse HEAD)
pin_bad "pin: missing committed init with valid working copy" "register check failed"
# The link text is the register prefix itself, so only the entry's mode refuses the file.
pin_fresh; command rm "$pin_init"; ln -s 'def register(ctx' "$pin_init"; pin_commit 'init is a symlink'
pin_bad "pin: init path is a symlink" "register check failed"

pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 2'; pin_commit 'unequal original head'
git -C "$p" replace "$pin_sha" "$pin_other"
pin_bad "pin: replacement ref cannot substitute an older matching tree" "protocol check failed"

# The failure goes into the show of the XML blob. The subcommand is looked up among the
# arguments, so global options before it do not hide it; the real Git writes the valid bytes.
pin_fresh; pin_stub="$tmp/pin-show-$pin_n"; mkdir "$pin_stub"
pin_real_git=$(command -v git)
pin_show_injected="$tmp/pin-show-injected-$pin_n"
cat > "$pin_stub/git" <<END
#!/bin/sh
show=
for argument; do
    [ "\$argument" = show ] && show=1
    if [ -n "\$show" ]; then
        case \$argument in *:app/src/main/res/values/strings.xml)
            : > "$pin_show_injected"
            "$pin_real_git" "\$@"
            exit 1 ;;
        esac
    fi
done
exec "$pin_real_git" "\$@"
END
chmod +x "$pin_stub/git"; pin_path="$pin_stub:$PATH"
pin_bad "pin: Git producer emits valid XML bytes then exits nonzero" "settings_source_url check failed"
check "  pin: Git producer emits valid XML bytes then exits nonzero: the failure was injected" \
    "$(if [ -e "$pin_show_injected" ]; then echo 1; else echo 0; fi)" 1

pin_fresh; pin_stub="$tmp/pin-python-$pin_n"; mkdir "$pin_stub"
# The stand-in is noisy: it prints a line to standard output before it fails.
printf '#!/bin/sh\necho checker noise\nexit 127\n' > "$pin_stub/python3"; chmod +x "$pin_stub/python3"
pin_path="$pin_stub:$PATH"
pin_bad "pin: isolated checker unavailable on otherwise valid inputs" "settings_source_url check failed"
# The stand-in is noisy where a check takes only a status. The script calls the interpreter as
# python3 -I - <selector> ..., so on each of the three status-only selectors the stand-in prints
# a line to standard output, then runs the real interpreter with the same arguments and
# standard input. The two selectors that return digits get the real interpreter alone.
pin_fresh; pin_stub="$tmp/pin-python-noise-$pin_n"; mkdir "$pin_stub"
pin_real_python=$(command -v python3)
cat > "$pin_stub/python3" <<END
#!/bin/sh
case \$3 in url|manifest|register) echo checker noise ;; esac
exec "$pin_real_python" "\$@"
END
chmod +x "$pin_stub/python3"; pin_path="$pin_stub:$PATH"
pin_good "pin: isolated checker prints a noise line before each status-only selector"

# A local partial clone: its trees are there and its blobs are promised by a promisor remote
# that is a recording helper failing every request, so a lazy fetch shows in the helper's log.
pin_partial_clone() {
    c="$tmp/pin-partial-$pin_n"
    git -C "$p" config uploadpack.allowFilter true
    git clone -q --filter=blob:none --no-local --no-checkout "$p" "$c"
    git -C "$c" config remote.origin.url "pin-record::$p"
    pin_helper="$tmp/pin-helper-$pin_n"; mkdir "$pin_helper"
    pin_helper_log="$tmp/pin-helper-log-$pin_n"
    cat > "$pin_helper/git-remote-pin-record" <<END
#!/bin/sh
printf '%s\n' "\$*" >> "$pin_helper_log"
exit 1
END
    chmod +x "$pin_helper/git-remote-pin-record"
    pin_path="$pin_helper:$PATH"
    p="$c"
}
pin_helper_called() { if [ -e "$pin_helper_log" ]; then echo 1; else echo 0; fi; }

# The probe forbids its own transport, so learning that the blob is absent cannot fetch it.
pin_fresh; pin_partial_clone
check "pin: partial clone: the blob the URL check reads is promised, not held" \
    "$(st git -C "$p" -c protocol.allow=never cat-file -e "$(git -C "$p" rev-parse "$pin_sha:app/src/main/res/values/strings.xml")")" 1
pin_bad "pin: partial clone whose blob is missing" "settings_source_url check failed"
check "  pin: partial clone whose blob is missing: the remote helper was not invoked" "$(pin_helper_called)" 0

# A Git that ignores GIT_NO_LAZY_FETCH has only the forbidden transports between the script and
# the remote. This stand-in drops the variable, as such a Git does, so that is what runs here.
pin_fresh; pin_partial_clone
pin_stub="$tmp/pin-git-old-$pin_n"; mkdir "$pin_stub"
pin_real_git=$(command -v git)
printf '#!/bin/sh\nexec env -u GIT_NO_LAZY_FETCH "%s" "$@"\n' "$pin_real_git" > "$pin_stub/git"
chmod +x "$pin_stub/git"; pin_path="$pin_stub:$pin_path"
pin_bad "pin: partial clone whose blob is missing under a Git that ignores the lazy-fetch setting" \
    "settings_source_url check failed"
check "  pin: partial clone under a Git that ignores the lazy-fetch setting: the remote helper was not invoked" \
    "$(pin_helper_called)" 0

pin_xml_reject() {
    pin_fresh
    case $1 in
    wrong)
        pin_lines "$pin_xml" '<resources>' \
            '    <string name="settings_source_url" translatable="false">https://github.com/example/apofis</string>' \
            '</resources>' ;;
    comment)
        pin_lines "$pin_xml" '<resources>' '<!--' \
            '<string name="settings_source_url" translatable="false">https://github.com/knightdave/apofis</string>' \
            '-->' '</resources>' ;;
    commented_wrong)
        pin_lines "$pin_xml" '<resources>' \
            '<!-- <string name="settings_source_url" translatable="false">https://github.com/knightdave/apofis</string> -->' \
            '<string translatable="false" name="settings_source_url">https://github.com/example/apofis</string>' \
            '</resources>' ;;
    empty_duplicate)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' \
            '<string name="settings_source_url"></string>' '</resources>' ;;
    same_line)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string><string name="settings_source_url">https://github.com/example/apofis</string>' \
            '</resources>' ;;
    # The canonical string and the same-name item are both direct children, so a count over
    # string elements alone misses the competitor.
    typed_item)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' \
            '<item name="settings_source_url" type="string">https://github.com/knightdave/apofis</item>' \
            '</resources>' ;;
    sole_item)
        pin_lines "$pin_xml" '<resources>' \
            '<item name="settings_source_url" type="string">https://github.com/knightdave/apofis</item>' \
            '</resources>' ;;
    # The canonical text comes first and an empty child follows it, so only the child rule fails.
    child_markup)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis<b/></string>' \
            '</resources>' ;;
    child_text)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/<b>knightdave/apofis</b></string>' \
            '</resources>' ;;
    product)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">@product:string/settings_source_url</string>' '</resources>' ;;
    malformed)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' ;;
    doctype)
        pin_lines "$pin_xml" '<!DOCTYPE resources>' '<resources>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' '</resources>' ;;
    whitespace)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url"> https://github.com/knightdave/apofis </string>' '</resources>' ;;
    nested)
        pin_lines "$pin_xml" '<resources>' '<group>' \
            '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' \
            '</group>' '</resources>' ;;
    extra_attribute)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url" product="phone">https://github.com/knightdave/apofis</string>' \
            '</resources>' ;;
    bad_translatable)
        pin_lines "$pin_xml" '<resources>' \
            '<string name="settings_source_url" translatable="yes">https://github.com/knightdave/apofis</string>' \
            '</resources>' ;;
    namespaced)
        pin_lines "$pin_xml" '<resources xmlns:android="urn:android">' \
            '<android:string name="settings_source_url">https://github.com/knightdave/apofis</android:string>' \
            '</resources>' ;;
    esac
    pin_commit "XML $1"
    pin_bad "pin: XML: $2" "settings_source_url check failed"
}
pin_xml_reject wrong 'wrong URL'
pin_xml_reject comment 'sole canonical line inside multiline XML comment'
pin_xml_reject commented_wrong 'commented canonical plus live wrong URL with reordered attributes'
pin_xml_reject empty_duplicate 'second empty string'
pin_xml_reject same_line 'two elements on one line'
pin_xml_reject typed_item 'competing typed item'
pin_xml_reject sole_item 'typed item alone'
pin_xml_reject child_markup 'child markup'
pin_xml_reject child_text 'descendant text inside child markup'
pin_xml_reject product 'product-qualified URL'
pin_xml_reject malformed 'malformed XML'
pin_xml_reject doctype 'DOCTYPE'
pin_xml_reject whitespace 'whitespace around URL is not stripped'
pin_xml_reject nested 'matching string is not a direct child'
pin_xml_reject extra_attribute 'unexpected attribute'
pin_xml_reject bad_translatable 'invalid translatable value'
pin_xml_reject namespaced 'namespaced string is not unqualified'

pin_fresh; pin_lines "$pin_xml" '<resources>' \
    '<string translatable="false" name="settings_source_url">https://github.com/knightdave/apofis</string>' \
    '</resources>'; pin_commit 'reordered XML attributes'
pin_good "pin: XML reordered attributes"
pin_fresh; pin_lines "$pin_xml" '<resources>' '<string' 'name="settings_source_url"' \
    'translatable="false"' '>https://github.com/knightdave/apofis</string>' '</resources>'
pin_commit 'XML attributes split over lines'
pin_good "pin: XML attributes split over lines"
pin_fresh; pin_lines "$pin_xml" '<resources>' \
    '<!-- <string name="settings_source_url">https://github.com/example/apofis</string> -->' \
    '<string name="settings_source_url">https://github.com/knightdave/apofis</string>' '</resources>'
pin_commit 'stale commented XML example'
pin_good "pin: commented stale example plus one live canonical value"

pin_fresh; pin_lines "$pin_manifest" 'kind: standalone'; pin_commit 'manifest without name'
pin_bad "pin: missing manifest name" "plugin manifest check failed"
pin_fresh; pin_lines "$pin_manifest" 'name: apofis-media'; pin_commit 'manifest without kind'
pin_bad "pin: missing manifest kind" "plugin manifest check failed"
pin_fresh; pin_lines "$pin_manifest" '  name: apofis-media' 'kind: standalone'; pin_commit 'indented name'
pin_bad "pin: indented required manifest key" "plugin manifest check failed"
pin_fresh; pin_lines "$pin_manifest" 'name: apofis-media' '# kind: standalone'; pin_commit 'commented kind'
pin_bad "pin: commented required manifest key" "plugin manifest check failed"
pin_fresh; pin_lines "$pin_init" 'def other(ctx):' '    pass'; pin_commit 'no register prefix'
pin_bad "pin: missing register prefix" "register check failed"
pin_fresh; pin_lines "$pin_init" 'class Entry:' '    def register(ctx):' '        pass'; pin_commit 'indented register'
pin_bad "pin: only an indented register method" "register check failed"

pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 0'; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 0'
pin_commit 'equal zero protocols'
pin_good "pin: equal zero protocol values"
pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 420'; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 420'
pin_commit 'equal multi-digit protocols'
pin_good "pin: equal multi-digit protocol values"
# The example line sits in the module docstring, which comes first; the live assignment follows.
pin_fresh; pin_lines "$pin_core" '"""' 'PROTOCOL = 1' '"""' 'PROTOCOL = 1'; pin_commit 'docstring example'
pin_good "pin: matching declarations and an exact example line in a Python docstring"
pin_fresh; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1'; pin_commit 'minimal Kotlin file'
pin_good "pin: minimal declaration-only Kotlin fixture"
pin_fresh; pin_lines "$pin_kotlin" '// const val APP_PROTOCOL = 9 is only an example' \
    'const val APP_PROTOCOL = 1'; pin_commit 'single-line header comment'
pin_good "pin: single-line Kotlin header comment containing a declaration example"

pin_python_reject() {
    pin_fresh
    case $1 in
    two) pin_lines "$pin_core" 'PROTOCOL = 1' 'PROTOCOL = 1' ;;
    function) pin_lines "$pin_core" 'PROTOCOL = 1' 'def f():' '    PROTOCOL = 2' ;;
    typed) pin_lines "$pin_core" 'PROTOCOL = 1' 'PROTOCOL: int = 2' ;;
    augmented) pin_lines "$pin_core" 'PROTOCOL = 1' 'PROTOCOL += 1' ;;
    chained) pin_lines "$pin_core" 'PROTOCOL = 1' 'OTHER = PROTOCOL = 2' ;;
    tuple) pin_lines "$pin_core" 'PROTOCOL = 1' 'PROTOCOL, OTHER = 2, 0' ;;
    multiline_target) pin_lines "$pin_core" 'PROTOCOL = 1' '(' '    PROTOCOL,' '    OTHER,' ') = (2, 0)' ;;
    for_target) pin_lines "$pin_core" 'PROTOCOL = 1' 'for PROTOCOL in (2,):' '    pass' ;;
    import_alias) pin_lines "$pin_core" 'PROTOCOL = 1' 'import math as PROTOCOL' ;;
    deletion) pin_lines "$pin_core" 'PROTOCOL = 1' 'del PROTOCOL' ;;
    top_level_indented) pin_lines "$pin_core" '    PROTOCOL = 1' ;;
    indented_suite) pin_lines "$pin_core" 'if True:' '    PROTOCOL = 1' ;;
    # The backslash joins the header and the next physical line, so the assignment lies inside
    # the suite and still starts at column zero of a line of its own.
    continued_suite) pin_lines "$pin_core" "if True: \\" 'PROTOCOL = 1' ;;
    trailing) pin_lines "$pin_core" 'PROTOCOL = 1 # x' ;;
    docstring) pin_lines "$pin_core" '"""' 'PROTOCOL = 1' '"""' ;;
    read_only) pin_lines "$pin_core" 'PROTOCOL = 1' 'OTHER = PROTOCOL' ;;
    star) pin_lines "$pin_core" 'PROTOCOL = 1' 'from math import *' ;;
    cookie) pin_lines "$pin_core" '# coding: latin-1' 'PROTOCOL = 1' ;;
    leading_zero) pin_lines "$pin_core" 'PROTOCOL = 01' ;;
    trailing_space) pin_lines "$pin_core" 'PROTOCOL = 1 ' ;;
    esac
    pin_commit "Python $1"
    pin_bad "pin: Python declaration: $2" "protocol check failed"
}
pin_python_reject two 'two plain declarations'
pin_python_reject function 'valid plus indented assignment in a function'
pin_python_reject typed 'valid plus typed assignment'
pin_python_reject augmented 'valid plus augmented assignment'
pin_python_reject chained 'valid plus chained assignment'
pin_python_reject tuple 'valid plus tuple assignment'
pin_python_reject multiline_target 'valid plus multiline target'
pin_python_reject for_target 'valid plus for target'
pin_python_reject import_alias 'valid plus import alias'
pin_python_reject deletion 'valid plus deletion'
pin_python_reject top_level_indented 'sole top-level indented declaration'
pin_python_reject indented_suite 'sole Python line indented in a suite'
pin_python_reject continued_suite 'sole Python line at column zero on a line continued from a suite header'
pin_python_reject trailing 'trailing comment'
pin_python_reject docstring 'sole match in a docstring'
pin_python_reject read_only 'second Python read only'
pin_python_reject star 'star import'
pin_python_reject cookie 'source cookie selecting another encoding'
pin_python_reject leading_zero 'leading zero'
pin_python_reject trailing_space 'trailing space'

pin_kotlin_reject() {
    pin_fresh
    case $1 in
    two) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'const val APP_PROTOCOL = 1' ;;
    trailing) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1 // x' ;;
    indented_copy) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' '    const val APP_PROTOCOL = 2' ;;
    nested_typed) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'object Other {' \
        '    const val APP_PROTOCOL: Int = 2' '}' ;;
    nested_uninitialized) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'interface Other {' \
        '    val APP_PROTOCOL: Int' '}' ;;
    nested_delegated) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'object Other {' \
        '    val APP_PROTOCOL by lazy { 2 }' '}' ;;
    nested_plain) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'object Other {' \
        '    val APP_PROTOCOL = 2' '}' ;;
    block_comment) pin_lines "$pin_kotlin" '/*' 'const val APP_PROTOCOL = 1' '*/' ;;
    nested_comment) pin_lines "$pin_kotlin" '/*/*/' 'const val APP_PROTOCOL = 1' '// */ */' ;;
    raw_string) pin_lines "$pin_kotlin" 'val text = """' 'const val APP_PROTOCOL = 1' '"""' ;;
    # A declaration at column zero follows the member, so the boundary after the constant holds
    # and only the header rule refuses the file.
    object_member) pin_lines "$pin_kotlin" 'object Other {' 'const val APP_PROTOCOL = 1' 'val next = 0' '}' ;;
    continuation) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' '    + 0' ;;
    earlier_declaration) pin_lines "$pin_kotlin" 'val OTHER = 0' 'const val APP_PROTOCOL = 1' ;;
    multiline_kdoc) pin_lines "$pin_kotlin" '/**' ' * Documentation.' ' */' 'const val APP_PROTOCOL = 1' ;;
    suffix_comment) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'enum class Other { READY }' \
        '// APP_PROTOCOL is mentioned again' ;;
    longer_identifier) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1' 'enum class Other { READY }' \
        'val OTHER_APP_PROTOCOL_NAME = 2' ;;
    typed) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL: Int = 1' ;;
    leading_zero) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 01' ;;
    trailing_space) pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 1 ' ;;
    esac
    pin_commit "Kotlin $1"
    pin_bad "pin: Kotlin declaration: $2" "protocol check failed"
}
pin_kotlin_reject two 'two plain declarations'
pin_kotlin_reject trailing 'trailing comment'
pin_kotlin_reject indented_copy 'valid plus indented copy'
pin_kotlin_reject nested_typed 'valid plus nested typed property'
pin_kotlin_reject nested_uninitialized 'valid plus nested uninitialized property'
pin_kotlin_reject nested_delegated 'valid plus nested delegated property'
pin_kotlin_reject nested_plain 'valid plus indented val assignment'
pin_kotlin_reject block_comment 'constant only in multiline block comment'
pin_kotlin_reject nested_comment 'balanced nested comment hides the only constant'
pin_kotlin_reject raw_string 'constant only in raw string'
pin_kotlin_reject object_member 'unindented inside object'
pin_kotlin_reject continuation 'multiline initializer continuation'
pin_kotlin_reject earlier_declaration 'unrelated valid declaration before constant'
pin_kotlin_reject multiline_kdoc 'multiline KDoc before constant'
pin_kotlin_reject suffix_comment 'second mention in suffix comment'
pin_kotlin_reject longer_identifier 'second mention in longer identifier'
pin_kotlin_reject typed 'typed sole declaration'
pin_kotlin_reject leading_zero 'leading zero'
pin_kotlin_reject trailing_space 'trailing space'

pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 2'; pin_commit 'unequal protocols'
pin_bad "pin: unequal canonical protocol numbers" "protocol check failed"
pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 00'; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 00'
pin_commit 'double zero protocols'
pin_bad "pin: 00 in both protocol declarations" "protocol check failed"
# Python accepts 00 as a literal for zero: only its spelling rule keeps it from a canonical 0.
pin_fresh; pin_lines "$pin_core" 'PROTOCOL = 00'; pin_lines "$pin_kotlin" 'const val APP_PROTOCOL = 0'
pin_commit 'Python double zero against a canonical Kotlin zero'
pin_bad "pin: Python double zero against a canonical Kotlin zero" "protocol check failed"

pin_fresh; sed -i 's/$/\r/' "$pin_xml" "$pin_manifest" "$pin_init" "$pin_core" "$pin_kotlin"
pin_commit 'CRLF across all five'
pin_good "pin: CRLF across all five files"
pin_fresh; pin_bom "$pin_manifest"; pin_commit 'BOM on manifest'
pin_good "pin: initial BOM on manifest"
pin_fresh; pin_bom "$pin_xml"; pin_commit 'BOM on XML'
pin_good "pin: initial UTF-8 BOM on XML"
pin_fresh; pin_bom "$pin_init"; pin_commit 'BOM on init'
pin_good "pin: initial UTF-8 BOM on init"
pin_fresh; pin_bom "$pin_core"; pin_commit 'BOM on core'
pin_good "pin: initial UTF-8 BOM on core"
pin_fresh; pin_bom "$pin_kotlin"; pin_commit 'BOM on Kotlin'
pin_good "pin: initial UTF-8 BOM on Kotlin"

pin_fresh; printf 'name: apofis-media\nkind: standalone' > "$pin_manifest"; pin_commit 'unterminated manifest marker'
pin_good "pin: manifest marker on final unterminated source line"
pin_fresh; printf 'def register(ctx' > "$pin_init"; pin_commit 'unterminated register marker'
pin_good "pin: register marker on final unterminated source line"
pin_fresh; printf 'PROTOCOL = 1' > "$pin_core"; pin_commit 'unterminated Python declaration'
pin_good "pin: Python declaration on final unterminated source line"
pin_fresh; printf 'const val APP_PROTOCOL = 1' > "$pin_kotlin"; pin_commit 'unterminated Kotlin declaration'
pin_good "pin: Kotlin declaration on final unterminated source line"
pin_fresh; printf '<resources>\n<string name="settings_source_url">https://github.com/knightdave/apofis</string>\n</resources>' \
    > "$pin_xml"; pin_commit 'unterminated XML root'
pin_good "pin: XML closing root on final unterminated source line"

pin_fresh; printf 'PROTOCOL = 1\nXY\000Z = 2\n' > "$pin_core"; pin_commit 'NUL in Python identifier'
pin_bad "pin: NUL in Python identifier" "protocol check failed"
pin_fresh; printf 'const val APP_PROTOCOL = 1\n// \377\n' > "$pin_kotlin"; pin_commit 'invalid UTF-8 in Kotlin'
pin_bad "pin: invalid UTF-8 elsewhere in Kotlin" "protocol check failed"
pin_fresh; printf 'name: apofis-media\nkind: standalone\nother\000key\n' > "$pin_manifest"
pin_commit 'NUL away from manifest markers'
pin_bad "pin: NUL away from marker in manifest" "plugin manifest check failed"
pin_fresh; printf 'name: apofis-media\nkind: standalone\nother\357\273\277key\n' > "$pin_manifest"
pin_commit 'interior BOM in manifest'
pin_bad "pin: interior BOM in manifest" "plugin manifest check failed"
pin_fresh; printf 'def register(ctx):\n    pass\rmore\n' > "$pin_init"; pin_commit 'bare CR in init'
pin_bad "pin: bare CR in init" "register check failed"

pin_fresh
pin_good "pin: empty env"
pin_fresh; command rm "$pin_env"; pin_env_absent=1
pin_good "pin: absent creatable env"
pin_fresh; printf 'OTHER=one\n' > "$pin_env"
pin_good "pin: preserved prefix already ending in LF"
pin_fresh; printf 'OTHER=one' > "$pin_env"; pin_unfinished=1
pin_good "pin: nonempty unfinished prefix on success"
pin_fresh; command rm "$pin_env"; printf 'OTHER=one\n' > "$tmp/pin-target-$pin_n"
ln -s "$tmp/pin-target-$pin_n" "$pin_env"
pin_good "pin: env path is a symbolic link to a regular file"

# The env file is the regular file named - in the fixture's directory, so GITHUB_ENV is exactly
# that: a tool given it as an operand reads standard input instead of the file. Standard input
# holds as many bytes as the file and ends in a line feed, the wrong stream's last byte.
pin_stdin_run() {
    (cd "$p" && PATH="$pin_path" APOFIS_COMMIT=inherited GITHUB_REPOSITORY="$pin_repo" \
        GITHUB_SHA="$pin_sha" GITHUB_ENV=- "$here/check-server-pin.sh" < "$tmp/pin-stdin")
}
pin_fresh; pin_repo=example/apofis
printf 'APOFIS_COMMIT=%s\nOTHER=x' "$pin_other" > "$p/-"
pin_env="$p/-"; pin_unfinished=1
pin_size=$(wc -c < "$pin_env")
{ head -c "$((pin_size - 1))" /dev/zero; printf '\n'; } > "$tmp/pin-stdin"
pin_bad "pin: env file named - in the fixture directory, wrong repository, a line feed on standard input" \
    "repository check failed" pin_stdin_run

pin_fresh; pin_env="$tmp/pin-missing-$pin_n/env"
pin_error "pin: missing env parent" pin_run
pin_fresh; pin_env=""
pin_error "pin: empty env path" pin_run
pin_fresh
pin_error "pin: unset env" pin_unset
pin_fresh; pin_env="$tmp/pin-directory-$pin_n"; mkdir "$pin_env"
pin_error "pin: directory at env path" pin_run
# A FIFO without a writer blocks whoever opens it, so the run is bounded.
pin_run_bounded() {
    (cd "$p" && PATH="$pin_path" APOFIS_COMMIT=inherited GITHUB_REPOSITORY="$pin_repo" \
        GITHUB_SHA="$pin_sha" GITHUB_ENV="$pin_env" timeout 10 "$here/check-server-pin.sh")
}
# pin_error_bounded <name> <runner>: as pin_error for a run under a bound, keeping the status of
# the bounded command as it is. 0 is no error, 124 means the bound stopped a run that had not
# ended, 125 to 127 is a failure of the launcher, and any other status is the script's own exit.
pin_error_bounded() {
    pin_cases=$((pin_cases + 1)); pin_error_cases=$((pin_error_cases + 1))
    if "$2" > "$tmp/out" 2>&1; then pin_status=0; else pin_status=$?; fi
    case $pin_status in
        0) pin_end="the script exited 0" ;;
        124) pin_end="the bound stopped a run that had not ended" ;;
        125|126|127) pin_end="the launcher failed" ;;
        *) pin_end="the script exited nonzero" ;;
    esac
    check "$1: the script itself exited nonzero (status $pin_status)" "$pin_end" "the script exited nonzero"
    check "  $1: complete output" "$(pin_output "::error::APOFIS_COMMIT could not be written")" 0
}
pin_fresh; pin_env="$tmp/pin-fifo-$pin_n"; mkfifo "$pin_env"
pin_error_bounded "pin: FIFO at env path" pin_run_bounded
# Permission bits decide the next case: a user who overrides them cannot make a file unreadable.
# The file keeps write permission and loses read, so only the read is denied: a script that
# refused an env file it cannot append to would stop before the read with mode 000.
pin_fresh; printf 'OTHER=one\n' > "$pin_env"; chmod 200 "$pin_env"
if ( : < "$pin_env" ) 2>/dev/null; then
    echo "skip pin: env file that cannot be read (this user reads it despite its permission bits)"
else
    # Opening the file for appending writes nothing: this user may append to it. The shell's
    # diagnostic of a failed open is kept, so that a red check shows it.
    if ( : >> "$pin_env" ) 2>"$tmp/out"; then pin_append=0; else pin_append=1; fi
    check "  pin: env file that cannot be read: this user may append to it" "$pin_append" 0
    pin_error "pin: env file that cannot be read" pin_run
fi
pin_fresh; pin_repo=example/apofis; pin_env="$tmp/pin-missing-$pin_n/env"
pin_error "pin: failed append despite wrong repository" pin_run

### The pin inputs of this checkout (W21): the real tree at HEAD, not a fixture repository
real="$(cd "$here/.." && pwd)"
# rc <command...>: the command's own exit status (st maps every failure to 1); its stdout in out, its stderr in err.
rc() { if "$@" > "$tmp/out" 2> "$tmp/err"; then echo 0; else echo "$?"; fi; }
# err_empty: 0 when the last rc command wrote nothing on stderr.
err_empty() { if [ -s "$tmp/err" ]; then echo 1; else echo 0; fi; }
pin_paths_env="$tmp/pin-paths.env"
# A private env file with one synthetic record; the guard must leave it byte for byte as it was.
pin_paths_fresh() { printf 'SENTINEL=kept\n' > "$pin_paths_env"; printf 'SENTINEL=kept\n' > "$tmp/pin-paths.before"; }
pin_paths_kept() { if cmp -s "$tmp/pin-paths.before" "$pin_paths_env"; then echo 0; else echo 1; fi; }
pin_paths() { (cd "$real" && env -u GITHUB_SHA GITHUB_REPOSITORY=example/apofis GITHUB_ENV="$pin_paths_env" \
    APOFIS_COMMIT=inherited sh "$1" --check-paths); }
pin_paths_noenv() { (cd "$real" && env -u GITHUB_SHA -u GITHUB_ENV GITHUB_REPOSITORY=example/apofis \
    APOFIS_COMMIT=inherited sh "$1" --check-paths); }
# From a directory that is no repository, with no env file: HEAD cannot be read.
mkdir "$tmp/norepo"
pin_paths_nohead() { (cd "$tmp/norepo" && env -u GITHUB_SHA -u GITHUB_ENV GIT_CEILING_DIRECTORIES="$tmp" \
    GITHUB_REPOSITORY=example/apofis APOFIS_COMMIT=inherited sh "$1" --check-paths); }
pin_paths_fresh
check "pin paths: every input the pin reads is present at HEAD of this checkout" "$(rc pin_paths "$here/check-server-pin.sh")" 0
check "  pin paths: complete output" "$(pin_output 'pin inputs present at HEAD')" 0
check "  pin paths: nothing on stderr" "$(err_empty)" 0
check "  pin paths: the env file is unchanged" "$(pin_paths_kept)" 0
check "pin paths: no env file is needed" "$(rc pin_paths_noenv "$here/check-server-pin.sh")" 0
check "  pin paths: complete output without an env file" "$(pin_output 'pin inputs present at HEAD')" 0
check "  pin paths: nothing on stderr without an env file" "$(err_empty)" 0
pin_stale=app/src/main/kotlin/stale/media/AddonStatus.kt
sed "s#^kotlin_path=.*#kotlin_path=$pin_stale#" "$here/check-server-pin.sh" > "$tmp/pin-stale.sh"
check "  pin paths: the stale copy differs only in kotlin_path" \
    "$(diff "$here/check-server-pin.sh" "$tmp/pin-stale.sh" | grep -c '^[<>]') $(diff "$here/check-server-pin.sh" "$tmp/pin-stale.sh" | grep -c '^[<>] kotlin_path=')" "2 2"
pin_paths_fresh
check "pin paths: a stale Kotlin path fails with status 1" "$(rc pin_paths "$tmp/pin-stale.sh")" 1
check "  pin paths: complete output names the stale path" "$(pin_output "::error::pin input missing at HEAD: $pin_stale")" 0
check "  pin paths: nothing on stderr after the failure" "$(err_empty)" 0
check "  pin paths: the env file is unchanged after the failure" "$(pin_paths_kept)" 0
check "pin paths: an unreadable HEAD fails with status 1" "$(rc pin_paths_nohead "$here/check-server-pin.sh")" 1
check "  pin paths: complete output names the unreadable HEAD" "$(pin_output '::error::pin inputs: HEAD cannot be read')" 0
check "  pin paths: nothing on stderr when HEAD cannot be read" "$(err_empty)" 0
exit "$fail"
