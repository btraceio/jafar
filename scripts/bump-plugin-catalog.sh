#!/usr/bin/env bash
# bump-plugin-catalog.sh — point the released plane's plugins in jfr-shell-plugins.json at a version.
#
# Usage: scripts/bump-plugin-catalog.sh <catalog.json> <plane> <version>
#
# Each catalog entry's artifactId is a Gradle project; its plane is the one
# gradle/version-from-tag.gradle maps it to (planeByProject, default shell), read from that
# file so the two cannot drift. Only the entries of <plane> move, and none moves down:
# an entry already at a newer version keeps it. Entries of other planes are left as they
# are (doc/agents/Release.md: "only the released plane's entries move ... never .plugins[]
# mass-bump"). A release of a plane with no plugin entries (core, mcp) changes nothing.
#
# Prints one line per entry it moved; exits 0 when nothing needed to move.
set -euo pipefail

[ $# -eq 3 ] || { echo "Usage: $0 <catalog.json> <plane> <version>" >&2; exit 2; }
catalog="$1" plane="$2" version="$3"
repo="$(cd "$(dirname "$0")/.." && pwd)"
planes_file="${PLANES_FILE:-$repo/gradle/version-from-tag.gradle}"

case "$version" in
    *[!0-9.]* | "" ) echo "ERROR: '$version' is not a plain X.Y.Z release version" >&2; exit 2 ;;
esac

# planeByProject as a JSON object {"project": "plane", ...}
planes_json=$(
    sed -n '/^def planeByProject = \[/,/^\]/p' "$planes_file" \
        | grep -o "'[A-Za-z0-9._-]*': *'[A-Za-z0-9._-]*'" \
        | sed -E "s/'([^']*)': *'([^']*)'/\"\1\": \"\2\"/" \
        | paste -sd, - \
        | sed 's/^/{/; s/$/}/'
)
[ "$planes_json" != "{}" ] || { echo "ERROR: no planeByProject entries in $planes_file" >&2; exit 2; }

# jq has no semver compare: compare dotted numbers as arrays of numbers
jq --arg plane "$plane" --arg ver "$version" --argjson planes "$planes_json" '
  def nums: split(".") | map(tonumber);
  .plugins |= with_entries(
    if (($planes[.value.artifactId] // "shell") == $plane)
       and (($ver | nums) > (.value.latestVersion | nums))
    then .value.latestVersion = $ver
    else . end)
' "$catalog" > "$catalog.tmp"

jq -r --slurpfile before "$catalog" '
  .plugins | to_entries[]
  | select(.value.latestVersion != $before[0].plugins[.key].latestVersion)
  | "moved \(.key) (\(.value.artifactId)): \($before[0].plugins[.key].latestVersion) -> \(.value.latestVersion)"
' "$catalog.tmp"
mv "$catalog.tmp" "$catalog"
