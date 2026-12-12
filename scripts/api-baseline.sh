#!/usr/bin/env bash
set -euo pipefail

# ---------------------------------------------------------------------------
# api-baseline.sh — materialize the japicmp baseline artifact for every gated
# API surface in gradle/api-surfaces.txt (the single list of surfaces, R7).
#
# Per row, the baseline tag is derived per plane via
# scripts/derive-version.sh --plane <P> --baseline-tag — never a hardcoded
# version, never 0.0.0: a plane with no qualifying tag fails loudly, naming
# the plane and the surface (R3).
#
#   maven rows  download io.btrace:<artifactId>:<version> directly from
#              ${JAFAR_MAVEN_REPO_URL:-https://repo1.maven.org/maven2} with
#              curl and verify the jar's .sha1. Baselines are NEVER resolved
#              through Gradle: settings.gradle's composite substitution would
#              replace io.btrace:jafar-* with the current project and compare
#              current code with itself (spec Risk 1 / AC-1.4). When the repo
#              override is set it is printed, so a test repo is never silent
#              (R3). A row written maven:<artifactId>,<formerArtifactId> names
#              an artifact that was renamed: a baseline version released
#              before the rename is on Maven Central under the former
#              artifactId only, and is fetched from there, saying so.
#   tag rows   build :<project>:jar in a TEMPORARY git worktree of the plane's
#              baseline tag — outside the repo tree, so the doc-link and
#              failing-set scans never see it — then copy the plain jar
#              (never -sources, -javadoc, -all or -plain). Rows sharing a tag
#              are built in ONE gradle invocation. The worktrees are removed
#              and pruned on exit, even on failure.
#
# Output (default build/api-baseline/), per surface <s>:
#   <out>/<s>/baseline.jar  the baseline jar
#   <out>/<s>/BASELINE      provenance stamp (key=value): surface, kind, tag,
#                           version, sha256; maven rows add coordinates and
#                           url, tag rows add commit. gradle/api-compat.gradle
#                           logs this provenance and refuses a baseline equal
#                           to the current output (AC-1.4).
#   <out>/manifest.txt      one line per surface:
#                           <surface>\t<path>\t<sha256-of-jar>
#
# A row whose stamp already carries the same tag and a matching jar sha256 is
# skipped with "cached".
#
# Run from inside the repository whose tags define the baselines. Gradle in
# the tag worktree inherits this shell's JAVA_HOME and runs
# ${JAFAR_API_BASELINE_GRADLEW:-./gradlew} --no-daemon (the override exists so
# the hermetic tests can stub the build; the real fetch against
# repo1.maven.org runs in CI, never in a test — network in tests is flake).
#
# Before deriving anything, the local release tags are compared with
# ${JAFAR_API_BASELINE_REMOTE:-origin} (git ls-remote): a release tag the
# remote has and this clone lacks makes every derived baseline stale (a clone
# without v0.30.0 compares against v0.29.0 and reports changes v0.30.0
# already shipped as breaks), so that exits 1 naming the tags and the fetch
# command. An unreachable or missing remote only warns.
#
# Usage: api-baseline.sh [--surfaces F] [--out DIR] [--only S[,S...]]
#
# Every function is defined before main(), and main() only runs when this
# file is executed, so scripts/tests/test_api_baseline.sh can source it and
# unit-test the table parsing. The surface->plane mapping lives in the table,
# not in code (one list, R7).
# ---------------------------------------------------------------------------

die() { printf 'api-baseline: %s\n' "$*" >&2; exit 1; }

# Directory of this script (works when executed and when sourced).
self_dir() { cd "$(dirname "${BASH_SOURCE[0]}")" && pwd; }

sha_of() { # sha_of <1|256> <file> -> hex digest
    if command -v shasum >/dev/null 2>&1; then
        shasum -a "$1" "$2" | awk '{print $1}'
    elif command -v "sha$1sum" >/dev/null 2>&1; then
        "sha$1sum" "$2" | awk '{print $1}'
    else
        die "no sha tool found (need shasum or sha$1sum)"
    fi
}

stamp_get() { # stamp_get <BASELINE file> <key> -> value (empty when absent)
    [[ -f "$1" ]] || return 0
    awk -F= -v k="$2" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$1"
}

