#!/usr/bin/env bash
# test_jbang_catalog.sh — scripts/jbang-catalog.sh moves only the released plane's JBang catalog
# files, reports whether a plane is current, and refuses what it cannot do.
#
# Why this exists: the scheduled sync (sync-jbang-catalog.yml) moved only the shell's files, so
# an mcp or core release whose Maven Central sync outlasted release.yml's wait was never retried
# (#339); 0.30.0's jfr-mcp alias and jafar-tools wrapper stayed at 0.29.0.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/jbang-catalog.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

expect() { # expect <description> <want> <got>
    if [ "$2" = "$3" ]; then
        echo "ok   $1"; pass=$((pass + 1))
    else
        echo "FAIL $1: want '$2', got '$3'"; fail=$((fail + 1))
    fi
}

catalog() { # catalog -> $work/c laid out as btraceio/jbang-catalog, every plane at 0.29.0
    rm -rf "$work/c"; mkdir -p "$work/c"
    cat > "$work/c/jbang-catalog.json" <<'JSON'
{
  "catalogs": {},
  "aliases": {
    "jafar-shell": { "script-ref": "io.btrace:jafar-shell:0.29.0", "java": "26+" },
    "jafar-shell-latest": { "script-ref": "jafar-shell-latest.java" },
    "jfr-shell": { "script-ref": "jafar-shell.java" },
    "jfr-mcp": { "script-ref": "io.btrace:jfr-mcp:0.29.0", "java": "26+" },
    "jfr-mcp-latest": { "script-ref": "jfr-mcp-latest.java" },
    "jafar-tools-latest": { "script-ref": "jafar-tools-latest.java" },
    "btrace": { "script-ref": "btrace.java" }
  }
}
JSON
    printf '//JAVA 26+\n//DEPS io.btrace:jafar-shell:0.29.0\n//DEPS org.slf4j:slf4j-simple:2.0.5\n//MAIN io.jafar.shell.Main\n' > "$work/c/jafar-shell.java"
    printf '//JAVA 26+\n//DEPS io.btrace:jafar-shell:0.29.0-SNAPSHOT\n//MAIN io.jafar.shell.Main\n' > "$work/c/jafar-shell-latest.java"
    printf '//JAVA 26+\n//DEPS io.btrace:jfr-mcp:0.29.0-SNAPSHOT\n//MAIN io.jafar.mcp.JafarMcpServer\n' > "$work/c/jfr-mcp-latest.java"
    printf '//JAVA 26+\n//DEPS io.btrace:jafar-tools:0.29.0-SNAPSHOT\n//MAIN io.jafar.tools.Main\n' > "$work/c/jafar-tools-latest.java"
    printf '//DEPS io.btrace:btrace-client:2.2.6\n' > "$work/c/btrace.java"
    rm -rf "$work/before"; cp -r "$work/c" "$work/before"
}

# state: every version the catalog pins, in one line, to compare whole catalogs
state() {
    printf '%s %s %s %s %s %s %s\n' \
        "$(jq -r '.aliases["jafar-shell"]["script-ref"]' "$work/c/jbang-catalog.json")" \
        "$(jq -r '.aliases["jfr-mcp"]["script-ref"]' "$work/c/jbang-catalog.json")" \
        "$(grep -h '^//DEPS io.btrace:jafar-shell' "$work/c/jafar-shell.java")" \
        "$(grep -h '^//DEPS io.btrace:jafar-shell' "$work/c/jafar-shell-latest.java")" \
        "$(grep -h '^//DEPS io.btrace' "$work/c/jfr-mcp-latest.java")" \
        "$(grep -h '^//DEPS io.btrace' "$work/c/jafar-tools-latest.java")" \
        "$(grep -h '^//DEPS' "$work/c/btrace.java")"
}

expect "artifact: shell" "jafar-shell" "$("$script" artifact shell)"
expect "artifact: mcp" "jfr-mcp" "$("$script" artifact mcp)"
expect "artifact: core" "jafar-tools" "$("$script" artifact core)"
expect "artifact: a plane with no catalog files" "" "$("$script" artifact llm-openai)"

