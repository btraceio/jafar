#!/usr/bin/env bash
# test_mcp_install.sh — jfr-mcp/install.sh installs and points at aliases the JBang catalog has,
# and keeps the command name the server had before it was renamed.
#
# Why this exists: the catalog renamed jfr-mcp-dev to jfr-mcp-latest (btraceio/jbang-catalog
# b84bfde), but the installer kept using one name for both the catalog alias and the installed
# command, so JFR_MCP_DEV=1 (install.sh --dev) asked JBang for jfr-mcp-dev@btraceio, and its
# client-config hints named that alias too (#348).
#
# The server was jfr-mcp up to 0.30.0 and is jafar-mcp since. The installer installs jafar-mcp
# (jafar-mcp-dev) and leaves jfr-mcp (jfr-mcp-dev) behind as a wrapper that runs it, so a client
# configuration or a service unit that starts "jfr-mcp --stdio" keeps working. The wrapper's note
# must go to stderr: in stdio mode stdout is the MCP protocol stream, and one extra line on it
# breaks the client's JSON-RPC framing.
#
# jbang, systemctl and uname are stubs on PATH: nothing is downloaded or installed. The jbang stub
# installs an app the way JBang does, as an executable in ~/.jbang/bin.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/jfr-mcp/install.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

# The jafar aliases btraceio/jbang-catalog's jbang-catalog.json defines (moved by
# scripts/jbang-catalog.sh). An alias the installer names must be one of these.
catalog_aliases="jafar-shell jafar-shell-latest jfr-shell jafar-mcp jafar-mcp-latest jfr-mcp jfr-mcp-latest jafar-tools-latest"

expect() { # expect <description> <want> <got>
    if [ "$2" = "$3" ]; then
        echo "ok   $1"; pass=$((pass + 1))
    else
        echo "FAIL $1: want '$2', got '$3'"; fail=$((fail + 1))
    fi
}

mkdir -p "$work/bin"
cat > "$work/bin/jbang" <<'SH'
#!/usr/bin/env bash
echo "$*" >> "$STUB_LOG"
# "app install [--force] [--name <command>] <alias>@btraceio": leave a command in ~/.jbang/bin
# that prints one protocol-shaped line with its arguments on stdout, and exits 7
if [ "${1:-}" = app ] && [ "${2:-}" = install ]; then
    shift 2
    name=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --force) shift ;;
            --name) name="$2"; shift 2 ;;
            *) ref="$1"; shift ;;
        esac
    done
    name="${name:-${ref%@*}}"
    mkdir -p "$HOME/.jbang/bin"
    {
        echo '#!/bin/sh'
        echo "echo \"{\\\"ran\\\":\\\"$name\\\",\\\"args\\\":\\\"\$*\\\"}\""
        echo 'exit 7'
    } > "$HOME/.jbang/bin/$name"
    chmod +x "$HOME/.jbang/bin/$name"
fi
SH
cat > "$work/bin/systemctl" <<'SH'
#!/usr/bin/env bash
echo "systemctl $*" >> "$STUB_LOG"
SH
cat > "$work/bin/uname" <<'SH'
#!/usr/bin/env bash
echo Linux
SH
chmod +x "$work/bin/"*

# run <name> [env...] -- [args...]: run the installer in a fresh HOME; output in $work/<name>.out,
# jbang/systemctl calls in $work/<name>.log; reports a failing installer as a FAIL, not an abort
run() {
    local name="$1"; shift
    local envs=()
    while [ $# -gt 0 ] && [ "$1" != -- ]; do envs+=("$1"); shift; done
    [ "${1:-}" = -- ] && shift
    rm -rf "$work/home-$name"; mkdir -p "$work/home-$name"
    : > "$work/$name.log"
    env -i PATH="$work/bin:/usr/bin:/bin" HOME="$work/home-$name" STUB_LOG="$work/$name.log" \
        ${envs[@]+"${envs[@]}"} bash "$script" "$@" > "$work/$name.out" 2>&1 && rc=0 || rc=$?
    expect "$name: the installer exits 0" "0" "$rc"
    [ "$rc" -eq 0 ] || sed 's/^/     | /' "$work/$name.out"
}

# Every <alias>@btraceio the installer printed or passed to jbang, one per line
aliases_named() { cat "$work/$1.out" "$work/$1.log" | grep -o -E '[A-Za-z0-9._-]+@btraceio' | sed 's/@btraceio$//' | sort -u; }

unknown_aliases() { # the aliases named in run <name> that the catalog does not define
    local a out=""
    for a in $(aliases_named "$1"); do
        case " $catalog_aliases " in *" $a "*) ;; *) out="$out $a" ;; esac
    done
    echo "${out# }"
}

