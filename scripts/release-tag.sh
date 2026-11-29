#!/usr/bin/env bash
# release-tag.sh — the plane and version a release tag names, as release.yml's prepare job uses them.
#
# Usage: scripts/release-tag.sh <tag>
# Prints "<plane> <version>": a bare vX.Y.Z tag is the shell plane, <plane>/vX.Y.Z any other.
# Exits 1, saying why, for anything else; a version is always plain X.Y.Z (no leading v).
set -euo pipefail

[ $# -eq 1 ] || { echo "Usage: $0 <tag>" >&2; exit 2; }
tag="$1"
case "$tag" in
    v[0-9]*) plane="shell" ;;
    core/v[0-9]*) plane="core" ;;
    mcp/v[0-9]*) plane="mcp" ;;
    llm-anthropic/v[0-9]*) plane="llm-anthropic" ;;
    llm-openai/v[0-9]*) plane="llm-openai" ;;
    *) echo "ERROR: tag '$tag' is not a release tag (vX.Y.Z or <plane>/vX.Y.Z with plane core, mcp, llm-anthropic, llm-openai)" >&2; exit 1 ;;
esac
# Drop the plane prefix, if any, then the v: 'v0.30.0' and 'core/v0.30.0' both give 0.30.0
version="${tag##*/}"
version="${version#v}"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
    || { echo "ERROR: tag '$tag' does not end in vX.Y.Z" >&2; exit 1; }
echo "$plane $version"
