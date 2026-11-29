#!/usr/bin/env bash
# test_bump_plugin_catalog.sh — scripts/bump-plugin-catalog.sh moves only the released plane's
# plugin entries, never down, and leaves the file otherwise byte-identical.
#
# Why this exists: release.yml used to run `.plugins[].latestVersion = $ver` for every plane,
# so a shell release pointed the LLM plugin entries at a version their planes never published
# (doc/agents/Release.md: "only the released plane's entries move").
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/bump-plugin-catalog.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

catalog() { # catalog <jdk> <jafar> <anthropic> <openai> <ollama>
    cat > "$work/c.json" <<JSON
{
  "plugins": {
    "jdk": { "artifactId": "jfr-shell-jdk", "latestVersion": "$1" },
    "jafar": { "artifactId": "jfr-shell-jafar", "latestVersion": "$2" },
    "anthropic": { "artifactId": "llm-anthropic", "latestVersion": "$3" },
    "openai": { "artifactId": "llm-openai", "latestVersion": "$4" },
    "ollama": { "artifactId": "llm-openai", "latestVersion": "$5" }
  }
}
JSON
}

versions() { jq -r '[.plugins[] | .latestVersion // "-"] | join(" ")' "$work/c.json"; }

check() { # check <description> <expected versions> <plane> <version>
    local desc="$1" want="$2"
    "$script" "$work/c.json" "$3" "$4" >/dev/null
    local got
    got="$(versions)"
    if [ "$got" = "$want" ]; then
        echo "ok   $desc"
        pass=$((pass + 1))
    else
        echo "FAIL $desc: want '$want', got '$got'"
        fail=$((fail + 1))
    fi
}

catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
check "shell moves jdk and jafar only" "0.30.0 0.30.0 0.29.0 0.29.0 0.29.0" shell 0.30.0
catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
check "core moves nothing" "0.29.0 0.29.0 0.29.0 0.29.0 0.29.0" core 0.30.0
catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
check "mcp moves nothing" "0.29.0 0.29.0 0.29.0 0.29.0 0.29.0" mcp 0.30.0
catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
check "llm-openai moves openai and ollama" "0.29.0 0.29.0 0.29.0 0.29.1 0.29.1" llm-openai 0.29.1
catalog 0.30.0 0.30.0 0.29.0 0.29.0 0.29.0
check "an llm patch is not blocked by the shell's newer entries" \
    "0.30.0 0.30.0 0.29.1 0.29.0 0.29.0" llm-anthropic 0.29.1
catalog 0.30.0 0.30.0 0.29.0 0.29.0 0.29.0
check "no entry moves down" "0.30.0 0.30.0 0.29.0 0.29.0 0.29.0" shell 0.29.5
catalog 0.9.0 0.9.0 0.29.0 0.29.0 0.29.0
check "versions compare as numbers, not text" "0.10.0 0.10.0 0.29.0 0.29.0 0.29.0" shell 0.10.0

# the real catalog: only the version lines change
cp "$repo/jfr-shell-plugins.json" "$work/c.json"
"$script" "$work/c.json" shell 99.0.0 >/dev/null
changed="$(diff "$repo/jfr-shell-plugins.json" "$work/c.json" | grep -c '^>' || true)"
if [ "$changed" = "2" ] && diff "$repo/jfr-shell-plugins.json" "$work/c.json" | grep '^>' | grep -qv '"latestVersion": "99.0.0"' ; then
    echo "FAIL the real catalog: a line other than latestVersion changed"; fail=$((fail + 1))
elif [ "$changed" = "2" ]; then
    echo "ok   the real catalog: only the two shell entries' latestVersion lines change"; pass=$((pass + 1))
else
    echo "FAIL the real catalog: $changed lines changed, want 2"; fail=$((fail + 1))
fi

if "$script" "$work/c.json" shell 1.0.0-SNAPSHOT >/dev/null 2>&1; then
    echo "FAIL a SNAPSHOT version is refused"; fail=$((fail + 1))
else
    echo "ok   a SNAPSHOT version is refused"; pass=$((pass + 1))
fi

refuses() { # refuses <description> <message substring> <plane> <version>: fails, says why, leaves the file and no .tmp
    local desc="$1" msg="$2" before err
    before="$(cat "$work/c.json")"
    if err="$("$script" "$work/c.json" "$3" "$4" 2>&1 >/dev/null)"; then
        echo "FAIL $desc: exit 0"; fail=$((fail + 1))
    elif [[ "$err" != *"$msg"* ]]; then
        echo "FAIL $desc: message '$err' lacks '$msg'"; fail=$((fail + 1))
    elif [ "$(cat "$work/c.json")" != "$before" ] || [ -e "$work/c.json.tmp" ]; then
        echo "FAIL $desc: the catalog changed or c.json.tmp was left"; fail=$((fail + 1))
    else
        echo "ok   $desc"; pass=$((pass + 1))
    fi
}

catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
refuses "a malformed version is refused" "not a plain X.Y.Z" shell 0..1
catalog 0.29.0 0.29.0-SNAPSHOT 0.29.0 0.29.0 0.29.0
refuses "a released-plane entry that is not X.Y.Z names its key" "plugin jafar" shell 0.30.0
jq 'del(.plugins.jdk.latestVersion)' "$work/c.json" > "$work/x" && mv "$work/x" "$work/c.json"
catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
jq 'del(.plugins.jdk.latestVersion)' "$work/c.json" > "$work/x" && mv "$work/x" "$work/c.json"
refuses "a released-plane entry with no latestVersion names its key" "plugin jdk" shell 0.30.0
check "another plane's entry with no latestVersion is left alone" \
    "- 0.29.0 0.29.0 0.29.1 0.29.1" llm-openai 0.29.1

catalog 0.29.0 0.29.0 0.29.0 0.29.0 0.29.0
printf 'def planeByProject = [\n]\n' > "$work/planes.gradle"
before="$(cat "$work/c.json")"
if err="$(PLANES_FILE="$work/planes.gradle" "$script" "$work/c.json" shell 0.30.0 2>&1 >/dev/null)"; then
    echo "FAIL an empty planeByProject is refused: exit 0"; fail=$((fail + 1))
elif [[ "$err" != *"no planeByProject entries"* ]]; then
    echo "FAIL an empty planeByProject is refused: message '$err'"; fail=$((fail + 1))
else
    echo "ok   an empty planeByProject is refused with its message"; pass=$((pass + 1))
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
