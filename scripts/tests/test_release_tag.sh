#!/usr/bin/env bash
# test_release_tag.sh — scripts/release-tag.sh gives each release tag's plane and plain X.Y.Z.
# Why this exists: release.yml took the version as ${TAG##*/v}, which leaves a bare shell tag
# untouched, so v0.30.0's publish job compared the derived 0.30.0 with 'v0.30.0' and failed
# before publishing anything.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/release-tag.sh"
pass=0
fail=0

check() { # check <tag> <expected output>
    local got
    got="$("$script" "$1" 2>/dev/null)" || got="(exit $?)"
    if [ "$got" = "$2" ]; then
        echo "ok   $1 -> $2"; pass=$((pass + 1))
    else
        echo "FAIL $1: want '$2', got '$got'"; fail=$((fail + 1))
    fi
}

check v0.30.0 "shell 0.30.0"
check v1.2.10 "shell 1.2.10"
check core/v0.30.0 "core 0.30.0"
check mcp/v0.30.0 "mcp 0.30.0"
check llm-anthropic/v0.29.1 "llm-anthropic 0.29.1"
check llm-openai/v0.29.1 "llm-openai 0.29.1"
check go-parser/v0.30.0 "(exit 1)"
check v0.30.0-rc1 "(exit 1)"
check v0.30 "(exit 1)"
check main "(exit 1)"

# The workflow takes its version from this script, not from its own parameter expansion
wf="$repo/.github/workflows/release.yml"
if grep -q 'scripts/release-tag.sh' "$wf" && ! grep -q 'TAG##\*/v' "$wf"; then
    echo "ok   release.yml uses scripts/release-tag.sh"; pass=$((pass + 1))
else
    echo "FAIL release.yml does not take the plane and version from scripts/release-tag.sh"; fail=$((fail + 1))
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
