#!/bin/sh
# Pin a release install command only to a commit with the matching plugin and protocol.
# This guards packaging mistakes, not a forged build.
set -u

canonical=knightdave/apofis
warning=
sha=${GITHUB_SHA-}

valid_sha() {
    [ "${#sha}" -eq 40 ] || return 1
    case $sha in
        *[!0-9a-f]*) return 1 ;;
    esac
    return 0
}

check_pin() {
    [ "${GITHUB_REPOSITORY-}" = "$canonical" ] || {
        warning="repository check failed"
        return 1
    }
    valid_sha || {
        warning="SHA syntax check failed"
        return 1
    }
    head=$(git rev-parse HEAD 2>/dev/null) || head=
    [ "$head" = "$sha" ] || {
        warning="HEAD check failed"
        return 1
    }

    strings=$(git show "$sha:app/src/main/res/values/strings.xml" 2>/dev/null) || {
        warning="settings_source_url check failed"
        return 1
    }
    source_url=$(printf '%s\n' "$strings" | sed -n 's/^[[:space:]]*<string name="settings_source_url"[^>]*>\(.*\)<\/string>[[:space:]]*$/\1/p')
    [ "$source_url" = "https://github.com/$canonical" ] || {
        warning="settings_source_url check failed"
        return 1
    }

    manifest=$(git show "$sha:server/apofis-media/plugin.yaml" 2>/dev/null) || {
        warning="plugin manifest check failed"
        return 1
    }
    if ! printf '%s\n' "$manifest" | grep -Fqx 'name: apofis-media' ||
            ! printf '%s\n' "$manifest" | grep -Fqx 'kind: standalone'; then
        warning="plugin manifest check failed"
        return 1
    fi

    init=$(git show "$sha:server/apofis-media/__init__.py" 2>/dev/null) || {
        warning="register check failed"
        return 1
    }
    if ! printf '%s\n' "$init" | grep -q '^def register(ctx'; then
        warning="register check failed"
        return 1
    fi

    core=$(git show "$sha:server/apofis-media/media_core.py" 2>/dev/null) || {
        warning="protocol check failed"
        return 1
    }
    app=$(git show "$sha:app/src/main/kotlin/xyz/rycerz/apofis/media/AddonStatus.kt" 2>/dev/null) || {
        warning="protocol check failed"
        return 1
    }
    protocol_declarations=$(printf '%s\n' "$core" | grep -Ec '^[[:space:]]*PROTOCOL[[:space:]]*=')
    protocol_valid=$(printf '%s\n' "$core" | grep -Ec '^PROTOCOL = [0-9]+$')
    app_declarations=$(printf '%s\n' "$app" | grep -Ec '^[[:space:]]*([[:alnum:]_]+[[:space:]]+)*APP_PROTOCOL[[:space:]]*=')
    app_valid=$(printf '%s\n' "$app" | grep -Ec '^const val APP_PROTOCOL = [0-9]+$')
    if [ "$protocol_declarations" != 1 ] || [ "$protocol_valid" != 1 ] ||
            [ "$app_declarations" != 1 ] || [ "$app_valid" != 1 ]; then
        warning="protocol check failed"
        return 1
    fi
    protocol=$(printf '%s\n' "$core" | sed -n 's/^PROTOCOL = \([0-9][0-9]*\)$/\1/p' | sed 's/^0*//')
    app_protocol=$(printf '%s\n' "$app" | sed -n 's/^const val APP_PROTOCOL = \([0-9][0-9]*\)$/\1/p' | sed 's/^0*//')
    [ "${protocol:-0}" = "${app_protocol:-0}" ] || {
        warning="protocol check failed"
        return 1
    }
    return 0
}

if [ -z "${GITHUB_ENV:-}" ]; then
    printf '%s\n' '::error::APOFIS_COMMIT could not be written'
    exit 1
fi

value=
if check_pin; then
    value=$sha
fi
if ! { printf 'APOFIS_COMMIT=%s\n' "$value" >> "$GITHUB_ENV"; } 2>/dev/null; then
    printf '%s\n' '::error::APOFIS_COMMIT could not be written'
    exit 1
fi
if [ -n "$warning" ]; then
    printf '::warning::APOFIS_COMMIT cleared: %s\n' "$warning"
else
    printf '::notice::APOFIS_COMMIT pinned to %s\n' "$value"
fi
exit 0
