#!/usr/bin/env bash
# jbang-catalog.sh — the btraceio/jbang-catalog files each release plane owns, and moving them.
#
# Usage:
#   scripts/jbang-catalog.sh artifact <plane>                 the artifactId whose presence on
#                                                             Maven Central gates the plane
#   scripts/jbang-catalog.sh status <catalog-dir> <plane> <version>
#                                                             "current", or "behind <found>"
#   scripts/jbang-catalog.sh update <catalog-dir> <plane> <version>
#                                                             point the plane's files at <version>
#
# A plane moves only its own files (doc/agents/Release.md, "jbang-catalog"):
#   shell  the jafar-shell alias (io.btrace:jafar-shell:<v>), jafar-shell.java (<v>) and
#          jafar-shell-latest.java (<v>-SNAPSHOT)
#   mcp    the jfr-mcp alias (io.btrace:jfr-mcp:<v>) and jfr-mcp-latest.java (<v>-SNAPSHOT)
#   core   jafar-tools-latest.java (<v>-SNAPSHOT); the plane has no pinned alias
# The -latest wrappers track the plane's development version, the newest release + -SNAPSHOT,
# as main derives it (gradle/version-from-tag.gradle). Any other plane has no catalog files: its
# status is "current" and update changes nothing. Used by release.yml (update-jbang-catalog) and
# sync-jbang-catalog.yml, so both make the same edits.
set -euo pipefail

usage() { echo "Usage: $0 artifact <plane> | status|update <catalog-dir> <plane> <version>" >&2; exit 2; }
[ $# -ge 2 ] || usage
cmd="$1"

artifact_of() {
    case "$1" in
        shell) echo jafar-shell ;;
        mcp) echo jfr-mcp ;;
        core) echo jafar-tools ;;
        *) echo "" ;;
    esac
}

if [ "$cmd" = artifact ]; then
    [ $# -eq 2 ] || usage
    artifact_of "$2"
    exit 0
fi

[ $# -eq 4 ] || usage
dir="$2" plane="$3" version="$4"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
    || { echo "ERROR: '$version' is not a plain X.Y.Z release version" >&2; exit 2; }
[ -f "$dir/jbang-catalog.json" ] || { echo "ERROR: no jbang-catalog.json in $dir" >&2; exit 2; }

alias_version() { # the version an alias pins: the third part of io.btrace:<a>:<v>
    jq -r --arg a "$1" '.aliases[$a]["script-ref"] // ""' "$dir/jbang-catalog.json" | cut -d: -f3
}
deps_version() { # the version of the //DEPS io.btrace:<artifact> line in <file>
    sed -n "s|^//DEPS io\\.btrace:$2:\\(.*\\)\$|\\1|p" "$dir/$1" | head -1
}

# The version that decides whether the plane is current: its pinned alias, or for core (no alias)
# its -latest wrapper less the -SNAPSHOT
found_version() {
    case "$plane" in
        shell) alias_version jafar-shell ;;
        mcp) alias_version jfr-mcp ;;
        core) deps_version jafar-tools-latest.java jafar-tools | sed 's/-SNAPSHOT$//' ;;
        *) echo "$version" ;;
    esac
}

set_alias() { # set_alias <alias> <artifact>
    jq --arg a "$1" --arg ref "io.btrace:$2:$version" '.aliases[$a]["script-ref"] = $ref' \
        "$dir/jbang-catalog.json" > "$dir/jbang-catalog.json.tmp"
    mv "$dir/jbang-catalog.json.tmp" "$dir/jbang-catalog.json"
}
set_deps() { # set_deps <file> <artifact> <version>: only an existing //DEPS line of that artifact
    [ -f "$dir/$1" ] || { echo "ERROR: $dir/$1 not found" >&2; exit 1; }
    grep -q "^//DEPS io\\.btrace:$2:" "$dir/$1" \
        || { echo "ERROR: $1 has no //DEPS io.btrace:$2 line" >&2; exit 1; }
    sed -i.bak "s|^//DEPS io\\.btrace:$2:.*|//DEPS io.btrace:$2:$3|" "$dir/$1"
    rm -f "$dir/$1.bak"
}

case "$cmd" in
    status)
        found=$(found_version)
        if [ "$found" = "$version" ]; then echo current; else echo "behind ${found:-none}"; fi
        ;;
    update)
        case "$plane" in
            shell)
                set_alias jafar-shell jafar-shell
                set_deps jafar-shell.java jafar-shell "$version"
                set_deps jafar-shell-latest.java jafar-shell "$version-SNAPSHOT"
                ;;
            mcp)
                set_alias jfr-mcp jfr-mcp
                set_deps jfr-mcp-latest.java jfr-mcp "$version-SNAPSHOT"
                ;;
            core)
                set_deps jafar-tools-latest.java jafar-tools "$version-SNAPSHOT"
                ;;
            *) echo "The $plane plane has no JBang catalog files; nothing to update" ;;
        esac
        ;;
    *) usage ;;
esac
