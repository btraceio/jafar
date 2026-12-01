# Jafar MCP Server via JBang

This guide covers using the Jafar MCP (Model Context Protocol) server through [JBang](https://jbang.dev), which provides the easiest installation and usage experience without requiring Java or build tools.

## Installation Methods

### Direct Execution (No Installation)

The simplest way to use the MCP server is to run it directly without any setup:

```bash
# From custom catalog (recommended - stable)
jbang jafar-mcp@btraceio

# Development snapshots (latest features)
jbang jafar-mcp-latest@btraceio

# From Maven Central coordinates (specific version): io.btrace:jafar-mcp:<version>.
# Releases up to 0.30.0 were published as io.btrace:jfr-mcp
jbang io.btrace:jfr-mcp:0.30.0
```

### Install as Command

For repeated use, install the MCP server as a permanent command:

```bash
# Install stable version
jbang app install jafar-mcp@btraceio

# Or install development version
jbang app install --name jafar-mcp-dev jafar-mcp-latest@btraceio

# Now use like a native command
jafar-mcp                    # HTTP mode on port 3000
jafar-mcp --stdio            # STDIO mode for Claude Desktop
JAVA_TOOL_OPTIONS="$JAVA_TOOL_OPTIONS -Dmcp.port=8080" jafar-mcp   # Custom port (a JVM property, not an argument)

# Uninstall
jbang app uninstall jafar-mcp
```

## JBang Setup

If you don't have JBang installed:

### macOS / Linux

```bash
curl -Ls https://sh.jbang.dev | bash -s - app setup
```

### Windows

```powershell
# PowerShell
iex "& { $(iwr https://ps.jbang.dev) } app setup"
```

### Package Managers

```bash
# macOS (Homebrew)
brew install jbangdev/tap/jbang

# SDKMAN (Linux/macOS/WSL)
sdk install jbang

# Windows (Scoop)
scoop install jbang

# Windows (Chocolatey)
choco install jbang
```

## Usage Examples

### HTTP Mode (Web Clients)

Start the server for web-based MCP clients:

```bash
# Default port 3000
jbang jafar-mcp@btraceio

# Custom port
jbang -Dmcp.port=8080 jafar-mcp@btraceio

# Development snapshot
jbang jafar-mcp-latest@btraceio
```

Server endpoints:
- **SSE**: `http://localhost:3000/mcp/sse`
- **Message**: `http://localhost:3000/mcp/message`

By default the server binds to `127.0.0.1` only and requires every request to carry the bearer
token it writes to `~/.jafar/mcp-sse.token` on startup. To run this mode unattended and
auto-restarting instead of in a foreground terminal, see [Daemon.md](Daemon.md) — it also
documents `-Dmcp.host` and the token file in full.

### STDIO Mode (Claude Desktop)

For Claude Desktop integration:

```bash
# Stable version
jbang jafar-mcp@btraceio --stdio

# Development version
jbang jafar-mcp-latest@btraceio --stdio
```

Add to `~/Library/Application Support/Claude/claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "jafar": {
      "command": "jbang",
      "args": ["jafar-mcp@btraceio", "--stdio"],
      "env": {}
    }
  }
}
```

### Port Detection

The MCP server detects an instance that is already running:

```bash
# First instance starts normally
jbang jafar-mcp@btraceio
# Server starts on port 3000

# Second instance finds the first, prints its URL and exits 0
jbang jafar-mcp@btraceio

# Another program holds port 3000: pick another port (a JVM property, before the alias)
jbang -Dmcp.port=8080 jafar-mcp@btraceio
```

If a Jafar SSE server is already running (it records its port in `~/.jafar/mcp-sse.port`), a new
one prints that server's URL and exits, whatever `-Dmcp.port` says: use the running server, or stop
it first. A different port helps only when another program holds port 3000; then the server exits
with `Port 3000 is in use by another process` and you can pick another port.

**Note:** Port detection only applies to HTTP mode. STDIO mode always starts a fresh instance.

## Version Management

### Stable vs Development

**Stable Release (`jafar-mcp@btraceio`):**
- Tested, production-ready versions
- Updated on each official release
- Recommended for most users

**Development Snapshots (`jafar-mcp-latest@btraceio`):**
- Latest features from main branch
- Published on every commit
- For testing new features or bug fixes

### Using Specific Versions

```bash
# Pin to a specific version: io.btrace:jafar-mcp:<version>, or io.btrace:jfr-mcp:<version> up to 0.30.0
jbang io.btrace:jfr-mcp:0.30.0

# Use latest development snapshot
jbang jafar-mcp-latest@btraceio

# Force refresh to get absolute latest snapshot
jbang --fresh jafar-mcp-latest@btraceio
```

### Updating

```bash
# Update stable version
jbang app install --force jafar-mcp@btraceio

# Update development version
jbang app install --force --name jafar-mcp-dev jafar-mcp-latest@btraceio

# Clear cache and reinstall
jbang cache clear
jbang app install jafar-mcp@btraceio
```

### Switching Between Versions

**Install both versions:**
```bash
# Both can coexist as different commands
jbang app install jafar-mcp@btraceio
jbang app install --name jafar-mcp-dev jafar-mcp-latest@btraceio

# Use stable
jafar-mcp --stdio

# Use dev
jafar-mcp-dev --stdio
```

**Or replace one with the other:**
```bash
# Switch to dev
jbang app uninstall jafar-mcp
jbang app install --name jafar-mcp-dev jafar-mcp-latest@btraceio

# Switch back to stable
jbang app uninstall jafar-mcp-dev
jbang app install jafar-mcp@btraceio
```

## Advanced Usage

### Custom Catalog

Add the catalog explicitly for tab completion:

```bash
# Add catalog
jbang catalog add --name btraceio https://github.com/btraceio/jbang-catalog/blob/main/jbang-catalog.json

# List available aliases
jbang alias list btraceio

# Remove catalog
jbang catalog remove btraceio
```

### Environment Variables

Control server behavior:

```bash
# Custom port: a JVM system property, so -D goes before the alias (after it, JBang passes it to
# the server as an argument, which it ignores; there is no MCP_PORT variable)
jbang -Dmcp.port=8080 jafar-mcp@btraceio

# Use specific Java version
export JAVA_HOME=/path/to/java-26
jbang jafar-mcp@btraceio

# Enable JBang debug output
export JBANG_DEBUG=true
jbang jafar-mcp@btraceio
```

### Shell Aliases

Create convenient shell aliases:

```bash
# Bash/Zsh
echo 'alias jafar-mcp="jbang jafar-mcp@btraceio"' >> ~/.bashrc
echo 'alias jafar-mcp-dev="jbang jafar-mcp-latest@btraceio"' >> ~/.bashrc
source ~/.bashrc

# Now use as:
jafar-mcp                    # Stable
jafar-mcp-dev               # Development
```

### Running in Docker

The server binds to `127.0.0.1` by default (see [Daemon.md](Daemon.md#security-properties-of-sse-mode)),
which `docker run -p` cannot forward into — pass `-Dmcp.host=0.0.0.0` so the container's own
network isolation stands in for the loopback restriction:

```bash
# JBang works in containers
docker run -it --rm -p 3000:3000 jbangdev/jbang-action \
  jbang -Dmcp.host=0.0.0.0 jafar-mcp@btraceio
```

### GitHub Actions

Use in CI/CD pipelines. The server also requires a bearer token on every request (written to
`~/.jafar/mcp-sse.token` on startup):

```yaml
- name: Start Jafar MCP Server
  run: |
    curl -Ls https://sh.jbang.dev | bash -s - app setup
    jbang jafar-mcp@btraceio &
    sleep 5

- name: Test MCP Server
  run: |
    curl -s -H "Authorization: Bearer $(cat ~/.jafar/mcp-sse.token)" http://localhost:3000/mcp/sse
```

## Troubleshooting

### JBang Not Found

**Problem**: `jbang: command not found`

**Solution**: Install JBang first (see Installation section above).

---

### Port Already in Use

**Problem**: Want to start server but port 3000 is already in use.

**Solution**: If a Jafar SSE server is already running (it records its port in `~/.jafar/mcp-sse.port`), a new one prints that server's URL and exits, whatever `-Dmcp.port` says: use the running server, or stop it first. A different port helps only when another program holds port 3000; then the server exits with `Port 3000 is in use by another process` and you can pick another port.

- Another program on 3000: `jbang -Dmcp.port=8080 jafar-mcp@btraceio`
- Another Jafar server: use it, or stop it and start again

**Manual check:**
```bash
# Check what's using port 3000
lsof -i :3000

# Or on Windows
netstat -ano | findstr :3000
```

---

### Java Version Mismatch

**Problem**: `UnsupportedClassVersionError` or Java version errors

**Solution**: JBang automatically downloads Java 26+ if needed. Force a fresh install:

```bash
jbang --fresh jafar-mcp@btraceio
```

Or specify Java version explicitly:

```bash
export JAVA_HOME=/path/to/java-21
jbang jafar-mcp@btraceio
```

---

### Catalog Not Found

**Problem**: `Could not resolve alias: jafar-mcp@btraceio`

**Solution**: Add the catalog explicitly:

```bash
jbang catalog add --name btraceio \
  https://github.com/btraceio/jbang-catalog/blob/main/jbang-catalog.json

# Verify
jbang catalog list
```

Or run the released jar by its Maven coordinates, without the catalog (`io.btrace:jafar-mcp:<version>`;
releases up to 0.30.0 are `io.btrace:jfr-mcp`):

```bash
jbang io.btrace:jfr-mcp:0.30.0
```

---

### Development Snapshot Not Updating

**Problem**: `jafar-mcp-latest@btraceio` (or the `jafar-mcp-dev` command) doesn't have the latest changes

**Solution**: Force a fresh fetch:

```bash
# Clear cache and reinstall
jbang cache clear
jbang --fresh jafar-mcp-latest@btraceio
```

---

### Claude Desktop Not Detecting Server

**Problem**: Claude Desktop doesn't show the Jafar MCP server

**Solution**:
1. Verify JBang is in PATH:
   ```bash
   which jbang
   ```

2. Test server manually:
   ```bash
   jbang jafar-mcp@btraceio --stdio
   # Should start and wait for input
   ```

3. Check Claude Desktop logs:
   - macOS: `~/Library/Logs/Claude/`
   - Windows: `%APPDATA%\Claude\logs\`

4. Restart Claude Desktop after config changes

---

### Slow First Run

**Problem**: First execution is slow

**Solution**: This is normal - JBang downloads Java and dependencies on first run. Subsequent runs are fast due to caching. To see what's happening:

```bash
jbang --verbose jafar-mcp@btraceio
```

---

### Cache Issues

**Problem**: Outdated dependencies or corrupted cache

**Solution**: Clear JBang cache:

```bash
# Clear all cache
jbang cache clear

# Clear and force reinstall
jbang cache clear --force
jbang app install --force jafar-mcp@btraceio
```

## Performance Considerations

### Cache Location

JBang caches artifacts in:
- **Linux**: `~/.jbang/cache`
- **macOS**: `~/.jbang/cache`
- **Windows**: `%LOCALAPPDATA%\jbang\cache`

First run downloads ~70MB (Java + MCP SDK + Jetty + dependencies). Subsequent runs are instant.

### Startup Time

```bash
# First run: ~10-30 seconds (downloads dependencies)
jbang jafar-mcp@btraceio

# Subsequent runs: <2 seconds (cached)
jbang jafar-mcp@btraceio
```

### Network Requirements

- First run requires internet connection to download artifacts
- HTTP mode requires network access for port binding
- STDIO mode works offline after initial download:

```bash
jbang --offline jafar-mcp@btraceio --stdio
```

## Comparison with Other Installation Methods

| Method | Setup Time | Disk Space | Java Required | Best For |
|--------|-----------|------------|---------------|----------|
| **JBang** | 1 minute | ~70MB | No (auto-downloads) | Quick start, Claude Desktop |
| **Gradle** | 2 minutes | ~200MB | Yes (25+) | Development |
| **Fat JAR** | 2 minutes | ~35MB | Yes (25+) | Custom deployment, containers |

## Advantages of JBang

✅ **No Java installation required** - JBang downloads Java automatically
✅ **No build tools needed** - No Gradle, Maven, or other setup
✅ **Automatic dependency resolution** - JBang handles all dependencies
✅ **Version pinning** - Lock to specific versions or use snapshots
✅ **Cross-platform** - Works on Windows, macOS, Linux
✅ **Can run from any location** - No need to clone repository
✅ **Isolated environment** - Doesn't interfere with system Java
✅ **Perfect for Claude Desktop** - Simple one-line configuration

## Common Workflows

### Quick Testing with Claude Desktop

```bash
# Install
jbang app install jafar-mcp@btraceio

# Configure Claude Desktop
cat << EOF > ~/Library/Application\ Support/Claude/claude_desktop_config.json
{
  "mcpServers": {
    "jafar": {
      "command": "jbang",
      "args": ["jafar-mcp@btraceio", "--stdio"],
      "env": {}
    }
  }
}
EOF

# Restart Claude Desktop
# Ready to analyze JFR files!
```

### Testing Latest Features

```bash
# Switch to development version
jbang app uninstall jafar-mcp
jbang app install --name jafar-mcp-dev jafar-mcp-latest@btraceio

# Update Claude Desktop config to use dev version
# (change "jafar-mcp@btraceio" to "jafar-mcp-latest@btraceio")

# Test new features
# When done, switch back to stable
```

### Running Alongside jfr-shell

```bash
# Install both tools
jbang app install jfr-shell@btraceio
jbang app install jafar-mcp@btraceio

# Use jfr-shell for interactive analysis
jfr-shell recording.jfr

# Use jafar-mcp for AI-assisted analysis via Claude
jafar-mcp --stdio
```

## See Also

- [MCP Server Tutorial](Tutorial.md) - Complete MCP server guide
- [JFR Shell via JBang](../jbang/JFRShellUsage.md) - Interactive JFR analysis tool
- [JfrPath Reference](../cli/JFRPath.md) - Query language syntax
- [JBang Documentation](https://www.jbang.dev) - Official JBang docs
- [btraceio/jbang-catalog](https://github.com/btraceio/jbang-catalog) - JBang catalog repository
- [Model Context Protocol](https://modelcontextprotocol.io) - MCP specification
