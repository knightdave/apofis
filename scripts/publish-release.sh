#!/bin/sh
# Usage: publish-release.sh <apk>. Publishes this run's release once. Never edits or deletes a release or a tag.
# A published release supersedes this run when it carries a versionCode at least as high, in its pre-N name or in
# a "versionCode: N" line of its notes: a main run then does nothing, a tag run fails.
set -eu
releases=$(gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" \
    --jq '.[] | select(.draft | not) | [.tag_name, (.body // ""), (.assets | length)] | @json')
files=$(printf '%s\n' "$releases" | jq -s --arg t "$RELEASE_TAG" 'map(select(.[0] == $t) | .[2]) | first')
if [ "$files" = 0 ]; then
    echo "::error::$RELEASE_TAG has a release page without an APK, made by hand: delete the page, not the tag, and rerun"
    exit 1
elif [ "$files" != null ]; then
    echo "::notice::$RELEASE_TAG is already published; nothing changed"
    exit 0
fi
newest=$(printf '%s\n' "$releases" | jq -s '[.[] | (.[0] | capture("^pre-(?<n>[0-9]+)$").n),
    (.[1] | capture("(^|\n)versionCode: (?<n>[0-9]+)").n) | tonumber] | max // 0')
if [ "$newest" -ge "$APOFIS_VERSION_CODE" ]; then
    if [ "$GITHUB_REF_TYPE" = branch ]; then
        echo "::notice::Skipping: versionCode $newest is already published"
        exit 0
    fi
    echo "::error::versionCode $APOFIS_VERSION_CODE is not above the published $newest"
    exit 1
fi
asset=$(mktemp -d)/apofis-$APOFIS_VERSION_NAME.apk
cp "$1" "$asset"
set -- --title "Apofis $APOFIS_VERSION_NAME" --notes "versionCode: $APOFIS_VERSION_CODE" --generate-notes
if [ "$GITHUB_REF_TYPE" = tag ]; then
    set -- "$@" --verify-tag
else
    set -- "$@" --prerelease --target "$GITHUB_SHA"
fi
gh release create "$RELEASE_TAG" "$asset" "$@"
