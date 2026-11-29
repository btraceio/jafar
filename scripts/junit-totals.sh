#!/usr/bin/env bash
# junit-totals.sh — the totals of every JUnit XML report under a directory, as the "Combined
# JUnit Test Report" PR comment shows them.
#
# Sums the tests, failures, errors and skipped attributes of every <testsuite> in every *.xml
# file under <root>, at any depth: CI downloads each JDK's junit-xml artifact into its own
# subdirectory, because the artifacts share file names (TEST-<class>.xml for a class tested on
# both JDKs) and one directory kept only one of them, so the total changed from run to run (#352).
# A report that cannot be parsed is skipped, not fatal: a half-written XML file is not a result.
#
# Prints shell assignments, for `. <(scripts/junit-totals.sh reports)` or a file:
#   TOTAL=<tests> FAIL=<failures> ERR=<errors> SKIP=<skipped> PASS=<tests - the other three>
#
# Usage: scripts/junit-totals.sh <root>
set -euo pipefail

[ $# -eq 1 ] && [ -d "$1" ] || { echo "Usage: $0 <directory of JUnit XML reports>" >&2; exit 2; }

exec python3 - "$1" <<'PY'
import pathlib, sys, xml.etree.ElementTree as ET

tests = fail = errs = skipped = 0
for path in sorted(pathlib.Path(sys.argv[1]).rglob("*.xml")):
    try:
        root = ET.parse(path).getroot()
    except (ET.ParseError, OSError):
        continue  # a half-written report is not a test result
    if root.tag.endswith("testsuite"):
        suites = [root]
    else:
        suites = [el for el in root if el.tag.endswith("testsuite")]
    for s in suites:
        tests += int(s.attrib.get("tests", 0))
        fail += int(s.attrib.get("failures", 0))
        errs += int(s.attrib.get("errors", 0))
        skipped += int(s.attrib.get("skipped", 0))
print(f"TOTAL={tests}\nFAIL={fail}\nERR={errs}\nSKIP={skipped}\nPASS={tests - fail - errs - skipped}")
PY
