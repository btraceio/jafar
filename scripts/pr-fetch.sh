#!/usr/bin/env bash
# pr-fetch.sh — print a pull request's body or changed file paths, for the statement gates.
#
# Usage: pr-fetch.sh body  <owner/repo> <pr-number>   the PR body ("" when it has none)
#        pr-fetch.sh files <owner/repo> <pr-number>   one changed path per line
#
# It uses the REST API (`gh api`), not `gh pr view`, which goes through GraphQL: on #364 the
# Alloc budget statement job failed on "HTTP 504: 504 Gateway Timeout
# (https://api.github.com/graphql)" and the Parity job on "unexpected end of JSON input", both
# before their check ran, and both passed on re-run. Each request is retried: up to
# PR_FETCH_ATTEMPTS attempts (default 4), PR_FETCH_DELAY seconds apart times the attempt number
# (default 5). Files are read 100 per page until a short page; a page is retried on its own, so
# a retry never repeats or drops a path. The REST API lists at most 3000 files; more is refused
# rather than cut short. Output is written only when every request succeeded: a failure prints
# nothing on stdout and exits 1, so a gate never runs on a partial list.
set -euo pipefail

usage() { echo "usage: pr-fetch.sh body|files <owner/repo> <pr-number>" >&2; exit 2; }
[ $# -eq 3 ] || usage
what="$1" repo="$2" number="$3"
[[ "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || usage
[[ "$number" =~ ^[0-9]+$ ]] || usage

attempts="${PR_FETCH_ATTEMPTS:-4}"
delay="${PR_FETCH_DELAY:-5}"

# fetch <path> <jq>: the filtered response, retried; exit 1 after the last failed attempt.
fetch() {
    local path="$1" filter="$2" i out
    for ((i = 1; i <= attempts; i++)); do
        if out=$(gh api "$path" --jq "$filter"); then
            printf '%s' "$out"
            return 0
        fi
        echo "pr-fetch: attempt $i of $attempts failed: GET $path" >&2
        [ "$i" -lt "$attempts" ] && sleep $((delay * i))
    done
    return 1
}

case "$what" in
    body)
        body=$(fetch "repos/$repo/pulls/$number" '.body // ""') || exit 1
        printf '%s\n' "$body"
        ;;
    files)
        all=""
        for ((page = 1; ; page++)); do
            if [ "$page" -gt 30 ]; then
                echo "pr-fetch: more than 3000 files, which the REST API cannot list" >&2
                exit 1
            fi
            chunk=$(fetch "repos/$repo/pulls/$number/files?per_page=100&page=$page" '.[].filename') || exit 1
            count=0
            [ -n "$chunk" ] && count=$(printf '%s\n' "$chunk" | wc -l)
            [ -n "$chunk" ] && all+="$chunk"$'\n'
            [ "$count" -lt 100 ] && break
        done
        printf '%s' "$all"
        ;;
    *)
        usage
        ;;
esac
