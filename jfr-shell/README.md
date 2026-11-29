# JFR Shell

An interactive CLI for exploring and analyzing Java Flight Recorder (JFR) files with a powerful query language.

**Quick Links**: [Usage Guide](../doc/cli/Usage.md) | [JfrPath Reference](../doc/cli/JFRPath.md)

## Features

- **Interactive REPL** with intelligent tab completion
- **JfrPath query language** for filtering, projection, and aggregation
- **Variables**: scalars, maps, and lazy query results with `${var}` substitution ⭐ NEW
- **Map variables**: structured data storage with nested field access ⭐ NEW
- **Conditionals**: if/elif/else/endif for control flow ⭐ NEW
- **Scripting support**: record, save, and replay analysis workflows
- **Positional parameters**: parameterize scripts for reusability
- **Shebang support**: make scripts directly executable
- **Multiple output formats**: table (default) and JSON
- **Multi-session support**: work with multiple recordings simultaneously
- **Non-interactive mode**: execute queries from command line for scripting/CI; `--json` gives
  one JSON result on stdout ([details](../doc/cli/Usage.md#one-json-result---json))
- **Live event streaming**: `connect`/`tail` a running JVM's events, with live aggregation
  (`tail <pid> "events/X | groupBy(...)"`, [details](../doc/cli/Usage.md#live-aggregation))
- **Offline mode**: `--offline` keeps the plugin system off the network
  ([details](../doc/cli/Backends.md#offline-mode))
- **Fast streaming parser**: efficient memory usage, handles large recordings

## Quick Start

### Installation

#### Option 1: JBang (Easiest - No Build Required) ⭐

[JBang](https://jbang.dev) provides the simplest installation - no Java or build tools required!

```bash
# One-time JBang setup (if needed)
curl -Ls https://sh.jbang.dev | bash -s - app setup

# Run jfr-shell directly
jbang jfr-shell@btraceio recording.jfr

# Or install as a permanent command
jbang app install jfr-shell@btraceio
jfr-shell recording.jfr
```

See [JBang Usage Guide](../doc/jbang/JFRShellUsage.md) for more options.

#### Option 2: Standalone Distribution (Bundled JRE)

Build a self-contained distribution with bundled JRE:

```bash
# Build standalone distribution
./gradlew :jfr-shell:jlinkDist

# Run the standalone distribution
jfr-shell/build/jlink/bin/jfr-shell

# Or create a distributable zip archive (~39MB)
./gradlew :jfr-shell:jlinkZip
# Distribution will be at: jfr-shell/build/distributions/jfr-shell-<version>-standalone.zip
```

#### Option 3: Build Fat JAR

```bash
# Build and use fat JAR (requires Java 25+)
./gradlew :jfr-shell:shadowJar
java -jar jfr-shell/build/libs/jfr-shell-*-all.jar
```

### Interactive Session

```
jfr> open recording.jfr
Opened session #1: recording.jfr

jfr> events/jdk.FileRead[bytesRead>=1000] --limit 5
| startTime           | duration | path              | bytes  |
+---------------------+----------+-------------------+--------+
| 2024-01-15 10:23:41 | 1234567  | /tmp/data.txt     | 524288 |
...

jfr> events/jdk.ExecutionSample | groupBy(sampledThread/javaName)
| key              | count |
+------------------+-------+
| main             | 15234 |
| ForkJoinPool-1   | 8923  |
| GC Thread#0      | 4521  |
...

jfr> events/jdk.ExecutionSample | flamegraph()
[Opens interactive flame graph in terminal]

jfr> events/jdk.FileRead | top(10, by=bytesRead)
| path                    | bytes    |
+-------------------------+----------+
| /data/large-file.bin    | 10485760 |
| /logs/app.log           | 5242880  |
...
```

## Common Use Cases

### Count Events

```bash
# How many execution samples?
events/jdk.ExecutionSample | count()

# How many file reads over 1MB?
events/jdk.FileRead[bytesRead>1048576] | count()
```

### Analyze Thread Activity

```bash
# Group execution samples by thread
events/jdk.ExecutionSample | groupBy(sampledThread/javaName)

# Group by thread, sorted by count descending (default)
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, sortBy=value)

# Group by thread, sorted alphabetically by thread name
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, sortBy=key, asc=true)

# Find threads with deep call stacks
events/jdk.ExecutionSample[len(stackTrace/frames)>20] --limit 10

# Top threads by sample count
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, agg=count) | top(10, by=count)
```

### File I/O Analysis

```bash
# Sum total bytes read
events/jdk.FileRead/bytesRead | sum()

# Statistics on read sizes
events/jdk.FileRead/bytesRead | stats()

# Top 10 files by bytes read
events/jdk.FileRead | groupBy(path, agg=sum, value=bytesRead) | top(10, by=sum)

# Files read from /tmp
events/jdk.FileRead[path~"/tmp/.*"] --limit 20
```

### GC Analysis

```bash
# GC events after collection
events/jdk.GCHeapSummary[when/when="After GC"]/heapSpace

# Large committed heap sizes
events/jdk.GCHeapSummary/heapSpace[committedSize>1000000000]

# GC pause statistics
events/jdk.GarbageCollection/sumOfPauses | stats()
```

### Metadata Exploration

```bash
# Browse a type structure
show metadata/jdk.types.StackTrace --tree --depth 2

# List all fields in a type
show metadata/jdk.types.Method/fields/name

# Find event types
metadata --search jdk.* --events-only
```

### Chunks and Constant Pools

```bash
# Chunk summary statistics
chunks --summary

# Browse constant pool symbols
constants jdk.types.Symbol

# Find specific symbols
constants/jdk.types.Symbol[string~"java/lang/.*"]
```

## Non-Interactive Mode

Execute queries without entering the shell - perfect for scripts and CI pipelines:

```bash
# Count events
jfr-shell show recording.jfr "events/jdk.ExecutionSample | count()"

# Get JSON output
jfr-shell show recording.jfr "events/jdk.FileRead | top(10, by=bytesRead)" --format json

# Group analysis
jfr-shell show recording.jfr "events/jdk.ExecutionSample | groupBy(sampledThread/javaName)"

# List event types
jfr-shell metadata recording.jfr --events-only

# Chunk information
jfr-shell chunks recording.jfr --summary

# Compare a candidate recording against a baseline (self and inclusive frame shares, rates)
jfr-shell compare before.jfr after.jfr --json
```

See [Comparing two recordings](../doc/cli/Usage.md#comparing-two-recordings) for what `compare`
reports. Run from the `jafar-shell` jar, either side can also be a pprof profile; see
[Comparing a pprof profile](../doc/cli/Usage.md#comparing-a-pprof-profile).

Exit codes: 0 for success, 1 for errors (sent to stderr).

## Variables

Store and reuse values in your analysis sessions with `${var}` substitution. The unified
`jafar-shell` has the same variables, maps, conditionals and `script` command for heap dumps, pprof
and OTLP profiles as well as recordings — see
[Scripting in jafar-shell](../doc/cli/Scripting.md#in-jafar-shell).

### Scalar Variables

```bash
jfr> set threshold = 1000
jfr> set limit = 10
jfr> events/jdk.FileRead[bytesRead>=${threshold}] --limit ${limit}

# Copy variables
jfr> set backup = threshold       # Copy value from threshold
jfr> set copy = $threshold         # Alternative syntax with $
jfr> echo "Backup: ${backup}"
```

### Map Variables ⭐ NEW

Store structured configuration data with nested field access:

```bash
# Create maps with JSON-like syntax
jfr> set config = {"threshold": 1000, "enabled": true, "pattern": ".*Error.*"}
jfr> echo "Threshold: ${config.threshold}"
Threshold: 1000

# Nested maps for organization
jfr> set db = {"host": "localhost", "port": 5432, "credentials": {"user": "admin"}}
jfr> echo "Connecting to ${db.host}:${db.port} as ${db.credentials.user}"
Connecting to localhost:5432 as admin

# Use in queries
jfr> events/jdk.FileRead[bytesRead>=${config.threshold}]

# Get map size
jfr> echo "Config has ${config.size} entries"
Config has 3 entries

# Copy map variables
jfr> set backup = config          # Creates a copy of the map
jfr> echo "${backup.threshold}"
1000
```

**Supported value types:**
- Strings: `{"name": "test"}`
- Numbers: `{"count": 42, "ratio": 3.14}`
- Booleans: `{"enabled": true}`
- Null: `{"optional": null}`
- Nested maps: `{"db": {"host": "localhost"}}`

**Tab completion:** Use Tab key to complete map field names in `${var.` expressions.

### Advanced Map Operations ⭐ NEW

#### Converting Query Results to Maps

Use `toMap()` to convert query results into accessible maps:

```bash
# Extract JFR settings as a map
jfr> set config = events/jdk.ActiveSetting | select(name, value) | toMap(name, value)
jfr> echo "CPU Engine: ${config.cpuEngine}"
CPU Engine: jstackstraces

# Create GC statistics map
jfr> set gcStats = events/jdk.GCHeapSummary | select(when, heapUsed) | toMap(when, heapUsed)
jfr> echo "GC stats: ${gcStats.size} entries"
```

#### Merging Multiple Maps

Combine maps from different sources to build composite reports:

```bash
# Extract configuration
jfr> set config = events/jdk.ActiveSetting | select(name, value) | toMap(name, value)

# Add metadata
jfr> set metadata = {"reportDate": "2024-01-15", "author": "admin"}

# Merge into single report
jfr> set report = merge(${config}, ${metadata})
jfr> echo "Report: ${report.reportDate} - CPU: ${report.cpuEngine}"
Report: 2024-01-15 - CPU: jstackstraces

# Last wins for duplicate keys
jfr> set defaults = {"threshold": 100, "enabled": true}
jfr> set overrides = {"threshold": 500}
jfr> set final = merge(${defaults}, ${overrides})
jfr> echo "Threshold: ${final.threshold}"
Threshold: 500
```

**Key Features:**
- `toMap(keyField, valueField)` - Convert query rows to map
- `merge(map1, map2, ...)` - Combine multiple maps (last wins)
- Shallow merge - nested maps replaced entirely
- Supports both variables and inline literals: `merge(${map1}, {"extra": "data"})`

See [example script](src/main/resources/examples/map-operations.jfrs) for complete demonstration.

### Lazy Query Variables

Store queries for on-demand evaluation with caching:

```bash
jfr> set fileReads = events/jdk.FileRead[bytesRead>=1000]
jfr> set stats = events/jdk.ExecutionSample | groupBy(sampledThread/javaName)

# Access results
jfr> echo "Found ${fileReads.size} large file reads"
jfr> echo "Top thread: ${stats[0].sampledThread/javaName}"
```

### Variable Scopes

```bash
# Session-scoped (default) - cleared when session closes
jfr> set myvar = "value"

# Global - persists across all sessions
jfr> set --global config = {"key": "value"}
```

### Variable Commands

```bash
jfr> vars                    # List all variables
jfr> vars --session          # List session variables only
jfr> vars --info config      # Show detailed info for a variable
jfr> unset myvar             # Remove variable
jfr> invalidate data         # Clear lazy variable cache
jfr> echo "Value: ${myvar}"  # Print with substitution
```

See [Scripting Guide](../doc/cli/Scripting.md#variables) and [Map Variables Tutorial](../doc/parser/MapVariables.md) for complete reference.

## Conditionals

Control script flow with if/elif/else/endif blocks:

```bash
jfr> set count = events/jdk.FileRead | count()
jfr> if ${count.count} > 0
...(1)>   echo "Found ${count.count} file reads"
...(1)>   if ${count.count} > 100
...(2)>     echo "That's a lot!"
...(2)>   endif
...(1)> else
...(1)>   echo "No file reads found"
...(1)> endif
```

### Condition Expressions

```bash
# Comparisons
if ${x} == 0
if ${value} != "error"
if ${bytes} > 1000

# String operations
if ${path} contains "/tmp/"
if ${name} contains "Error"

# Arithmetic
if ${a} + ${b} > 100

# Logical operators (symbols and keywords supported)
if ${a} > 0 && ${b} > 0
if ${a} > 0 and ${b} > 0
if ${x} == 0 || ${y} == 0
if ${x} == 0 or ${y} == 0
if !${flag}
if not ${flag}

# Built-in functions
if exists(myvar)
if empty(results)
if !empty(data)

# Combined with keywords
if ${scenario} == "prod" or ${scenario} == "staging"
if ${path} contains "/tmp/" and ${bytes} > 1000
```

See [Scripting Guide](../doc/cli/Scripting.md#conditionals) for complete reference.

## Scripting

JFR Shell supports powerful scripting capabilities for automating analysis workflows.

### Scripts Directory

Store reusable scripts in `~/.jfr-shell/scripts` and run them by name:

```bash
# List available scripts
jfr> script list
Available scripts in ~/.jfr-shell/scripts:

  basic-analysis           Comprehensive recording overview
  thread-profiling         Detailed thread analysis

Run with: script run <name> [args...]

# Run a script by name
jfr> script run basic-analysis /tmp/app.jfr
```

### Script Execution

Create reusable analysis scripts with positional parameter substitution:

**analysis.jfrs:**
```bash
# Comprehensive file I/O analysis
# Usage: script analysis.jfrs <recording> [min_bytes] [top_n]

open ${1:?recording file required}
set min_bytes = ${2:-1000}     # Default to 1000 if not provided
set top_n = ${3:-10}           # Default to 10 if not provided

events/jdk.FileRead[bytesRead>=${min_bytes}] --limit ${top_n}
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | top(${top_n}, by=count)
close
```

**Positional Parameters:**
- `$1`, `$2`, ... - Required parameters (error if missing)
- `${1}`, `${2}`, ... - Optional (empty string if missing)
- `${1:-default}` - Parameter with default value
- `${1:?error message}` - Required with custom error
- `$@` - All arguments space-separated

**Execute by path:**
```bash
# With all arguments
jfr-shell script analysis.jfrs /tmp/app.jfr 1000 10

# With defaults (uses min_bytes=1000, top_n=10)
jfr-shell script analysis.jfrs /tmp/app.jfr
```

### Command Recording

Record your interactive commands for later replay:

```bash
jfr> record start analysis.jfrs
Recording started: analysis.jfrs

jfr> open /tmp/app.jfr
jfr> events/jdk.ExecutionSample | count()
jfr> events/jdk.FileRead | sum(bytesRead)

jfr> record stop
Recording stopped: analysis.jfrs

# Replay the recorded script
$ jfr-shell script analysis.jfrs
```

### Shebang Support

Make scripts directly executable:

**analyze.jfrs:**
```bash
#!/usr/bin/env -S jbang jfr-shell@btraceio script -
# Arguments: recording

open $1
events/jdk.ExecutionSample | count()
close
```

```bash
chmod +x analyze.jfrs
./analyze.jfrs recording=/tmp/app.jfr
```

### Example Scripts

Check `jfr-shell/src/main/resources/examples/` for ready-to-use scripts:
- `basic-analysis.jfrs` - Recording overview, threads, I/O, GC
- `thread-profiling.jfrs` - Detailed thread analysis
- `gc-analysis.jfrs` - Comprehensive GC statistics
- `map-operations.jfrs` - Map operations demo (toMap, merge)

### Documentation

- [Scripting Guide](../doc/cli/Scripting.md) - Complete scripting reference
- [Script Execution Tutorial](../doc/cli/ScriptExecution.md) - Learn by example
- [Command Recording Tutorial](../doc/cli/CommandRecording.md) - Record and replay workflows

## JfrPath Query Language

JfrPath is a concise path-based query language for JFR data:

```
<root>/<segments>[filters]/<projection> | <aggregation>
```

### Roots
- `events/<type>` - Event data (e.g., `events/jdk.FileRead`)
- `metadata/<type>` - Type metadata (e.g., `metadata/java.lang.Thread`)
- `chunks` - Chunk information
- `constants/<type>` - Constant pool entries (e.g., `constants/jdk.types.Symbol`)

### Filters

Simple comparisons:
```
[field op value]
```
Operators: `=` `!=` `>` `>=` `<` `<=` `~` (regex)

Boolean expressions with functions:
```
[contains(path, "substring")]
[startsWith(path, "prefix")]
[matches(path, "regex")]
[exists(path)]
[empty(path)]
[between(value, min, max)]
[len(field)>10]
```

Logic operators: `and`, `or`, `not`, parentheses

List matching:
```
[any:stackTrace/frames[matches(method/name/string, ".*Foo.*")]]
[all:items[value>100]]
[none:items[error=true]]
```

### Aggregations

- `| count()` - Count rows
- `| sum([path])` - Sum numeric values
- `| stats([path])` - Min, max, avg, stddev
- `| groupBy(key[, agg=count|sum|avg|min|max, value=path, sortBy=key|value, asc=false])` - Group and aggregate with optional sorting
- `| sortBy(field[, asc=false])` - Sort rows by field (works after any multi-row operator)
- `| top(n[, by=path, asc=false])` - Sort and take top N
- `| head(n)` - Take first N rows
- `| tail(n)` - Take last N rows
- `| filter(predicate)` - Filter rows in pipeline
- `| distinct([field])` - Remove duplicate rows by field
- `| quantiles(0.5,0.9,0.99[,path=])` - Percentiles
- `| sketch([path])` - Stats + p50, p90, p99
- `| stackprofile([direction=top-down|bottom-up][, buckets=N][, minPct=D])` - Weighted call tree with temporal bucketing
- `| flamegraph([direction=bottom-up|top-down])` - Interactive flame graph from stack traces

### Field Projection with Expressions

- `| select(field1, field2, ...)` - Project specific fields
- `| select(field as alias)` - Rename fields
- `| select(expr as alias)` - Computed expressions

**Expressions support**:
- Arithmetic: `+` `-` `*` `/`
- String concatenation: `+`
- String templates: `"text ${expr} more text"`
- Functions: `if()`, `upper()`, `lower()`, `substring()`, `length()`, `coalesce()`

**Examples:**
```bash
# Simple field selection
events/jdk.FileRead | select(path, bytesRead)

# Computed expressions
events/jdk.FileRead | select(bytesRead / 1024 as kilobytes)
events/jdk.FileRead | select(path + ' (' + bytesRead + ')' as description)

# String templates (cleaner syntax)
events/jdk.FileRead | select("${path} (${bytesRead} bytes)" as description)
events/jdk.FileRead | select("${path}: ${bytesRead / 1024} KB" as summary)

# Mixed fields and expressions
events/jdk.FileRead | select(path, bytesRead / 1024 as kb, duration * 1000 as micros)

# Built-in functions
events/jdk.FileRead | select(upper(path) as upperPath, length(path) as len)
events/jdk.FileRead | select(if(bytesRead, 'large', 'small') as size)

# Functions in templates
events/jdk.FileRead | select("File: ${upper(path)}" as info)
```

### Transforms

- `| len([path])` - String/list length
- `| uppercase([path])`, `| lowercase([path])`, `| trim([path])`
- `| abs([path])`, `| round([path])`, `| floor([path])`, `| ceil([path])`
- `| contains([path], "s")`, `| replace([path], "old", "new")`

### Event Decoration (Joining)

- `| decorateByTime(DecoratorType, fields=...)` - Join events by time overlap on same thread
- `| decorateByKey(DecoratorType, key=..., decoratorKey=..., fields=...)` - Join events by correlation key

Decorator fields accessed with `$decorator.fieldName` prefix.

**Examples:**
```bash
# Monitor contention: execution samples during lock waits
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, fields=monitorClass)

# Request tracing: correlate samples with request context
events/jdk.ExecutionSample | decorateByKey(RequestStart,
                                                  key=sampledThread/javaThreadId,
                                                  decoratorKey=thread/javaThreadId,
                                                  fields=requestId,endpoint)

# Group by decorator field
events/jdk.ExecutionSample | decorateByTime(jdk.GCPhase, fields=name)
  | groupBy($decorator.name)
```

See [doc/JFRPath.md](../doc/cli/JFRPath.md) for complete reference.

## Available Commands

### Session Management
- `open <path> [--alias NAME]` - Open a recording
- `sessions` - List all sessions
- `use <id|alias>` - Switch current session
- `info [id|alias]` - Show session information
- `close [id|alias|--all]` - Close session(s)

### Querying
- `show <expr> [options]` - Execute JfrPath query
- `metadata [options]` - List/inspect metadata types
- `chunks [options]` - List chunks
- `chunk <index> show` - Show chunk details
- `constants [<type>] [options]` - Browse constant pools

### Variables
- `set [--global] <name> = <value>` - Set variable (scalar, map, or lazy query)
- `vars [--global|--session] [--info <name>]` - List variables or show detailed info
- `unset <name>` - Remove a variable
- `echo <text>` - Print with `${var}` substitution (supports nested: `${var.field.subfield}`)
- `invalidate <name>` - Clear cached lazy variable

### Conditionals
- `if <condition>` - Start conditional block
- `elif <condition>` - Else-if branch
- `else` - Else branch
- `endif` - End conditional block

### Live Streaming
- `connect [<pid>] [--alias NAME] [--repository <dir>]` - List local JVMs, or attach to one's JFR event repository
- `tail [filter] [--limit N] [--format table|json] [--every D] [--max-rows N]` - Stream its events; a filter with
  `count()`, `groupBy()`, `top()`, ... aggregates and prints the result every `--every` (default 5s)
- `connect --jmx <host:port> [--user NAME] [--alias NAME]` - Attach to a remote JVM over its JMX agent
- One-shot: `jfr-shell ps`, `jfr-shell tail <pid> [filter] [options]`,
  `jfr-shell tail --jmx <host:port> [--user NAME] [filter] [options]`

See [Live aggregation](../doc/cli/Usage.md#live-aggregation) and
[Remote JVMs over JMX](../doc/cli/Usage.md#remote-jvms-over-jmx).

### Scripting
- `script list` - List available scripts in `~/.jfr-shell/scripts`
- `script run <name> [args...]` - Run script by name
- `script <path> [args...]` - Run script by full path
- `record start [path]` - Start recording commands
- `record stop` - Stop recording
- `record status` - Show recording status

### Help
- `help [<command>]` - Show help (use `help show` for JfrPath syntax)
- `exit` / `quit` - Exit shell

## Requirements

### Using Standalone Distribution
- No external dependencies (JRE is bundled)

### Building from Source
- Java 25+ (for compilation)
- Gradle 8+ (wrapper included)

## Development

```bash
# Run tests
./gradlew :jfr-shell:test

# Build fat jar
./gradlew :jfr-shell:shadowJar

# Run with test recording
java -jar jfr-shell/build/libs/jfr-shell-*.jar -f parser-core/src/test/resources/test-jfr.jfr
```

## Documentation

- [jfr_shell_Usage.md](../doc/cli/Usage.md) - Complete usage guide
- [JFRPath.md](../doc/cli/JFRPath.md) - JfrPath grammar and operator reference
