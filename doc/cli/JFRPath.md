# JfrPath Reference

JfrPath is a path-based query language for navigating and querying Java Flight Recorder (JFR) files. It provides a concise syntax for accessing events, metadata, chunks, and constant pools with filtering, projection, and aggregation capabilities.

## Grammar Overview

```
<query>     ::= <root> "/" <segments> [<filters>] [<projection>] [<pipeline>]
<root>      ::= "events" | "metadata" | "chunks" | "constants"
<segments>  ::= <segment> ("/" <segment>)*
<segment>   ::= <identifier> | <index> | <slice>
<filters>   ::= "[" <predicate> "]" ("[" <predicate> "]")*
<predicate> ::= <simple-filter> | <expr-filter>
<projection>::= "/" <segment> ("/" <segment>)*
<pipeline>  ::= "|" <operator> ("|" <operator>)*
```

## Roots

JfrPath queries start with one of four roots:

### `events/<type>`
Access event data from the recording.
- **Requires**: Event type name (e.g., `jdk.ExecutionSample`, `jdk.FileRead`)
- **Returns**: Event instances with all fields
- **Example**: `events/jdk.FileRead`

### `metadata/<type>`
Access type metadata (structure, fields, annotations).
- **Requires**: Type name (e.g., `java.lang.Thread`, `jdk.types.Method`)
- **Returns**: Type metadata as structured data
- **Example**: `metadata/jdk.types.StackTrace`

### `chunks`
Access chunk-level information from the recording.
- **Returns**: Chunk metadata (offset, size, duration, compression status)
- **Example**: `chunks`
- **Pipeline**: `chunks | count()` (in jfr-shell a root word followed by `|`, `/` or `[` is a query,
  not the command of the same name; `chunks|count()` without spaces works too)
- **Specific chunk**: `chunks/1` (by the `index` that `chunks` lists: 1-based, in file order)
- **Field of a chunk**: `chunks/1/size`

### `constants`
Access constant pool entries.
- **Summary**: `constants` returns all CP types with counts
- **Entries**: `constants/<type>` returns entries for specific type
- **Crossref**: `constants/<type> | crossref()` crosschecks CP entries against event references
- **Example**: `constants/jdk.types.Symbol`

## Path Segments

After the root, segments navigate through the structure:

### Field Access
```
events/jdk.FileRead/path
metadata/jdk.types.Method/name
constants/jdk.types.Symbol/string
```

### Nested Fields
```
events/jdk.ExecutionSample/sampledThread/javaName
events/jdk.FileRead/stackTrace/frames
metadata/jdk.types.StackTrace/fields/name
```

### Array/List Access
```
events/jdk.ExecutionSample/stackTrace/frames/0          # First element
events/jdk.ExecutionSample/stackTrace/frames/0:3        # Slice [0,3)
```

### Array Indexing and Slices

A bracket whose content is an index or a `start:end` slice traverses array elements, attached to a
field or standing alone — the same traversal the pipeline operators' path arguments accept:

```
events/jdk.ExecutionSample/stackTrace/frames[0]              # First frame
events/jdk.ExecutionSample/stackTrace/frames[0:3]            # Slice [0,3), fanned out flat
events/jdk.ExecutionSample/stackTrace/frames[0]/lineNumber   # A field of that element
```

A bracket holding anything else is a filter, so `frames[0]` traverses and `frames[n>0]` filters.
Out-of-range or negative indexes resolve to nothing: a bare path projection yields no value, in
groupBy the event contributes no group, and in select() the row is kept with a null value for that
field. Slices are honoured on the last bracket group of the last segment only; a slice elsewhere
is rejected with an error.

### Metadata Aliases
Convenient shortcuts for metadata navigation:
```
metadata/jdk.types.Method/fields.name           # Same as /fields/name
metadata/jdk.types.Method/fieldsByName.name     # Access field by name
```

### Metadata across chunks
Each chunk of a recording carries its own metadata, and chunks can disagree, for example when
a recording joins chunks written by different JVMs or profilers. The Jafar backend returns one
class per name:

- `fields` / `fieldsByName` contain every field declared by any chunk, in declaration order.
- `chunks` lists the chunks that define the class. Each field has its own `chunks` list, and in
  `fields` a field that some chunks lack is marked, e.g. `group:jdk.types.ThreadGroup [chunks: 1]`.
  Events from the other chunks have no value for that field.
- When chunks give a field different types, the first chunk's type is shown and the field gets
  `typesByChunk`. When chunks disagree on the super type, the class gets `superTypesByChunk`.
- `id` is the first chunk's class id. Class ids are local to a chunk.

```
metadata/java.lang.Thread/fieldsByName.group/chunks
```

## Filters

Filters use square brackets `[...]` to constrain results. Filters can be placed:
- After the root/type: `events/jdk.FileRead[bytesRead>1000]`
- After any segment (interleaved): `events/jdk.GCHeapSummary/heapSpace[committedSize>1000000]`

### Simple Filters

Simple field comparisons:

```
[field op value]
```

**Operators**:
- `=` : Equal
- `!=` : Not equal
- `>` : Greater than
- `>=` : Greater than or equal
- `<` : Less than
- `<=` : Less than or equal
- `~` : Regex match, anywhere in the value: `[name ~ "pekko"]` matches `org.apache.pekko.Actor`.
  Anchor with `^...$` to match the whole value (`[state ~ "^RUNNABLE$"]`). This is how `~` reads in
  every path language (JFR, heap dump, pprof, OTLP). `matches(field, "re")` matches the whole value.

A field whose name holds dots, such as Datadog's `_dd.trace.operation`, goes in backticks.
Unquoted, the dots separate nested fields, so `_dd.trace.operation` reads as `_dd/trace/operation`:

```
events/datadog.MethodSample[`_dd.trace.operation` ~ "servlet"]
events/datadog.MethodSample | groupBy(`_dd.trace.operation`)
```

Tab completion offers such names already in backticks.

