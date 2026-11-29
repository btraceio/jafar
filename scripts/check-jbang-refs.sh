#!/usr/bin/env bash
# check-jbang-refs.sh — the docs' JBang commands name what btraceio/jbang-catalog has.
#
# Scans what users read and run: the markdown (except CHANGELOG.md, which records history, and the
# dated design and plan records under doc/design and doc/plans), the installers (install.sh,
# jfr-mcp/install.sh) and main-source Java, whose messages print commands. It checks:
#   1. <alias>@btraceio: the alias must be defined in the catalog's jbang-catalog.json
#   2. a link to a catalog file (github.com/btraceio/jbang-catalog/{blob,raw}/main/<file> or
#      raw.githubusercontent.com/btraceio/jbang-catalog/main/<file>): the file must be
#      jbang-catalog.json, README.md, or a launcher an alias names (its script-ref)
#   3. a -D<property> after <alias>@btraceio, or after an installed Jafar command (jfr-mcp,
#      jfr-mcp-dev, jafar-shell, jfr-shell) on the same command: JBang passes anything after the
#      script to the program as an argument, so a system property there is never set (#349)
#
# Why this exists: the catalog renamed jfr-mcp-dev to jfr-mcp-latest and dropped jfr-shell-latest,
# jfr-shell.java and jfr-mcp.java, and the docs and installer kept using them for months (#348,
# #349); -Dmcp.port after the alias left the server on port 3000 in eleven places.
#
# Usage: scripts/check-jbang-refs.sh [--catalog <jbang-catalog.json path or URL>] [root]
#   The default catalog is the live one on btraceio/jbang-catalog main. Run it before tagging a
#   release (doc/agents/Release.md); CI runs it on every PR (the guardrails job).
set -euo pipefail

catalog="https://raw.githubusercontent.com/btraceio/jbang-catalog/main/jbang-catalog.json"
root=""
while [ $# -gt 0 ]; do
    case "$1" in
        --catalog) catalog="$2"; shift 2 ;;
        -h|--help) sed -n '2,21p' "$0"; exit 0 ;;
        *) root="$1"; shift ;;
    esac
done
root="${root:-$(cd "$(dirname "$0")/.." && pwd)}"

catalog_file="$(mktemp)"
trap 'rm -f "$catalog_file"' EXIT
case "$catalog" in
    http://*|https://*)
        ok=""
        for attempt in 1 2 3; do
            if curl -fsSL --max-time 30 -o "$catalog_file" "$catalog"; then ok=1; break; fi
            echo "check-jbang-refs: fetching $catalog failed (attempt $attempt)" >&2
            sleep 5
        done
        [ -n "$ok" ] || { echo "check-jbang-refs: cannot read the catalog at $catalog" >&2; exit 2; }
        ;;
    *) cp "$catalog" "$catalog_file" 2>/dev/null \
           || { echo "check-jbang-refs: cannot read the catalog at $catalog" >&2; exit 2; } ;;
esac

exec python3 - "$root" "$catalog_file" "$catalog" <<'PY'
import json, pathlib, re, sys

root = pathlib.Path(sys.argv[1]).resolve()
try:
    catalog = json.load(open(sys.argv[2]))
    aliases = catalog["aliases"]
except (ValueError, KeyError, TypeError) as e:
    print(f"check-jbang-refs: {sys.argv[3]} is not a JBang catalog ({e})", file=sys.stderr)
    sys.exit(2)

alias_names = set(aliases)
files = {"jbang-catalog.json", "README.md"}
for a in aliases.values():
    ref = a.get("script-ref", "") if isinstance(a, dict) else ""
    if ref and ":" not in ref:          # a file in the repository, not a Maven coordinate
        files.add(ref)

INSTALLED = r"(?:jfr-mcp-dev|jfr-mcp|jafar-shell|jfr-shell)"
alias_re = re.compile(r"(?<![\w.@/-])([A-Za-z0-9._-]+)@btraceio(?![\w-])")
file_re = re.compile(
    r"(?:github\.com/btraceio/jbang-catalog/(?:blob|raw)/main/"
    r"|raw\.githubusercontent\.com/btraceio/jbang-catalog/main/)([A-Za-z0-9._/-]+)")
# A command segment: stops at a shell separator, a comment or the end of an inline code span
SEG = r"[^`|;&#\n]*?"
late_d_alias = re.compile(r"[A-Za-z0-9._-]+@btraceio(?![\w-])" + SEG + r"\s(-D[A-Za-z][\w.]*)")
late_d_cmd = re.compile(r"(?:^|[\s`'\"(])" + INSTALLED + r"(?=\s)" + SEG + r"\s(-D[A-Za-z][\w.]*)")

SKIP_DIRS = {"site", "build", ".git", ".gradle", "node_modules", "out"}
SKIP_PREFIXES = (("doc", "design"), ("doc", "plans"))

def scanned(p):
    parts = p.relative_to(root).parts
    if SKIP_DIRS & set(parts) or any(parts[:len(x)] == x for x in SKIP_PREFIXES):
        return False
    if p.suffix == ".md":
        return p.name != "CHANGELOG.md"
    if p.suffix == ".java":
        return "src" in parts and "main" in parts[parts.index("src") + 1:parts.index("src") + 2]
    return False

docs = sorted(p for p in root.rglob("*") if p.is_file() and scanned(p))
docs += [root / s for s in ("install.sh", "jfr-mcp/install.sh") if (root / s).is_file()]
# '/plugin install jafar@btraceio' is a Claude Code plugin marketplace, not a JBang alias
plugin_ctx = re.compile(r"plugin\s+(?:install|uninstall|enable|disable|update)\s+$")
problems = []
for path in docs:
    rel = path.relative_to(root)
    for n, line in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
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

for p in dict.fromkeys(problems):
    print(p)
if problems:
    print(f"check-jbang-refs: {len(set(problems))} problem(s); catalog aliases: "
          + ", ".join(sorted(alias_names)), file=sys.stderr)
    sys.exit(1)
print(f"check-jbang-refs: clean ({len(docs)} documents, {len(alias_names)} catalog aliases)")
PY
