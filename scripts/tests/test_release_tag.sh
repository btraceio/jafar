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

# Releasing an existing tag again (workflow_dispatch release_tag): every job that builds or
# reads the release checks out the tag, not the branch the run was started from. The jobs that
# do: publish-maven, publish-backends-only, create-release and the Go module tag (4); prepare
# reads only scripts/ from the run's ref, update-plugin-catalog branches from main on purpose
tag_checkouts=$(grep -c 'ref: \${{ needs.prepare.outputs.version_tag }}' "$wf")
if grep -q '^      release_tag:' "$wf" && grep -q 'RELEASE_TAG_INPUT' "$wf" && [ "$tag_checkouts" -ge 4 ]; then
    echo "ok   release_tag dispatch: the input, and the tag checked out by the 4 release jobs"; pass=$((pass + 1))
else
    echo "FAIL release_tag dispatch wiring: input or tag checkouts missing ($tag_checkouts of 4)"; fail=$((fail + 1))
fi
if grep -q 'GITHUB_REF_NAME\|github.sha' "$wf"; then
    echo "FAIL release.yml reads the run's own ref or commit, which a release_tag dispatch does not release"
    fail=$((fail + 1))
else
    echo "ok   release.yml names the release by the tag, never by the run's own ref"; pass=$((pass + 1))
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
