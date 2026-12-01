#!/usr/bin/env bash
# test_check_jbang_refs.sh — scripts/check-jbang-refs.sh fails on a JBang alias, catalog file or
# -D placement the catalog cannot honour, and passes what it can.
#
# Why this exists: the docs and the installer named catalog entries that had been renamed or
# removed (jfr-mcp-dev, jfr-shell-latest, jfr-shell.java, jfr-mcp.java) and put -Dmcp.port after
# the alias, where JBang passes it as a program argument (#348, #349). Hermetic: a fixture catalog
# file, no network.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/check-jbang-refs.sh"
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

cat > "$work/catalog.json" <<'JSON'
{
  "aliases": {
    "jafar-shell": { "script-ref": "io.btrace:jafar-shell:0.30.0" },
    "jafar-shell-latest": { "script-ref": "jafar-shell-latest.java" },
    "jfr-shell": { "script-ref": "jafar-shell.java" },
    "jfr-mcp": { "script-ref": "io.btrace:jfr-mcp:0.30.0" },
    "jfr-mcp-latest": { "script-ref": "jfr-mcp-latest.java" }
  }
}
JSON

# check <name> <relative file> <content>: a repository holding only that file; sets rc and out
check() {
    rm -rf "$work/r"; mkdir -p "$work/r/$(dirname "$2")"
    printf '%s\n' "$3" > "$work/r/$2"
    out="$("$script" --catalog "$work/catalog.json" "$work/r" 2>&1)" && rc=0 || rc=$?
}

# --- aliases ---
check alias-ok doc/a.md 'Run `jbang jfr-mcp-latest@btraceio --stdio` or `jbang jafar-shell@btraceio x.jfr`.'
expect "catalog aliases pass" "0" "$rc"
check alias-bad doc/a.md 'jbang app install jfr-mcp-dev@btraceio'
expect "an alias the catalog lacks fails" "1" "$rc"
expect "  and names it with its line" "1" "$(grep -c 'doc/a.md:1: jfr-mcp-dev@btraceio is not an alias' <<<"$out")"
check alias-plugin README.md '/plugin install jafar@btraceio and jafar-perf@btraceio-agent-plugins'
expect "a Claude Code plugin and a marketplace name are not JBang aliases" "0" "$rc"
check alias-email README.md 'Mail dev@btraceio.org or jaroslav.bachorik@btraceio.io'
expect "an e-mail address is not an alias" "0" "$rc"
check alias-dotted README.md 'the key user.jfr-mcp-dev@btraceio is a property'
expect "the end of a dotted name is not an alias" "0" "$rc"
check alias-sentence README.md 'Then run jfr-mcp-dev@btraceio.'
expect "an alias that ends a sentence is still checked" "1" "$rc"

# --- catalog files ---
check file-ok doc/a.md 'https://github.com/btraceio/jbang-catalog/blob/main/jafar-shell.java and https://raw.githubusercontent.com/btraceio/jbang-catalog/main/jbang-catalog.json'
expect "a launcher an alias names, and jbang-catalog.json, pass" "0" "$rc"
check file-bad doc/a.md 'jbang https://github.com/btraceio/jbang-catalog/blob/main/jfr-mcp.java'
expect "a file the catalog lacks fails" "1" "$rc"
expect "  and names it" "1" "$(grep -c 'jbang-catalog has no jfr-mcp.java' <<<"$out")"
check file-other doc/a.md 'https://raw.githubusercontent.com/btraceio/jbang-catalog/main/jfr-shell-latest.java'
expect "a launcher no alias names fails" "1" "$rc"

# --- -D placement ---
check d-before doc/a.md 'jbang -Dmcp.port=8080 jfr-mcp@btraceio'
expect "-D before the alias passes" "0" "$rc"
check d-after doc/a.md 'jbang jfr-mcp@btraceio -Dmcp.port=8080'
expect "-D after the alias fails" "1" "$rc"
expect "  and says why" "1" "$(grep -c -- '-Dmcp.port after the alias/command is a program argument' <<<"$out")"
check d-cmd doc/a.md 'jfr-mcp -Dmcp.port=8080    # Custom port'
expect "-D after an installed command fails" "1" "$rc"
check d-cmd-renamed doc/a.md 'jafar-mcp -Dmcp.port=8080    # Custom port'
expect "-D after the installed command under its new name (jafar-mcp) fails" "1" "$rc"
check d-cmd-renamed-dev doc/a.md '- Start on a different port: `jafar-mcp-dev -Dmcp.port=8080`'
expect "-D after jafar-mcp-dev fails" "1" "$rc"
check d-cmd-inline doc/a.md '- Start on a different port: `jfr-mcp-dev -Dmcp.port=8080`'
expect "-D after an installed command in an inline span fails" "1" "$rc"
check d-env doc/a.md 'JAVA_TOOL_OPTIONS="$JAVA_TOOL_OPTIONS -Dmcp.port=8080" jfr-mcp'
expect "-D in JAVA_TOOL_OPTIONS passes" "0" "$rc"
check d-java doc/a.md 'java -Dmcp.port=8080 -jar jfr-mcp-*-all.jar'
expect "-D before -jar passes" "0" "$rc"
check d-separate doc/a.md 'jfr-mcp --stdio; java -Dfoo=1 -jar other.jar'
expect "-D in the next command passes" "0" "$rc"
check d-span doc/a.md 'Use `jfr-shell show x.jfr` with `java -Dx=1`'
expect "-D in another inline span passes" "0" "$rc"
check d-path doc/a.md 'see jfr-mcp/README.md, -Dmcp.port is a property'
expect "a path that starts with a command name is not a command" "0" "$rc"
check d-latest doc/a.md 'jafar-shell-latest -Djfr.shell.offline=true x.jfr'
expect "-D after an installed -latest command fails" "1" "$rc"
check d-longer doc/a.md 'myjfr-mcp -Dmcp.port=8080'
expect "a longer word ending in a command name is not the command" "0" "$rc"
check d-remark doc/a.md 'jbang jfr-mcp@btraceio --stdio  (use -Dmcp.port before the alias)'
expect "-D in a parenthesised remark is not part of the command" "0" "$rc"
check d-sentence doc/a.md 'Run jfr-mcp --stdio. Use java -Dx=1 -jar y.jar for the rest.'
expect "-D in the next sentence is not part of the command" "0" "$rc"

