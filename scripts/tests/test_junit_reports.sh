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
forks="$repo/.github/workflows/pr-results-comment.yml"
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
suite "$r/junit-xml-jdk-8/TEST-io.jafar.parser.ClassDefinerTest.xml" 5 1 1 "definesOnJdk8"
suite "$r/junit-xml-jdk-21/TEST-io.jafar.parser.ClassDefinerTest.xml" 8 1 0 "definesOnJdk21"
suite "$r/junit-xml-jdk-21/TEST-io.jafar.Other.xml" 2 0 0
printf '<testsuite name="half' > "$r/junit-xml-jdk-21/TEST-half-written.xml"

totals="$("$repo/scripts/junit-totals.sh" "$r")"
expect "totals add both JDKs' copies of a shared file name" "TOTAL=15" "$(grep '^TOTAL=' <<<"$totals")"
expect "  failures" "FAIL=2" "$(grep '^FAIL=' <<<"$totals")"
expect "  skipped" "SKIP=1" "$(grep '^SKIP=' <<<"$totals")"
expect "  passed = total - failed - errors - skipped" "PASS=12" "$(grep '^PASS=' <<<"$totals")"
printf '<testsuite name="x" tests="abc" failures="0" errors="0" skipped="0"/>' > "$work/odd.xml"
mkdir -p "$work/odd" && mv "$work/odd.xml" "$work/odd/" && suite "$work/odd/TEST-ok.xml" 4 0 0
expect "a report with a non-numeric count is skipped, not fatal" "TOTAL=4" \
    "$("$repo/scripts/junit-totals.sh" "$work/odd" 2>&1 | grep '^TOTAL=')"
out="$("$repo/scripts/junit-totals.sh" "$work/nope" 2>&1)" && rc=0 || rc=$?
expect "junit-totals refuses a missing directory (2)" "2" "$rc"

# failing-set reads *.xml directly inside each root it is given: the workflow passes reports
# and each artifact directory
(shopt -s nullglob; cd "$work" && "$repo/scripts/failing-set.sh" reports reports/*/) > "$work/failing.txt"
expect "the failing set has the failures from both JDKs' copies" \
    "io.jafar.parser.ClassDefinerTest.definesOnJdk21 io.jafar.parser.ClassDefinerTest.definesOnJdk8" \
    "$(tr '\n' ' ' < "$work/failing.txt" | sed 's/ $//')"

# Nothing downloaded: only the placeholder the workflow writes into reports itself
p="$work/placeholder/reports"; mkdir -p "$p"
echo '<testsuite name="placeholder" tests="0" failures="0" errors="0" skipped="0"/>' > "$p/placeholder.xml"
expect "the placeholder alone totals 0" "TOTAL=0" "$("$repo/scripts/junit-totals.sh" "$p" | grep '^TOTAL=')"
(shopt -s nullglob; cd "$work/placeholder" && "$repo/scripts/failing-set.sh" reports reports/*/) > "$work/none.txt"
expect "no failures leaves the failing-set file empty (the step summary checks -s)" \
    "0" "$(wc -c < "$work/none.txt" | tr -d ' ')"

# --- the workflow wires it that way ---
# every download of junit-xml artifacts, from the parsed workflows: (file, name/pattern, path, merge)
# (no PyYAML on the runner) A step is the block that starts at a "- " line at the indent of the
# first item under "steps:"; its keys are its "key: value" lines (every value kept), comments dropped
downloads="$(python3 -I - "$workflow" "$forks" <<'PY'
import re, sys
for f in sys.argv[1:]:
    steps, cur, indent, after_steps = [], None, None, False
    for line in open(f):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        lead = len(line) - len(line.lstrip())
        if re.match(r"^\s*steps:\s*$", line):
            after_steps, indent, cur = True, None, None
            continue
        if after_steps and line.lstrip().startswith("- ") and indent is None:
            indent = lead
        if indent is not None and lead < indent:
            after_steps, indent, cur = False, None, None
            continue
        if indent is not None and lead == indent and line.lstrip().startswith("- "):
            cur = {}
            steps.append(cur)
        if cur is not None:
            kv = re.match(r"^\s*(?:- )?([\w-]+):\s*(.*?)\s*(?:#.*)?$", line)
            if kv and kv.group(2):
                cur.setdefault(kv.group(1), []).append(kv.group(2))
    for w in steps:
        # a step's own "name:" and its artifact's "with: name:" are both "name" keys
        what = next((v for v in w.get("pattern", []) + w.get("name", []) if v.startswith("junit-xml")), "")
        if any("download-artifact" in u for u in w.get("uses", [])) and what:
            print(f.rsplit("/", 1)[-1], what, ",".join(w.get("path", [])),
                  ",".join(w.get("merge-multiple", ["false"])).capitalize())
PY
)"
expect "pr-tests.yml downloads junit-xml-jdk-* into one directory per artifact" \
    "pr-tests.yml junit-xml-jdk-* reports False" "$(grep '^pr-tests.yml' <<<"$downloads")"
expect "the fork comment workflow downloads junit-xml-jdk-* into one directory per artifact" \
    "pr-results-comment.yml junit-xml-jdk-* reports False" \
    "$(grep '^pr-results-comment.yml' <<<"$downloads" | paste -sd'|')"
expect "the fork comment's totals come from scripts/junit-totals.sh" \
    "1" "$(grep -c 'scripts/junit-totals.sh reports > summary.env' "$forks")"
expect "the PR comment's totals come from scripts/junit-totals.sh" \
    "1" "$(grep -c 'scripts/junit-totals.sh reports > summary.env' "$workflow")"
expect "the failing set reads each artifact's directory" \
    "1" "$(grep -c 'scripts/failing-set.sh reports reports/\*/' "$workflow")"
expect "the annotations read reports at any depth" \
    "1" "$(grep -c "path: reports/\*\*/\*.xml" "$workflow")"

echo "test_junit_reports.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
