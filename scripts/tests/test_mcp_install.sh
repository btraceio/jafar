#!/usr/bin/env bash
# test_mcp_install.sh — jfr-mcp/install.sh installs and points at aliases the JBang catalog has.
#
# Why this exists: the catalog renamed jfr-mcp-dev to jfr-mcp-latest (btraceio/jbang-catalog
# b84bfde), but the installer kept using one name for both the catalog alias and the installed
# command, so JFR_MCP_DEV=1 (install.sh --dev) asked JBang for jfr-mcp-dev@btraceio, and its
# client-config hints named that alias too (#348).
#
# jbang, systemctl and uname are stubs on PATH: nothing is downloaded or installed.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
script="$repo/jfr-mcp/install.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0
fail=0

# The jafar aliases btraceio/jbang-catalog's jbang-catalog.json defines (moved by
# scripts/jbang-catalog.sh). An alias the installer names must be one of these.
catalog_aliases="jafar-shell jafar-shell-latest jfr-shell jfr-mcp jfr-mcp-latest jafar-tools-latest"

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

# --- stable ---
run stable --
expect "stable: installs jfr-mcp@btraceio" \
    "app install --force jfr-mcp@btraceio" "$(grep '^app install' "$work/stable.log")"
expect "stable: every alias it names is in the catalog" "" "$(unknown_aliases stable)"
expect "stable: hints run jfr-mcp@btraceio --stdio" \
    "1" "$(grep -c 'claude mcp add jafar -- jbang jfr-mcp@btraceio --stdio' "$work/stable.out")"

# --- development snapshot ---
run dev JFR_MCP_DEV=1 --
expect "dev: installs jfr-mcp-latest@btraceio as the jfr-mcp-dev command" \
    "app install --force --name jfr-mcp-dev jfr-mcp-latest@btraceio" \
    "$(grep '^app install' "$work/dev.log")"
expect "dev: every alias it names is in the catalog" "" "$(unknown_aliases dev)"
expect "dev: hints run jfr-mcp-latest@btraceio --stdio" \
    "1" "$(grep -c 'claude mcp add jafar -- jbang jfr-mcp-latest@btraceio --stdio' "$work/dev.out")"
expect "dev: Claude Desktop config names jfr-mcp-latest@btraceio" \
    "1" "$(grep -c '"args": \["jfr-mcp-latest@btraceio", "--stdio"\]' "$work/dev.out")"
expect "dev: quick start names the installed command" \
    "1" "$(grep -c '^    jfr-mcp-dev --stdio' "$work/dev.out")"

# --- development snapshot as a daemon (systemd --user) ---
run devd JFR_MCP_DEV=1 -- --daemon
unit="$work/home-devd/.config/systemd/user/jafar-mcp-dev.service"
expect "dev daemon: unit is jafar-mcp-dev.service" "yes" "$([ -f "$unit" ] && echo yes || echo no)"
expect "dev daemon: unit runs the installed jfr-mcp-dev command" \
    "ExecStart=$work/home-devd/.jbang/bin/jfr-mcp-dev" "$(grep '^ExecStart=' "$unit" 2>/dev/null)"
expect "dev daemon: enables jafar-mcp-dev.service" \
    "1" "$(grep -c 'systemctl --user enable --now jafar-mcp-dev.service' "$work/devd.log")"
expect "dev daemon: every alias it names is in the catalog" "" "$(unknown_aliases devd)"

echo "test_mcp_install.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