# parse_surfaces <file>: the unit-testable read of the surface table. Prints
# one TSV row per surface: surface, project, plane, baseline, includes.
# Blank lines and '#' comments are skipped; malformed rows are refused (R3).
parse_surfaces() {
    local f="$1" line surface project plane baseline includes rest
    [[ -f "$f" ]] || die "surfaces file not found: $f"
    while IFS= read -r line || [[ -n "$line" ]]; do
        [[ -z "${line//[[:space:]]/}" ]] && continue
        [[ "$line" =~ ^[[:space:]]*\# ]] && continue
        read -r surface project plane baseline includes rest <<<"$line"
        if [[ -z "$surface" || -z "$project" || -z "$plane" || -z "$baseline" || -z "$includes" ]]; then
            die "malformed surfaces row (want: surface project plane baseline includes): $line"
        fi
        [[ -z "$rest" ]] || die "unexpected extra column in surfaces row: $line"
        [[ "$project" == :* ]] || die "project column must start with ':' (got '$project'): $line"
        case "$baseline" in
            tag) ;;
            maven:*)
                [[ "${baseline#maven:}" =~ ^[A-Za-z0-9._-]+(,[A-Za-z0-9._-]+)?$ ]] \
                    || die "bad artifactId in baseline column: $line"
                ;;
            *) die "baseline column must be 'tag' or 'maven:<artifactId>[,<formerArtifactId>]': $line" ;;
        esac
        printf '%s\t%s\t%s\t%s\t%s\n' "$surface" "$project" "$plane" "$baseline" "$includes"
    done <"$f"
}

# derive <plane> <mode> <surface>: run scripts/derive-version.sh; a failed
# derivation never passes silently — it names the surface and the plane
# (derive-version itself prints "no baseline tag for plane P", never 0.0.0).
derive() {
    local result
    if ! result=$("$(self_dir)/derive-version.sh" --plane "$1" "$2"); then
        die "surface $3: baseline derivation failed for plane $1 (see message above)"
    fi
    printf '%s\n' "$result"
}

install_baseline() { # install_baseline <surface> <jar>
    mkdir -p "$OUT/$1"
    cp "$2" "$OUT/$1/baseline.jar"
}

write_stamp() { # write_stamp <surface> <key=value>...
    local s="$1"; shift
    mkdir -p "$OUT/$s"
    : >"$OUT/$s/BASELINE"
    local kv
    for kv in "$@"; do printf '%s\n' "$kv" >>"$OUT/$s/BASELINE"; done
}

# is_cached <surface> <tag>: true when the stamp's tag matches and the local
# jar's sha256 still equals the stamped one.
is_cached() {
    local s="$1" t="$2" stamp="$OUT/$1/BASELINE" want have
    [[ -f "$stamp" && -f "$OUT/$s/baseline.jar" ]] || return 1
    [[ "$(stamp_get "$stamp" tag)" == "$t" ]] || return 1
    want=$(stamp_get "$stamp" sha256)
    [[ -n "$want" ]] || return 1
    have=$(sha_of 256 "$OUT/$s/baseline.jar")
    [[ "$want" == "$have" ]]
}

# maven_url <artifactId> <version>: where the baseline jar lives
maven_url() {
    printf '%s/io/btrace/%s/%s/%s-%s.jar\n' \
        "${JAFAR_MAVEN_REPO_URL:-https://repo1.maven.org/maven2}" "$1" "$2" "$1" "$2"
}

# maven_absent <artifactId> <version>: the repository answers that the jar does not exist (HTTP
# 404, or no such file in a file:// repository). Any other failure (429, 5xx, no network) is not
# absence: the caller then fails on the fetch, rather than quietly moving the baseline
maven_absent() {
    local code rc=0
    code=$(curl -sS -r 0-0 -o /dev/null -w '%{http_code}' "$(maven_url "$1" "$2")" 2>/dev/null) || rc=$?
    [[ "$code" == 404 ]] || [[ "$rc" == 37 ]]
}

# published_as <artifactId> <formerArtifactId> <version>: the artifactId the version's jar is on
# the repository under: the artifactId itself, else the former one when the row names one and the
# jar is there (a release from before the artifact was renamed); empty when neither has it
published_as() {
    if ! maven_absent "$1" "$3"; then
        printf '%s\n' "$1"
    elif [[ -n "$2" ]] && ! maven_absent "$2" "$3"; then
        printf '%s\n' "$2"
    fi
}

