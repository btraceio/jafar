#!/usr/bin/env bash
# jbang-catalog.sh — the btraceio/jbang-catalog files each release plane owns, and moving them.
#
# Usage:
#   scripts/jbang-catalog.sh artifact <plane>                 the artifactId whose presence on
#                                                             Maven Central gates the plane
#   scripts/jbang-catalog.sh status <catalog-dir> <plane> <version>
#                                                             "current", "behind <found>", or
#                                                             "ahead <found>"
#   scripts/jbang-catalog.sh update <catalog-dir> <plane> <version>
#                                                             point the plane's files at <version>,
#                                                             never lower (Release.md: entries
#                                                             never move down)
#
# A plane moves only its own files (doc/agents/Release.md, "jbang-catalog"):
#   shell  the jafar-shell alias (io.btrace:jafar-shell:<v>), jafar-shell.java (<v>) and
#          jafar-shell-latest.java (<v>-SNAPSHOT)
#   mcp    the jafar-mcp alias and the jfr-mcp alias, its former name (both io.btrace:jafar-mcp:<v>),
#          and jafar-mcp-latest.java (io.btrace:jafar-mcp:<v>-SNAPSHOT), which the jafar-mcp-latest
#          and jfr-mcp-latest aliases both run
#   core   jafar-tools-latest.java (<v>-SNAPSHOT); the plane has no pinned alias
# The -latest wrappers track the plane's development version, the newest release + -SNAPSHOT,
# as main derives it (gradle/version-from-tag.gradle). Any other plane has no catalog files: its
# status is "current" and update changes nothing. Used by release.yml (update-jbang-catalog) and
# sync-jbang-catalog.yml, so both make the same edits.
#
# The mcp plane's artifact was io.btrace:jfr-mcp up to 0.30.0 and is io.btrace:jafar-mcp from the
# release after it. The catalog pins io.btrace:jfr-mcp:0.30.0 under both alias names until that
# release; the first update of the plane rewrites the artifactId along with the version. status
# compares versions only, so the catalog as it stands at 0.30.0 reads "current", not "behind".
set -euo pipefail

usage() { echo "Usage: $0 artifact <plane> | status|update <catalog-dir> <plane> <version>" >&2; exit 2; }
[ $# -ge 2 ] || usage
cmd="$1"

artifact_of() {
    case "$1" in
        shell) echo jafar-shell ;;
        mcp) echo jafar-mcp ;;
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
    jq -e --arg a "$1" '.aliases[$a]' "$dir/jbang-catalog.json" >/dev/null \
        || { echo "ERROR: jbang-catalog.json has no '$1' alias" >&2; exit 1; }
    jq -r --arg a "$1" '.aliases[$a]["script-ref"] // ""' "$dir/jbang-catalog.json" | cut -d: -f3
}
deps_version() { # the version of the //DEPS io.btrace:<artifact> line in <file> (a CR dropped)
    [ -f "$dir/$1" ] || { echo "ERROR: $dir/$1 not found" >&2; exit 1; }
    sed -n "s|^//DEPS io\\.btrace:$2:\\([^[:space:]]*\\).*|\\1|p" "$dir/$1" | head -1
}

# compare <a> <b>: "lt", "eq" or "gt" for two X.Y.Z versions
compare() {
    [ "$1" = "$2" ] && { echo eq; return; }
    if [ "$(printf '%s\n%s\n' "$1" "$2" | sort -V | head -1)" = "$1" ]; then echo lt; else echo gt; fi
}

# The version that decides whether the plane is current: its pinned alias, or for core (no alias)
# its -latest wrapper less the -SNAPSHOT
found_version() {
    case "$plane" in
        shell) alias_version jafar-shell ;;
        mcp)
            # Both names must be at the release: the older of the two decides
            local new former
            new=$(alias_version jafar-mcp) || exit 1
            former=$(alias_version jfr-mcp) || exit 1
            if [[ "$new" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$former" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
                && [ "$(compare "$former" "$new")" = lt ]; then
                echo "$former"
            else
                echo "$new"
            fi
            ;;
        core) deps_version jafar-tools-latest.java jafar-tools | sed 's/-SNAPSHOT$//' ;;
        *) echo "$version" ;;
    esac
}

set_alias() { # set_alias <alias> <artifact>: only an existing alias, keeping its other fields
    alias_version "$1" >/dev/null
    jq --arg a "$1" --arg ref "io.btrace:$2:$version" '.aliases[$a]["script-ref"] = $ref' \
        "$dir/jbang-catalog.json" > "$dir/jbang-catalog.json.tmp"
    mv "$dir/jbang-catalog.json.tmp" "$dir/jbang-catalog.json"
}
# set_deps <file> <artifact> <version> [<former-artifact>]: only an existing //DEPS line of that
# artifact, or of the artifactId it was published under before
set_deps() {
    local file="$1" artifact="$2" v="$3" former="${4:-$2}"
    [ -f "$dir/$file" ] || { echo "ERROR: $dir/$file not found" >&2; exit 1; }
    grep -q -e "^//DEPS io\\.btrace:$artifact:" -e "^//DEPS io\\.btrace:$former:" "$dir/$file" \
        || { echo "ERROR: $file has no //DEPS io.btrace:$artifact line" >&2; exit 1; }
    # Only the coordinate: the rest of the line, a CR included, stays as it was
    sed -i.bak \
        -e "s|^//DEPS io\\.btrace:$artifact:[^[:space:]]*|//DEPS io.btrace:$artifact:$v|" \
        -e "s|^//DEPS io\\.btrace:$former:[^[:space:]]*|//DEPS io.btrace:$artifact:$v|" "$dir/$file"
    rm -f "$dir/$file.bak"
}

case "$cmd" in
    status)
        found=$(found_version)
        if [ "$found" = "$version" ]; then
            echo current
        elif [[ "$found" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] && [ "$(compare "$version" "$found")" = lt ]; then
            echo "ahead $found"
        else
            echo "behind ${found:-none}"
        fi
        ;;
    update)
        found=$(found_version)
        if [[ "$found" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] && [ "$(compare "$version" "$found")" = lt ]; then
            # An older line's release (a 0.29.x patch after 0.30.0), or a catalog moved ahead by
            # hand or by a release whose GitHub release is not out yet: not a reason to go down
            echo "The $plane plane's JBang entries are at $found, newer than $version; not moving them down"
            exit 0
        fi
        case "$plane" in
            shell)
                set_alias jafar-shell jafar-shell
                set_deps jafar-shell.java jafar-shell "$version"
                set_deps jafar-shell-latest.java jafar-shell "$version-SNAPSHOT"
                ;;
            mcp)
                # Checked before anything is written: a catalog without one of the two names is
                # refused whole, not half moved
                alias_version jafar-mcp >/dev/null
                alias_version jfr-mcp >/dev/null
                [ -f "$dir/jafar-mcp-latest.java" ] \
                    || { echo "ERROR: $dir/jafar-mcp-latest.java not found" >&2; exit 1; }
                set_alias jafar-mcp jafar-mcp
                set_alias jfr-mcp jafar-mcp
                set_deps jafar-mcp-latest.java jafar-mcp "$version-SNAPSHOT" jfr-mcp
                ;;
            core)
                set_deps jafar-tools-latest.java jafar-tools "$version-SNAPSHOT"
                ;;
            *) echo "The $plane plane has no JBang catalog files; nothing to update" ;;
        esac
        ;;
    *) usage ;;
esac
