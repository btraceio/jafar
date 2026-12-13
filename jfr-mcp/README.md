# Jafar MCP Server

MCP (Model Context Protocol) server for JVM diagnostics: AI agents analyze JFR recordings, heap dumps (HPROF), pprof and OpenTelemetry (OTLP) profiles, and live JFR streams with it.

It is `jafar-mcp`; until 0.30.0 it was `jfr-mcp`, and that name still works ([Renamed from jfr-mcp](#renamed-from-jfr-mcp)).

## Quick Install

```bash
curl -Ls https://raw.githubusercontent.com/btraceio/jafar/main/jfr-mcp/install.sh | bash
```

This installs [JBang](https://www.jbang.dev) (if needed) and the `jafar-mcp` command in one step.

For development snapshots:

```bash
curl -Ls https://raw.githubusercontent.com/btraceio/jafar/main/jfr-mcp/install.sh | JAFAR_MCP_DEV=1 bash
```

## Renamed from jfr-mcp

The server was called `jfr-mcp` up to 0.30.0. It reads heap dumps, pprof and OTLP profiles and live
JFR streams as well as recordings, so it is `jafar-mcp` now: the Maven artifact, the jar, the
installed command and the JBang alias. **The tool names (`jfr_open`, `jfr_query`, ...) did not
change**, and neither did the name MCP clients are told to register it under (`jafar`). Nothing has
to be done at once; everything that carried the old name still works:

| You have | It keeps working because | To move to the new name |
|---|---|---|
| `jbang jfr-mcp@btraceio ...` in a client configuration (`claude mcp add jafar -- jbang jfr-mcp@btraceio --stdio`) | the catalog keeps `jfr-mcp` and `jfr-mcp-latest` as aliases of `jafar-mcp` and `jafar-mcp-latest` | write `jafar-mcp@btraceio` |
| the `jfr-mcp` (or `jfr-mcp-dev`) command, installed by JBang | it runs `jfr-mcp@btraceio`, see above | run the installer again: it installs `jafar-mcp` (`jafar-mcp-dev`) and replaces `jfr-mcp` (`jfr-mcp-dev`) with a wrapper that runs it and says so on stderr, never on stdout |
| a `jafar-mcp.service` or `io.btrace.jafar-mcp` unit running `~/.jbang/bin/jfr-mcp` | that command still exists; the unit and plist names did not change | run the installer again with `--daemon`, or change the unit's command to `~/.jbang/bin/jafar-mcp` ([Daemon.md](../doc/mcp/Daemon.md#units-installed-before-the-rename)) |
| `JFR_MCP_DEV=1`, `JFR_MCP_DAEMON=1` for the installer | they are read when `JAFAR_MCP_DEV`, `JAFAR_MCP_DAEMON` are unset | use the `JAFAR_MCP_` names |
| `io.btrace:jfr-mcp:<version>` in a Maven or Gradle build, or in `jbang io.btrace:jfr-mcp:<version>` | every released version up to 0.30.0 stays on Maven Central; from the release after it, `io.btrace:jfr-mcp` is a POM that relocates to `io.btrace:jafar-mcp` at the same version | depend on `io.btrace:jafar-mcp` |
| a path to `jfr-mcp-<version>-all.jar` | nothing: a jar you built or downloaded is still there, but a new build writes `jafar-mcp-<version>-all.jar` | point at the new file name |

The compatibility command and the `jfr-mcp` aliases stay for now; they will be removed in a later
release, announced in the changelog.

## Usage

```bash
jafar-mcp --stdio          # STDIO mode (Claude Desktop / Claude Code)
jafar-mcp                  # HTTP  mode on port 3000
jafar-mcp --version        # print "jafar-mcp <version>" and exit
jafar-mcp --help           # list the options and the main -D settings, then exit
```

Any other argument is an error (exit code 2): settings such as the port are `-D` JVM properties.

```bash
JAVA_TOOL_OPTIONS="$JAVA_TOOL_OPTIONS -Dmcp.port=8080" jafar-mcp  # Custom port (a JVM property, not an argument)
```

## Integration

### Claude Code

```bash
claude mcp add jafar -- jbang jafar-mcp@btraceio --stdio
```

### Claude Desktop

Add to `~/Library/Application Support/Claude/claude_desktop_config.json` (macOS) or `%APPDATA%\Claude\claude_desktop_config.json` (Windows):

```json
{
  "mcpServers": {
    "jafar": {
      "command": "jbang",
      "args": ["jafar-mcp@btraceio", "--stdio"]
    }
  }
}
```

### Sharing one server between clients

Each plain `--stdio` client starts its own JVM. Add `--attach` and they all use one shared
daemon (started on demand), which answers in a fraction of the time and gives every client its own
sessions:

```bash
claude mcp add jafar -- jbang jafar-mcp@btraceio --stdio --attach
```

See [Daemon.md](../doc/mcp/Daemon.md#one-shared-daemon-for-many-stdio-clients---attach) for what
it does and how to tune it.

## Available Tools

The server exposes 37 tools across four artifact formats. Every family shares the same
session model: `*_open` returns a session id, other tools default to the most recently
opened session, and `*_close` releases it. Sessions of different formats can be open at the
same time, which is what makes cross-format correlation possible.

### JFR recordings

| Tool | Description |
|------|-------------|
| `jfr_open` | Open a JFR recording file |
| `jfr_close` | Close a recording session |
| `jfr_list_types` | List available event types |
| `jfr_query` | Execute JfrPath queries |
| `jfr_help` | JfrPath query language docs |
| `jfr_summary` | Recording overview |
| `jfr_diagnose` | Automated diagnosis: runs the USE and TSA analyses and returns merged, severity-ranked findings plus capability gaps |
| `jfr_compare` | Compare a candidate recording against a baseline: duration-normalised rates and per-frame self-time deltas. A frame counts as a regression only if its move is significant; below 30 samples in either recording the result is reported as inconclusive |
| `profile_compare` | Compare a candidate against a baseline where either side is a JFR recording or a pprof profile, each named as `{format, sessionId}`: frame shares of each side's total, judged by `jfr_compare`'s significance rule where observation counts are known. Refuses CPU against wall clock unless `allowMixedSamplers`, and allocation against CPU or wall always |
| `jfr_flamegraph` | Aggregated stack trace data |
| `jfr_callgraph` | Caller-callee relationship graph |
| `jfr_stackprofile` | Frames with self/total shares, time buckets and per-thread counts |
| `jfr_hotmethods` | CPU-intensive method identification |
| `jfr_exceptions` | Exception pattern analysis |
| `jfr_use` | USE Method analysis (Utilization, Saturation, Errors) |
| `jfr_tsa` | Thread State Analysis |

### Live streams (a running JVM)

| Tool | Description |
|------|-------------|
| `jfr_stream_open` | Open a live stream of a running JVM's events: `pid` on the server's machine, or `jmx` (`host:port` of its JMX agent), with an optional tail filter. Returns a `streamId` |
| `jfr_stream_next` | The events that arrived since the last call (up to `maxEvents`, waiting up to `waitMs` for the first), or, for an aggregating filter, the aggregate over every matching event so far; with the drop count and whether the stream ended |
| `jfr_stream_close` | Close the stream and detach; returns the final counts and aggregate |

MCP has no push for tool results, so a stream is read by calling `jfr_stream_next` again; between
calls the server keeps the newest 1024 events. See
[Live streams](../doc/mcp/Tutorial.md#live-streams-jfr_stream_open-jfr_stream_next-jfr_stream_close).

### Heap dumps (HPROF)

| Tool | Description |
|------|-------------|
| `hdump_open` | Open an HPROF heap dump |
| `hdump_close` | Close one or all heap dump sessions |
| `hdump_query` | Execute HdumpPath queries (retained sizes, GC root paths, leak detectors, clusters, waste, cross-session joins) |
| `hdump_summary` | Fast overview without computing retained sizes |
| `hdump_report` | Heap health report with severity-ranked findings |
| `hdump_help` | HdumpPath query language docs |

### pprof profiles

| Tool | Description |
|------|-------------|
| `pprof_open` / `pprof_close` | Session management. Accepts gzipped and uncompressed profiles, detected from the content rather than the extension |
| `pprof_query` | Execute PprofPath queries |
| `pprof_summary` | Profile overview |
| `pprof_flamegraph` | Aggregated stack data |
| `pprof_hotmethods` | Top leaf functions by self cost |
| `pprof_tsa` | Thread state analysis (heuristic: states are inferred from function names) |
| `pprof_use` | USE method analysis |
| `pprof_help` | PprofPath query language docs |

### OpenTelemetry profiles

| Tool | Description |
|------|-------------|
| `otlp_open` / `otlp_close` | Session management |
| `otlp_query` | Execute OtlpPath queries |
| `otlp_summary` | Profile overview |
| `otlp_flamegraph` | Aggregated stack data |
| `otlp_use` | USE method analysis |
| `otlp_help` | OtlpPath query language docs |

## Prompts and Resources

Besides tools, the server offers MCP prompts and resources.

**Prompts** are analysis playbooks — `triage`, `compare`, `leak-hunt`, `latency`. In Claude
Code they appear as `/mcp__jafar__<name>` slash commands.

**Resources** are readable context: `jafar://sessions` lists what is currently open with
ids and aliases, and `jafar://help/jfrpath`, `jafar://help/hdumppath` and
`jafar://help/tools` serve the query-language and tool-selection references.

## Claude Code plugin

For a guided workflow — methodology skills and specialist analysis subagents on top of these
tools — install the bundled plugin, which also registers this server for you:

```
/plugin marketplace add btraceio/agent-plugins
/plugin install jafar-perf@btraceio-agent-plugins
```

See [btraceio/agent-plugins](https://github.com/btraceio/agent-plugins).

## Build from Source

```bash
./gradlew :jfr-mcp:shadowJar
java -jar jfr-mcp/build/libs/jafar-mcp-*-all.jar --stdio
```

Requires Java 25+.

## Documentation

- **[Tutorial](../doc/mcp/Tutorial.md)** — Full MCP server guide
- **[JBang Usage](../doc/mcp/JBANGUsage.md)** — Detailed JBang installation and usage
- **[JfrPath Reference](../doc/cli/JFRPath.md)** — Query language syntax
