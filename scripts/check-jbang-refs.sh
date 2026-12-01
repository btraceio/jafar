#!/usr/bin/env bash
# check-jbang-refs.sh — the JBang commands users are told to run name what btraceio/jbang-catalog has.
#
# Scans what users read and run: the markdown (except CHANGELOG.md, which records history, and the
# dated design and plan records under doc/design and doc/plans), the installers (install.sh,
# jfr-mcp/install.sh), the release notes release.yml generates, and main sources (Java messages and
# the shipped .jfrs script examples, whose shebangs run JBang). It checks:
#   1. <alias>@btraceio: the alias must be defined in the catalog's jbang-catalog.json
#   2. a link to a catalog file (github.com/btraceio/jbang-catalog/{blob,raw}/main/<file> or
#      raw.githubusercontent.com/btraceio/jbang-catalog/main/<file>): the file must be
#      jbang-catalog.json, README.md, or a launcher an alias names (its script-ref)
#   3. a -D<property> after <alias>@btraceio, or after an installed Jafar command (jafar-mcp,
#      jafar-mcp-dev, jafar-mcp-latest, their former names jfr-mcp, jfr-mcp-dev and jfr-mcp-latest,
#      jafar-shell, jafar-shell-latest, jfr-shell), in the same
#      command: JBang passes anything after the script to the program as an argument, so a system
#      property there is never set (#349)
#
# Why this exists: the catalog renamed jfr-mcp-dev to jfr-mcp-latest and dropped jfr-shell-latest,
# jfr-shell.java and jfr-mcp.java, and the docs and installer kept using them for months (#348,
# #349); -Dmcp.port after the alias left the server on port 3000 in eleven places (#353).
#
# Usage: scripts/check-jbang-refs.sh [--catalog <jbang-catalog.json path or URL>] [root]
#   The default catalog is the live one on btraceio/jbang-catalog main. Exit 0: clean; 1: problems
#   in the scanned files; 2: usage error, or the catalog or root cannot be read. Run it before
#   tagging a release (doc/agents/Release.md); CI runs it on every PR (the guardrails job).
set -euo pipefail

usage() { sed -n '2,25p' "$0" >&2; exit 2; }

catalog="https://raw.githubusercontent.com/btraceio/jbang-catalog/main/jbang-catalog.json"
root=""
while [ $# -gt 0 ]; do
    case "$1" in
        --catalog) [ $# -ge 2 ] || usage; catalog="$2"; shift 2 ;;
        --catalog=*) catalog="${1#--catalog=}"; shift ;;
        -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
        -*) usage ;;
        *) [ -z "$root" ] || usage; root="$1"; shift ;;
    esac
done
root="${root:-$(cd "$(dirname "$0")/.." && pwd)}"
[ -d "$root" ] || { echo "check-jbang-refs: $root is not a directory" >&2; exit 2; }

catalog_file="$(mktemp)"
cleanup() { rm -f "$catalog_file"; }
trap cleanup EXIT
case "$catalog" in
    http://*|https://*)
        ok=""
        for attempt in 1 2 3; do
            if curl -fsSL --max-time 30 -o "$catalog_file" "$catalog"; then ok=1; break; fi
            echo "check-jbang-refs: fetching $catalog failed (attempt $attempt of 3)" >&2
            [ "$attempt" -eq 3 ] || sleep 5
        done
        [ -n "$ok" ] || { echo "check-jbang-refs: cannot read the catalog at $catalog" >&2; exit 2; }
        ;;
    *) cp "$catalog" "$catalog_file" 2>/dev/null \
           || { echo "check-jbang-refs: cannot read the catalog at $catalog" >&2; exit 2; } ;;
esac

# Not exec: the EXIT trap removes the catalog copy once python is done
rc=0
python3 - "$root" "$catalog_file" "$catalog" <<'PY' || rc=$?
import json, pathlib, re, subprocess, sys

root = pathlib.Path(sys.argv[1]).resolve()
source = sys.argv[3]

def bad_catalog(why):
    print(f"check-jbang-refs: {source} is not a usable JBang catalog ({why})", file=sys.stderr)
    sys.exit(2)

try:
    catalog = json.load(open(sys.argv[2]))
except ValueError as e:
    bad_catalog(e)
aliases = catalog.get("aliases") if isinstance(catalog, dict) else None
if not isinstance(aliases, dict):
    bad_catalog("no 'aliases' object")
if not aliases:
    bad_catalog("'aliases' is empty")

alias_names = set(aliases)
files = {"jbang-catalog.json", "README.md"}
for a in aliases.values():
    ref = a.get("script-ref", "") if isinstance(a, dict) else ""
    if ref and ":" not in ref:          # a launcher in the repository, not a Maven coordinate
        files.add(ref)