Against `null`, `=` and `!=` are presence checks: `[field = null]` matches events where the field
is missing or null (a missing step on a nested path included), `[field != null]` events where it is
present. Against `null`, a path that crosses an array needs an index (`frames/0/lineNumber`);
without one it does not resolve, and reads as missing. Any other comparison on a path that crosses
an array without an index tests the elements, as [List/Array Matching](#listarray-matching)
describes: `[stackTrace/frames/lineNumber > 0]` is `[any:stackTrace/frames/lineNumber > 0]`, or
the mode `show --list-match` names. The `any:`/`all:`/`none:` forms keep their own rules: there a
missing list or element matches nothing.

**Examples**:
```
events/jdk.FileRead[bytesRead>1000]
events/jdk.ExecutionSample[sampledThread/javaName="main"]
events/jdk.FileRead[path~"/tmp/.*"]
metadata/jdk.types.Method[name="toString"]
```

### Numeric Literals and Units

Numeric literals may be negative (`[delta > -1]`, `between(x, -10, 10)`, `-0.5`, `-.5`), and accept
unit suffixes, so a filter reads the way the value does.

**Size suffixes** are binary and apply to byte-valued fields:

| Suffix | Multiplier |
|--------|-----------|
| `K`, `KB` | 1024 |
| `M`, `MB` | 1024² |
| `G`, `GB` | 1024³ |

**Duration suffixes** convert to nanoseconds, which is how JFR stores durations:

| Suffix | Value in nanoseconds |
|--------|---------------------|
| `ns` | 1 |
| `us` | 1 000 |
| `ms` | 1 000 000 |
| `s` | 1 000 000 000 |

Suffixes are case-insensitive, and work with decimals (`1.5ms` is 1 500 000 ns). A bare
number carries the field's own unit, so `[duration>10000000]` and `[duration>10ms]` are the
same filter.

There is deliberately no minute suffix: `m` already means mebibytes, and a silently wrong
unit is worse than a parse error.

**Examples**:
```
events/jdk.FileRead[bytesRead>1MB]
events/jdk.GCPhasePause[duration>10ms]
events/jdk.JavaMonitorEnter[duration>1ms] | count()
events/jdk.SocketRead[duration>500us and bytesRead>4KB]
```

### Boolean Expression Filters

Complex conditions with functions and logic:

```
[<expr> and <expr>]
[<expr> or <expr>]
[not <expr>]
[(<expr>) and (<expr>)]
```

**Examples**:
```
events/jdk.FileRead[bytesRead>1000 and path~"/tmp/.*"]
events/jdk.ExecutionSample[sampledThread/javaName="main" or sampledThread/javaName="worker"]
events/jdk.FileRead[not (bytesRead<100)]
```

### Filter Functions

#### String Functions
- `contains(field, "substr")` - Check if string contains substring
- `startsWith(field, "prefix")` - Check if string starts with prefix
- `endsWith(field, "suffix")` - Check if string ends with suffix
- `matches(field, "regex")` - Check if the whole string matches regex (`~` matches anywhere)
- `matches(field, "regex", "i")` - Case-insensitive regex match

**Examples**:
```
events/jdk.FileRead[contains(path, "tmp")]
events/jdk.ExecutionSample[startsWith(sampledThread/javaName, "pool-")]
events/jdk.FileRead[endsWith(path, ".log")]
events/jdk.ExecutionSample[matches(sampledThread/javaName, "worker-[0-9]+")]
```

#### Existence and Emptiness
- `exists(field)` - Check if field is present and not null
- `empty(field)` - Check if string/list is empty

**Examples**:
```
events/jdk.FileRead[exists(path)]
events/jdk.ExecutionSample[not empty(stackTrace/frames)]
```

#### Numeric Functions
- `between(field, min, max)` - Check if value is between min and max (inclusive). Bounds can be numbers or datetime strings (see below)
- `len(field)` - Get length of string or list (can be used in comparisons)

**Examples**:
```
events/jdk.FileRead[between(bytesRead, 1000, 10000)]
events/jdk.ExecutionSample[len(stackTrace/frames)>10]
events/jdk.FileRead[len(path)>50]
```

#### Time Filter Functions

Filter events by timestamp. All time fields (`startTime`) store epoch nanoseconds.
Datetime strings are parsed in order: ISO-8601 instant → local datetime → date (start of day in local timezone).

- `before(field, datetime)` - Event occurred before the given datetime
- `after(field, datetime)` - Event occurred after the given datetime
- `between(field, "datetime1", "datetime2")` - Event occurred within a datetime range (inclusive)
- `on(field, "yyyy-MM-dd")` - Event occurred on a specific calendar date (local timezone)

**Supported datetime formats**:
- ISO-8601 instant: `"2024-08-13T16:24:00Z"` or `"2024-08-13T16:24:00+02:00"`
- Local datetime: `"2024-08-13T16:24:00"` (interpreted in system timezone)
- Date only: `"2024-08-13"` (treated as start of day in system timezone)

**Examples**:
```
# Events before a point in time
events/jdk.ExecutionSample[before(startTime, "2024-08-13T17:00:00")]

# Events after a point in time
events/jdk.ExecutionSample[after(startTime, "2024-08-13T16:00:00")]

# Events within a time window
events/jdk.ExecutionSample[between(startTime, "2024-08-13T16:00:00", "2024-08-13T17:00:00")]

# Events on a specific date
events/jdk.ExecutionSample[on(startTime, "2024-08-13")]

# Combine with other filters
events/jdk.JavaMonitorEnter[on(startTime, "2024-08-13") and duration>1000000]
```

**Which time filters make a query faster.** A filter that puts a lower bound on `startTime`
(`after`, `between`, `on`, `startTime>=...`, `startTime>...`) lets the parser skip every chunk that
ended before it, without reading that chunk's constant pools or events. An upper bound alone
(`before`, `startTime<=...`) skips nothing: an event is written when it ends, so a later chunk can
hold events that started earlier. The result is the same either way. Only filters on `startTime`
itself, inside the brackets and combined with `and`, are used; a filter inside `filter(...)` or
under `or`/`not` with another field is not. With a [recording index](#the-recording-index) both
bounds skip chunks, and a `count()` filtered on `startTime` alone counts whole chunks without
reading them.

### List/Array Matching

For list and array fields, control how filters apply to elements:

- `any:` (default) - Filter matches if ANY element satisfies condition
- `all:` - Filter matches if ALL elements satisfy condition
- `none:` - Filter matches if NO elements satisfy condition

**Syntax**:
```
[any:<fieldPath> <op> <value>]
[all:<fieldPath> <op> <value>]
[none:<fieldPath> <op> <value>]
```

The condition applies when the field path resolves to a list; each element is tested in turn.

Without a prefix, a comparison on a path that crosses an array uses the default mode: `any`, or
the one `show --list-match any|all|none` names. `[stackTrace/frames/lineNumber > 0]` is
`[any:stackTrace/frames/lineNumber > 0]`, and with `--list-match all` it is `[all:...]`. A
comparison against `null` is not one of these: it checks whether the path itself resolves.

**Examples**:
```
events/jdk.ExecutionSample[any:stackTrace/frames/method/name/string ~ ".*Foo.*"]
events/jdk.ExecutionSample[all:stackTrace/frames/lineNumber > 0]
events/jdk.ExecutionSample[none:stackTrace/frames/method/name/string ~ ".*Test.*"]
```

### Interleaved Filters

Filters can be placed after any segment to filter at that level:

```
events/jdk.GCHeapSummary[when/when="After GC"]/heapSpace[committedSize>1000000]/reservedSize
```

This filters:
1. Events where `when/when="After GC"`
2. Then projects to `heapSpace`
3. Then filters heapSpace entries where `committedSize>1000000`
4. Then projects to `reservedSize`

## Aggregation Pipeline

Pipeline operators transform or aggregate results. Append with `|`:

```
events/jdk.FileRead | count()
events/jdk.FileRead/bytesRead | stats()
```

### Count
```
| count()
```

Count the number of rows/events.

**Returns**: `{ "count": N }`

**Examples**:
```
events/jdk.FileRead | count()
metadata/jdk.types.Method/name | count()
constants/jdk.types.Symbol | count()
```

`events/<type> | count()` counts event headers and decodes nothing. With a valid
[recording index](#the-recording-index) it reads nothing at all, and neither does most of a count
whose brackets test only `startTime`.

### Sum
```
| sum([path])
```

Sum numeric values. If `path` is omitted, uses the projection path.

**Returns**: `{ "sum": total, "count": N }`

**Examples**:
```
events/jdk.FileRead/bytesRead | sum()
events/jdk.FileRead | sum(bytesRead)
```

### Stats
```
| stats([path])
```

Compute statistics for numeric values: min, max, avg, stddev.

**Returns**: `{ "min": M, "max": N, "avg": A, "stddev": S, "count": C }`

**Examples**:
```
events/jdk.FileRead/bytesRead | stats()
events/jdk.FileRead | stats(bytesRead)
```

### Quantiles
```
| quantiles(q1, q2, ...[, path=...])
```

Compute percentiles at specified quantiles (0.0 to 1.0).

**Returns**: One row: `count` (the number of values), then a `pXX` column for each quantile, in the
order given (e.g., `p50`, `p90`, `p99`)

**Examples**:
```
events/jdk.FileRead/bytesRead | quantiles(0.5, 0.9, 0.99)
events/jdk.FileRead | quantiles(0.5, 0.9, path=bytesRead)
```

### Sketch
```
| sketch([path])
```

Shortcut for stats + common percentiles (p50, p90, p99).

**Returns**: `{ "min": M, "max": N, "avg": A, "stddev": S, "p50": X, "p90": Y, "p99": Z, "count": C }`

**Examples**:
```
events/jdk.FileRead/bytesRead | sketch()
events/jdk.FileRead | sketch(bytesRead)
```

### Head
```
| head(n)
```

Return only the first N rows from the result set.

**Examples**:
```
events/jdk.FileRead | head(10)
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | head(5)
```

### Tail
```
| tail(n)
```

Return only the last N rows from the result set.

**Examples**:
```
events/jdk.FileRead | tail(10)
events/jdk.FileRead | sortBy(bytesRead) | tail(5)
```

### Filter
```
| filter(predicate)
```

Filter rows in the pipeline using the same predicate syntax as path filters, without the square brackets.

**Examples**:
```
events/jdk.FileRead | groupBy(path, agg=sum, value=bytesRead) | filter(sum>1048576)
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | filter(count>100)
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | filter(startsWith(key, "worker-"))
events/jdk.ExecutionSample | filter(len(stackTrace/frames) > 50) | count()
```

The predicate functions (`contains`, `between`, `len(...) > n`, ...) work as in path filters, and
so do nested paths with array indexes (`stackTrace/frames/0/lineNumber`). In both, `field == null`
is a presence check: it matches rows where the field is missing or null, and `field != null` rows
where it is present.

### Distinct
```
| distinct([path])
```

Return the first row for each distinct value at `path`, which may be nested (`sampledThread/javaName`),
in row order; with no path, the first of each set of equal rows.

**Examples**:
```
events/jdk.FileRead | distinct(path)
events/jdk.ExecutionSample | distinct(sampledThread/javaName)
```

### Stack Profile
```
| stackprofile([direction=top-down|bottom-up][, buckets=N][, minPct=D])
```

Aggregate stack trace data into a weighted call tree with temporal bucketing. Intended for CPU profiling event types with a `stackTrace` field (e.g., `jdk.ExecutionSample`).

**Parameters**:
- `direction` - `top-down` (default) or `bottom-up`
- `buckets` - number of time buckets (default: 10)
- `minPct` - minimum percentage threshold to include a frame (default: 1.0)

**Examples**:
```
events/jdk.ExecutionSample | stackprofile()
events/jdk.ExecutionSample | stackprofile(direction=bottom-up, buckets=20)
events/jdk.ExecutionSample[sampledThread/javaName="main"] | stackprofile(minPct=0.5)
```

### Flame Graph
```
| flamegraph([direction=bottom-up|top-down])
```

Aggregate stack trace data into a flame graph. Intended for event types with a `stackTrace` field (e.g., `jdk.ExecutionSample`). Renders an interactive HTML flame graph in the terminal (inline ANSI in plain mode, scrollable pane in `--tui` mode).

**Parameters**:
- `direction` - `bottom-up` (default, classic flame graph) or `top-down` (icicle graph)

**Examples**:
```
events/jdk.ExecutionSample | flamegraph()
events/jdk.ExecutionSample | flamegraph(direction=top-down)
events/jdk.ExecutionSample[sampledThread/javaName="main"] | flamegraph()
```

### Group By
```
| groupBy(key[, agg=count|sum|avg|min|max, value=path, sortBy=key|value, asc=false])
```

Group results by key and apply aggregation function with optional sorting.

**Parameters**:
- `key` - What to group by: a field path (with array indexing, e.g. `frames[0]`), a string template
  (`"${a}-${b}"`), or a computed expression (`n * 10`). A plain path fans out over arrays it
  crosses — one group per element; an indexed path (`frames[0]`) selects a single element per
  event; a slice (`frames[0:2]`) fans out over the selected range. A template or expression
  evaluates to one key per event; an event where it evaluates to nothing contributes no group.
- `agg` - Aggregation function: `count` (default), `sum`, `avg`, `min` or `max`. Any other name is
  an error.
- `value` - Value path for sum/avg/min/max (accepts array indexing too)
- `sortBy` - Sort results by `key` (grouping key) or `value` (aggregated value)
- `asc` - Sort ascending (default: `false`, descending)

**Returns**: `{ "key": groupKey, "<agg>": result }` — so `agg=sum` produces a column called `sum`,
`agg=count` one called `count`. Later stages accept either that name or `value`.

**Unknown keys are rejected.** If events reach the grouping and none of them yields a key, the query
fails with the field names the type does have, rather than returning an empty result that reads like
"this recording has no such events":

```
jfr> events/jdk.GarbageCollection | groupBy(gcType, agg=count)
Error: groupBy: key 'gcType' matched nothing in 218 events of jdk.GarbageCollection.
       Available: [cause, duration, eventThread, gcId, longestPause, name, startTime, sumOfPauses]
```

A group-by over a type with no events at all is still an empty result, not an error.

**Examples**:
```
events/jdk.FileRead | groupBy(path, agg=count)                              # Count by file path
events/jdk.FileRead | groupBy(path, agg=sum, value=bytesRead)                   # Total bytes by path
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, agg=count)                # Count by thread name
events/jdk.ExecutionSample | groupBy(stackTrace/frames[0]/lineNumber, agg=count)   # Count by top frame line
events/jdk.FileRead | groupBy("${path}:${bytesRead}", agg=count)                # Composed template key
events/jdk.FileRead | groupBy(bytesRead / 10, agg=count)                        # Computed key (exact division gives a whole number, others a decimal)
events/jdk.FileRead | groupBy(path, agg=avg, value=bytesRead)                   # Avg bytes by path
events/jdk.FileRead | groupBy(path, agg=min, value=bytesRead)                   # Min bytes by path
events/jdk.FileRead | groupBy(path, agg=max, value=bytesRead)                   # Max bytes by path
events/jdk.ExecutionSample/sampledThread/javaName | groupBy(value)              # Group a projected path's values
events/jdk.ExecutionSample/sampledThread | groupBy(javaName)                    # Group by a field of a projected struct

# Sorted results
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, sortBy=value)             # Sort by count descending
events/jdk.ExecutionSample | groupBy(sampledThread/javaName, sortBy=key, asc=true)     # Sort alphabetically
events/jdk.FileRead | groupBy(path, agg=sum, value=bytesRead, sortBy=value)     # Sort by total bytes
```

### Sort By
```
| sortBy(field[, asc=false])
```

Sort rows by any field in the current result set. Works after any operator that produces multiple rows.

**Parameters**:
- `field` - Field name to sort by (must exist in current row structure)
- `asc` - Sort ascending (default: `false`, descending)

**Key constraint**: Can only sort by fields available after previous operators:
- After `select(a, b)` → only `a`, `b` available
- After `groupBy(x)` → only `key`, `<aggFunc>` available — plus `value` as an alias for the
  aggregate column, so `groupBy(path, agg=sum, value=bytesRead) | sortBy(value)` and `| sortBy(sum)`
  are the same sort. `top(n, by=value)` reads it the same way.
- After `len(path)` → all original fields + `len`
- After a projected path (`events/jdk.FileRead/bytesRead`) → `value`, the projected value; a
  projected struct (`events/jdk.ExecutionSample/sampledThread`) gives its own fields instead.
  `groupBy`, `top` and `select` read the same rows.

**Examples**:
```
events/jdk.FileRead | select(path, bytesRead) | sortBy(bytesRead)              # Sort by bytes descending
events/jdk.FileRead | select(path, bytesRead) | sortBy(path, asc=true)     # Sort by path ascending
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | sortBy(count)      # Sort grouped results by count
events/jdk.FileRead | len(path) | sortBy(len)                          # Sort by computed length
```

### Top
```
| top(n[, by=path, asc=false])
```

Sort and return top N rows.

**Parameters**:
- `n` - Number of results to return
- `by` - Path to sort by (default: `value`)
- `asc` - Sort ascending (default: `false`, descending)

**Examples**:
```
events/jdk.FileRead | top(10, by=bytesRead)                   # Top 10 by bytes (descending)
events/jdk.FileRead | top(5, by=bytesRead)                     # Top 5 by bytes
events/jdk.FileRead | top(10, by=bytesRead, asc=true)         # Bottom 10 by bytes (ascending)
events/jdk.FileRead/bytesRead | top(3)                          # Top 3 projected values (by=value)
```

### Decorate By Time
```
| decorateByTime(decoratorEventType, fields=field1,field2[, threadPath=..., decoratorThreadPath=...])
```

Decorate events with information from time-overlapping events on the same thread.

`decorateByTime()` reads the recording again for its decorator events, so it must be the first
operator of the pipeline: after another operator it is an error.

**Use Cases**: Correlate events that occur during the same time period (e.g., execution samples during monitor waits, allocations during GC phases).

**Parameters**:
- `decoratorEventType` - Event type to use as decorator (quoted string)
- `fields` - Comma-separated list of fields to extract from decorator
- `threadPath` - Optional: path to thread ID in primary event (default: the event's own thread's
  `javaThreadId` — `sampledThread` for `jdk.ExecutionSample` and `jdk.NativeMethodSample`, which
  have no `eventThread`, else `eventThread`)
- `decoratorThreadPath` - Optional: path to thread ID in decorator (default: the same rule)

**Overlap Logic**: Events overlap if their time ranges intersect:
```
primaryStart < decoratorEnd && primaryEnd > decoratorStart
```

**Decorator Field Access**: Decorated fields are accessed using `$decorator.` prefix:
```
$decorator.fieldName
```

**Examples**:
```
# Find execution samples during monitor waits
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, fields=monitorClass,duration)

# Correlate allocations with GC phases
events/jdk.ObjectAllocationSample | decorateByTime(jdk.GCPhase, fields=name,duration)

# Execution samples during I/O operations
events/jdk.ExecutionSample | decorateByTime(jdk.SocketWrite, fields=host,port,bytesWritten)

# Access decorator fields
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorEnter, fields=monitorClass)
  | groupBy($decorator.monitorClass)
```

### Decorate By Key
```
| decorateByKey(decoratorEventType, key=keyPath, decoratorKey=decoratorKeyPath, fields=field1,field2)
```

Decorate events using correlation keys derived from event fields.

Like `decorateByTime()`, `decorateByKey()` must be the first operator of the pipeline.

**Use Cases**: Join events with shared identifiers (e.g., request tracing, correlation by thread or custom IDs).

**Parameters**:
- `decoratorEventType` - Event type to use as decorator (quoted string)
- `key` - Path to correlation key in primary event
- `decoratorKey` - Path to correlation key in decorator event
- `fields` - Comma-separated list of fields to extract from decorator

**Decorator Field Access**: Decorated fields are accessed using `$decorator.` prefix:
```
$decorator.fieldName
```

**Examples**:
```
# Correlate execution samples with request context by thread ID
events/jdk.ExecutionSample | decorateByKey(RequestStart,
                                            key=sampledThread/javaThreadId,
                                            decoratorKey=thread/javaThreadId,
                                            fields=requestId,endpoint,userId)

# Join file reads with thread metadata
events/jdk.FileRead | decorateByKey(jdk.ThreadStart,
                                     key=eventThread/javaThreadId,
                                     decoratorKey=thread/javaThreadId,
                                     fields=javaName,group)

# Group execution samples by request endpoint
events/jdk.ExecutionSample | decorateByKey(RequestStart,
                                            key=sampledThread/javaThreadId,
                                            decoratorKey=thread/javaThreadId,
                                            fields=endpoint)
  | groupBy($decorator.endpoint)

# Access decorator fields in filters
events/jdk.ExecutionSample | decorateByKey(RequestStart,
                                            key=sampledThread/javaThreadId,
                                            decoratorKey=thread/javaThreadId,
                                            fields=endpoint,requestId)
  | top(10, by=$decorator.requestId)
```

**Notes**:
- If no decorator matches, `$decorator.` fields will be `null`
- Multiple decorators matching the same event: first match is used
- Only requested fields from decorator are accessible
- Memory-efficient: decorator fields are lazily accessed

### Select
```
| select(field1, field2, expr1 as alias1, ...)
```

Project specific fields from events, filtering out all other fields. Supports both simple field paths and computed expressions.

**Use Cases**: Reduce output to only relevant fields, compute derived values, transform data, control JSON output structure, focus analysis on specific attributes.

**Parameters**:
- `field` - Simple field path to include in output (array indexing and tail slices work:
  `frames[0]`, `frames[0:2]`)
- `field as alias` - Field path with custom output name
- `expression as alias` - Computed expression (requires alias)
- Supports nested fields using `/` syntax (e.g., `eventThread/javaThreadId`)

**Behavior**:
- Only specified fields/expressions are included in the output
- Simple fields use leaf segment as column name (or alias if provided)
- Expressions require `as alias` clause
- Works with filters and other query operations
- Expressions are evaluated per row
- Array traversal keeps one value per row: `frames[0]` reaches the element, an unindexed array
  field stays whole, a tail slice yields a List — select never fans out rows

**Simple Field Selection**:
```
# Select single field
events/jdk.ExecutionSample | select(startTime)

# Select multiple top-level fields
events/jdk.FileRead | select(path, bytesRead)

# Select nested fields
events/jdk.ExecutionSample | select(sampledThread/javaThreadId, sampledThread/javaName)

# Array element traversal
events/jdk.ExecutionSample | select(stackTrace/frames[0]/lineNumber as topLine)
events/jdk.ExecutionSample | select("top=${stackTrace/frames[0]/method/name}" as topFrame)
events/jdk.ExecutionSample | select(frames[0:2] as firstTwoFrames)

# Field with alias
events/jdk.ExecutionSample | select(sampledThread/javaThreadId as threadId)

# Combine with filters
events/jdk.FileRead[bytesRead>1000] | select(path, bytesRead)

# Select decorator fields
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, fields=monitorClass)
  | select(startTime, $decorator.monitorClass)
```

**Computed Expressions**:

Expressions support arithmetic operations, string concatenation, and built-in functions.

**Arithmetic Operators**:
- `+` - Addition or string concatenation
- `-` - Subtraction
- `*` - Multiplication
- `/` - Division

Number literals in expressions may be negative or start with the decimal point (`-1`, `-0.5`,
`.5`, `-.5`). Unlike filter literals, they take no unit suffix (`5s`, `1MB`). Put spaces around a
minus that subtracts: a field name may contain `-`, so `v-1` and `v-.5` read as field paths, while
`v - 1` and `v -.5` subtract.

```
# Convert bytes to kilobytes
events/jdk.FileRead | select(bytesRead / 1024 as kilobytes)

# Multiply duration by 1000
events/jdk.FileRead | select(duration * 1000 as micros)

# Complex arithmetic
events/jdk.FileRead | select((bytesRead * 2) / 1024 as doubledKb)
```

The divisor must be a number. `/` followed by a name is read as a path separator, so
`select(bytesRead / duration as x)` is a parse error.

**String Concatenation**:
```
# Build descriptive string
events/jdk.FileRead | select(path + ' (' + bytesRead + ' bytes)' as description)

# Combine fields
events/jdk.ExecutionSample | select(sampledThread/javaName + ' [' + sampledThread/javaThreadId + ']' as threadInfo)

# Format output
events/jdk.FileRead | select('File: ' + path as label)
```

**String Templates**:

String templates provide a cleaner syntax for string interpolation using `${...}` embedded expressions:

```
# Simple field interpolation
events/jdk.FileRead | select("File: ${path}" as description)

# Multiple expressions in one template
events/jdk.FileRead | select("${path} (${bytesRead} bytes)" as info)

# Arithmetic in templates
events/jdk.FileRead | select("${path}: ${bytesRead / 1024} KB" as summary)

# Functions in templates
events/jdk.FileRead | select("File: ${upper(path)} - ${bytesRead} bytes" as info)

# Nested fields in templates
events/jdk.ExecutionSample | select("Thread ${sampledThread/javaName} (ID: ${sampledThread/javaThreadId})" as threadInfo)

# Mix templates with regular fields
events/jdk.FileRead | select(path, "${bytesRead / 1024} KB" as sizeKb)
```

Templates are equivalent to string concatenation but more readable:
- `"${path} (${bytesRead} bytes)"` is the same as `path + ' (' + bytesRead + ' bytes)'`
- Use double quotes for templates: `"${expr}"`
- Any expression can be embedded in `${...}`
- Null values render as empty strings

**Templates and shell variables.** The shells also read `${name}` as a shell variable. In a query,
a `${name}` inside a string literal is a shell variable only when one of that name is defined, so
`select("File: ${path}" as d)` keeps its template while there is no shell variable `path`. Write
`$${path}` to keep a template even when such a variable exists. Outside string literals, `${name}`
is always a shell variable and an undefined one is an error.

**Built-in Functions**:

**if(condition, trueValue, falseValue)** - Conditional expression

The condition is a field or expression, true when non-zero. Comparisons such as
`if(bytesRead > 1000, ...)` are a parse error; use a filter such as
`events/jdk.FileRead[bytesRead>1000]` to select by threshold.
```
events/jdk.FileRead | select(if(bytesRead, 'has data', 'empty') as status)
```

**upper(string)** - Convert to uppercase
```
events/jdk.FileRead | select(upper(path) as upperPath)
events/jdk.ExecutionSample | select(upper(sampledThread/javaName) as threadName)
```

**lower(string)** - Convert to lowercase
```
events/jdk.FileRead | select(lower(path) as lowerPath)
```

**substring(string, start[, length])** - Extract substring
```
events/jdk.FileRead | select(substring(path, 0, 20) as shortPath)
events/jdk.FileRead | select(substring(path, 5) as pathTail)
events/jdk.FileRead | select(substring(path, 0, 10) as prefix)
```

**length(value)** - The length of a string, or the number of elements of a list or array, as
`len()` in a filter; `null` for any other value
```
events/jdk.FileRead | select(length(path) as pathLength)
events/jdk.ExecutionSample | select(length(sampledThread/javaName) as nameLen)
events/jdk.ExecutionSample | select(length(stackTrace/frames) as stackDepth)
```

**coalesce(value1, value2, ...)** - Return first non-null value
```
events/jdk.FileRead | select(coalesce(path, altPath, 'unknown') as finalPath)
events/jdk.ExecutionSample | select(coalesce(sampledThread/javaName, sampledThread/osName, 'unnamed') as name)
```

**asDateTime(epochNanos[, format])** - Format epoch-nanoseconds as datetime string
```
events/jdk.ExecutionSample | select(asDateTime(startTime) as time)
events/jdk.FileRead | select(asDateTime(startTime, "HH:mm:ss.SSS") as time, path)
```

**truncate(epochNanos, unit)** - Truncate timestamp to a time boundary, returns epoch nanoseconds
```
# Units: "second", "minute", "hour", "day", "week", "month"
events/jdk.ExecutionSample | select(asDateTime(truncate(startTime, "minute")) as bucket)
events/jdk.ExecutionSample
  | select(asDateTime(truncate(startTime, "minute")) as bucket, eventThread/name as thread)
  | groupBy(bucket, agg=count)
```

**formatDuration(nanos)** - Format nanosecond duration as human-readable string. Also available as a pipeline operator: `| formatDuration([path])`
```
events/jdk.JavaMonitorEnter | select(startTime, formatDuration(duration) as dur, monitorClass)
events/jdk.FileRead | top(10, by=duration) | select(path, formatDuration(duration) as dur)
events/jdk.JavaMonitorEnter/duration | formatDuration()
```

**Mixed Fields and Expressions**:
```
# Simple fields with computed expressions
events/jdk.FileRead | select(path, bytesRead / 1024 as kb, duration)

# Multiple expressions and fields
events/jdk.FileRead | select(
    path as file,
    bytesRead / 1024 as kilobytes,
    if(bytesRead, 'has data', 'empty') as status,
    duration * 1000 as microseconds
)

# Transform and compute
events/jdk.ExecutionSample | select(
    startTime,
    upper(sampledThread/javaName) as threadName,
    sampledThread/javaThreadId as tid,
    length(stackTrace/frames) as stackDepth
)
```

**Expression Evaluation**:
- Field references in expressions access the current row's data
- Arithmetic operations convert values to numbers (null becomes 0)
- `+`, `-` and `*` on two whole numbers give a whole number, exactly (`startTime + duration` keeps
  every nanosecond); only on overflow is the result a double
- `/` gives a whole number when the division is exact (`bytesRead / 1024` on 589824 is `576`),
  otherwise a decimal
- String concatenation converts all values to strings
- Division by zero returns NaN
- Functions receive evaluated arguments

**Column Naming**:
- Simple fields: Use leaf segment name (e.g., `javaThreadId` from `eventThread/javaThreadId`)
- Aliased fields: Use the specified alias
- Expressions: Must provide alias (e.g., `bytes / 1024 as kb`)

## Value Transform Functions

Transform individual values (can also be used in filters where applicable):

### String Transforms
- `| len([path])` - String or list length
- `| uppercase([path])` - Convert to uppercase
- `| lowercase([path])` - Convert to lowercase
- `| trim([path])` - Trim whitespace
- `| contains([path], "substr")` - Check if contains substring
- `| replace([path], "old", "new")` - Replace occurrences

### Numeric Transforms
- `| abs([path])` - Absolute value
- `| round([path])` - Round to nearest integer
- `| floor([path])` - Round down
- `| ceil([path])` - Round up
- `| formatDuration([path])` - Format nanosecond value as human-readable duration string

**Examples**:
```
constants/jdk.types.Symbol/string | len()
events/jdk.ExecutionSample/sampledThread/javaName | uppercase()
events/jdk.FileRead/path | replace("/tmp/", "/data/")
events/jdk.FileRead/bytesRead | abs()
events/jdk.JavaMonitorEnter/duration | formatDuration()
```

## Time Analysis

### Time Range
```
| timerange([path], [duration=path], [format=str])
```

Computes the min/max time span covered by events. Returns a single-row summary with human-readable wall-clock times and duration.

**Parameters**:
- `path` - Time field to analyze (default: `startTime`)
- `duration` - Duration field; if present, max is computed as `startTime + duration`
- `format` - Output format string for `minTime`/`maxTime` (default: ISO local datetime). A
  `java.time` pattern, formatted with US English conventions on every machine: month, day, era
  and zone names, the `AM`/`PM` marker, and US week numbering for `w`/`W`/`Y`/`e`/`c` (weeks start
  on Sunday; week 1 is the one containing 1 January). The time zone is
  the machine's

**Output fields**: `count`, `field`, `minEpochNanos`, `maxEpochNanos`, `minTime`, `maxTime`, `durationNanos`, `durationMs`, `duration`

**Examples**:
```
# Recording time span
events/jdk.ExecutionSample | timerange()

# Span of file reads including their duration
events/jdk.FileRead | timerange(startTime, duration=duration)

# Custom output format
events/jdk.ExecutionSample | timerange(format="HH:mm:ss")
```

### Format Timestamps — `asDateTime()`
```
| asDateTime([path][, format=str])
```

Converts epoch-nanosecond fields to human-readable datetime strings. Can be used both as a pipeline operator and as a `select()` expression function.

**Parameters**:
- `path` - Time field to format (default: `startTime`)
- `format` - Date format string (default: ISO local datetime). A `java.time` pattern, formatted
  with US English conventions on every machine, as for `timerange`

**Examples**:
```
# Format startTime (pipeline operator)
events/jdk.ExecutionSample | asDateTime(startTime)

# Format as select expression
events/jdk.ExecutionSample | select(asDateTime(startTime) as time, sampledThread/javaName as thread)

# Custom format
events/jdk.ExecutionSample | select(asDateTime(startTime, "HH:mm:ss.SSS") as time)
```

### Time-Series Bucketing — `truncate()`

`truncate(field, unit)` is a `select()` expression function that truncates an epoch-nanoseconds value to a time boundary, enabling time-series groupby.

**Supported units**: `"second"`, `"minute"`, `"hour"`, `"day"`, `"week"`, `"month"`

Returns epoch nanoseconds of the truncated instant (chains naturally with `asDateTime()`).

**Examples**:
```
# Count samples per minute
events/jdk.ExecutionSample
  | select(asDateTime(truncate(startTime, "minute")) as bucket, eventThread/name as thread)
  | groupBy(bucket, agg=count)

# Allocations per hour
events/jdk.ObjectAllocationSample
  | select(truncate(startTime, "hour") as hourBucket, allocationSize)
  | groupBy(hourBucket, agg=sum, value=allocationSize)
```

### Format Durations — `formatDuration()`

`formatDuration(field)` is a `select()` expression function that converts a nanosecond duration to a human-readable string.

**Output examples**: `"123ns"`, `"4.56us"`, `"789.12ms"`, `"1.23s"`, `"5m 30s"`, `"2h 15m 30s"`

**Examples**:
```
# Show lock wait durations in readable form
events/jdk.JavaMonitorEnter | select(startTime, formatDuration(duration) as dur, monitorClass)

# Top slowest file reads
events/jdk.FileRead | top(10, by=duration) | select(path, formatDuration(duration) as dur)
```

## Usage Patterns

### Event Queries

List all events of a type:
```
events/jdk.FileRead
events/jdk.ExecutionSample
```

Project to specific field:
```
events/jdk.FileRead/path
events/jdk.ExecutionSample/sampledThread/javaName
```

Filter and project:
```
events/jdk.FileRead[bytesRead>1000]/path
events/jdk.ExecutionSample[sampledThread/javaName="main"]/stackTrace
```

Count matching events:
```
events/jdk.FileRead[bytesRead>1000] | count()
events/jdk.ExecutionSample[sampledThread/javaName~"worker-.*"] | count()
```

Aggregate values:
```
events/jdk.FileRead/bytesRead | stats()
events/jdk.FileRead[path~"/tmp/.*"]/bytesRead | sum()
events/jdk.ExecutionSample | groupBy(sampledThread/javaName)
events/jdk.FileRead | top(10, by=bytesRead)
```

### Metadata Queries

Inspect type structure:
```
metadata/jdk.types.StackTrace
metadata/java.lang.Thread
```

List field names:
```
metadata/jdk.types.Method/fields/name
metadata/jdk.types.StackTrace/fields.name
```

Access specific field metadata:
```
metadata/jdk.types.Method/fields/name/type
metadata/jdk.types.StackTrace/fields.frames/annotations
```

Tree view (recursive):
```
metadata/jdk.types.StackTrace --tree --depth 2
metadata/jdk.types.Method/fields/name --tree
```

### Chunk Queries

List all chunks:
```
chunks
```

Specific chunk by index:
```
chunks/1
chunks/5
```

One field of a chunk:
```
chunks/1/size
```

Filter chunks:
```
chunks[size>1000000]
chunks[compressed=true]
```

Chunk summary:
```
chunks --summary
```

### Constant Pool Queries

CP summary (all types with counts):
```
constants
```

Entries for specific type:
```
constants/jdk.types.Symbol
constants/jdk.types.Method
constants/jdk.types.Package
```

Filter CP entries:
```
constants/jdk.types.Symbol[string~"java/.*"]
constants/jdk.types.Method[name="toString"]
```

Project CP entry field:
```
constants/jdk.types.Symbol/string
constants/jdk.types.Method/name
```

Aggregate:
```
constants/jdk.types.Symbol | count()
constants/jdk.types.Symbol/string | len()
```

Crosscheck CP entries against event references:
```
constants/jdk.types.StackTrace | crossref()
constants/jdk.types.Method | crossref()
```

`crossref()` yields one row:

| column | meaning |
|---|---|
| `type` | the constant pool type |
| `total` | its entries (an entry is one id in one chunk) |
| `referenced` / `unreferenced` | entries some event reaches, directly or through other pool entries, and the rest |
| `referencedPercent` / `unreferencedPercent` | the same as percentages of `total` |
| `referencingEventTypes` | per event type that reaches the type, most events first: `eventType`, `events` (events that reach it), `uniqueRefs` (distinct entries they reach), `directRefs` (direct references) |

Tables show `referencingEventTypes` as `<N items>`; `--format json` and variables (`set x =
constants/<type> | crossref()`) carry the whole list, and the row chains like any other (`| select(type,
referenced)`). It must directly follow a bare `constants/<type>`: after a filter, a projection or
another operator, or on another root, it is an error. `cp <type> | crossref()` runs the same query.

`crossref()` decodes every event and every constant pool entry in the recording. If any of them
cannot be decoded, the command fails with an error naming the event type or pool entry, the chunk
and the position, and prints no counts: figures from a partial read would be wrong.

Constant pool ids are local to a chunk, so every constants query counts per chunk: an entry is one
id in one chunk. `constants --summary` and `crossref()` report the sum of the chunks' figures, and
`constants/<type>` lists each chunk's entries in chunk order, so a recording made of several chunks
can list the same id more than once; those rows are different entries.

## Operator Chaining

Many operators are chainable in a pipeline. For example:

```
events/jdk.FileRead | select(path, bytesRead) | sortBy(bytesRead) | top(10)
events/jdk.ExecutionSample | groupBy(sampledThread/javaName) | sortBy(count) | head(5)
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, fields=monitorClass) | select(startTime, $decorator.monitorClass) | top(10)
```

**Terminal aggregation operators** (`count()`, `sum()`, `stats()`, `quantiles()`, `sketch()`, `timerange()`, `flamegraph()`, `stackprofile()`) consume the stream and produce a summary result — they cannot be chained with each other.

**Transform and filter operators** (`select()`, `sortBy()`, `top()`, `head()`, `tail()`, `filter()`, `distinct()`, `groupBy()`, `decorateByTime()`, `decorateByKey()`, value transforms) can be combined freely.

## Design Principles

1. **Streaming First**: All operations use streaming parser when possible
2. **Lazy Evaluation**: Events processed incrementally, not loaded into memory
3. **Early Abort**: `--limit` stops parsing once enough matches collected
4. **Type Pushdown**: only the event types a query names are decoded; every other event is skipped
   at the cost of reading its header
5. **Chunk Skipping**: a lower bound on `startTime` in a query's brackets skips the chunks that end
   before it
6. **Recording index**: per-chunk counts and start times, kept between sessions, answer counts and
   skip chunks by type and by both time bounds ([below](#the-recording-index))
7. **Minimal Syntax**: Path-based navigation, filters inline with brackets
8. **Composability**: Filters, projection, and pipelines compose naturally

## The recording index

A recording index holds, for each chunk of a recording, its position and timing and, per event type
with events in it, the number of events, the smallest and largest `startTime` (the events' own,
never the chunk's header bounds: an event can start long before its chunk) and the bytes they take.
The shells and jafar-mcp keep one per recording in the user cache directory and use it while it
still describes the file: same size, modification time and chunk headers, built by the running
Jafar version. For a recording still being written, the index covers its finished chunks and
answers while only the unfinished last chunk grows; an index of a recording that has since grown
is extended by the new chunks instead of rebuilt. Commands and settings:
[Usage](Usage.md#the-recording-index).

What a valid index does to a query on `events/`:

| Query | Without an index | With a valid index |
|---|---|---|
| `events/T \| count()` | reads every event header | the sum of the index's counts; no chunk is read |
| `events/T[<startTime bounds only>] \| count()` | decodes `T` in every chunk not skipped by the lower bound | chunks whose `T` events all start inside the range add their count unread; chunks where none can match are skipped; only the chunks the range cuts through are read |
| any other query on `T` | skips chunks ending before a lower bound | also skips the chunks without `T`, and those whose `T` start times all miss either bound |
| `countAllEventTypes` (summaries, `jfr_list_types` with `scan`, `ask`'s inventory) | reads every event header | the index |
| `groupBy`, `top`, stacks, filters on other fields | | unchanged: they need decoded values |

"`startTime` bounds only" means a filter the index can read exactly: `startTime` compared with a
number (`>`, `>=`, `<`, `<=`), `after`, `before`, `between` and `on`, combined with `and`. Anything
else in the brackets (`or`, `not`, `=`, another field) and the count reads every chunk it cannot
skip. Comparisons are decided as the filter decides them, on doubles, which near today's epoch
nanoseconds are 256 ns apart: a chunk counts as inside only if every one of its events is certainly
inside, one double step in from the bound.

The answer is always the one the query gives without the index (`-Djafar.index=false`); tests
compare the two on every recording in the repository. One difference is not in the answer but in a
failure: an event in a chunk counted from the index is not decoded, so a payload that would fail
to decode is counted where reading it would have failed the query, as `count()` without a filter
already does.

A query never builds an index, except a counting pass that reads every event header anyway
(`count()` without a filter, the summaries); `index <recording>` builds one explicitly. With the
debug log of `io.jafar.shell.index` and `io.jafar.shell.jfrpath`, each lookup names the index file
that answered (`cache <file>` or `sidecar <file>`) or why none did, and a ranged count says how
many chunks it counted from the index, read and skipped; `index status` shows the same lookup.

## Examples by Root

### Events Examples
```bash
# Count execution samples
events/jdk.ExecutionSample | count()

# Top 10 files by bytes read
events/jdk.FileRead | top(10, by=bytesRead)

# Execution samples by thread
events/jdk.ExecutionSample | groupBy(sampledThread/javaName)

# File reads to /tmp, sum bytes
events/jdk.FileRead[path~"/tmp/.*"] | sum(bytesRead)

# Execution samples with deep stacks
events/jdk.ExecutionSample[len(stackTrace/frames)>20] --limit 5

# GC events after GC
events/jdk.GCHeapSummary[when/when="After GC"]/heapSpace

# Monitor contention analysis: samples during lock waits
events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, fields=monitorClass,duration)

# Request tracing: correlate samples with request context
events/jdk.ExecutionSample | decorateByKey(RequestStart,
                                                  key=sampledThread/javaThreadId,
                                                  decoratorKey=thread/javaThreadId,
                                                  fields=requestId,endpoint)

# GC impact: allocations during GC phases
events/jdk.ObjectAllocationSample | decorateByTime(jdk.GCPhase, fields=name)
  | groupBy($decorator.name, agg=sum, value=allocationSize)

# Flame graph from execution samples
events/jdk.ExecutionSample | flamegraph()

# Icicle graph (top-down)
events/jdk.ExecutionSample | flamegraph(direction=top-down)

# Weighted call tree with temporal bucketing
events/jdk.ExecutionSample | stackprofile()

# Recording time span
events/jdk.ExecutionSample | timerange()

# Filter events to a specific hour
events/jdk.ExecutionSample[between(startTime, "2024-08-13T16:00:00", "2024-08-13T17:00:00")]

# Filter events on a specific date
events/jdk.ExecutionSample[on(startTime, "2024-08-13")]

# CPU samples per minute (time-series)
events/jdk.ExecutionSample
  | select(asDateTime(truncate(startTime, "minute")) as bucket, eventThread/name as thread)
  | groupBy(bucket, agg=count)

# Lock contention with human-readable durations
events/jdk.JavaMonitorEnter | select(startTime, formatDuration(duration) as dur, monitorClass)
```

### Metadata Examples
```bash
# Inspect StackTrace structure
show metadata/jdk.types.StackTrace

# List all field names in Method
show metadata/jdk.types.Method/fields/name

# Field annotations
show metadata/jdk.types.StackTrace/fields.frames/annotations

# Recursive tree view
show metadata/jdk.types.StackTrace --tree --depth 3

# Count metadata types
show metadata/jdk.types.Method/name | count()
```

### Chunks Examples
```bash
# List all chunks
show chunks

# Chunk summary stats (an option of the chunks command, not of show)
chunks --summary

# Large chunks only
show chunks[size>10000000]

# Compressed chunks
show chunks[compressed=true]

# Specific chunk
show chunks/1
```

### Constant Pool Examples
```bash
# CP summary
constants

# All Symbol entries
constants/jdk.types.Symbol

# Symbols matching pattern
constants/jdk.types.Symbol[string~"java/.*"]

# Count symbols
constants/jdk.types.Symbol | count()

# Symbol string lengths
constants/jdk.types.Symbol/string | len()

# Methods named "toString"
constants/jdk.types.Method[name="toString"]

# Crosscheck StackTrace CP entries against event references
constants/jdk.types.StackTrace | crossref()
```

## Interactive Commands

In the interactive shell, use these commands:

- `open <path> [--alias NAME]` - Open a recording (a path may contain spaces, or be quoted)
- `sessions` - List all sessions
- `use <id|alias>` (or `session`) - Switch session
- `close [<id|alias>|--all]` - Close session(s)
- `info [<id|alias>]` - Show session info
- `show <expr> [options]` - Execute JfrPath query. Options (`--limit N`, `--format`, `--tree`,
  `--depth N`, `--list-match any|all|none`) are read outside string literals, brackets and
  parentheses, so `[path ~ "--tree"]` is a pattern; an unknown option or a bad value is an error.
  An option value may be a variable: `--limit ${n}`
- `metadata [options]` - List types
- `metadata class <name> [options]` - Inspect class
- `chunks [options]` - List chunks (`chunks | count()`, `chunks/1` and `chunks[...]` are queries)
- `chunk <index> show` - Show specific chunk
- `index [--sidecar]` / `index status` - Build the recording's index, or show which index answers
  ([The recording index](#the-recording-index))
- `constants [<type>] [options]` - List constant pool entries (alias: `cp`)
- `constants/<type> | crossref()` - Crosscheck CP entries against event references
- `events/<type>[filter] [options]` - Query events (shorthand for `show events`)
- `help [<command>]` - Show help
- `exit` / `quit` - Exit

## Non-Interactive Mode

Execute queries without entering the shell:

```bash
# Show command
jfr-shell show recording.jfr "events/jdk.FileRead | count()"
jfr-shell show recording.jfr "events/jdk.FileRead/bytesRead | stats()" --format json

# Metadata command
jfr-shell metadata recording.jfr --events-only
jfr-shell metadata recording.jfr --search FileRead

# Chunks command
jfr-shell chunks recording.jfr --summary

# Constants command (alias: cp)
jfr-shell constants recording.jfr --type jdk.types.Symbol
jfr-shell constants recording.jfr --summary
```

All non-interactive commands:
- Return exit code 0 on success, 1 on error
- Write errors to stderr
- Support `--format json` for structured output
- Execute without prompts (suitable for CI/scripting)

See `jfr-shell --help` and `jfr-shell <command> --help` for full options.