catalog
expect "status: shell behind" "behind 0.29.0" "$("$script" status "$work/c" shell 0.30.0)"
expect "status: mcp behind" "behind 0.29.0" "$("$script" status "$work/c" mcp 0.30.0)"
expect "status: core behind (from its -latest wrapper)" "behind 0.29.0" "$("$script" status "$work/c" core 0.30.0)"
expect "status: a plane with no catalog files is current" "current" "$("$script" status "$work/c" llm-anthropic 0.30.0)"

catalog
"$script" update "$work/c" shell 0.30.0
expect "shell moves only the shell's files" \
    "io.btrace:jafar-shell:0.30.0 io.btrace:jfr-mcp:0.29.0 //DEPS io.btrace:jafar-shell:0.30.0 //DEPS io.btrace:jafar-shell:0.30.0-SNAPSHOT //DEPS io.btrace:jfr-mcp:0.29.0-SNAPSHOT //DEPS io.btrace:jafar-tools:0.29.0-SNAPSHOT //DEPS io.btrace:btrace-client:2.2.6" \
    "$(state)"
expect "status: shell current after update" "current" "$("$script" status "$work/c" shell 0.30.0)"
expect "shell update keeps //MAIN and the other //DEPS lines" \
    "$(grep -v 'io.btrace:jafar-shell' "$work/before/jafar-shell.java")" \
    "$(grep -v 'io.btrace:jafar-shell' "$work/c/jafar-shell.java")"

catalog
"$script" update "$work/c" mcp 0.30.0
expect "mcp moves only the mcp's files" \
    "io.btrace:jafar-shell:0.29.0 io.btrace:jfr-mcp:0.30.0 //DEPS io.btrace:jafar-shell:0.29.0 //DEPS io.btrace:jafar-shell:0.29.0-SNAPSHOT //DEPS io.btrace:jfr-mcp:0.30.0-SNAPSHOT //DEPS io.btrace:jafar-tools:0.29.0-SNAPSHOT //DEPS io.btrace:btrace-client:2.2.6" \
    "$(state)"
expect "mcp update keeps the other aliases' fields" \
    "$(jq -S 'del(.aliases["jfr-mcp"])' "$work/before/jbang-catalog.json")" \
    "$(jq -S 'del(.aliases["jfr-mcp"])' "$work/c/jbang-catalog.json")"
expect "mcp update keeps the alias's own other fields" "26+" "$(jq -r '.aliases["jfr-mcp"].java' "$work/c/jbang-catalog.json")"

catalog
"$script" update "$work/c" core 0.30.0
expect "core moves only jafar-tools-latest" \
    "io.btrace:jafar-shell:0.29.0 io.btrace:jfr-mcp:0.29.0 //DEPS io.btrace:jafar-shell:0.29.0 //DEPS io.btrace:jafar-shell:0.29.0-SNAPSHOT //DEPS io.btrace:jfr-mcp:0.29.0-SNAPSHOT //DEPS io.btrace:jafar-tools:0.30.0-SNAPSHOT //DEPS io.btrace:btrace-client:2.2.6" \
    "$(state)"
expect "status: core current after update" "current" "$("$script" status "$work/c" core 0.30.0)"

catalog
"$script" update "$work/c" shell 0.30.0
first="$(state)"
"$script" update "$work/c" shell 0.30.0
expect "update is idempotent" "$first" "$(state)"

catalog
"$script" update "$work/c" llm-openai 0.30.0 >/dev/null
expect "a plane with no catalog files changes nothing" "" "$(diff -r "$work/before" "$work/c")"

catalog
if "$script" update "$work/c" shell 0.30.0-SNAPSHOT 2>/dev/null; then
    echo "FAIL a SNAPSHOT version is refused"; fail=$((fail + 1))
else
    expect "a SNAPSHOT version is refused, nothing changed" "" "$(diff -r "$work/before" "$work/c")"
fi
rm "$work/c/jfr-mcp-latest.java"
if err=$("$script" update "$work/c" mcp 0.30.0 2>&1); then
    echo "FAIL a missing wrapper fails"; fail=$((fail + 1))
else
    expect "a missing wrapper fails, naming it" "1" "$(grep -c 'jfr-mcp-latest.java not found' <<<"$err")"
fi

catalog
"$script" update "$work/c" mcp 0.30.0
expect "status: mcp current after update" "current" "$("$script" status "$work/c" mcp 0.30.0)"