# --- what is scanned ---
check changelog CHANGELOG.md '- installed jfr-mcp-dev@btraceio (renamed since)'
expect "CHANGELOG.md is history, not scanned" "0" "$rc"
check design doc/design/x.md 'jbang app install jfr2pprof@btraceio'
expect "doc/design records are not scanned" "0" "$rc"
check plans doc/plans/x.md 'jbang app install jfr2pprof@btraceio'
expect "doc/plans records are not scanned" "0" "$rc"
check java-main mod/src/main/java/a/B.java 'String hint = "jbang jfr-shell-latest@btraceio";'
expect "main-source Java is scanned" "1" "$rc"
check java-test mod/src/test/java/a/B.java 'String s = "jfr-mcp-dev@btraceio";'
expect "test-source Java is not scanned" "0" "$rc"
check installer jfr-mcp/install.sh 'jbang app install --force "jfr-mcp-dev@btraceio"'
expect "the jfr-mcp installer is scanned" "1" "$rc"
check installer-var jfr-mcp/install.sh 'jbang app install --force "${CATALOG_ALIAS}@btraceio"'
expect "a shell variable is not an alias name" "0" "$rc"
check build mod/build/doc.md 'jfr-mcp-dev@btraceio'
expect "build output is not scanned" "0" "$rc"
check release-notes .github/workflows/release.yml '            jbang jfr-shell-latest@btraceio recording.jfr'
expect "the release notes release.yml writes are scanned" "1" "$rc"
check jfrs mod/src/main/resources/examples/a.jfrs '#!/usr/bin/env -S jbang jfr-shell-latest@btraceio script -'
expect "a shipped .jfrs example is scanned" "1" "$rc"

# In a git checkout only tracked files count: an untracked scratch file does not
rm -rf "$work/g"; mkdir -p "$work/g/doc"
printf 'jbang jfr-mcp@btraceio\n' > "$work/g/doc/a.md"
git -C "$work/g" init -q && git -C "$work/g" add doc/a.md
printf 'jfr-mcp-dev@btraceio\n' > "$work/g/doc/scratch.md"
out="$("$script" --catalog "$work/catalog.json" "$work/g" 2>&1)" && rc=0 || rc=$?
expect "an untracked file in a git checkout is not scanned" "0" "$rc"
git -C "$work/g" add doc/scratch.md
out="$("$script" --catalog "$work/catalog.json" "$work/g" 2>&1)" && rc=0 || rc=$?
expect "  and is once tracked" "1" "$rc"

# --- the catalog itself ---
check missing doc/a.md 'x'
out="$("$script" --catalog "$work/nope.json" "$work/r" 2>&1)" && rc=0 || rc=$?
expect "an unreadable catalog is an error (2), not a pass" "2" "$rc"
printf '{"not":"a catalog"}' > "$work/bad.json"
out="$("$script" --catalog "$work/bad.json" "$work/r" 2>&1)" && rc=0 || rc=$?
expect "a file that is not a catalog is an error (2)" "2" "$rc"
printf '{"aliases":[]}' > "$work/bad.json"
out="$("$script" --catalog "$work/bad.json" "$work/r" 2>&1)" && rc=0 || rc=$?
expect "aliases that are not an object are an error (2)" "2" "$rc"
printf '{"aliases":{}}' > "$work/bad.json"
out="$("$script" --catalog "$work/bad.json" "$work/r" 2>&1)" && rc=0 || rc=$?
expect "an empty (truncated) catalog is an error (2), not a reason to fail every doc" "2" "$rc"

# --- usage ---
out="$("$script" --catalog "$work/catalog.json" "$work/no-such-root" 2>&1)" && rc=0 || rc=$?
expect "a root that does not exist is an error (2), not clean" "2" "$rc"
out="$("$script" --catalog 2>&1)" && rc=0 || rc=$?
expect "--catalog without a value is a usage error (2)" "2" "$rc"
out="$("$script" --catalog="$work/catalog.json" "$work/r" 2>&1)" && rc=0 || rc=$?
expect "--catalog=<file> works" "0" "$rc"

# --- no temp file left behind ---
mkdir -p "$work/tmp"
TMPDIR="$work/tmp" "$script" --catalog "$work/catalog.json" "$work/r" > /dev/null 2>&1 || true
expect "the catalog copy is removed" "0" "$(find "$work/tmp" -type f | wc -l | tr -d ' ')"

echo "test_check_jbang_refs.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
