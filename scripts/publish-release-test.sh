#!/bin/sh
# Usage: publish-release-test.sh. Runs publish-release.sh against a stub gh; nothing reaches GitHub.
# Needs jq.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/bin"

# `gh api` answers with releases.json through the script's own --jq (and fails without that file);
# `gh release create` records its arguments and the asset's bytes.
cat > "$tmp/bin/gh" <<'END'
#!/bin/sh
case "$1 $2" in
'api --paginate')
    [ "$3" = 'repos/o/r/releases?per_page=100' ] || { echo "stub gh: unexpected $3" >&2; exit 1; }
    [ -f "$STUB/releases.json" ] || { echo "stub gh: HTTP 502" >&2; exit 1; }
    jq -r "$5" "$STUB/releases.json" ;;
'release create')
    shift 2; cp "$2" "$STUB/asset"; tag=$1 file=${2##*/}; shift 2; echo "$tag $file $*" >> "$STUB/created" ;;
*) echo "stub gh: unhandled $*" >&2; exit 1 ;;
esac
END
chmod +x "$tmp/bin/gh"
# Even a missed stub could not log in.
export PATH="$tmp/bin:$PATH" STUB="$tmp" GH_CONFIG_DIR="$tmp" GH_TOKEN=none GITHUB_TOKEN=none
export GITHUB_REPOSITORY=o/r GITHUB_SHA=abc APOFIS_VERSION_CODE=7
printf 'apk bytes' > "$tmp/built.apk"

# A draft with a higher code counts for nothing.
listed='{"tag_name":"pre-4","draft":false,"body":null},
    {"tag_name":"v0.1.0","draft":false,"body":"versionCode: 5\r\n\r\nNotes."},
    {"tag_name":"pre-99","draft":true,"body":"versionCode: 99"}'
fail=0
# run <name> <ref type> <release tag> <version name> <listed releases> <status> <expected create arguments, or nothing>
run() {
    rm -f "$tmp/created" "$tmp/asset"
    printf '[%s]\n' "$5" > "$tmp/releases.json"
    [ -n "$5" ] || rm "$tmp/releases.json" # nothing listed: gh fails
    status=0
    GITHUB_REF_TYPE=$2 RELEASE_TAG=$3 APOFIS_VERSION_NAME=$4 sh "$here/publish-release.sh" "$tmp/built.apk" \
        > "$tmp/out" 2>&1 || status=1
    created=$(cat "$tmp/created" 2> /dev/null || true)
    if [ "$status" = "$6" ] && [ "$created" = "$7" ] && { [ -z "$7" ] || cmp -s "$tmp/built.apk" "$tmp/asset"; }; then
        echo "ok   $1"
    else
        echo "FAIL $1 (status $status, created '$created')"
        sed 's/^/     | /' "$tmp/out"
        fail=1
    fi
}
run "a main run publishes a pre-release" branch pre-7 0.1.1-pre.7 "$listed" 0 \
    "pre-7 apofis-0.1.1-pre.7.apk --title Apofis 0.1.1-pre.7 --notes versionCode: 7 --generate-notes --prerelease --target abc"
run "a tag run publishes a release of the existing tag" tag v0.2.0 0.2.0 "$listed" 0 \
    "v0.2.0 apofis-0.2.0.apk --title Apofis 0.2.0 --notes versionCode: 7 --generate-notes --verify-tag"
run "a main run behind the notes of a release skips" branch pre-7 0.1.1-pre.7 \
    '{"tag_name":"v0.2.0","draft":false,"body":"versionCode: 8"}' 0 ""
run "a tag run behind a pre-release fails" tag v0.2.0 0.2.0 '{"tag_name":"pre-8","draft":false,"body":""}' 1 ""
run "a published release of this tag is left alone" branch pre-7 0.1.1-pre.7 \
    '{"tag_name":"pre-7","draft":false,"body":"versionCode: 7","assets":[{}]}' 0 ""
run "a release page of this tag without an APK stops the run" tag v0.2.0 0.2.0 \
    '{"tag_name":"v0.2.0","draft":false,"body":"By hand.","assets":[]}' 1 ""
run "releases that cannot be read stop the run" branch pre-7 0.1.1-pre.7 "" 1 ""
exit "$fail"
