#!/usr/bin/env bash
#
# Jafar MCP Server installer
#
# Usage:
#   curl -Ls https://raw.githubusercontent.com/btraceio/jafar/main/jfr-mcp/install.sh | bash
#   curl -Ls https://raw.githubusercontent.com/btraceio/jafar/main/jfr-mcp/install.sh | bash -s -- --daemon
#
# Options (via environment variables):
#   JAFAR_MCP_DEV=1      Install development snapshot instead of stable release
#   JAFAR_MCP_DAEMON=1   Same as passing --daemon
# The server was called jfr-mcp up to 0.30.0: JFR_MCP_DEV, JFR_MCP_DAEMON and
# JFR_MCP_SKIP_CLIENT_HINTS are still read when the JAFAR_MCP_ one is unset, and the old command
# name is installed next to the new one (see "Compatibility command" below).
#
# Flags:
#   --daemon           Also install and start jafar-mcp as a supervised background service
#                       (systemd --user on Linux, launchd on macOS) running in SSE mode. Default
#                       behavior (no flag) is unchanged: install the command only, run manually.
#
set -euo pipefail

# Each setting: JAFAR_MCP_<NAME>, or the former JFR_MCP_<NAME> when that one is unset
OPT_DEV="${JAFAR_MCP_DEV-${JFR_MCP_DEV-}}"
OPT_DAEMON="${JAFAR_MCP_DAEMON-${JFR_MCP_DAEMON-}}"
OPT_SKIP_CLIENT_HINTS="${JAFAR_MCP_SKIP_CLIENT_HINTS-${JFR_MCP_SKIP_CLIENT_HINTS-}}"

# CATALOG_ALIAS is the btraceio/jbang-catalog alias to run; ALIAS is the command it is installed
# as. The development snapshot's alias is jafar-mcp-latest; it is installed as jafar-mcp-dev so it
# can sit next to a stable jafar-mcp (#348). FORMER_ALIAS is the command the same thing was
# installed as before the rename.
CATALOG_ALIAS="jafar-mcp"
ALIAS="jafar-mcp"
FORMER_ALIAS="jfr-mcp"
SERVICE_SUFFIX=""
if [ "${OPT_DEV}" = "1" ]; then
  CATALOG_ALIAS="jafar-mcp-latest"
  ALIAS="jafar-mcp-dev"
  FORMER_ALIAS="jfr-mcp-dev"
  SERVICE_SUFFIX="-dev"
fi

INSTALL_DAEMON="${OPT_DAEMON:-0}"
for arg in "$@"; do
  if [ "$arg" = "--daemon" ]; then
    INSTALL_DAEMON=1
  fi
done

info()  { printf '  \033[1;34m>\033[0m %s\n' "$*"; }
ok()    { printf '  \033[1;32m✔\033[0m %s\n' "$*"; }
err()   { printf '  \033[1;31m✘\033[0m %s\n' "$*" >&2; }

# --- Install JBang if missing ---
if command -v jbang >/dev/null 2>&1; then
  ok "jbang found: $(command -v jbang)"
else
  info "Installing jbang ..."
  curl -Ls https://sh.jbang.dev | bash -s - app setup
  # Source the jbang env so it is available in the current shell
  if [ -f "$HOME/.jbang/bin/jbang" ]; then
    export PATH="$HOME/.jbang/bin:$PATH"
  fi
  if ! command -v jbang >/dev/null 2>&1; then
    err "jbang installation failed – please install manually: https://www.jbang.dev/download"
    exit 1
  fi
  ok "jbang installed"
fi

# --- Install jafar-mcp ---
if [ "${CATALOG_ALIAS}" = "${ALIAS}" ]; then
  info "Installing ${CATALOG_ALIAS}@btraceio ..."
  jbang app install --force "${CATALOG_ALIAS}@btraceio"
else
  info "Installing ${CATALOG_ALIAS}@btraceio as ${ALIAS} ..."
  jbang app install --force --name "${ALIAS}" "${CATALOG_ALIAS}@btraceio"
fi
ok "${ALIAS} installed"

# --- Verify ---
info "Verifying installation ..."
if command -v "${ALIAS}" >/dev/null 2>&1; then
  ok "${ALIAS} is on PATH: $(command -v "${ALIAS}")"
else
  ok "Installed. Run with: jbang ${CATALOG_ALIAS}@btraceio --stdio"
fi

# --- Compatibility command ---
# The server was installed as jfr-mcp (jfr-mcp-dev) up to 0.30.0, and client configurations,
# service units and scripts written then name that command. Keep it, as a wrapper that runs the
# new one: a client that starts "jfr-mcp --stdio" keeps working. The note goes to stderr only;
# in stdio mode stdout carries the MCP protocol and nothing else may be written there.
JBANG_BIN="${JBANG_DIR:-${HOME}/.jbang}/bin"
if [ -d "${JBANG_BIN}" ]; then
  cat > "${JBANG_BIN}/${FORMER_ALIAS}" <<WRAPPER
