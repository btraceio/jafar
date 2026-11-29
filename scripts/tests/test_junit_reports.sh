#!/usr/bin/env bash
# test_junit_reports.sh — the Combined Test Report counts every JDK's JUnit results.
#
# Why this exists: pr-tests.yml downloaded the junit-xml-jdk-8 and junit-xml-jdk-21 artifacts
# into one directory (merge-multiple). Both hold TEST-io.jafar.parser.ClassDefinerTest.xml, so
# one overwrote the other and the PR comment's total changed between identical runs (4036 vs
# 4033 on #351, #352). Each artifact now gets its own directory; scripts/junit-totals.sh and
# scripts/failing-set.sh must read them all.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
workflow="$repo/.github/workflows/pr-tests.yml"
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

# suite <file> <tests> <failures> <skipped> [failing test name]
suite() {
    mkdir -p "$(dirname "$1")"
    {
        echo "<testsuite name=\"io.jafar.parser.ClassDefinerTest\" tests=\"$2\" failures=\"$3\" errors=\"0\" skipped=\"$4\">"
        if [ -n "${5:-}" ]; then
            echo "  <testcase classname=\"io.jafar.parser.ClassDefinerTest\" name=\"$5\"><failure message=\"x\"/></testcase>"
        fi
        echo "</testsuite>"
    } > "$1"
}

# --- the layout CI now produces: one directory per artifact, a file name in both ---
r="$work/reports"
suite "$r/junit-xml-jdk-8/TEST-io.jafar.parser.ClassDefinerTest.xml" 5 0 1
suite "$r/junit-xml-jdk-21/TEST-io.jafar.parser.ClassDefinerTest.xml" 8 1 0 "definesOnJdk21"
suite "$r/junit-xml-jdk-21/TEST-io.jafar.Other.xml" 2 0 0
printf '<testsuite name="half' > "$r/junit-xml-jdk-21/TEST-half-written.xml"

totals="$("$repo/scripts/junit-totals.sh" "$r")"
expect "totals add both JDKs' copies of a shared file name" "TOTAL=15" "$(grep '^TOTAL=' <<<"$totals")"
expect "  failures" "FAIL=1" "$(grep '^FAIL=' <<<"$totals")"
expect "  skipped" "SKIP=1" "$(grep '^SKIP=' <<<"$totals")"
expect "  passed = total - failed - errors - skipped" "PASS=13" "$(grep '^PASS=' <<<"$totals")"
out="$("$repo/scripts/junit-totals.sh" "$work/nope" 2>&1)" && rc=0 || rc=$?
expect "junit-totals refuses a missing directory (2)" "2" "$rc"

# failing-set reads *.xml directly inside each root it is given: the workflow passes reports
# and each artifact directory
(shopt -s nullglob; cd "$work" && "$repo/scripts/failing-set.sh" reports reports/*/) > "$work/failing.txt"
expect "the failing set has the failure from the JDK 21 copy" \
    "io.jafar.parser.ClassDefinerTest.definesOnJdk21" "$(cat "$work/failing.txt")"

# --- the workflow wires it that way ---
download="$(awk '/- name: Download all JUnit XML artifacts/{f=1} f&&/path: reports/{print; exit} f' "$workflow")"
expect "the junit-xml download keeps one directory per artifact (no merge-multiple)" \
    "0" "$(grep -c 'merge-multiple' <<<"$download" || true)"
expect "the PR comment's totals come from scripts/junit-totals.sh" \
    "1" "$(grep -c 'scripts/junit-totals.sh reports > summary.env' "$workflow")"
expect "the failing set reads each artifact's directory" \
    "1" "$(grep -c 'scripts/failing-set.sh reports reports/\*/' "$workflow")"
expect "the annotations read reports at any depth" \
    "1" "$(grep -c "path: reports/\*\*/\*.xml" "$workflow")"

echo "test_junit_reports.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