# compat <name> <former> <command>: the former command name left by run <name> runs <command>
# with its arguments, writes nothing of its own to stdout, says so on stderr, and exits as it does
compat() {
    local name="$1" former="$2" command="$3" bin="$work/home-$1/.jbang/bin" rc
    expect "$name: $former is installed next to $command" "yes" "$([ -x "$bin/$former" ] && echo yes || echo no)"
    "$bin/$former" --stdio --attach > "$work/$name.compat.out" 2> "$work/$name.compat.err" && rc=0 || rc=$?
    expect "$name: $former runs $command with its arguments, and stdout is $command's alone" \
        "{\"ran\":\"$command\",\"args\":\"--stdio --attach\"}" "$(cat "$work/$name.compat.out")"
    expect "$name: $former says on stderr what it is now" \
        "1" "$(grep -c "$former is now $command" "$work/$name.compat.err")"
    expect "$name: $former exits with $command's status" "7" "$rc"
}

# --- stable ---
run stable --
expect "stable: installs jafar-mcp@btraceio" \
    "app install --force jafar-mcp@btraceio" "$(grep '^app install' "$work/stable.log")"
expect "stable: every alias it names is in the catalog" "" "$(unknown_aliases stable)"
expect "stable: hints run jafar-mcp@btraceio --stdio" \
    "1" "$(grep -c 'claude mcp add jafar -- jbang jafar-mcp@btraceio --stdio' "$work/stable.out")"
expect "stable: no hint names the former alias" "0" "$(grep -c 'jfr-mcp@btraceio' "$work/stable.out")"
compat stable jfr-mcp jafar-mcp
expect "stable: no jfr-mcp-dev is left behind" "no" \
    "$([ -e "$work/home-stable/.jbang/bin/jfr-mcp-dev" ] && echo yes || echo no)"

# --- development snapshot ---
run dev JAFAR_MCP_DEV=1 --
expect "dev: installs jafar-mcp-latest@btraceio as the jafar-mcp-dev command" \
    "app install --force --name jafar-mcp-dev jafar-mcp-latest@btraceio" \
    "$(grep '^app install' "$work/dev.log")"
expect "dev: every alias it names is in the catalog" "" "$(unknown_aliases dev)"
expect "dev: hints run jafar-mcp-latest@btraceio --stdio" \
    "1" "$(grep -c 'claude mcp add jafar -- jbang jafar-mcp-latest@btraceio --stdio' "$work/dev.out")"
expect "dev: Claude Desktop config names jafar-mcp-latest@btraceio" \
    "1" "$(grep -c '"args": \["jafar-mcp-latest@btraceio", "--stdio"\]' "$work/dev.out")"
expect "dev: quick start names the installed command" \
    "1" "$(grep -c '^    jafar-mcp-dev --stdio' "$work/dev.out")"
compat dev jfr-mcp-dev jafar-mcp-dev

# --- the settings' former names still work, and the new name wins ---
run olddev JFR_MCP_DEV=1 --
expect "JFR_MCP_DEV=1 still selects the development snapshot" \
    "app install --force --name jafar-mcp-dev jafar-mcp-latest@btraceio" \
    "$(grep '^app install' "$work/olddev.log")"
run bothdev JAFAR_MCP_DEV=0 JFR_MCP_DEV=1 --
expect "JAFAR_MCP_DEV wins over JFR_MCP_DEV" \
    "app install --force jafar-mcp@btraceio" "$(grep '^app install' "$work/bothdev.log")"
run oldhints JFR_MCP_SKIP_CLIENT_HINTS=1 --
expect "JFR_MCP_SKIP_CLIENT_HINTS=1 still suppresses the client hints" \
    "0" "$(grep -c 'claude mcp add' "$work/oldhints.out")"
run olddaemon JFR_MCP_DAEMON=1 --
expect "JFR_MCP_DAEMON=1 still installs the daemon" \
    "1" "$(grep -c 'systemctl --user enable --now jafar-mcp.service' "$work/olddaemon.log")"

# --- development snapshot as a daemon (systemd --user) ---
run devd JAFAR_MCP_DEV=1 -- --daemon
unit="$work/home-devd/.config/systemd/user/jafar-mcp-dev.service"
expect "dev daemon: unit is jafar-mcp-dev.service" "yes" "$([ -f "$unit" ] && echo yes || echo no)"
expect "dev daemon: unit runs the installed jafar-mcp-dev command" \
    "ExecStart=$work/home-devd/.jbang/bin/jafar-mcp-dev" "$(grep '^ExecStart=' "$unit" 2>/dev/null)"
expect "dev daemon: enables jafar-mcp-dev.service" \
    "1" "$(grep -c 'systemctl --user enable --now jafar-mcp-dev.service' "$work/devd.log")"
expect "dev daemon: every alias it names is in the catalog" "" "$(unknown_aliases devd)"

# --- the units in the repository run the same command the installer writes ---
expect "jfr-mcp/systemd/jafar-mcp.service runs jafar-mcp" "ExecStart=%h/.jbang/bin/jafar-mcp" \
    "$(grep '^ExecStart=' "$repo/jfr-mcp/systemd/jafar-mcp.service")"
expect "jfr-mcp/launchd/io.btrace.jafar-mcp.plist runs jafar-mcp" "1" \
    "$(grep -c '<string>__HOME__/.jbang/bin/jafar-mcp</string>' "$repo/jfr-mcp/launchd/io.btrace.jafar-mcp.plist")"

echo "test_mcp_install.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
