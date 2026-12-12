#!/usr/bin/env bash
# test_pr_fetch.sh — scripts/pr-fetch.sh, which the statement gates use to read a PR's body and
# changed files. It runs against a fake `gh` that answers from fixture files and fails a given
# number of times first, so it needs no network.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
fetch="$repo/scripts/pr-fetch.sh"

pass=0
fail=0
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
ok() { printf 'ok   %s\n' "$1"; pass=$((pass + 1)); }
bad() { printf 'FAIL %s\n' "$1"; [ -n "${2:-}" ] && printf '%s\n' "$2"; fail=$((fail + 1)); }

# The fake: `gh api <path> --jq <filter>`. It logs each call, fails while $FAKE/fails-<key> holds a
# positive count (decrementing it), and otherwise runs jq over $FAKE/<key>.json, where <key> is
# the path with / ? & = turned into _.
mkdir -p "$W/bin"
cat >"$W/bin/gh" <<'SH'
#!/usr/bin/env bash
[ "$1" = api ] || { echo "fake gh: only api" >&2; exit 64; }
path="$2"; [ "$3" = --jq ] || { echo "fake gh: --jq expected" >&2; exit 64; }
filter="$4"
key=$(printf '%s' "$path" | tr '/?&=' '____')
echo "$path" >>"$FAKE/calls"
if [ -f "$FAKE/fails-$key" ]; then
    n=$(cat "$FAKE/fails-$key")
    if [ "$n" -gt 0 ]; then
        echo $((n - 1)) >"$FAKE/fails-$key"
        echo "HTTP 504: 504 Gateway Timeout" >&2
        exit 1
    fi
fi
[ -f "$FAKE/$key.json" ] || { echo "HTTP 404: Not Found" >&2; exit 1; }
jq -r "$filter" "$FAKE/$key.json"
SH
chmod +x "$W/bin/gh"
export PATH="$W/bin:$PATH" PR_FETCH_DELAY=0

lines() { printf '%s\n' "$1" | awk 'NF' | wc -l | tr -d ' '; }
scenario() { export FAKE="$W/$1"; rm -rf "$FAKE"; mkdir -p "$FAKE"; }
key() { printf '%s' "$1" | tr '/?&=' '____'; }
files_page() { # files_page <first index> <count> <page>
    python3 -c "import json,sys; a,n=int(sys.argv[1]),int(sys.argv[2]); print(json.dumps([{'filename': f'f/{i}.java'} for i in range(a, a+n)]))" \
        "$1" "$2" >"$FAKE/$(key "repos/o/r/pulls/7/files?per_page=100&page=$3").json"
}

# ------------------------------------------------------------------------------ body
scenario body
printf '%s' '{"body": "Parity: not applicable — x\nAPI-Break: y"}' >"$FAKE/$(key repos/o/r/pulls/7).json"
out=$("$fetch" body o/r 7)
[ "$out" = $'Parity: not applicable — x\nAPI-Break: y' ] && ok "body: printed as is" || bad "body" "$out"

scenario nobody
printf '%s' '{"body": null}' >"$FAKE/$(key repos/o/r/pulls/7).json"
out=$("$fetch" body o/r 7)
[ -z "$out" ] && ok "body: none prints an empty line" || bad "null body" "$out"

scenario flaky
printf '%s' '{"body": "after two 504s"}' >"$FAKE/$(key repos/o/r/pulls/7).json"
echo 2 >"$FAKE/fails-$(key repos/o/r/pulls/7)"
out=$("$fetch" body o/r 7 2>/dev/null) || true
calls=$(wc -l <"$FAKE/calls")
[ "$out" = "after two 504s" ] && [ "$calls" -eq 3 ] && ok "body: two failures, then the answer (3 calls)" \
    || bad "retry: out=$out calls=$calls"

scenario down
printf '%s' '{"body": "never"}' >"$FAKE/$(key repos/o/r/pulls/7).json"
echo 99 >"$FAKE/fails-$(key repos/o/r/pulls/7)"
set +e; out=$(PR_FETCH_ATTEMPTS=3 "$fetch" body o/r 7 2>"$W/err"); rc=$?; set -e
calls=$(wc -l <"$FAKE/calls")
[ "$rc" -eq 1 ] && [ -z "$out" ] && [ "$calls" -eq 3 ] && ok "body: gives up after PR_FETCH_ATTEMPTS, prints nothing, exit 1" \
    || bad "give up: rc=$rc out=$out calls=$calls"
grep -q "attempt 3 of 3 failed" "$W/err" && ok "body: each failed attempt is reported" || bad "attempt log" "$(cat "$W/err")"

# ------------------------------------------------------------------------------ files
scenario files
files_page 0 100 1
files_page 100 5 2
out=$("$fetch" files o/r 7)
n=$(lines "$out")
first=$(printf '%s\n' "$out" | head -1); last=$(printf '%s\n' "$out" | tail -1)
[ "$n" -eq 105 ] && [ "$first" = f/0.java ] && [ "$last" = f/104.java ] && ok "files: 105 paths over two pages, in order" \
    || bad "files: n=$n first=$first last=$last"

scenario exact
files_page 0 100 1
files_page 100 0 2
out=$("$fetch" files o/r 7)
n=$(lines "$out")
[ "$n" -eq 100 ] && ok "files: exactly 100 reads one empty page and stops" || bad "exact 100: n=$n"

scenario pageflaky
files_page 0 100 1
files_page 100 3 2
echo 1 >"$FAKE/fails-$(key 'repos/o/r/pulls/7/files?per_page=100&page=2')"
out=$("$fetch" files o/r 7 2>/dev/null) || true
n=$(lines "$out"); u=$(lines "$(printf '%s\n' "$out" | sort -u)")
[ "$n" -eq 103 ] && [ "$u" -eq 103 ] && ok "files: a retried page neither repeats nor drops a path" || bad "page retry: n=$n unique=$u"

scenario pagedown
files_page 0 100 1
files_page 100 3 2
echo 99 >"$FAKE/fails-$(key 'repos/o/r/pulls/7/files?per_page=100&page=2')"
set +e; out=$("$fetch" files o/r 7 2>/dev/null); rc=$?; set -e
[ "$rc" -eq 1 ] && [ -z "$out" ] && ok "files: a page that never answers prints no partial list, exit 1" \
    || bad "partial list: rc=$rc lines=$(lines "$out")"

scenario none
files_page 0 0 1
out=$("$fetch" files o/r 7)
[ -z "$out" ] && ok "files: none prints nothing" || bad "no files" "$out"

# ------------------------------------------------------------------------------ arguments
for args in "body" "body o/r" "body o/r x" "body 'o r' 7" "nope o/r 7" "body o/r '7;rm'" "body 'o/r;x' 7"; do
    set +e; eval "\"$fetch\" $args" >/dev/null 2>&1; rc=$?; set -e
    [ "$rc" -eq 2 ] && ok "refuses arguments: $args" || bad "arguments $args: exit $rc"
done

echo "pr_fetch: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