INSTALLED = (r"(?:jafar-mcp-latest|jafar-mcp-dev|jafar-mcp|jfr-mcp-latest|jfr-mcp-dev|jfr-mcp"
             r"|jafar-shell-latest|jafar-shell|jfr-shell)")
# An alias token (catalog aliases have no dots): not the end of a longer name or of a dotted/e-mail
# local part, and not followed
# by more name or a domain (dev@btraceio.org); a sentence-ending '.' still counts
alias_re = re.compile(r"(?<![\w.@/-])([A-Za-z0-9_-]+)@btraceio(?![\w-]|\.[A-Za-z])")
file_re = re.compile(
    r"(?:github\.com/btraceio/jbang-catalog/(?:blob|raw)/main/"
    r"|raw\.githubusercontent\.com/btraceio/jbang-catalog/main/)([A-Za-z0-9._/-]+)")
# One command: it ends at a shell separator, a comment, the end of an inline code span, a
# parenthesis that opens a remark, or the end of a sentence
SEG = r"(?:(?!\.\s|\s\()[^`|;&#\n])*?"
late_d_alias = re.compile(r"(?<![\w.@/-])[A-Za-z0-9_-]+@btraceio(?![\w-]|\.[A-Za-z])" + SEG + r"\s(-D[A-Za-z][\w.]*)")
late_d_cmd = re.compile(r"(?:^|(?<=[\s`'\"(]))" + INSTALLED + r"(?=\s)" + SEG + r"\s(-D[A-Za-z][\w.]*)")
plugin_ctx = re.compile(r"plugin\s+(?:install|uninstall|enable|disable|update)\s+$")

SKIP_DIRS = {"site", "build", ".git", ".gradle", "node_modules", "out"}
SKIP_PREFIXES = (("doc", "design"), ("doc", "plans"))
EXTRA = ("install.sh", "jfr-mcp/install.sh", ".github/workflows/release.yml")

def in_main_sources(parts):
    return any(parts[i] == "src" and parts[i + 1] == "main" for i in range(len(parts) - 1))

def scanned(rel):
    parts = rel.parts
    if rel.as_posix() in EXTRA:
        return True
    if SKIP_DIRS & set(parts) or any(parts[:len(x)] == x for x in SKIP_PREFIXES):
        return False
    if rel.suffix == ".md":
        return rel.name != "CHANGELOG.md"
    if rel.suffix in (".java", ".jfrs"):
        return in_main_sources(parts)
    return False

# Tracked files when root is a git checkout (no build output or scratch files); else a walk
try:
    out = subprocess.run(["git", "-C", str(root), "ls-files", "-z"], capture_output=True, check=True)
    candidates = [pathlib.PurePosixPath(p) for p in out.stdout.decode().split("\0") if p]
    candidates = [p for p in candidates if (root / p).is_file()]
except (OSError, subprocess.CalledProcessError):
    candidates = [p.relative_to(root) for p in root.rglob("*")
                  if p.is_file() and not (SKIP_DIRS & set(p.relative_to(root).parts))]
docs = sorted(rel for rel in candidates if scanned(rel))

problems = []
for rel in docs:
    text = (root / rel).read_text(encoding="utf-8", errors="replace")
    for n, line in enumerate(text.splitlines(), 1):
        for m in alias_re.finditer(line):
            if plugin_ctx.search(line[:m.start()]):
                continue
            if m.group(1) not in alias_names:
                problems.append(f"{rel}:{n}: {m.group(1)}@btraceio is not an alias in the catalog")
        for m in file_re.finditer(line):
            f = m.group(1).rstrip(".,)")
            if f not in files:
                problems.append(f"{rel}:{n}: jbang-catalog has no {f}")
        for pat in (late_d_alias, late_d_cmd):
            for m in pat.finditer(line):
                problems.append(
                    f"{rel}:{n}: {m.group(1)} after the alias/command is a program argument, "
                    f"not a system property; put it before the alias (jbang -D... <alias>@btraceio) "
                    f"or in JAVA_TOOL_OPTIONS")

problems = list(dict.fromkeys(problems))
for p in problems:
    print(p)
if problems:
    print(f"check-jbang-refs: {len(problems)} problem(s) against {source}; its aliases: "
          + ", ".join(sorted(alias_names))
          + ". If the catalog changed rather than this branch, the docs must follow it.",
          file=sys.stderr)
    sys.exit(1)
print(f"check-jbang-refs: clean ({len(docs)} files, {len(alias_names)} catalog aliases)")
PY
exit "$rc"