# previous_tag <tag>: the newest well-formed tag of the same shape (bare vX.Y.Z,
# or <plane>/vX.Y.Z) older than <tag>; empty when there is none
previous_tag() {
    local tag="$1" prefix=""
    [[ "$tag" == */* ]] && prefix="${tag%/*}/"
    git for-each-ref "refs/tags/${prefix}v[0-9]*" --format='%(refname:short)' \
        | grep -E "^${prefix}v[0-9]+\.[0-9]+\.[0-9]+\$" \
        | sort -rV \
        | awk -v t="$tag" 'found { print; exit } $0 == t { found = 1 }'
}

# fetch_maven <surface> <artifactId> <version> <tag>
fetch_maven() {
    local s="$1" a="$2" v="$3" tag="$4"
    local repo_url="${JAFAR_MAVEN_REPO_URL:-https://repo1.maven.org/maven2}"
    if [[ -n "${JAFAR_MAVEN_REPO_URL:-}" ]]; then
        printf 'api-baseline: maven repo override in effect: %s\n' "$repo_url"
    fi
    local url="$repo_url/io/btrace/$a/$v/$a-$v.jar"
    local dl="$SCRATCH/$a-$v.jar"
    if ! curl -fsSL -o "$dl" "$url"; then
        die "surface $s: failed to fetch $url (missing or unreachable)"
    fi
    if ! curl -fsSL -o "$dl.sha1" "$url.sha1"; then
        die "surface $s: failed to fetch $url.sha1"
    fi
    local expected actual
    # .sha1 files may carry "hash  filename"; only the first word is the digest
    expected=$(awk '{print $1}' "$dl.sha1")
    actual=$(sha_of 1 "$dl")
    if [[ "$expected" != "$actual" ]]; then
        die "surface $s: sha1 mismatch for $url: expected $expected, got $actual"
    fi
    install_baseline "$s" "$dl"
    local sha256; sha256=$(sha_of 256 "$OUT/$s/baseline.jar")
    write_stamp "$s" "surface=$s" "kind=maven" "tag=$tag" "version=$v" \
        "sha256=$sha256" "coordinates=io.btrace:$a:$v" "url=$url"
    printf 'api-baseline: %s: maven io.btrace:%s:%s (tag %s) sha256=%s\n' \
        "$s" "$a" "$v" "$tag" "$sha256"
}

# build_tag_group <tag> <rows>: rows are newline-separated "surface project"
# pairs sharing <tag>. Creates ONE detached worktree per tag, runs ONE gradle
# invocation for all its projects, then copies each jar and writes its stamp.
build_tag_group() {
    local tag="$1" rows="$2"
    local wt_name; wt_name="checkout-$(printf '%s' "$tag" | tr '/' '-')"
    local wt="$TAGTMP/$wt_name"
    if ! git worktree add --detach "$wt" "$tag" >/dev/null; then
        die "failed to create a git worktree for tag $tag"
    fi
    WORKTREES[${#WORKTREES[@]}]="$wt"

    # build once per tag: every project's :jar in a single invocation
    local surface project tasks="" row
    while IFS=' ' read -r surface project; do
        [[ -n "$surface" ]] || continue
        tasks="$tasks $project:jar"
    done <<<"$rows"
    # shellcheck disable=SC2086 # tasks is a deliberately word-split task list
    if ! (cd "$wt" && ${JAFAR_API_BASELINE_GRADLEW:-./gradlew} --no-daemon -q $tasks); then
        die "surface build failed in the tag worktree $wt (tag $tag, tasks:$tasks)"
    fi

    local projdir jar v commit sha256
    while IFS=' ' read -r surface project; do
        [[ -n "$surface" ]] || continue
        projdir="${project#:}" # jar base name == the Gradle project name
        jar=$(ls "$wt/$projdir/build/libs/$projdir-"*.jar 2>/dev/null \
            | grep -vE -- '-(sources|javadoc|all|plain)\.jar$' | head -1 || true)
        [[ -n "$jar" ]] || die "surface $surface: no jar built for $project at tag $tag under $projdir/build/libs"
        v=$(basename "$jar"); v="${v#$projdir-}"; v="${v%.jar}"
        commit=$(git rev-list -n1 "$tag")
        install_baseline "$surface" "$jar"
        sha256=$(sha_of 256 "$OUT/$surface/baseline.jar")
        write_stamp "$surface" "surface=$surface" "kind=tag" "tag=$tag" \
            "version=$v" "sha256=$sha256" "commit=$commit"
        printf 'api-baseline: %s: tag %s@%s (built) sha256=%s\n' \
            "$surface" "$tag" "$commit" "$sha256"
    done <<<"$rows"
}

# missing_release_tags <remote>: the release tags (vX.Y.Z, <plane>/vX.Y.Z)
# the remote has and the local clone lacks, one per line. Exit 2 when the
# remote cannot be listed.
missing_release_tags() {
    local remote_tags
    remote_tags=$(git ls-remote --tags --refs "$1" 2>/dev/null) || return 2
    local re='^refs/tags/(v|[a-z][a-z0-9-]*/v)[0-9]+\.[0-9]+\.[0-9]+$'
    local sha ref
    while read -r sha ref; do
        [[ "$ref" =~ $re ]] || continue
        git show-ref --verify --quiet "$ref" || printf '%s\n' "${ref#refs/tags/}"
    done <<<"$remote_tags"
}

# require_current_tags: refuse to derive baselines from stale local tags
require_current_tags() {
    local remote="${JAFAR_API_BASELINE_REMOTE:-origin}" missing rc=0
    missing=$(missing_release_tags "$remote") || rc=$?
    if [[ $rc -ne 0 ]]; then
        printf 'api-baseline: warning: cannot list the tags of remote %s; baselines come from local tags only\n' \
            "$remote" >&2
        return 0
    fi
    [[ -z "$missing" ]] && return 0
    die "remote $remote has release tags this clone lacks: $(tr '\n' ' ' <<<"$missing")- the derived baselines would be stale; run: git fetch --tags $remote"
}

# State shared by the helpers above; set by main(), also defaulted here so
# sourcing this file for its functions is safe.
OUT="" SCRATCH="" TAGTMP="" WORKTREES=()

main() {
    local surfaces="" outdir="" only=""
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --surfaces) surfaces="${2:?--surfaces needs a path}"; shift 2 ;;
            --out)      outdir="${2:?--out needs a path}";       shift 2 ;;
            --only)     only="${2:?--only needs surface names}";  shift 2 ;;
            *) printf 'usage: %s [--surfaces F] [--out DIR] [--only S[,S...]]\n' "$0" >&2; exit 2 ;;
        esac
    done
    command -v curl >/dev/null 2>&1 || die "curl not found"

    local repo; repo=$(cd "$(self_dir)/.." && pwd)
    local surfaces_file="${surfaces:-$repo/gradle/api-surfaces.txt}"
    OUT="${outdir:-$repo/build/api-baseline}"
    mkdir -p "$OUT"
    # temp dirs must sit OUTSIDE the repo tree so the doc-link and failing-set
    # scans never see a tag checkout (RUNNER_TEMP wins in CI)
    SCRATCH=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/jafar-api-baseline-dl.XXXX")
    TAGTMP=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/jafar-api-baseline.XXXX")
    WORKTREES=()
    cleanup() {
        local wt
        for wt in "${WORKTREES[@]:-}"; do
            [[ -n "$wt" ]] && git worktree remove --force "$wt" 2>/dev/null || true
        done
        git worktree prune 2>/dev/null || true
        rm -rf "$SCRATCH" "$TAGTMP" 2>/dev/null || true
    }
    trap cleanup EXIT

    local rows
    rows=$(parse_surfaces "$surfaces_file")
    require_current_tags

    # --only: filter to named surfaces; unknown names are refused (R3)
    if [[ -n "$only" ]]; then
        local WANT filtered="" want surface rest ok
        IFS=',' read -r -a WANT <<<"$only"
        for want in "${WANT[@]}"; do
            ok=""
            while IFS=$'\t' read -r surface rest; do
                [[ "$surface" == "$want" ]] && ok=1
            done <<<"$rows"
            [[ -n "$ok" ]] || die "unknown surface '$want' in --only (not in $surfaces_file)"
        done
        while IFS=$'\t' read -r surface rest; do
            for want in "${WANT[@]}"; do
                if [[ "$surface" == "$want" ]]; then
                    filtered="$filtered$surface"$'\t'"$rest"$'\n'
                    break
                fi
            done
        done <<<"$rows"
        # strip the trailing newline: a herestring appends one itself, and a
        # blank line would read as an all-empty row
        rows="${filtered%$'\n'}"
    fi

    # Pass 1: maven rows fetch immediately; tag rows collect per tag
    local surface project plane baseline includes tag version
    local tag_rows="" # newline-separated: tag \t surface \t project
    while IFS=$'\t' read -r surface project plane baseline includes; do
        [[ -n "$surface" ]] || continue # tolerate a stray blank line
        tag=$(derive "$plane" --baseline-tag "$surface")
        if is_cached "$surface" "$tag"; then
            printf 'api-baseline: %s: cached (tag %s)\n' "$surface" "$tag"
            continue
        fi
        if [[ "$baseline" == tag ]]; then
            # the compared project must exist at its baseline tag: an absent
            # project is a misconfigured row, never a silent skip
            if ! git cat-file -e "$tag:${project#:}" 2>/dev/null; then
                die "surface $surface: project $project is absent at tag $tag"
            fi
            tag_rows="$tag_rows$tag"$'\t'"$surface"$'\t'"$project"$'\n'
        else
            version=$(derive "$plane" --baseline "$surface")
            local artifact former="" found
            artifact="${baseline#maven:}"
            if [[ "$artifact" == *,* ]]; then
                former="${artifact#*,}"
                artifact="${artifact%%,*}"
            fi
            found=$(published_as "$artifact" "$former" "$version")
            # A release tag whose artifact is not on Maven Central yet (still
            # syncing, or its publish failed) is not a baseline anyone can
            # depend on: compare against the release before it, saying so. One
            # step only; when that one is missing too, fetch_maven fails on the
            # newest URL as before
            if [[ -z "$found" ]]; then
                local prev prev_version
                prev=$(previous_tag "$tag")
                # the version of 'v0.29.0' and of 'core/v0.29.0' alike: drop any plane, then the v
                prev_version="${prev##*/}"
                prev_version="${prev_version#v}"
                if [[ -n "$prev" ]]; then
                    found=$(published_as "$artifact" "$former" "$prev_version")
                fi
                if [[ -n "$found" ]]; then
                    printf 'api-baseline: %s: %s is not on Maven Central (%s: not found);' \
                        "$surface" "$tag" "$(maven_url "$artifact" "$version")"
                    printf ' comparing against %s, the release before it\n' "$prev"
                    tag="$prev"
                    version="$prev_version"
                fi
            fi
            if [[ -n "$found" && "$found" != "$artifact" ]]; then
                # Not a fallback: this release was published under the former artifactId
                printf 'api-baseline: %s: %s was released as io.btrace:%s, before it became io.btrace:%s\n' \
                    "$surface" "$tag" "$found" "$artifact"
            fi
            fetch_maven "$surface" "${found:-$artifact}" "$version" "$tag"
        fi
    done <<<"$rows"

    # Pass 2: one worktree + one gradle invocation per distinct tag
    if [[ -n "$tag_rows" ]]; then
        local t group
        while IFS= read -r t; do
            [[ -n "$t" ]] || continue
            group=$(printf '%s\n' "$tag_rows" | awk -F'\t' -v t="$t" '$1 == t {print $2" "$3}')
            build_tag_group "$t" "$group"
        done < <(printf '%s\n' "$tag_rows" | awk -F'\t' '{print $1}' | awk '!seen[$0]++')
    fi

    # manifest: one line per surface, from the jars actually on disk
    local manifest="$OUT/manifest.txt" sha
    : >"$manifest"
    while IFS=$'\t' read -r surface rest; do
        [[ -n "$surface" ]] || continue # tolerate a stray blank line
        [[ -f "$OUT/$surface/baseline.jar" ]] \
            || die "internal: no baseline.jar for $surface under $OUT"
        sha=$(sha_of 256 "$OUT/$surface/baseline.jar")
        printf '%s\t%s\t%s\n' "$surface" "$OUT/$surface/baseline.jar" "$sha" >>"$manifest"
    done <<<"$rows"
    printf 'api-baseline: manifest %s: %s surface(s)\n' "$manifest" "$(grep -c . "$manifest")"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    main "$@"
fi
