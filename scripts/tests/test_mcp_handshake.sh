#!/usr/bin/env bash
# test_mcp_handshake.sh — scripts/mcp-handshake.sh passes a server that answers `initialize` as
# jafar-mcp, and fires on each thing it is there to catch.
#
# Why this exists: the server was renamed from jfr-mcp to jafar-mcp (the jar, the command, the
# Maven coordinates). The name a client sees is serverInfo.name in the handshake, and the only
# evidence of it is the built jar answering a request (R1); the check that reads that answer needs
# its own proof that it fails on a wrong one (R5).
#
# java is a stub (JAVA): it reads the request and prints what the case tells it to. No JVM runs.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/scripts/mcp-handshake.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

expect() { # expect <description> <want> <got>
    if [ "$2" = "$3" ]; then
        echo "ok   $1"; pass=$((pass + 1))
    else
        echo "FAIL $1: want '$2', got '$3'"; fail=$((fail + 1))
    fi
}

cat > "$work/java" <<'SH'
#!/usr/bin/env bash
# Stands in for `java -jar <jar> --stdio`: records its arguments and the request, prints $STUB_OUT
echo "$*" > "$STUB_DIR/args"
cat > "$STUB_DIR/stdin"
echo "a log line" >&2
printf '%s' "$STUB_OUT"
SH
chmod +x "$work/java"
: > "$work/fake.jar"

reply() { printf '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","serverInfo":{"name":"%s","version":"%s"}}}\n' "$1" "$2"; }

# run <stdout the server writes> [args...]: sets rc and out (stdout and stderr of the script)
run() {
    local stub_out="$1"; shift
    out="$(JAVA="$work/java" STUB_DIR="$work" STUB_OUT="$stub_out" "$script" "$@" 2>&1)" && rc=0 || rc=$?
}

run "$(reply jafar-mcp 0.31.0)" "$work/fake.jar"
expect "a server answering as jafar-mcp passes" "0" "$rc"
expect "  and its serverInfo is printed" "1" \
    "$(grep -c 'reply:   serverInfo = {"name":"jafar-mcp","version":"0.31.0"}' <<<"$out")"
expect "  the jar is run in stdio mode" "-jar $work/fake.jar --stdio" "$(cat "$work/args")"
expect "  with one initialize request on stdin" "initialize" "$(jq -r '.method' "$work/stdin")"
expect "  stderr output of the server is not held against it" "0" "$(grep -c 'a log line' <<<"$out")"

run "$(reply jfr-mcp 0.31.0)" "$work/fake.jar"
expect "a server answering under the former name fails" "1" "$rc"
expect "  naming both" "1" "$(grep -c "serverInfo.name is 'jfr-mcp', expected 'jafar-mcp'" <<<"$out")"

run "$(reply jafar-mcp '')" "$work/fake.jar"
expect "an empty serverInfo.version fails" "1" "$rc"

run "$(printf 'jfr-mcp is now jafar-mcp\n'; reply jafar-mcp 0.31.0)" "$work/fake.jar"
expect "a line on stdout that is not JSON fails, whatever the reply says" "1" "$rc"
expect "  naming the line" "1" "$(grep -c 'stdout line 1 is not JSON' <<<"$out")"

run "" "$work/fake.jar"
expect "a server that writes nothing fails" "1" "$rc"

run '{"jsonrpc":"2.0","method":"notifications/message","params":{}}' "$work/fake.jar"
expect "no reply to the request fails" "1" "$rc"

run "$(reply jafar-mcp 0.31.0)" "$work/missing.jar"
expect "a jar that does not exist is a usage error" "2" "$rc"

# With no argument the jar is the newest jafar-mcp-*-all.jar of the checkout the script is in; a
# jar under the former name there fails before anything runs
mkdir -p "$work/checkout/scripts" "$work/checkout/jfr-mcp/build/libs"
cp "$script" "$work/checkout/scripts/"
script="$work/checkout/scripts/mcp-handshake.sh"
run "$(reply jafar-mcp 0.31.0)"
expect "no jar built is a usage error" "2" "$rc"
: > "$work/checkout/jfr-mcp/build/libs/jafar-mcp-0.30.0-SNAPSHOT-all.jar"
touch -d '2026-01-01' "$work/checkout/jfr-mcp/build/libs/jafar-mcp-0.30.0-SNAPSHOT-all.jar"
: > "$work/checkout/jfr-mcp/build/libs/jafar-mcp-0.31.0-SNAPSHOT-all.jar"
: > "$work/checkout/jfr-mcp/build/libs/jafar-mcp-0.31.0-SNAPSHOT.jar"
run "$(reply jafar-mcp 0.31.0-SNAPSHOT)"
expect "the built jar is found" "0" "$rc"
expect "  the newest fat jar, not an older one or the thin jar" \
    "-jar $work/checkout/jfr-mcp/build/libs/jafar-mcp-0.31.0-SNAPSHOT-all.jar --stdio" "$(cat "$work/args")"
: > "$work/checkout/jfr-mcp/build/libs/jfr-mcp-0.31.0-SNAPSHOT-all.jar"
run "$(reply jafar-mcp 0.31.0-SNAPSHOT)"
expect "a fat jar under the former name fails" "1" "$rc"
expect "  naming it" "1" "$(grep -c 'jfr-mcp-0.31.0-SNAPSHOT-all.jar: the build still produces a jfr-mcp jar' <<<"$out")"

echo "test_mcp_handshake.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
