#!/usr/bin/env bash
# release-notes.sh — print the CHANGELOG.md section a release tag matches.
#
# Usage: scripts/release-notes.sh <CHANGELOG.md> <tag> <version>
#
# A section starts at a `## [<tag>]` header (vX.Y.Z for the shell plane, <plane>/vX.Y.Z for
# the rest) or, the pre-split layout, a `## [<version>]` header, and ends before the next
# `## [` header. Prints nothing when no section matches (release.yml then falls back to
# "Release <version>").
set -euo pipefail
[ $# -eq 3 ] || { echo "Usage: $0 <CHANGELOG.md> <tag> <version>" >&2; exit 2; }
awk -v tag="$2" -v ver="$3" '
  /^## / && section == 1 { exit }   # the next section, of any form: this one is complete
  /^## \[/ {
    h = $0
    sub(/^## \[/, "", h)
    sub(/\].*$/, "", h)
    if (h == tag || h == ver) { section = 1 }
  }
  section == 1 { print }
' "$1"