# Never down (Release.md): an older release, or a catalog moved ahead, leaves the catalog alone
catalog
"$script" update "$work/c" shell 0.30.0 && "$script" update "$work/c" mcp 0.30.0 && "$script" update "$work/c" core 0.30.0
cp -r "$work/c" "$work/ahead"
expect "status: shell ahead of an older release" "ahead 0.30.0" "$("$script" status "$work/c" shell 0.29.0)"
expect "status: mcp ahead of an older release" "ahead 0.30.0" "$("$script" status "$work/c" mcp 0.29.1)"
expect "status: core ahead of an older release" "ahead 0.30.0" "$("$script" status "$work/c" core 0.29.0)"
expect "status compares numerically (0.30.0 is ahead of 0.9.0)" "ahead 0.30.0" "$("$script" status "$work/c" shell 0.9.0)"
for p in shell mcp core; do "$script" update "$work/c" "$p" 0.29.0 >/dev/null; done
expect "update never moves a plane down" "" "$(diff -r "$work/ahead" "$work/c")"
expect "update says why it moved nothing" "1" "$("$script" update "$work/c" mcp 0.29.0 | grep -c 'not moving them down')"
expect "status: a newer release (0.30.10 over 0.30.0) is behind" "behind 0.30.0" "$("$script" status "$work/c" shell 0.30.10)"
rm -rf "$work/ahead"

# A missing alias fails, rather than being recreated without its other fields
catalog
jq 'del(.aliases["jfr-mcp"])' "$work/c/jbang-catalog.json" > "$work/x" && mv "$work/x" "$work/c/jbang-catalog.json"
cp "$work/c/jbang-catalog.json" "$work/x.json"
if err=$("$script" update "$work/c" mcp 0.30.0 2>&1); then
    echo "FAIL a missing alias fails the update"; fail=$((fail + 1))
else
    expect "a missing alias fails the update, naming it" "1" "$(grep -c "no 'jfr-mcp' alias" <<<"$err")"
    expect "a missing alias: jbang-catalog.json unchanged" "" "$(diff "$work/x.json" "$work/c/jbang-catalog.json")"
fi
expect "a missing alias fails status too" "1" "$("$script" status "$work/c" mcp 0.30.0 2>&1 | grep -c "no 'jfr-mcp' alias")"

# CRLF wrappers: current reads as current, and an update keeps the CR
catalog
printf '//JAVA 26+\r\n//DEPS io.btrace:jafar-tools:0.30.0-SNAPSHOT\r\n//MAIN io.jafar.tools.Main\r\n' > "$work/c/jafar-tools-latest.java"
expect "a CRLF wrapper at the version is current" "current" "$("$script" status "$work/c" core 0.30.0)"
"$script" update "$work/c" core 0.31.0
expect "an update keeps the CR of a CRLF wrapper" "1" "$(grep -c $'^//DEPS io.btrace:jafar-tools:0.31.0-SNAPSHOT\r$' "$work/c/jafar-tools-latest.java")"

# Both workflows make their catalog edits through this script, the sync for every plane
sync="$repo/.github/workflows/sync-jbang-catalog.yml"
rel="$repo/.github/workflows/release.yml"
expect "sync-jbang-catalog.yml runs one job per plane: shell, mcp and core" "1" \
    "$(grep -c 'plane: \[shell, mcp, core\]' "$sync")"
expect "sync-jbang-catalog.yml edits through scripts/jbang-catalog.sh" "1" \
    "$(grep -c 'jbang-catalog.sh update catalog' "$sync")"
expect "release.yml edits through scripts/jbang-catalog.sh" "1" \
    "$(grep -c 'jbang-catalog.sh update catalog' "$rel")"
expect "neither workflow edits an alias or a //DEPS line inline" "0" \
    "$(cat "$sync" "$rel" | grep -c 'script-ref\"\] = \|s|//DEPS io.btrace')"

expect "sync-jbang-catalog.yml leaves a catalog that is ahead alone" "1" "$(grep -c '"${STATUS%% \*}" = ahead' "$sync")"
expect "sync-jbang-catalog.yml files one issue per release, open or closed" "1" "$(grep -c "state: 'all', labels: 'maven-central'" "$sync")"
expect "sync-jbang-catalog.yml ages a release from its publication" "1" "$(grep -c "core.setOutput('created_at', newest.published_at)" "$sync")"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
