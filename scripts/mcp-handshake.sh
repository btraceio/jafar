#!/usr/bin/env bash
# mcp-handshake.sh — R1 for the MCP server's identity: start the built fat jar in stdio mode, send
# it one `initialize` request, and check what it answers.
#
# Checks:
#   1. the jar: with no argument, jfr-mcp/build/libs holds a jafar-mcp-*-all.jar and no
#      jfr-mcp-*-all.jar (the artifact was io.btrace:jfr-mcp up to 0.30.0; a jar under that name
#      means the build still produces the old one)
#   2. stdout holds JSON-RPC messages only: every line the server writes there parses as JSON
#   3. the reply to the request carries result.serverInfo.name = jafar-mcp and a non-empty version
#
# Usage: scripts/mcp-handshake.sh [<jar>]
#   JAVA  the java launcher to run the jar with (default: java). The jar needs the JDK the module
#         builds for (jfr-mcp/build.gradle's toolchain); in CI that is $JAVA_HOME_25_X64/bin/java.
# Prints the jar, the request and the reply's serverInfo. Exit 0: all three hold; 1: one does not;
# 2: usage error, or no jar to run.
set -euo pipefail

EXPECTED_NAME="jafar-mcp"
FORMER_NAME="jfr-mcp"
REQUEST='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"mcp-handshake","version":"1"}}}'

fail() { echo "mcp-handshake: $*" >&2; exit 1; }

[ $# -le 1 ] || { sed -n '2,16p' "$0" >&2; exit 2; }
command -v jq >/dev/null 2>&1 || { echo "mcp-handshake: jq not found" >&2; exit 2; }

if [ $# -eq 1 ]; then
    jar="$1"
else
    libs="$(cd "$(dirname "$0")/.." && pwd)/jfr-mcp/build/libs"
    former=$(find "$libs" -maxdepth 1 -name "$FORMER_NAME-*-all.jar" 2>/dev/null | sort | head -1)
    [ -z "$former" ] || fail "$former: the build still produces a $FORMER_NAME jar"
    # the newest: build/libs keeps the jars of earlier versions
    jar=$(find "$libs" -maxdepth 1 -name "$EXPECTED_NAME-*-all.jar" -printf '%T@ %p\n' 2>/dev/null \
        | sort -rn | head -1 | cut -d' ' -f2-)
    [ -n "$jar" ] || { echo "mcp-handshake: no $EXPECTED_NAME-*-all.jar in $libs (run ./gradlew :jfr-mcp:shadowJar)" >&2; exit 2; }
fi
[ -f "$jar" ] || { echo "mcp-handshake: $jar not found" >&2; exit 2; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

echo "jar:     $jar"
echo "request: $REQUEST"
# stdin closes after the one request; the timeout only bounds a server that does not stop then
printf '%s\n' "$REQUEST" | timeout 60 "${JAVA:-java}" -jar "$jar" --stdio > "$work/out" 2> "$work/err" && rc=0 || rc=$?
if [ ! -s "$work/out" ]; then
    sed 's/^/stderr:  /' "$work/err" >&2
    fail "the server wrote nothing to stdout (exit $rc)"
fi

n=0
while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    [ -n "$line" ] || continue
    jq -e . >/dev/null 2>&1 <<<"$line" || fail "stdout line $n is not JSON, and stdout is the protocol stream: $line"
done < "$work/out"

reply=$(jq -c 'select(.id == 1)' "$work/out" | head -1)
[ -n "$reply" ] || fail "no reply to request 1 on stdout: $(head -c 400 "$work/out")"
name=$(jq -r '.result.serverInfo.name // ""' <<<"$reply")
version=$(jq -r '.result.serverInfo.version // ""' <<<"$reply")
echo "reply:   serverInfo = $(jq -c '.result.serverInfo' <<<"$reply")"
[ "$name" = "$EXPECTED_NAME" ] || fail "serverInfo.name is '$name', expected '$EXPECTED_NAME'"
[ -n "$version" ] || fail "serverInfo.version is empty"
echo "mcp-handshake: ok ($name $version)"