#!/bin/sh
# Written by the Jafar MCP installer: ${FORMER_ALIAS} was renamed to ${ALIAS}.
echo "${FORMER_ALIAS} is now ${ALIAS}: this compatibility command runs it and will be removed in a later release" >&2
exec "\$(dirname "\$0")/${ALIAS}" "\$@"
WRAPPER
  chmod +x "${JBANG_BIN}/${FORMER_ALIAS}"
  ok "${FORMER_ALIAS} kept as a compatibility command for ${ALIAS}"
else
  info "No ${JBANG_BIN}: the ${FORMER_ALIAS} compatibility command was not installed"
fi

# --- Optional: install as a supervised background daemon (SSE mode) ---
# Keep in sync with jfr-mcp/systemd/jafar-mcp.service and jfr-mcp/launchd/io.btrace.jafar-mcp.plist
# in the repo, which contain the same units for users who prefer to install them manually.
install_systemd_user_service() {
  local unit_dir="${HOME}/.config/systemd/user"
  local unit_name="jafar-mcp${SERVICE_SUFFIX}.service"
  mkdir -p "${unit_dir}"
  cat > "${unit_dir}/${unit_name}" <<UNIT
[Unit]
Description=Jafar MCP Server (SSE/daemon mode)
After=network.target

[Service]
Type=simple
ExecStart=${HOME}/.jbang/bin/${ALIAS}
Restart=on-failure
RestartSec=2s

[Install]
WantedBy=default.target
UNIT
  systemctl --user daemon-reload
  systemctl --user enable --now "${unit_name}"
  ok "Installed and started ${unit_name}"
  info "Check status: systemctl --user status ${unit_name}"
  info "Stop it:      systemctl --user stop ${unit_name}"
  info "Logs:         journalctl --user -u ${unit_name} -f"
}

install_launchd_service() {
  local plist_dir="${HOME}/Library/LaunchAgents"
  local label="io.btrace.jafar-mcp${SERVICE_SUFFIX}"
  local plist="${plist_dir}/${label}.plist"
  mkdir -p "${plist_dir}" "${HOME}/.jafar"
  cat > "${plist}" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>${label}</string>
    <key>ProgramArguments</key>
    <array>
        <string>${HOME}/.jbang/bin/${ALIAS}</string>
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>KeepAlive</key>
    <dict>
        <key>SuccessfulExit</key>
        <false/>
    </dict>
    <key>StandardOutPath</key>
    <string>${HOME}/.jafar/mcp-sse.log</string>
    <key>StandardErrorPath</key>
    <string>${HOME}/.jafar/mcp-sse.err.log</string>
</dict>
</plist>
PLIST
  launchctl unload "${plist}" >/dev/null 2>&1 || true
  launchctl load -w "${plist}"
  ok "Installed and started ${label}"
  info "Check status: launchctl list | grep ${label}"
  info "Stop it:      launchctl unload ${plist}"
  info "Logs:         ${HOME}/.jafar/mcp-sse.log"
}

if [ "${INSTALL_DAEMON}" = "1" ]; then
  echo ""
  info "Installing ${ALIAS} as a supervised background daemon (SSE mode) ..."
  case "$(uname -s)" in
    Linux)
      if command -v systemctl >/dev/null 2>&1; then
        install_systemd_user_service
      else
        err "systemctl not found — cannot install a systemd --user service on this system."
        err "See jfr-mcp/systemd/jafar-mcp.service in the repo to install one manually."
        exit 1
      fi
      ;;
    Darwin)
      install_launchd_service
      ;;
    *)
      err "Daemon supervision is only supported on Linux (systemd --user) and macOS (launchd)."
      exit 1
      ;;
  esac
fi

# The top-level install.sh registers the jafar-perf plugin, which already brings the MCP server;
# the manual client config below would register it a second time.
if [ "${OPT_SKIP_CLIENT_HINTS}" = "1" ]; then
  exit 0
fi

echo ""
info "Quick start:"
echo "    ${ALIAS} --stdio          # STDIO mode (Claude Desktop / Claude Code)"
echo "    ${ALIAS}                  # HTTP  mode on port 3000"
echo ""
info "Claude Desktop config (~/.config/Claude/claude_desktop_config.json):"
cat <<CONF
    {
      "mcpServers": {
        "jafar": {
          "command": "jbang",
          "args": ["${CATALOG_ALIAS}@btraceio", "--stdio"]
        }
      }
    }
CONF
echo ""
info "Claude Code:"
echo "    claude mcp add jafar -- jbang ${CATALOG_ALIAS}@btraceio --stdio"
