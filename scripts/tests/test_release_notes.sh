#!/usr/bin/env bash
# test_release_notes.sh — scripts/release-notes.sh prints exactly the CHANGELOG section a tag
# matches. Why this exists: release.yml's awk started at the matching header and never
# stopped, so a release's notes ran on through every older section to the end of the file.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/release-notes.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

cat > "$work/CHANGELOG.md" <<'MD'
# Changelog

## [Unreleased]

- next

## [v0.30.0] - 2026-11-29

- shell entry

## [core/v0.30.0] - 2026-11-29

- core entry

## [mcp/v0.30.0] - 2026-11-29

- mcp entry

## Earlier releases

- historical entry

## [0.10.0] - 2026-02-14

- old entry
MD

check() { # check <description> <tag> <version> <expected output>
    local got
    got="$("$script" "$work/CHANGELOG.md" "$2" "$3")"
    if [ "$got" = "$4" ]; then
        echo "ok   $1"
        pass=$((pass + 1))
    else
        printf 'FAIL %s\n--- want\n%s\n--- got\n%s\n' "$1" "$4" "$got"
        fail=$((fail + 1))
    fi
}

check "a shell tag gets its section only" v0.30.0 0.30.0 \
    "$(printf '## [v0.30.0] - 2026-11-29\n\n- shell entry\n')"
check "a plane tag gets its section only" core/v0.30.0 0.30.0 \
    "$(printf '## [core/v0.30.0] - 2026-11-29\n\n- core entry\n')"
check "the last plane section stops at a heading without brackets" mcp/v0.30.0 0.30.0 \
    "$(printf '## [mcp/v0.30.0] - 2026-11-29\n\n- mcp entry\n')"
check "a bare-version header still matches (pre-split layout)" v0.10.0 0.10.0 \
    "$(printf '## [0.10.0] - 2026-02-14\n\n- old entry')"
check "no section: nothing" v0.31.0 0.31.0 ""

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
