# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed
- **Java parser listeners now see unfinished JFR chunks (#386).** A listener installed with
  `withParserListener` receives `onUnfinishedChunk` before `onRecordingEnd` on both typed and
  untyped parsers, including when building or using an index or filtering by time. The typed
  parser now forwards `onRecordingEnd` as well.

## [mcp/v0.33.0] - 2026-12-30

The MCP server `jafar-mcp`. It embeds the updated shell-core and the core plane's parser 0.32.0,
whose changes are listed under v0.32.0 and core/v0.32.0; the jar's `Embedded-Modules` manifest
attribute names each embedded module and version. What the tools see:

### Changed
- **`~` matches anywhere in the value in JfrPath and HdumpPath queries**, as it already did in pprof
  and OTLP queries. Patterns that relied on the implicit whole-value match now also match longer
  values; anchor them with `^...$` (see v0.32.0)

### Added
- **Backtick-quoted field names in JfrPath**, for names that hold dots:
  `` groupBy(`_dd.trace.operation`) `` (see v0.32.0)
- **`jfr_open` opens VIREL recordings** (`.virl`, `.virc`), with core/v0.32.0's parser

### Fixed
- **The JfrPath, HdumpPath, PprofPath and OtlpPath evaluation fixes of v0.32.0**, among them: stages
  that follow a projected path read its values, `matches()` matches the whole value, whole-number
  arithmetic is exact, a filter across an array uses the list mode, an unknown `groupBy(agg=...)`
  and misspelt `asc=`/`direction=` values are errors, and an empty `stats()` has all its columns.
  The fixes there to shell commands, `show` options and shell variables do not concern the server
- **The tools' query help** describes `~`, backticks and the columns `stats()` answers

## [v0.32.0] - 2026-12-30

The shell plane: `jafar-shell` (the app), `jfr-shell-jdk` and `jfr-shell-jafar`. The app embeds
the updated shell-core and the core plane's parser 0.32.0 (`parser-core`, `parser-codegen`,
`tools`, whose changes are listed under core/v0.32.0); the jar's `Embedded-Modules` manifest
attribute names each embedded module and version.

### Changed
- **`~` matches anywhere in the value in JFR and heap dump queries.** It had to match the whole
  value there, so `[name ~ "pekko"]` matched nothing and needed `".*pekko.*"`, while pprof and OTLP
  paths already matched anywhere. All four path languages now read `~` the same way; anchor with
  `^...$` for a whole-value match. Patterns that relied on the implicit anchoring
  (`[class ~ "java.util.HashMap"]`) now also match longer values (`java.util.HashMap$Node`).
  `matches(field, "re")` still matches the whole value.

### Added
- **Backtick-quoted field names in JfrPath.** A field whose name holds dots, such as Datadog's
  `_dd.trace.operation`, was split into the path `_dd/trace/operation` and matched nothing, so
  `groupBy(_dd.trace.operation)` failed. `` groupBy(`_dd.trace.operation`) `` names it as one field,
  in filters, `filter()`, `select()` and every other place a field path is read. The `groupBy` error
  for an unmatched dotted key now suggests the backtick form. Tab completion offers such names
  already in backticks (`groupBy(_dd` completes to `` groupBy(`_dd.trace.operation` ``), in paths,
  filters and function arguments, and completes after a backtick you type.
- **`jafar-shell` and `jfr-shell` open VIREL recordings** (`.virl`, `.virc`), with core/v0.32.0's
  parser. They are recognised by their magic, whatever the file is called.

### Fixed
- **An empty `stats()` has all its columns, in one order (pprof and OTLP shells).** With no value
  to aggregate, the row was a `Map.of` of `field` and `count` only, whose iteration order is
  randomized per JVM run, so the same query printed `count, field` in some runs and `field, count`
  in others. It now has the six columns a row with values has, in their order: `count` and `sum`
  are `0`, and `min`, `max` and `avg` are `null`, as in JFR's `stats()`. The heap dump shell's
  empty `stats()` already had every column; its `avg` is now `null` too, where it was `0.0`.
  The pprof and OTLP `stats` help (in-shell, completion and MCP) now names the columns it prints,
  in order, and the empty case; it listed `min, max, avg, sum, count` without the `field` column.
  So does the JFR and heap dump `stats` help: the JFR in-shell help listed a `sum` that JFR's
  `stats()` does not have and left out `stddev`, and jfr-shell's `help` left out `count`; the heap
  dump help now gives its order and the `<field>_` names of a memory field.
- **The heap dump docs show `stats()`'s real column names.** For a memory field (`shallow`,
  `retained`, ...) the columns are `count, shallow_sum, shallow_min, shallow_max, shallow_avg`, as
  README.md showed; HdumpPath.md and the hdump tutorial showed plain `sum, min, max, avg`.
  HdumpPath.md also states that `sum(shallow)` names its column `shallow`.
- **Result columns print in one order, whatever route a query takes.** As a pipeline's first stage,
  `groupBy` printed `count, key` and `quantiles` `p90, count, p50`, built in a `HashMap`; after
  `| head(…)` or on a variable they printed `key, count` and `count, p50, p90`. Both now print the
  documented order: `key` then the aggregate, and `count` then the quantiles as asked. `sketch()`
  printed `p99, min, avg, max, p90, count, p50, stddev` on every route (stats and quantiles merged
  into a `HashMap`); it now prints `min, max, avg, stddev, p50, p90, p99, count`, as documented.
  `stats()` printed `min, avg, max, count, stddev` and `sum()` `count, sum`; they now print
  `min, max, avg, stddev, count` and `sum, count`, as documented. Events
  decorated by `decorateByTime`/`decorateByKey` printed their fields in an order that changed from
  run to run (a `HashSet` ordered them by their values' hashes); they now print the event's fields
  in order, then the `$decorator.` fields.
- **`groupBy`, `sortBy`, `top` and `select` see the values of a projected path.** As the first
  stage after `events/<type>/<field>`, they read the whole events instead of the projected values:
  `events/jdk.ExecutionSample/sampledThread/javaName | groupBy(value)` failed with
  `key 'value' matched nothing … Available: [<event fields>]`, `| sortBy(value)` with
  `field 'value' not found`, and `| top(1, by=value)` with
  `Use evaluate(...) for aggregation pipelines`, while the same stage after `| head(…)` or on a
  variable worked. They now read the same rows as every later stage: `value` for a projected value,
  the struct's own fields for a projected struct. A variable holding a projected struct pipes those
  fields too: after `set t = events/jdk.ExecutionSample/sampledThread`, `show ${t} | groupBy(javaName)`
  printed `[]`, because each thread was piped as one `value` column.
- **`show` no longer cuts option words out of string literals (jfr-shell).** Options were removed
  from the whole line with regular expressions, so `events/jdk.FileRead[path ~ "--tree"]` lost its
  pattern and matched every event, and `[contains(path, "x --limit 5")]` failed to parse. Options
  are now read only outside literals, brackets and parentheses. An unknown option
  (`--limitt 2`) and a bad value (`--limit abc`, `--limit -1`) are errors that name the option,
  spaces inside a literal stay as typed (every run became one), options after a JVM array class
  name (`show objects/[I --limit 5`) are read, and an option value may be a variable: `--limit ${n}`, as Scripting.md showed, failed with
  `For input string: "${n}"`.
- **JfrPath string templates work in the shells.** `select("File: ${path}" as d)` and
  `groupBy("${a}-${b}")` failed with `Undefined variable: path` in both shells, because the
  shell read every `${...}` in a query as a shell variable. In a query, a `${name}` inside a string
  literal is now a shell variable only when one of that name is defined; otherwise it is left for
  the template. `$${name}` is always a template. Outside literals nothing changed.
- **`matches(field, "re")` matches the whole value**, as documented and as HdumpPath's `matches()`
  does. It matched anywhere, the same as `~`, so `matches(name, "ork")` matched `worker-1`.
- **`groupBy(agg=...)` rejects an aggregate it does not compute.** `agg=median` was accepted and
  printed the count under a column named `median`. `count`, `sum`, `avg`, `min` and `max` are the
  aggregates.
- **Arithmetic on whole numbers is exact in `select()` and computed keys.** Every operator worked in
  double, so `startTime + duration` lost up to 128 ns of an epoch-nanosecond timestamp and printed
  as `1.7976902466326508E18`. `+`, `-` and `*` on whole numbers now give whole numbers (double only
  on overflow), and `/` gives a whole number when the division is exact (`bytesRead / 1024` is
  `576`, not `576.0`); other divisions are decimal as before.
- **A filter across an array uses the list mode.** `[stackTrace/frames/lineNumber > 0]` crosses the
  `frames` array without an index and matched no event, although `any:` is the documented default;
  `show --list-match all|none` had no effect on it. It now matches as `[any:...]` does, or with the
  mode `--list-match` names. A `null` literal is still a presence check of the path itself.
- **jfr-shell prints map-valued columns.** The table removed every column holding a map, so
  `select(sampledThread as t)` printed empty rows and `groupBy(sampledThread)` printed counts
  without their keys. Such a cell now shows the map on one line (`{javaName=main, ...}`); use
  `--format json` for all of it.
- **`chunks | count()` is a query in jfr-shell.** `chunks`, `metadata`, `constants` and `cp` with a
  pipeline ran the command of that name and dropped the pipeline: `chunks | count()` listed the
  chunks and `constants/jdk.types.Symbol | count()` listed the entries. They now run as queries, as
  in jafar-shell, and so do `chunks/1` and `chunks[size>1000]` (`metadata` as a query needs a type:
  `metadata/jdk.types.Method | count()`). `chunks|count()` without spaces
  parses too.
- **A variable holding a projected path pipes its values.** After `set v = events/jdk.FileRead/bytesRead`,
  `show ${v} | sum()` summed the first numeric field of whole events (`duration`), and
  `show ${v} | abs()` printed whole events; the variable's path was ignored. The pipeline now runs
  on the values the path names, as `show events/jdk.FileRead/bytesRead | sum()` does.
- **Pipeline operators answer the same shape wherever they stand.** On rows (after `head()`, or on
  a variable) `sum()` answered one column named `sum(bytesRead)`, not `{sum, count}`; `timerange()`
  answered raw ticks and the note "Time conversion unavailable for cached rows", not times; and
  `abs()` turned whole numbers into decimals (`7441` became `7441.0`). As the first operator,
  `len()`, `asDateTime()` and the other value transforms answered the value alone, where on rows
  they keep the event's fields beside the new column, as JFRPath.md says ("After `len(path)` → all
  original fields + `len`"); they now keep the fields in both places. An operator after a transform
  that names no column reads the transformed one, also on rows, where it read the event's first
  number: `len(path) | sum()` sums the lengths. `value`, the transformed value's name when it stood
  alone, still names it in `groupBy`, `top`, `sortBy` and `distinct`. `len()` of a missing field on
  rows is `null`, not 0.
- **`contains()`, `startsWith()`, `endsWith()`, `matches()`, `len()` and `length()` read a string
  constant as its string**, as `=` and `~` do: `matches(state, "R.*")` tested the text
  `{name=RUNNABLE}` and matched nothing.
- **`distinct(path)` reads through an array index**: `distinct(stackTrace/frames[0]/lineNumber)`
  kept one row.
- **Backticks name a projected field**: `` events/<type>/`_dd.trace.operation` `` found nothing.
- **Streamed `groupBy()` leaves out events whose key is missing**, as it does on rows and as
  JFRPath.md says. A key that pointed at an absent constant-pool entry made a `null` group
  (3432 events of `tck-test.jfr`).
- **jafar-shell shows `metadata/<type> --tree [--depth N]`**, the tree jfr-shell shows; it failed with
  "Trailing characters". jafar-shell's `show` on a recording also reads its options outside string
  literals and brackets now, as jfr-shell's does: `[path ~ "--limit 5"]` lost its literal there.
- **`distinct()` takes a nested path and no argument.** `distinct(sampledThread/javaName)`, as
  JFRPath.md shows, failed with "Expected ')'", and `distinct()`, which the reference documents as
  comparing whole rows, failed with "distinct() requires a field name".
- **`length()` in `select()` counts the elements of a list or array.** It measured the value's
  text, so `length(stackTrace/frames)`, as JFRPath.md shows it, counted the characters of
  `[Ljava.lang.Object;@<identity hash>` and answered 26, 27 or 28 from run to run, and
  `length(<missing field>)` answered 4 (`"null"`). It now answers as `len()` in a filter does: the
  characters of a string, the elements of a list or array, `null` for any other value.
- **`show ${v}` and `show ${v} | <pipeline>` work in both shells.** jafar-shell substituted a query
  variable piped into a pipeline as text, its first value, so after
  `set v = events/jdk.FileRead/bytesRead`, `show ${v} | sum()` failed with "Unknown root: 3879";
  jfr-shell did the same for `show ${v}` alone. Both now show what the variable's query shows and
  run the pipeline on it, and substitute variables inside the pipeline (`${v} | head(${n})` failed
  with "Expected literal" in jfr-shell). In jafar-shell the options of `show` on a recording are
  read before variables are substituted, so a variable holding option text (`--limit 5`) is no
  longer read as an option.
- **Misspelt `asc=` and `direction=` values are errors.** `sortBy(path, asc=truezz)`,
  `top(10, asc=yes)` and `flamegraph(direction=top-downzz)` were accepted and meant the default.
  `asc=` takes `true` or `false`, `direction=` takes `top-down` or `bottom-up`.
- **The `chunks` command rejects an unknown option.** `chunks --summaryzz` listed the chunks as
  `chunks` does. JFRPath.md's `show chunks --summary`, which is an error, now reads
  `chunks --summary`, and its `formatDuration` example sorts with `top(10, by=duration)` before the
  `select()` that drops `duration`; it failed with "field 'duration' not found".

## [core/v0.32.0] - 2026-12-30

The core plane: `jafar-parser` (`parser-core`, `parser-codegen`), `jafar-tools`,
`jafar-gradle-plugin` and, for the first time, `jafar-virel-writer`, with the Go module tagged
`go-parser/v0.32.0` at the same commit. The Rust `virel-writer/` crate is not published by the
release; build it from the source.

### Added
- **VIREL recordings.** The parsers read [VIREL](https://github.com/btraceio/virel) native chunk
  streams (`.virl`, magic `VIRL`: 76-byte header, streaming chunks ended by `END_OF_PARTITION`,
  chunk-relative ticks, `BYTES` strings, state-snapshot flags) and VIREL containers (`.virc`), whose
  `virel` and `jfr` streams are parsed in stream id order. An incomplete stream is read from its
  surviving records (spec §3.7): each run of consecutive records is read on its own, a native chunk a
  gap cuts gives its whole events, and where a run has no readable chunk the reader resumes at the
  next chunk header and reports the bytes it skipped. A container whose streams ended before their
  first chunk is an empty recording
  (`VirelContainer.Stream.runs()`, Go: `Stream.Runs()`). Typed, untyped, jfr-shell and the
  Go parser alike; detected by magic, no option needed. `VirelContainer` (Go: `jfr.ReadContainer`)
  lists, checks and extracts a container's streams. A native chunk the data ends inside is read up
  to its last whole event, a chunk of a foreign format version is bridged over, and each container
  stream's chunks are read within that stream. Damaged or hostile containers are bounded: record
  lengths that overflow, sequence gaps of 4 billion, gzip output over 1 GiB (configurable), OPEN
  records followed by other records, and streams in an unsupported encoding neither crash the
  reader nor stop the other streams being read. A container counts as cleanly closed only with a
  whole END record (stream id 0, 8-byte payload). In a native chunk, a pool reference no state
  snapshot defines reads as null and is reported once per pool, and a chunk caught mid-finalization
  keeps its pools. See `doc/parser/Virel.md`.
- **VIREL writer for Java (`io.btrace:jafar-virel-writer`, `virel-writer-java/`).** Writes VIREL
  native chunks, finalized or streaming, to a file, an output stream (socket, pipe) or memory,
  optionally in a VIRC container. Java 8, no dependencies, no allocation per event (non-ASCII
  strings included); byte-identical to the Rust writer for the same calls (a container's chunk
  larger than half the buffer may be split into records elsewhere).
  Bootstrap and reserved type ids are refused; a failed `endChunk` or `ContainerSink.finish()`
  can be retried, except on an output stream, which takes nothing more after a failed write;
  closing marks the last finalized chunk FINAL-CHUNK. Released on the core
  plane. See `virel-writer-java/README.md`.
- **VIREL writer (`virel-writer/`).** A Rust `no_std` library with a C ABI that writes VIREL
  native chunks, finalized or streaming, to a file descriptor, a memory region or callbacks,
  optionally in a VIRC container (one DATA record per chunk that fits half the buffer, RESYNC on each
  chunk start, a MANIFEST before END). No allocation; 32 KB of `.text` in a shared library
  (measured); for JVMTI agents and other native producers. The C ABI checks its contract:
  overlapping buffers, calls on a failed or copied writer, re-entry from a sink callback,
  undeclared or duplicate type ids, bootstrap or reserved type ids (spec §5.3), values outside
  an event. A failed `virel_end_chunk` or `virel_writer_close` can be retried, unless the sink kept part of
  the write and cannot take it back (a pipe, a socket: `VIREL_ETORN`, and nothing more is
  written): no record follows
  END_OF_PARTITION, it is written once, and a container's MANIFEST and END are still written.
  Closing marks the last finalized chunk FINAL-CHUNK. Standalone crate, outside the
  Gradle build; CI reads its output back with the Go parser. See `virel-writer/README.md`.

### Changed
- **`Scrubber.scrubFile` refuses an input it cannot scrub whole**, and writes nothing: a VIREL
  container, and a recording with bytes the parser does not read (a chunk cut short, still being
  written, or of another format version). Such bytes were copied with their values in clear.

## [mcp/v0.32.1] - 2026-12-13

The MCP server `jafar-mcp`: command-line fixes only. The embedded modules are the same code as in
mcp/v0.32.0; nothing outside `jfr-mcp` changed.

### Changed
- **`jafar-mcp` rejects arguments it does not know.** It used to ignore them and start the HTTP
  server on port 3000, so a mistyped `-stdio` or an argument such as `--port 8080` left a stdio
  client waiting on a server that never answered on stdout. Now it prints `jafar-mcp: unknown
  argument: <arg>` and the usage to stderr and exits with code 2. The accepted options are
  `--stdio`, `--attach`, `--version` and `--help`/`-h`; settings stay `-D` JVM properties
  (`-Dmcp.port`, `-Dmcp.host`, ...).

### Fixed
- **`jafar-mcp --version` and `jafar-mcp --help` (`-h`) print and exit.** The server ignored both
  and started the HTTP server on port 3000, so the command never returned. `--version` prints
  `jafar-mcp <version>`, the version the MCP handshake reports as `serverInfo.version`; `--help`
  lists the options and the `-Dmcp.port`/`-Dmcp.host` settings. Neither loads the server or its
  dependencies.

## [v0.31.0] - 2026-12-13

The shell plane: `jafar-shell` (the app), `jfr-shell-jdk` and `jfr-shell-jafar`. The app embeds
the updated shell-core and the core plane's parser 0.31.0 (`parser-core`, `parser-codegen`,
`tools`, whose changes are listed under core/v0.31.0); the jar's `Embedded-Modules` manifest
attribute names each embedded module and version.

### Added
- **Stored recording indexes are extended, not rebuilt, as a recording grows (core/v0.31.0's
  index format version 2).** `RecordingIndexStore` reports `EXTENDABLE` when chunks were finished
  or appended since the index was built, and `index`, `index status` and the counting passes then
  index only the new chunks. The index of a recording still being written covers its finished
  chunks; `index` says ", partial (the recording is still being written)" and its JSON output has
  `"partial": true`. Index files of format version 1 are rebuilt once.
- **pprof and OTLP profiles can be parsed from memory, for servers that receive them over the
  network.** All additions; nothing existing changes.
  - pprof: `PprofParser.parse(byte[])` and `parse(InputStream)`, gzipped or not, as `parse(Path)`
    detects it. The stream is read to its end and not closed; a gzipped stream is inflated as it
    is read, so the compressed bytes are never held whole.
  - OTLP profiles: `OtlpParser.parse(byte[])` and `parse(InputStream)` (read to its end, not
    closed).
- **The shells and jafar-mcp use a recording index (core/v0.31.0's `RecordingIndex`, phases 1
  and 2 of [the sidecar index design](doc/plans/jfr-sidecar-index.md)).** They keep one index per
  recording under `$XDG_CACHE_HOME/jafar/jfr-index` (else
  `~/.cache/jafar/jfr-index`; `-Djafar.index.dir` overrides it), never beside the recording; it
  answers only while the file's size, modification time and chunk headers, and the Jafar build,
  are those it was built for, and only from a directory and file the user owns that nobody else can
  write. `count()` without a predicate, `countAllEventTypes` (`jfr_list_types` with `scan`, the
  analyses, `ask`'s inventory, compare), `TypeDiscovery.getTypeCounts` and the TUI's event summary
  answer from a valid index and build it when there is none; every JfrPath query on named types
  skips chunks by it. Results are the same as without an index (differential tests on every JFR
  fixture in the repository, both untyped readers). `-Djafar.index=false` turns it off. The
  `index` commands and the `jfr_open` argument are phase 3, below.
- **Recording index, phase 3.** `jfr-shell index [--sidecar] <recording>` builds a recording's
  index (or keeps a valid one) in the user cache and says what it did; `jfr-shell index status
  <recording>` shows which index a query would use, why the cache or the sidecar does not answer,
  and the builder and contents of the one that does. Both are interactive commands too, in
  jfr-shell, jafar-shell and the TUI (`index`, `index status`). jafar-mcp's `jfr_open` takes
  `index: true` to build it on open and reports the outcome in an `index` object. A `count()`
  whose filter tests only `startTime` now counts the chunks in which every event of the type
  starts inside the range from the index, without reading them, skips those in which none can,
  and reads only the chunks the range cuts through; whether a chunk is inside is decided on the
  type's own start times in it, one double step inside the bound, so the result is the scan's
  (differential tests at every chunk boundary and per-type minimum and maximum, including
  `tck-test.jfr`'s `datadog.HeapLiveObject`, whose events start up to 36 minutes before their
  chunk). On a 4.16 GB recording a count whose range holds every chunk took 1.18-1.38 s against
  6.50-7.28 s without the index; a range that cuts through every chunk is not faster
  ([MultiGbQueries.md](doc/performance/MultiGbQueries.md) section 7.2). `-Djafar.index.sidecar=true`
  (off by default) reads `<recording>.jfri` beside the recording when the cache has no valid
  index, if it passes the same identity checks and nobody can write it who cannot write the
  recording (on a file system without POSIX permissions, such as NTFS, no sidecar is read);
  `index --sidecar` writes one. The debug log and `index status` name the index file
  that answered (`cache <file>` or `sidecar <file>`)

### Changed
- **Heap dumps parsed in memory allocate 16–18% less and keep 8 bytes less per object.** Each
  object of an in-memory `HeapDump` takes 72 bytes instead of 80 (a field narrowed from `int` to
  `byte`), and the ids of an object's outbound references are allocated once at their final size
  instead of in a full-size array and a trimmed copy. On an 848 MB HotSpot dump of 14.5 million
  objects a parse allocates 2.20 GB, was 2.61 GB, and the open dump retains 1.77 GB, was 1.91 GB;
  on an 89 MB dump of 1.5 million objects 201 MB, was 244 MB, and 171 MB retained, was 182 MB.
  The parsed model is unchanged; method and figures in `hdump-parser/bench/2026-12-13/REPORT.md`.
- **Heap dumps opened in INDEXED mode answer the first path and dominator queries 27–64% faster.**
  Paths to GC roots are read from a tree built by one breadth-first pass on the first query and
  kept until the dump is closed, instead of a breadth-first search per query (it falls back to
  the per-query search when the roots are not the dump's own or an object cannot be loaded).
  The inbound-reference counts are taken from the strong-reference index plus the `referent` and
  `discovered` fields of `java.lang.ref.Reference` objects, instead of a second scan of the HPROF
  file. On a 100,000-object generated dump, median of the first query on a freshly opened dump:
  20 paths 1,414 → 508 ms, approximate retained sizes 1,130 → 785 ms, full dominator tree
  1,375 → 994 ms, hybrid dominators 2,131 → 1,557 ms. Answers are unchanged; method and figures
  in `hdump-parser/bench/2026-12-13/INDEXED-REPORT.md`.
- **The pprof reader parses 10 to 30% faster and allocates 25 to 58% less.** It reads the file
  once instead of opening it two or three times, no longer doubles a decompression buffer that
  the gzip trailer had sized exactly (which copied the whole profile once more), and reads the
  string table first so that every record is built once. A 5 KB gzip profile parses in 52 µs
  instead of 70 and allocates 75 KB instead of 179 KB; a 150,000-sample profile parses in 21.0 ms
  instead of 29.9 uncompressed and 56.2 ms instead of 63.2 as gzip, where decompression is 38 ms of
  it. Profiles read, and the error for a file that cannot be, are the same (differential test
  against the previous reader). Figures and method:
  [pprof-parser/bench/2026-12-13/REPORT.md](pprof-parser/bench/2026-12-13/REPORT.md)
- **The OTLP reader parses 1.7 to 3.6 times faster and allocates 45 to 79% less.** `OtlpReader`
  decodes each varint once, builds no intermediate object per message, and keeps a sample's
  values, timestamps and attribute indices, and a stack's location indices, in lists over
  primitive arrays instead of boxed ones. On a 150,000-sample profile a parse went from 41.5 to
  11.6 ms and from 139.8 to 29.0 MB allocated, and the parsed profile holds 25.2 MB instead of
  57.5 MB; a 21 KB `jfrconv` file went from 51.8 to 28.4 µs. A query's pass over the samples no
  longer allocates. The `OtlpProfile` API and every value read are unchanged, as is what a
  malformed file does: the previous reader is kept in the tests and both are compared on the real
  fixtures and 20,000 mutations of them. Method and all figures:
  [otlp-parser/bench/2026-12-12/REPORT.md](otlp-parser/bench/2026-12-12/REPORT.md)
- **Compare weighs JFR samples by their weight fields (decision D6,
  [sample weights](doc/plans/sample-weights.md)).** `jfr-shell compare`, `jafar-shell compare`,
  `jfr_compare` and `profile_compare`:
  - read async-profiler's `profiler.WallClockSample` as a wall-clock sampler, with its `samples`
    field (the samples folded into one event) as weight and count, and pick it when a recording has
    no other execution sample type. `ap-wall.jfr` (296 events) gives 945 samples, the count and
    frame counts of its `jfrconv` pprof conversion;
  - take `jdk.ObjectAllocationSample`'s `weight` (bytes) and `datadog.ExecutionSample`'s `weight`
    as the weight, each event one observation. `jdk.ObjectAllocationSample` is now an
    `ALLOC_BYTES` sampler; in a recording of two threads, one with 62.0% of the bytes allocated,
    its share moved from 80.7% (events) to 61.9%. java-profiler writes 1 as every
    `datadog.ExecutionSample` weight (1.34.0 to 1.53.0, read in its source), so its shares do not
    change;
  - read `datadog.MethodSample`'s `weight` as weight and count: from java-profiler 1.46.0 on it is
    1 plus the skipped wall-clock samples of a blocked thread, the samples folded into one event.
    Recordings from before 1.46.0 hold only weights of 1;
  - drop the allocated-class frame (`byte[]`, `java.lang.String`) async-profiler puts at the leaf
    of its pprof and agent-OTLP allocation stacks, so the allocating method is the leaf, as in its
    JFR. A JFR allocation recording and its pprof conversion now agree frame for frame.

  A JFR side weighed by a field names it in the text output
- **`EventCountCache` is gone.** `ask`'s per-type event counts persist across sessions through the
  recording index instead of `$XDG_CACHE_HOME/jafar/event-counts`, which was written in place

### Fixed
- **The OTLP reader refuses a file that is not a well-formed message.** It checked no length
  against the message or the file that holds the field. A file cut short inside a field the
  reader skips read as a complete, smaller profile; a field longer than its message took the
  bytes that follow it as its own; a string length past the end of the file failed with
  `StringIndexOutOfBoundsException`, and a length near 2^31 with
  `ArrayIndexOutOfBoundsException`, instead of the `IOException` the API declares. All of these
  now fail with `IOException: Malformed protobuf: field of N bytes at offset X extends past the end
  of its message at offset Y` (or `field ends at offset X, past the end of its message at offset
  Y` for a number that crosses the end). Every cut of the eight real fixtures other than between
  two top-level fields is refused (92,318 cuts); a well-formed file reads as before. The checks
  cost no measurable parse time
- **Development builds are versioned after the newest release, not before it.** A build that is
  not on a release tag was `<newest tag>-SNAPSHOT`, so main kept publishing `0.30.0-SNAPSHOT`
  after `0.30.0` was released, and Maven orders `X.Y.Z-SNAPSHOT` before `X.Y.Z`. It is now the
  minor after the plane's newest tag: `0.31.0-SNAPSHOT` after `v0.30.0`
  (`gradle/version-from-tag.gradle`, `scripts/derive-version.sh`). The JBang `-latest` wrappers
  follow (`scripts/jbang-catalog.sh`), and a wrapper still naming the former form reads as behind,
  so the scheduled catalog sync moves it
- **A `startTime` comparison's chunk-skipping bound was up to 256 ns too narrow.** The filter
  compares `startTime` and its literal as doubles, which are 256 ns apart at today's epoch
  nanoseconds, so `[startTime<=t]` accepts events a little after `t`; the bound handed to the
  parser stopped at `t`. Time pruning's 1 s margin hid it; the index, which skips by the exact
  bound, does not, so the bound is now one double step wider beyond 2^53
- **`-q`/`--quiet` suppresses the banner (#355).** `jafar-shell` and `jfr-shell` both documented
  `-q, --quiet  Suppress banner (interactive mode)` and neither read the option, so the banner
  printed anyway. Both prompts now start without it when the flag is given

## [core/v0.31.0] - 2026-12-13

The core plane: `jafar-parser` (`parser-core`, `parser-codegen`), `jafar-tools` and
`jafar-gradle-plugin`, with the Go module tagged `go-parser/v0.31.0` at the same commit.

### Added
- **A recording that is still being written can be read.** Its finished chunks are parsed and its
  unfinished last chunk is skipped with a warning, where the whole parse used to fail ("declares
  size 1073741824 but only N byte(s) are left" on an async-profiler file during profiling). A
  chunk is unfinished when its header has no duration or a non-zero file-state byte (the marks
  async-profiler's placeholder header and the JVM leave until the chunk is finished) and it either
  runs past the end of the file or has a payload but no metadata or constant-pool offset and
  ends at the end of the file. Java: `ChunkParserListener.onUnfinishedChunk`, `ChunkHeader.fileState`,
  `markedUnfinished()`, `isUnfinishedTail(long)`, on the file and `InputStream` paths; Go:
  `Parser.UnfinishedChunk()`, `ChunkHeader.FileState()`, `MarkedUnfinished()`. An unfinished
  chunk followed by another chunk, and a finished chunk cut off, are still errors.
- **Recording indexes follow recordings that grow (index format version 2).** The index of a
  recording still being written covers its finished chunks (`RecordingIndex.isPartial()`, flag
  bit 0 of the file) and keeps answering while only the unfinished last chunk grows. When chunks
  are finished or appended, the stored index is extended by the new chunks instead of rebuilt:
  `UntypedJafarParser.buildIndex(RecordingIndex prefix)` (a default method that throws
  `UnsupportedOperationException`, like `buildIndex()`), `RecordingIndex.isPrefixOf(Fingerprint)`
  (the shells extend their stored indexes with it; see v0.31.0). The earlier chunks are trusted
  on their chunk headers, not reread. Index files of format version 1 are refused as `CORRUPT`
  and rebuilt once.
- **JFR recordings can be parsed from memory, for servers that receive them over the network.**
  All additions; nothing existing changes.
  - JFR: `ParsingContext.newTypedParser(ByteBuffer)`, `newUntypedParser(ByteBuffer)` and
    `newUntypedParser(ByteBuffer, UntypedStrategy)` parse the bytes between the buffer's position
    and limit, heap or direct, in place: no temporary file, no mapping that stays until a garbage
    collection, no copy. The caller's position, limit and byte order are left as given. The buffer
    must not change while the parser or values obtained from it are in use. Compressed input is
    refused with the format named, as for a file; `buildIndex()` on such a parser throws
    `UnsupportedOperationException` (an index is of a file). The three are default methods that
    throw `UnsupportedOperationException`, so an existing implementation of `ParsingContext`
    keeps compiling; contexts from `ParsingContext.create()` implement them.
- **Recording index (phases 1 and 2 of [the sidecar index design](doc/plans/jfr-sidecar-index.md)).**
  `UntypedJafarParser.buildIndex()` builds per-chunk statistics of a recording in one pass over
  the event headers: each chunk's position and timing, and per event type the count, the real
  smallest and largest `startTime` (the events' own, never the chunk's bounds) and the bytes.
  `RecordingIndex` writes and reads them in a checksummed binary format, and
  `withIndex(RecordingIndex)` makes a parse skip the chunks that hold no event its type-filtered
  handlers want, by type and by both bounds of a start-time range. The index
  reader accepts only what the writer produces: a type with one start time known and the other
  not is refused by the reader itself, and so is a type name or builder string in a non-canonical
  modified UTF-8 form (a raw zero byte or an overlong encoding), which it used to accept and then
  write back as different bytes; both found by fuzzing the decoder past the index's checksum

### Changed
- **Go JFR parser: constant pools are indexed 2–3× faster.** Indexing a checkpoint skips every
  pool entry; the skip now runs a per-type plan compiled once (as Java's `TypeSkipper` does)
  instead of walking fields and comparing type names per value, reads varints without per-byte
  checks when nine bytes remain, and keeps entry offsets in a slice indexed by id instead of a map.
  On a 179 MB async-profiler recording a header-only scan takes 358 ms, was 1,092 ms; decoding
  every event 1,133 ms, was 1,835 ms; with `ReuseValues` 638 ms, was 1,439 ms (median of five
  alternated rounds, one CPU). Counting the events of a 1.78 GB JDK recording takes 3.1 s, was
  7.6–8.5 s. Event values and errors are unchanged; method and full results in
  `go-parser/bench/2026-12-13/REPORT.md`.
- **Typed JFR parsing keeps one object per distinct stack frame.** A stack trace stores its
  frames inline, so every trace used to decode its own frame objects, and they live until the
  chunk ends. A 179 MB async-profiler recording has 23,757,417 frames in 564,474 traces and 9,115
  distinct frames. Both typed generators (the runtime classes and the build-time handlers of
  `jafar-processor`) now look an inline array element up by its bytes and reuse the value decoded
  from the same bytes earlier in the chunk. A typed parse of that recording that reads every frame
  allocates 374 MB, was 1,513 MB, takes 4.8 s, was 5.6 s (best of three parses, two alternated
  runs), and completes in a 300 MB heap; before, it did not finish within 90 s in 300 MB or in
  700 MB. This applies to any inline array of a type whose fields are all integers or
  constant-pool references and whose element takes at most 16 bytes. A value is kept from its
  second sighting and at most 65,536 are kept per type and chunk, so a recording whose frames do
  not repeat pays a fixed table: `BuildTimeHandlerBenchmark.parseAndReadReferences`, on a 117 KB
  recording with 731 distinct frames among 740, allocates 5.8 KB more per parse with either
  generator (249,443 to 255,300 B/op build time, 736,880 to 742,677 B/op runtime) at a throughput
  within the error of the old one. **Visible difference:** two frames with the same content are
  now the same object (`==`), across traces of one chunk; the values they return are unchanged.
- **Untyped JFR events allocate about 42% less.** The generated untyped reader (the default
  whenever `parser-codegen` is on the classpath) now returns every event, and every structure
  nested in one or decoded from a constant pool, as an array-backed map: one values array per map
  and one field-names array per type, instead of a `HashMap` with its table and a node per field.
  A parse that only counts the 2,914,799 events of a 179 MB async-profiler recording allocates
  210.7 B per event, was 362.9; on `tck-test.jfr` 312 B, was 565. A consumer that iterates every
  field of every event, and of the pool entries it refers to, allocates 0.7% more on `tck-test.jfr`
  (an entry object per field visited) and is not faster: median parse 41.5 to 49.9 ms before, 49.8
  to 55.8 ms after, over three alternated runs on a shared 4-vCPU machine. **Behaviour change:** maps of events with up to ten fields were `HashMap`s and accepted
  `put`/`remove`; they are now unmodifiable, as the maps of larger events already were, and
  iterate in field declaration order. `UntypedStrategy.FULL_ITERATION` still yields `HashMap`s
  throughout. The values, and `Map.equals` against the generic reader's maps, are unchanged.
- **JFR parsing: constant pools are indexed and looked up faster.** Indexing a chunk's constant
  pools skips a run of numeric fields, and an array of them, in one pass over the bytes instead of
  one varint read per field; a lookup of an entry that is already decoded takes one hash probe
  instead of two; and indexing an entry no longer does a compare-and-set, or allocates. On a
  179 MB async-profiler recording (2.9 million events) an untyped parse that counts events went
  from 746 to 519 ms and a typed parse reading every stack frame from 5.34 to 4.43 s; on a 1.78 GB
  JDK recording (13 million events) the untyped count went from 1.32 to 0.83 s. Best of two or
  three alternated runs on one shared machine; method, per-run figures and what was not measured
  are in [the report](parser-core/bench/2026-12-13/REPORT.md). The work-budget counter
  `varints.read` no longer counts varints that are skipped in bulk
  ([work budgets](doc/plans/work-budgets.md))

### Fixed
- **Strings of recordings larger than 2 GiB could be read wrong when chunks were parsed in
  parallel.** Such a file is mapped in several 2 GiB segments shared by every slice of it, and a
  string's bytes were read by moving the shared segment's position, reading relative to it and
  moving it back; a second thread could move it in between, so the first copied bytes from
  elsewhere in the file: a different string, or a correct start followed by garbage. Numbers were
  read with absolute positions and were not affected. On a 4.16 GB recording made of 690 copies of
  one chunk, identical chunks decoded to different constant-pool strings in 6 of 8 runs on 4
  processors and in none of 3 on one. Each slice now reads through its own view of a segment
  (`SplicedMappedByteBuffer`). Files up to 2 GiB use one mapping per slice and were not affected;
  the Go parser reads the file into one byte slice and was not affected.
- **A JFR chunk whose event framing is broken fails the parse.** When an event's size ran past the
  end of its chunk, or the chunk ended inside an event's size or type, the chunk parser logged a
  warning, ended the chunk there and returned normally: a typed or untyped parse, `countEvents`,
  the index builder and every shell query delivered the events read so far as if they were the
  whole recording (on one damaged recording, 24 of 80 `jdk.CPULoad` events and exit status 0). It
  is now an `IOException` naming the chunk and the position, for example `Chunk 1: the event at
  position 3127 has size 5 and runs past the end of the chunk (3128 bytes)`. A zero event size is
  still read over as padding. The Go parser fails the same way: it reported these conditions
  through `Options.OnError` and, without one or with one returning nil, ended the chunk quietly;
  they are now fatal there too, whatever `OnError` is
- **The generated untyped JFR reader on a damaged recording.** The reader a parse uses whenever
  `parser-codegen` is on the classpath did not refuse four kinds of damage the way the generic
  reader does. An array length was used unchecked, so a corrupt one ended the parse with
  `NegativeArraySizeException` or `OutOfMemoryError`; it is now refused with the generic reader's
  `IOException` (`Type.field: implausible array length N`). Chunk metadata declaring a field whose
  type id names no type, or a type or field whose name is missing, made the code generator throw
  `NullPointerException`; such an event type is now decoded as the generic reader decodes it,
  which reports the undeclared field type as an `IOException` and reads past a missing name. An
  event whose type id the metadata does not declare still fails with `No metadata for event type
  id N`, now as an `IOException` instead of an `IllegalStateException`. All of these reached the
  caller wrapped in an `IOException`, with the unchecked exception or the error as its root
  cause, which the parser's fuzz contract does not allow. The repository's fuzz test runs in
  `parser-core`, without `parser-codegen`, so it had only ever exercised the generic reader; a
  seeded mutation test now runs the generated one
- **Disable runtime bytecode generation in GraalVM `native-image` JVMs (#361).** Both the untyped
  and typed parsers now detect GraalVM `native-image` build-time (including `-J-javaagent`
  `premain()`) and runtime JVMs and skip `parser-codegen` `ServiceLoader` discovery altogether:
  `UntypedJafarParser` falls back to the generic `EventStream` reader, and `TypedJafarParser` uses
  only build-time `HandlerFactory`s (failing the parse with an `IOException` caused by
  `IllegalStateException` if a handled event type lacks one). Embedding applications can also force
  this explicitly with `-Djafar.codegen=false` (in addition to the existing untyped-only
  `-Djafar.untyped.generated=false`).

## [mcp/v0.32.0] - 2026-12-13

The MCP server `jafar-mcp`. It embeds the updated shell-core and the core plane's parser 0.31.0,
whose changes are listed under v0.31.0 and core/v0.31.0; the jar's `Embedded-Modules` manifest
attribute names each embedded module and version. What the tools see:

### Added
- **Recording index.** `jfr_list_types` with `scan`, the analyses and compare answer per-type counts
  from a valid index of the recording and build it when there is none; JfrPath queries on named
  types skip chunks by it. `jfr_open` takes `index: true` to build it on open and reports the
  outcome in an `index` object. A recording that is still being written can be opened: its
  finished chunks are read, and its index is extended as it grows (see v0.31.0 and core/v0.31.0)

### Changed
- **`jfr_compare` and `profile_compare` weigh JFR samples by their weight fields** (decision D6;
  see v0.31.0)
- **Faster, leaner parsing** of JFR, heap dumps, pprof and OTLP profiles (see v0.31.0 and
  core/v0.31.0)

## [mcp/v0.31.0] - 2026-12-01

The MCP server, renamed `jafar-mcp`. It embeds shell-core and the parser unchanged since
mcp/v0.30.0 (no source change under `shell-core/` or `parser*/` since then); the jar's
`Embedded-Modules` manifest attribute names each embedded module and version.

### Changed
- **Compare: async-profiler allocation profiles are judged; pprof defaults to the last sample type;
  constructors are not native frames** - async-profiler's `allocations/count` (pprof, via
  `jfrconv`) and `object_sampler/count` (its OTLP agent) count sampled allocations one by one (bytes
  over count is the 512 KiB sampling interval in 4.1 and 4.6), so they now give observation counts and
  an async-profiler allocation pair can be called significant; Go's scaled `alloc_objects` stays an
  estimate. A pprof profile with no CPU sample type defaults to its last type, as `go tool pprof`
  does (Go heap: `inuse_space`; mutex and block: `delay`). `JfrAnalyses.isNativeFrame` no longer
  marks `<init>`/`<clinit>` frames native, in compare rows and every other analysis that uses it.
  See section 10 of [doc/plans/cross-format-compare.md](doc/plans/cross-format-compare.md)
- **The MCP server is `jafar-mcp` (it was `jfr-mcp`).** It serves heap dumps, pprof and OTLP
  profiles and live JFR streams besides recordings, and "JFR MCP server" names a category, not this
  server. Renamed: the Maven artifact (`io.btrace:jafar-mcp`), the fat jar
  (`jafar-mcp-<version>-all.jar`), the installed command (`jafar-mcp`, `jafar-mcp-dev`), the JBang
  aliases (`jafar-mcp@btraceio`, `jafar-mcp-latest@btraceio`) and the installer's settings
  (`JAFAR_MCP_DEV`, `JAFAR_MCP_DAEMON`). **Not** renamed: the tool names (`jfr_*`, `hdump_*`,
  `pprof_*`, `otlp_*`), `serverInfo.name` (already `jafar-mcp`), the `jafar-mcp.service` and
  `io.btrace.jafar-mcp` units (they now run `~/.jbang/bin/jafar-mcp`), and the module directory and
  Gradle project (`jfr-mcp/`, `:jfr-mcp`). Existing setups keep working: `jfr-mcp@btraceio` and
  `jfr-mcp-latest@btraceio` stay in the catalog as aliases of the new ones; the installer leaves
  `jfr-mcp` (`jfr-mcp-dev`) behind as a wrapper that runs `jafar-mcp` and says so on stderr only,
  stdout being the protocol stream in stdio mode; `JFR_MCP_DEV` and `JFR_MCP_DAEMON` are still read;
  and `io.btrace:jfr-mcp` is published from now on as a POM that relocates Maven and Gradle builds
  to `io.btrace:jafar-mcp` at the same version (releases up to 0.30.0 stay where they are). The
  migration table is in `jfr-mcp/README.md`, "Renamed from jfr-mcp"

### Repository and build
- **The JBang catalog retry covers every plane (#339).** `sync-jbang-catalog.yml` retried only
  the shell's entries, so an mcp or core release whose Maven Central sync outlasted
  `release.yml`'s 10-minute wait never reached the catalog: 0.30.0's `jfr-mcp` alias and
  `jfr-mcp-latest`/`jafar-tools-latest` wrappers stayed at 0.29.0. The workflow now runs one job
  per plane, each with its plane's newest release (`vX.Y.Z`, `mcp/vX.Y.Z`, `core/vX.Y.Z`), its
  own Maven Central artifact and its own release age (from when the release was published), and
  files a "Maven Central sync failed" issue once per release, not on every run. The catalog edits
  are `scripts/jbang-catalog.sh`, shared with `release.yml`, and never move an entry down: an
  older line's release, or a catalog moved ahead by hand, is left as it is
- **`install.sh --dev` installs the development snapshot again (#348).** `jfr-mcp/install.sh`
  (run by `install.sh --dev` and `JFR_MCP_DEV=1`) installed `jfr-mcp-dev@btraceio`, an alias the
  JBang catalog renamed to `jfr-mcp-latest`, and its Claude Desktop and Claude Code hints named it
  too. It now installs `jfr-mcp-latest@btraceio` as the `jfr-mcp-dev` command (`jbang app install
  --name jfr-mcp-dev`), so the command, the `jafar-mcp-dev` daemon unit and the stable `jfr-mcp`
  are as before, and the hints name `jfr-mcp-latest@btraceio`
- **Docs name the JBang aliases the catalog has (#349).** The MCP docs ran `jfr-mcp-dev@btraceio`,
  an alias the catalog renamed to `jfr-mcp-latest`; the jfr-shell JBang guide pinned JitPack
  coordinates (`io.github.btraceio:jfr-shell`), ran a `jfr-shell-latest` alias and linked a
  `jfr-shell.java` that do not exist; the README opened a heap dump with `jfr-shell`, which reads
  JFR only (now `jafar-shell`, at the `hdump>` prompt). `-Dmcp.port`/`-Dmcp.host` were written after
  the alias or command, where JBang passes them to the server as arguments it ignores (the server
  stayed on port 3000): they now go before the alias (`jbang -Dmcp.port=8080 jfr-mcp@btraceio`), or
  in `JAVA_TOOL_OPTIONS` for an installed command; the `MCP_PORT` variable the docs named was never
  read. "Start on a different port" when a server is running is corrected: a running Jafar SSE
  server is reused (the new one prints its URL and exits) whatever the port; another port helps only
  when a different program holds it. `doc/mcp/JBANGCatalogSetup.md` describes the catalog as it is
- **A guardrail for the JBang commands users are told to run (#353).** `scripts/check-jbang-refs.sh`
  fails when the docs, the installers or the shell's messages name an `<alias>@btraceio` or a
  btraceio/jbang-catalog file the live catalog does not have, or put a `-D<property>` after the
  alias or an installed command (`jfr-mcp`, `jafar-shell`, ...), where JBang passes it as a
  program argument; CI runs it in the guardrails job. On the docs
  before #349 it reported the 43 problems #349 fixed. Releasing now checks this, and runs the
  README's quick-start commands against the jars built from the release commit, before the tag
  (`doc/agents/Release.md`, the release-steward skill)
- **The Combined Test Report counts both JDKs (#352).** The PR comment's total changed between
  identical runs (4036, then 4033, on #351): the JDK 8 and JDK 21 JUnit artifacts were downloaded
  into one directory, both hold `TEST-io.jafar.parser.ClassDefinerTest.xml`, and one copy replaced
  the other, or both were lost when the parallel downloads damaged the file, which the count skips.
  Each artifact now has its own directory, in the same-repo report (`pr-tests.yml`) and in the
  fork-PR comment (`pr-results-comment.yml`); the totals come from `scripts/junit-totals.sh`, the
  named failing set reads every artifact's directory, and prints nothing (not an empty line) when
  nothing failed, so the step summary no longer shows an empty block

## [v0.30.0] - 2026-11-29

The shell plane: `jafar-shell` (the app), `jfr-shell-jdk` and `jfr-shell-jafar`. The app embeds
the updated shell-core and the core plane's parser 0.30.0 (`parser-core`, `parser-codegen`,
`tools`, whose changes are listed under core/v0.30.0); the jar's `Embedded-Modules` manifest
attribute names each embedded module and version.

### Added
- **Live streaming from a remote JVM over JMX (#186)** - `connect --jmx <host:port> [--user
  NAME] [--alias NAME]` and the one-shot `jfr-shell tail --jmx <host:port> [--user NAME]
  [filter]` stream a JVM's events through its JMX agent (`jdk.management.jfr.RemoteRecordingStream`),
  with the same filters, aggregation and output as a local `tail`. The shell starts a recording of
  its own on the target, with no settings (events enabled by default, and those the target's own
  recordings enable, stream), and closes it with the session. With `--user` the password comes
  from `JFRSHELL_JMX_PASSWORD`, else a console prompt (not in the TUI). An agent with TLS works
  with the `javax.net.ssl.trustStore` properties, and so does one whose RMI registry uses TLS too
  (`jmxremote.registry.ssl=true`, #332: looked up again over TLS when it does not answer as plain
  RMI; a client certificate comes from `javax.net.ssl.keyStore`). A lost
  connection ends the tail with `error: connection to <host:port> lost` instead of waiting
  forever, and a one-shot `tail --jmx` then exits 1 (a `RemoteRecordingStream` whose target died never ends, and an RMI call to a host that
  stopped answering blocks for minutes): the shell pings the target every 2 seconds and gives up
  after 10; a connect gives up after 30. The `jlinkDist` runtime now includes `jdk.jfr`, which
  local live streaming already needed, and the JMX modules. See
  [Remote JVMs over JMX](doc/cli/Usage.md#remote-jvms-over-jmx).
- **Live aggregation in `tail` (#185)** - a `tail` filter with a row-set operator (`count()`,
  `groupBy()`, `top()`, `stats()`, ...) aggregates: the operators before it run on each event,
  the rest over every matching event since the tail started. The result is printed every
  `--every` (default 5s) while events come in and once more when the tail ends, with the number
  of events it covers and the live session's drop count (`--format json`: one
  `{"type":"aggregate",...}` line each). A projection (`events/T/field | stats()`) aggregates the
  field's values. `--limit` counts the events taken in; `--max-rows` (default 100000) bounds the
  rows kept, and a heap still 80% full after a collection ends the tail too, both with a final
  result. Refused when the filter is given: `crossref()`, `decorateByTime()`,
  `decorateByKey()`, `flamegraph()`, and a first `stats()`/`sum()`/`quantiles()`/`sketch()` with
  no projection, value path or `select()`. Row-set operators used to be rejected, and only when
  the first matching event arrived. See [Live aggregation](doc/cli/Usage.md#live-aggregation).
- **Offline mode for the shells (#235)** - `--offline` (anywhere before `--`),
  `-Djfr.shell.offline=true` or `JFRSHELL_OFFLINE=true`: the plugin system uses no network. No
  catalog fetch, no update check, no Maven resolution, and no backend is downloaded: with none
  installed, or with `--backend` naming one that is not, a jfr-shell command fails before reading
  the recording (exit 1) and names the local alternatives (`--install-plugin <jar>`,
  `-Djfr.shell.backend.jars=<jar>`). An installed LLM backend still uses its endpoint. Without it
  nothing changes. See
  [Backends](doc/cli/Backends.md#offline-mode).
- **`--json` for `show` and `script`: one JSON result on stdout (#234)** - `jfr-shell show ...
  --json` (and `jafar-shell show`) prints `{"result", "truncated", "limit"}` and nothing else on
  stdout; `truncated` says whether `--limit` left rows out. `jfr-shell script ... --json` prints
  `{"results": [...]}`, one entry per `show`, without the success footer. A failure is
  `{"error": ...}` on stdout with a nonzero exit status; diagnostics go to stderr. Output without
  `--json` is unchanged, except that the `jafar-shell` jar's error log lines now go to stderr
  rather than stdout. See [Usage](doc/cli/Usage.md#one-json-result---json).
- **Cross-format compare: `profile_compare` and pprof sides in `compare`** - a JFR recording or a
  pprof profile can be compared against either. The MCP tool `profile_compare` takes
  `{format: jfr|pprof, sessionId}` per side (each format numbers its sessions from 1), plus
  `sampleType`, `minDeltaPct`, `limit`, `inclusiveFrames` and `allowMixedSamplers`; `jfr_compare`
  is unchanged apart from dotted method names (see Changed). `compare` reads a pprof side when run
  from the `jafar-shell` jar, with `--sample-type`, `--baseline-sample-type`,
  `--candidate-sample-type`, `--allow-mixed-samplers` and `--list-sample-types` (a JFR side is
  listed by its bare event type, as `--event-type` takes it); misusing an option exits 2 with the
  usage. Shares come from the chosen sample type's values, the significance test from observation
  counts: the column itself when it counts samples, its producer partner (`samples/count` beside
  `cpu/nanoseconds`, `<x>-samples` beside `<x>-time`), or the summed values divided by the period
  once; allocation object counts (`alloc_objects`) are scaled estimates and never count as trials.
  With none of these nothing is called significant. Sample types named `cpu*` are CPU and `wall*`
  wall clock. With a pprof side, CPU against wall clock is refused unless allowed, allocation
  against CPU or wall always; two recordings are compared as `jfr_compare` compares them (a note,
  exit 0), by both `compare` and `profile_compare`. The default pprof sample type is the first CPU
  one, else the first, and the result says which and where its counts came from. Slashed Java names
  in a pprof profile are dotted only when the profile looks JVM-originated (a `<init>`, `<clinit>`,
  `$$Lambda` or `.java`/`.kt`/`.scala` function), so Go names such as `encoding/json.Marshal` stay
  as stored, and a trailing `:<line>` (jfr2pprof's `includeLineNumbers`) is not part of a frame's
  name. pprof records no truncation, so inclusive moves are judged with a note. The comparison is now `ProfileCompare` in
  `io.jafar.shell.core.compare`; `JfrCompare` reads recordings, `PprofProfileReader` (`pprof-shell`)
  reads profiles, and a module offers its reader through `ShellModule.profileReader()`. See
  [doc/plans/cross-format-compare.md](doc/plans/cross-format-compare.md)
- **OTLP profiles in `compare` and `profile_compare`** - an OTLP profiles file (`.otlp`) can be
  compared against a JFR recording, a pprof profile or another OTLP file: `compare` reads it from
  the `jafar-shell` jar, and `profile_compare` takes `{format: otlp, sessionId}` for a session
  `otlp_open` opened. `OtlpProfileReader` (`otlp-shell`) follows the pprof reader's rules. A file's
  sample types are its profiles' distinct `type/unit` pairs (`--list-sample-types`,
  `--sample-type`); the selected type reads every profile of that type. Counts come from a `count`
  sample type (not an allocation or lock one), one per sample timestamp, or values over the period.
  async-profiler's agent sample-type names (`perf_events` with a `perf_events/ns` period, `itimer`,
  `ctimer`, `wall`, `object_sampler`, `malloc_tracer`, `lock_tracer`) have their kinds, and its
  frame-type marks (`byte[]_[i]`, `_[k]`) are not part of a frame's name. Checked against real
  async-profiler 4.6 files (`otlp-shell/src/test/resources/real/`): one run as JFR, OTLP and pprof
  gives identical frames and counts
- **`jfr-shell compare <baseline.jfr> <candidate.jfr>`** - the `jfr_compare` comparison without an
  MCP server, for CI. Prints a short report, or with `--json` the keys `jfr_compare` returns plus
  `inclusiveFrames`: per frame, the share of samples whose stack contains it (once per sample under
  recursion), judged by the same significance rule as self time. Options `--event-type`,
  `--min-delta-pct` and `--limit`. Exits 1 with a message when a recording is missing or
  unreadable, and 2 with the message and usage on a missing or malformed argument. Stacks JFR cut at
  its stack depth are counted per side (`truncatedStacks`): above 1% on either side, no inclusive
  change is called significant, since a cut stack understates its outermost frames.
  The comparison now lives in `shell-core` (`io.jafar.shell.core.compare`) and `jfr_compare`
  delegates to it; its MCP output is unchanged and does not include inclusive frames
- **The TUI events browser and `TypeDiscovery.getTypeCounts` count from headers** instead of
  decoding every event
- **JfrPath skips chunks by a query's start-time filter.** `after(startTime, ...)`,
  `between(startTime, ...)`, `on(startTime, ...)` and `startTime>=...` in a query's brackets
  become a range for the parser, including the time windows of `jfr_use` and `jfr_tsa`. Results
  are unchanged; `before(...)` and `startTime<=...` alone skip nothing
- **JfrPath decodes only the event types a query names.** `events/T | ...` used to decode every
  event of every type and compare the type name afterwards; it now registers a type filter with
  the parser. Results are unchanged
- **`jafar-shell` scripts across formats.** The unified shell now has the full set of variable and
  scripting commands `jfr-shell` has: map literals (`set cfg = {"min": 1024}`), `merge(...)`,
  query-valued variables, `if`/`elif`/`else`/`endif`, `script <path> [args]` (`$1`,
  `${2:-default}`, `$@`), `invalidate`, `vars --info`, and session-scoped versus `--global`
  variables. A query variable is written in the current session's language — JfrPath, HdumpPath, or
  the pprof/OTLP samples grammar — run on first use by that module's query evaluator exactly as
  `show` runs it, cached, and bound to its session, so one script can hold a JFR count and a heap
  dump count and branch on both. `show ${var}` prints a query variable's rows, `${var}` works inside
  queries (including `--limit ${n}`), the prompt shows `if` nesting depth, and tab completion
  offers these commands and their arguments in every session type. A query variable whose session
  has been closed reports that when read instead of returning stale rows, and closing a session
  drops the cached rows of variables bound to it; scripts nest up to 16 deep, and each script has
  its own `if` blocks: one it leaves open is closed and reported, and a stray `endif` is an error in
  the script instead of closing the caller's block. A script line that reports an
  error stops the script (as the default stop-on-error mode always promised), instead of being
  counted as a success. The parsing, scoping and
  condition rules are one implementation in `shell-core` (`io.jafar.shell.core.scripting`), used by
  both shells. See [Scripting in jafar-shell](doc/cli/Scripting.md#in-jafar-shell)
- **`JFR_SHELL_VERBOSE` / `-Djfr.shell.verbose=true` applies to `jafar-shell script`** as it does
  to `jfr-shell script`: the open/close lines and `Set x = ...` confirmations script mode leaves
  out are printed. The switch is jfr-shell's own (`CommandDispatcher.isVerboseEnabled`), read by
  both
- **Query variables on non-JFR sessions in the TUI.** `set x = <query>` on a heap dump, pprof or
  OTLP session in `--tui` mode used to answer "Variable assignment requires a JFR session"; it now
  creates a lazy variable run by that module's evaluator
- **Live JFR event streaming: `connect`, `tail`, `ps` (#188)** - `connect` lists the local JVMs
  (`[jfr]` marks one with a discoverable disk-backed JFR repository) and `connect <pid>` attaches a
  live session to a running JVM's event repository, without the attach API and without changing
  the target. `tail [filter] [--limit N] [--format table|json]` streams its events, filtered per
  event by a JfrPath expression, until Ctrl-C, the target exits or the limit is reached. One-shot:
  `jfr-shell ps` and `jfr-shell tail <pid> [filter]`. The unified `jafar-shell` (`java -jar
  jafar-shell-<version>.jar`) has the same commands at its prompt and one-shot (`jafar-shell ps`,
  `jafar-shell tail ...`); there a query or a file-bound command typed at a live session is refused
  with the reason, as in jfr-shell. A tail ended with Ctrl-C no longer leaves the thread
  interrupted, which made the next command's file access fail (an `open` after the tail in a
  script). See
  [Live Event Streaming](doc/cli/Usage.md#live-event-streaming)
- **JfrPath: array elements in path arguments, `select` and `groupBy` keys (#192)** - a path
  argument takes `name[i]`, `a[0][1]` and a tail slice `name[a:b]`; `select()` keeps one value per
  row; `groupBy` keys accept indexed paths, string templates and computed expressions, and a key
  that evaluates to null adds no group. A streaming `groupBy` caps its distinct groups
  (`-Djafar.groupby.maxGroups`)
- **`crossref()` is a JfrPath function (#157)**, yielding one summary row, so `show`, `jafar-shell`,
  scripts, `set` and jfr-mcp's `jfr_query` accept it; out of place it is an error
- **`flamegraph()` renders HTML in `jafar-shell` (#163)**, at the prompt and in scripts, as in
  jfr-shell: an HTML page in a temp file and its `Flamegraph: file://...` URL, or `(no samples)`
  when nothing matched. It used to print a one-cell table holding the object's `toString`
- **`constants --limit N` and `jafar-shell help <command>` (#161)** - `constants`/`cp` cap the
  summary rows or a type's entries at `N`, and reject an unknown option or a missing value with the
  usage line; an unknown word used to be taken as a type name and listed nothing

### Changed
- **Compare keys native, C++ and kernel JFR frames by their symbol alone** - async-profiler's JFR
  gives a C++ frame its library as the class, so `jfr_compare` and `jfr-shell compare` named it
  `libjvm.so.Compile::Compile`, where its pprof conversion (and every other pprof producer) has
  `Compile::Compile`, and a recording compared with its own conversion mismatched on every such
  frame. Frames whose JFR frame type is `Native`, `C++` or `Kernel` now drop the class. This changes
  `jfr_compare`'s `method` values for those frames
- **`jfr_compare` and `jfr-shell compare` report dotted class names** - a frame's `method` was the
  class name as the recording stores it, `java/lang/String.indexOf`; it is now
  `java.lang.String.indexOf`, so it matches the same frame read from a pprof profile. Native frames
  keep their symbol. A script that matches `method` values against slashed names must change
- **`count()` without a filter reads event headers only, and analyses count once** - an
  unfiltered `count()` and `countAllEventTypes` count from the event headers
  (`UntypedJafarParser.countEvents`) instead of decoding every event, and each top-level
  analysis (`diagnose`, `summary`, `exceptions`, `hotmethods`, `use`, `tsa`) counts the recording
  once instead of once per detector and nested analysis (10 times in one `diagnose`). Phase 0 of
  [doc/plans/jfr-sidecar-index.md](doc/plans/jfr-sidecar-index.md)
- **`chunks/<n>` and `chunk <n> show` address a chunk by the `index` `chunks` lists** (1-based,
  in file order), which is also what tab completion offers and what `chunks --range` filters on.
  They took a 0-based position, so `chunks/1` showed the second chunk and the last chunk could
  not be shown by its listed index. `chunks/0` now matches no chunk
- **`constants --summary` and `constants/<type>` no longer read the event section.** They need
  only a chunk's constant pools, which are complete after its last checkpoint; on a 10.8 MB,
  800,000-event recording each call takes about a quarter of the time it did
- **`llm.*` settings in `jafar-shell` are scoped like other variables**, as they are in
  `jfr-shell`: set while a session is open they belong to that session; `set --global` keeps them
  for the whole shell. The LLM commands read the session's value first, then the global one
- **`CommandRecorder` moved** from `jfr-shell`'s `io.jafar.shell.cli` to `shell-core`'s
  `io.jafar.shell.core.scripting`; jfr-shell's recordings are unchanged
- **`ScriptRunner`, `VariableSubstitutor`, `ConditionEvaluator` and `ConditionalState` moved** from
  `jfr-shell`'s `io.jafar.shell.cli` to `shell-core`'s `io.jafar.shell.core.scripting`;
  `ScriptRunner` now takes a line dispatcher (`dispatcher::dispatch`) instead of a
  `CommandDispatcher` and an unused `IO`
- **No LLM backend ships inside the shell.** The Anthropic backend's SDK alone outweighed the
  rest of the release jar; the OpenAI-compatible backend (`openai` and `ollama` — two profiles
  of one small JDK-HttpClient adapter) never needed the jar at all. Both are standalone
  artifacts on the llm releases now (`llm-anthropic`, `llm-openai`), cataloged and installed at
  the first explicit use: select a backend (`set llm.backend = anthropic | openai | ollama`)
  and the first `ask` prints the same "Downloading from Maven repositories..." step the JFR
  backend selection already has; `llm.backend = auto` never installs anything; air-gapped
  machines install from files (`--install-plugin`, recipe in doc/cli/LlmSetup.md). The
  no-backend configuration remains fully supported — the SPI degrades to a clear message.
  `jafar-shell` drops to a 9.3 MiB artifact whose manifest's `Embedded-Modules` line names every
  io.btrace module and version the build embedded

### Fixed
- **A heap dump read on one thread and closed on another stayed mapped (#227, #272).** `HeapDump`
  kept each thread's view of the mapped file in a `ThreadLocal` that `close()` cleared only for
  the closing thread, so the file stayed mapped (and on Windows locked) until those threads
  exited. `close()` now releases every thread's view
- **pprof profiles that are not gzipped (#128).** `open` accepted only gzip-compressed profiles;
  an uncompressed one (the same protobuf, as producers other than Go write it) is now read too.
  Compression is detected from the first bytes; an uncompressed file still needs a pprof
  extension (`.pb`, `.pprof`), since a one-byte protobuf tag is too weak to claim a file alone
- **`tail` with its filter in quotes found no event type.** `tail "events/test.Busy | count()"`,
  as the docs write it, kept the quotes in the path and failed. One surrounding pair of `"` or
  `'` is now removed.
- **`--format json` printed `(no rows)` for a missing field.** `show
  metadata/<type>/<field> --format json`, when the type or the field does not exist, now prints
  `null`, as `--json` does, in jfr-shell and jafar-shell.
- **Offline mode: the missing-LLM-backend messages pointed at the plugin catalog.** With
  `--offline`, `ask`/`as-query` and `llm status` now say to install a backend from its jar
  (`--install-plugin <jar>`) or restart without offline mode.
- **JfrPath negative numbers did not parse (#304).** `[gcId > -1]` failed with "Expected literal",
  and in a function `[between(gcId, -1, 5)]` the bound was read as a field named `-1` and failed
  with 'For input string: "null"'. Negative integers and decimals (`-1`, `-0.5`, `-.5`) are now
  literals, in `[...]`, `filter(...)` and function arguments. Counts still may not be negative:
  `head(-1)`, `tail`, `top` and `stackprofile(buckets=)` take a whole count of 0 to 2147483647 and
  fail to parse naming the operator otherwise (`head(3000000000)` wrapped to a negative count, and
  failed in `subList`), and `minPct=` is 0 or more. `quantiles()` now rejects values outside 0..1:
  `quantiles(50, 90)` printed `p5000`/`p9000` columns holding the maximum; write
  `quantiles(0.5, 0.9)`.
- **Heap dump and pprof/OTLP count arguments were not checked (#312).** HdumpPath read `head`,
  `tail`, `top`, `depth=`, `threshold=`, `minsize=` and `join(session=)` with `intValue()`:
  `head(-1)` reached `limit(-1)`, `head(2.5)` became 2, and `head(3000000000)` or `minsize=3GB`
  wrapped to a negative number. The samples queries of pprof-shell and otlp-shell cast `head`,
  `tail` and `top` with `(int)`. Each count now takes a whole number from 0 to 2147483647 and fails
  to parse naming the argument otherwise, by the rule JfrPath applies since #304 (`2.0` is 2). The
  byte sizes `minsize=` and `dominators(minRetained=)` reject a negative value (`minRetained=-5MB`
  meant the default) and still round a fraction of a byte down. A number too large for a long
  (`9223372036854775807K`) is now a parse error in HdumpPath and JfrPath filters instead of
  wrapping, and a malformed HdumpPath number (`1e`) is reported as such instead of escaping as a
  `NumberFormatException`. In JfrPath expressions (`select(... as)`, `groupBy(...)`), `-.5` and
  `.5` are numbers: `select(-.5 + v as x)` read `-.5` as a field and gave 0.0, and `.5` did not
  parse.
- **JfrPath `[...]` and `filter(...)` disagreed on `== null` and on indexed paths (#309).**
  `[x == null]` matched nothing for a missing `x` while `filter(x == null)` matched every such row,
  and `filter(stackTrace/frames/0/lineNumber >= 0)` read `0` as a map key and matched nothing while
  the `[...]` form matched. Both now treat `= null`/`!= null` as presence checks (a missing or null
  field, a missing step on a nested path included), and `filter(...)` reads array indexes as
  `[...]` does: so a slice that is not the last part of a path now fails in `filter(...)` as in
  `[...]`. A path crossing an array without an index does not resolve, and reads as missing. The
  `any:`/`all:`/`none:` forms are unchanged.
- **The thread-state analyses never matched a JDK recording's states (#276).** JDK recordings name
  HotSpot's thread statuses (`STATE_RUNNABLE`, `STATE_BLOCKED_ON_MONITOR_ENTER`, `STATE_SLEEPING`,
  ...), and `jfr_tsa` (and the `tsa` analysis of jfr-shell's `ask`), its thread assessments and
  `jfr_use`'s thread-state CPU fallback compared them with `RUNNABLE`, `BLOCKED`, `WAITING`, so
  nothing matched: without `jdk.CPULoad`, `jfr_use` reported 0% of samples runnable. A state is now
  named by the `Thread.State` it is (a sleep or a timed park or wait is `TIMED_WAITING`, a park or
  wait `WAITING`, a monitor enter `BLOCKED`), and so are the Datadog profiler's `CONTENDED`
  (`BLOCKED`), `PARKED` (`WAITING`) and `SLEEPING` (`TIMED_WAITING`); `jfr_tsa`'s
  `stateDistribution`, `topThreadsByState` and `stateBreakdown` keys change with them (`RUNNABLE`
  for `STATE_RUNNABLE`). HotSpot's samplers record running threads only, so a JDK recording's
  samples are all `RUNNABLE` whatever the threads did. When every sample is `RUNNABLE` the analyses
  no longer read anything into it: `jfr_tsa` adds a `stateNote`, reports each thread's assessment as
  `NOT_APPLICABLE`, emits no state pattern or problematic thread (the `jdk.JavaMonitorEnter`
  correlation still applies), and the `jfr_use` fallback reports utilization and saturation as `N/A`
  with the reason. JfrPath filters still compare the names the recording holds (#288). `jfr_use` on
  a recording that does not declare `jdk.CPULoad` at all (one not written by the JDK) failed with
  "Event type 'jdk.CPULoad' not found"; it now falls back to the thread states too (the memory and
  I/O sections still fail that way: #291).
- **OTLP: stacks, attributes and values of real files** - OtlpPath (`show samples`, the `otlp_*`
  MCP tools) took OTLP table indices as one-based and resolved every stack, location, function and
  attribute to the entry before it; opentelemetry-proto v1.10.0 puts each table's zero value at
  index 0 and async-profiler 4.6 writes it, so indices are absolute. A sample's value is now the sum
  of its values, or its timestamp count when it has none (`jfrconv -o otlp` writes one value per
  timestamp, or none), not its first value. The OTLP parser refuses older `v1development` layouts
  (opentelemetry-proto v1.7.0, which async-profiler 4.1 writes; v1.8.0 and v1.9.0 samples with
  attributes) instead of misreading them
- **`groupBy`, `stats()`, `quantiles()` and `timerange()` got slower with more parser threads** -
  each updated one shared accumulator under a lock for every event. They now accumulate per thread
  and merge after the parse. On a 4.16 GB recording at the new default of 4 threads:
  `groupBy(sampledThread/javaName)` 12.6-16.7 s -> 7.1-8.6 s, `timerange()` 15.3-18.9 s -> 8.6-9.4 s,
  `quantiles()` 15.7-18.5 s -> 11.5-12.6 s, `stats()` 7.9-10.1 s -> 5.7-6.1 s; same results
- **Compare judged Go mutex and block profiles on scaled contention counts** - Go writes period 1
  for both whatever the sampling rate, and each sampled contention is already multiplied by the
  rate, so `contentions` divided by the period read as a count of samples (1,430 "samples" for 286
  sampled events at `SetMutexProfileFraction(5)`) and moves were called significant. Lock columns,
  like allocation ones, now never give counts: shares are reported, nothing is judged. Found on real
  Go 1.24 profiles, now fixtures in `pprof-shell/src/test/resources/real/`
- **async-profiler's allocation, lock and native-memory pprof columns had no sampler kind** -
  `jfrconv` (4.1) names them `allocations`, `locks` and `malloc`; read as `UNKNOWN`, an
  async-profiler allocation profile was compared against a CPU profile with a note instead of being
  refused. They are now allocation and lock kinds. The "observation counts unknown" reason and note
  no longer claim a count column or period is missing when the profile has one that does not count
  samples
- **JfrPath function conditions in `| filter(...)` matched nothing; `len()` comparisons did not
  parse (#303).** The pipeline filter had no case for a function condition, so `filter(between(...))`,
  `filter(contains(...))` and the other functions matched no row while the same `[...]` predicate
  matched, and an unknown function (`filter(foo(x))`) matched nothing instead of failing. It now
  evaluates functions with the `[...]` predicates' code, an unknown one fails as there, `and`/`or`
  short-circuit as there, and a value function compared (`filter(len(name) > 3)`) is compared by its
  value. The documented `[len(path)>50]` failed with "Expected ']'": a function followed by a
  comparison was read as a boolean function. It now parses, in `[...]` and in `filter(...)`; a
  boolean function compared (`contains(...) = true`) fails to parse naming it. `=` and `!=` in
  `[...]` (and the `any:`/`all:` forms) now compare a number with a numeric literal by exact value,
  whatever their types: `[len(path) = 7]` matched nothing, since a length is an `Integer` and the
  literal is not. The same held for short, byte, float and double fields (and `int` fields under
  the `jdk` backend, which reports them as `Integer`), numeric strings, and decimal literals
  (`[gcId = 0.0]`): such `=` queries now match, and `!=` ones match fewer rows. Integral values
  compare exactly, a double or float by its decimal form (a float field `= 0.1` now matches), and a
  string only when it is an ASCII decimal number.
- **JfrPath operators after `head(n)` lost the projection or were skipped (#305).** With a
  projection first piped to `head`, `tail`, `filter` or `distinct` (`events/T/heapUsed | head(2)`),
  whole events came back, and a later `stats()` read the events' first column, whatever it was;
  `sketch()` after another operator was ignored and the rows printed. The projected values are now
  the rows: a scalar or string constant (a method name, a thread state) as a `value` column, as a
  plain projection shows it, an object (`/sampledThread`) as its fields. A query that used the
  dropped projection's other fields (`/heapUsed | filter(gcId > 0)`) now finds no such field: filter
  on `value`, or drop the projection. `sketch()` after another operator computes as it does first,
  and with no values its quantiles are `null`, not NaN, as are `quantiles()`'s.
  `decorateByTime()`/`decorateByKey()` anywhere but first (after another operator, or on a
  variable's rows) fail instead of being skipped.
- **HdumpPath `filter` on a field that is no column returned nothing without a word (#295).**
  `classes | filter(retained > 10MB)` returned no rows, while `top` and `sortBy` on the same field
  fail; it led the jfr-mcp `leak-hunt` prompt astray (#289). A `filter(...)` or `[...]` predicate
  that matches no row because it compares a field that is no column of its rows now fails, naming
  the columns (`classes` with `retained` gets `top`'s hint to aggregate `objects`). A column the
  root can have but these rows lack (`arrayLength` on non-arrays, `retainedSize` before it is
  computed) is not an error; after a stage that builds new rows the columns are the keys they
  carry. When the input is an operator's error row, the filter reports that error. `ages[...]`
  predicates on the age columns (`estimatedAge`, `ageBucket`) now run after the ages are computed:
  they matched nothing. `ages` and `gcroots` queries that read a retained size now compute retained
  sizes first, as `objects` queries do: `gcroots[retained > 1KB] | count` gave 0 until another query
  had computed them.
- **The Tutorial's thread-state filter matched nothing on JDK recordings (#288).** JDK recordings
  name thread states as HotSpot does (`STATE_RUNNABLE`, ...), so
  `events/jdk.ExecutionSample[state="RUNNABLE"]` in doc/cli/Tutorial.md counted 0, and the
  `isRunnable()` helpers in doc/parser/TypedAPITutorial.md were never true. The examples now use
  `STATE_RUNNABLE`, and the Tutorial says that state names are the producer's (the Datadog profiler
  writes `RUNNABLE`). jfr-shell tests that filtered on `RUNNABLE` passed while matching nothing;
  they now use the recording's names and assert what matched.
- **A heap dump with an array over 2 GB reported a negative heap size (#262).** The shallow size
  (header estimate plus data) was computed in `int`, so an array whose shallow size exceeds
  `Integer.MAX_VALUE` bytes wrapped to a negative number. That number went into
  `getTotalHeapSize()` (a dump holding one 300-million-element `long[]` reported -2,147,483,629
  bytes in both parsing modes) and into retained sizes (-2,147,483,629 for that array, in both
  modes). The heap total now adds exact `long` sizes (an indexed array's from its length and
  element size). `HeapObject.getShallowSize()`, still an `int`, is capped at `Integer.MAX_VALUE`
  instead of going negative; retained sizes are summed from it, so such an object counts as
  `Integer.MAX_VALUE` bytes in them, an undercount, not a negative
- **`show ... --format json` wrote arrays as strings (#266).** A stack trace's `frames`, an
  `ArrayType` in the untyped model of both backends, came out as one JSON string of its `toString`
  text (`"frames": "[{method={hidden=false, ...`), in jfr-shell and in the unified shell. One writer
  (`io.jafar.shell.core.JsonText`) now serves `show --format json` in both shells and `tail --format
  json`: parser wrappers are written as what they hold (an `ArrayType` as its array, a `ComplexType`
  as its map), any Java array is a JSON array, and a non-finite `double` or `float` is `null` (it
  was a bare `NaN`, which is not JSON). Constants nested inside a value keep their wrapper maps
  (`"name": {"string": "libmPow"}`), as before; only cells are unwrapped. An `Iterable` that is not
  a collection is written as its string in all three (the unified shell and `tail` wrote it as an
  array). One-shot `jfr-shell show <file> ...` also no longer prints
  `Opened session #1: ...` on stdout before the result, so its JSON pipes into a parser as the
  tutorial shows (`-Djfr.shell.verbose=true` or `JFR_SHELL_VERBOSE` brings the line back). One-shot
  `metadata` no longer prints `Note: 'types' is deprecated`, which it printed because it runs the
  `types` command internally
- **`jfr-shell -b <backend> <subcommand>` ignored the backend (#268).** The option was set on the
  root command, and `show`, `metadata`, `chunks`, `cp`, `compare` and `script` read only their own
  `-b`, so `jfr-shell -b jdk script q.jfrs` ran on the default backend without a word. A `-b`
  before the subcommand now applies to it; given before and after with different values, or before
  `tail` or `ps` (which use no backend), it is a usage error (exit 2). `compare` checks a `-b` even
  when neither side is a recording, and a `-b` that an installed `JFRSHELL_BACKEND` overrides is an
  error naming the variable, in interactive mode too (it reported the backend as missing and
  downloaded it). In `jafar-shell`, a `-b`
  before `script` now runs the script in the unified shell, as `script -b` does, and `script -b`
  checks the backend instead of falling back to the default for an unknown one
- **The dev-build backend warning was wrong for both in-tree backends (#267).** `JdkJfrBackend`
  reported the JDK's version (`25.0.5.1+2-LTS`) as its own, so a `-SNAPSHOT` shell warned that its
  `jdk` backend was not the one built with it even when `-Djfr.shell.backend.jars` loaded exactly
  that jar. `JafarBackend` read its version through `Class.getPackage()`; the shell loads every
  plugin jar through one class loader, where both backends' package takes the manifest of whichever
  jar defines it first, so a released `jafar` backend next to a built `jdk` jar reported the `jdk`
  jar's version and the warning about the stale `jafar` stayed silent. Both now report the
  `Implementation-Version` of the jar they were loaded from, or `dev` from a classes directory, a
  jar with no or a blank attribute, or an unreadable location; the `backend` command shows that
  version (`dev` for the backends bundled in the `jafar-shell` jar, where the `jdk` backend used to
  show the JDK's version). Released backend jars up to 0.29.0 keep the old code, so a released
  `jafar` plugin next to a built `jdk` jar is still not flagged. The warning still compares versions
  only, so it cannot tell a stale SNAPSHOT jar from a fresh one
- **HdumpPath's JFR cross-type join never matched a hidden class (#280).** A heap dump names a
  hidden class `Alloc$$Lambda+0x0000000030045a10`; for the class itself (not an array of it) JFR
  stores `Class.getName()`'s `Alloc$$Lambda/0x...`, which the allocation statistics dot into
  `Alloc$$Lambda.0x...`. Within one run the address is the same class, but `classes |
  join(session=N, root="jdk.ObjectAllocationSample")` compared the two spellings, so every lambda
  had `allocCount = null`. Both sides are now keyed with `+` before the address, which is kept: two
  lambdas of one class stay apart, and a recording and a dump from different runs still do not match
- **HdumpPath `gcroots` rows of thread objects had no `threadSerial` (#302).** The parser keeps a
  THREAD_OBJ root's serial, but behind `getThreadObjSerial()`; the row read `getThreadSerial()`,
  which is -1 for THREAD_OBJ, so `gcroots/THREAD_OBJ[threadSerial > 0]` (doc/hdumppath.md) matched
  nothing. THREAD_OBJ rows now carry it; HotSpot gives a thread's THREAD_OBJ and frame roots the
  same serial, so `groupBy(threadSerial)` counts now include each thread's object, and threads with
  no frame roots appear.
- **HdumpPath heap diff reported every lambda and hidden class as new (#261).** A heap join matched
  classes by name, and a hidden class's name carries its address
  (`Collectors$$Lambda+0x0000000019009048` on JDK 21 and later), which differs between runs; before
  JDK 21 a lambda's name carries a number that follows the order a run created its lambdas in
  (`Main$$Lambda$1`). On two JDK 25 dumps of the same program from two runs, `classes |
  join(session=1) | filter(baseline.exists = false)` returned 76 rows; it now returns none. Class
  names in the join key are compared without those parts (`FrameNames.stableClassName`, next to the
  frame normalizer `jfr_compare` uses). `classes` rows keyed by their name and grouped rows that
  share a key, such as a lambda family or JDK 8's `LambdaForm$MH` classes, are paired in order, so a
  family that gained classes still shows the extra ones as new; before, every row with a duplicate
  key matched the baseline's first. Other rows (`objects`, ...) keep matching the first.
- **HdumpPath `join(session=N)` after `groupBy` never matched the baseline (#260).** The baseline
  was evaluated without the pipeline, on the root's default key, so grouped rows were compared with
  raw objects or roots: every group had `baseline.exists=false` and `countDelta == count`, and the
  documented diffs `objects | groupBy(class, agg=count) | join(session=1)` and `gcroots |
  groupBy(type, agg=count) | join(session=1)` computed nothing. The baseline now runs the steps up
  to and including the last `groupBy` before the `join` and joins on the group fields, null group
  values included. These are now errors: a `join` after `count`, `sum` or `stats` (it returned a
  row joined on nothing), a heap `join` after a `groupBy` that follows an earlier `join` (the
  baseline cannot repeat that join), and `by=` naming a field that is not a group field (it
  matched nothing)
- **`jafar-shell compare` was not routed to the compare command** - the unified jar printed its
  usage and exited 2; it now runs `compare` as `jfr-shell compare` does, with the pprof module on
  the class path
- **Compare kept the hidden-class address in the form `Handler$$Lambda.0x00007fd6a823c220`** - the
  address after a dot, as `tck-test.jfr` stores hidden lambda classes, was not removed, so the same
  lambda had a different name in each run. It is now removed like the `/0x...` form
- **Case-insensitive matching broke under a Turkish locale (#264).** Every `toLowerCase()` and
  `toUpperCase()` in the shipped modules used the JVM default locale, and under tr-TR `"I"`
  lower-cases to a dotless `"ı"` and `"i"` upper-cases to a dotted `"İ"`. `jfr_list_types` with
  `filter=initial` found no types (`jdk.InitialSystemProperty` became `jdk.ınitialsystemproperty`),
  and `gcroots/jni_global | count` gave 0: `JNİ_GLOBAL` names no root type, and the lookup
  swallows the error and returns no rows. All 155 calls in `*/src/main` (one of them in
  `test-recordings`) and the two `String::toLowerCase`/`toUpperCase` method references now pass
  `Locale.ROOT`, and arch rule (j) fails the build on a new case mapping without a locale
  (`doc/agents/Gates.md`)
- **Filtered JfrPath queries threw an exception per event** - a filter resolves its field path
  for every event it tests, and the path parser told a field name from an index by catching
  `NumberFormatException` from `Integer.parseInt`. `events/bench.Common[bucket=7] | count()` on a
  1 GB recording: 27.1-29.4 s -> 8.0-8.3 s. Same results. See
  [doc/performance/MultiGbQueries.md](doc/performance/MultiGbQueries.md)
- **`jfr-shell compare` kept hidden-class addresses in some frame names** - a hidden class
  without a `$` in its name, such as Jafar's generated `UntypedDeserializer_<type>_<n>`, kept its
  per-JVM `/0x...` suffix, so the same frame read as removed on one side and new on the other.
  This also affected perf-ab attribution
- **Numbers in tool payloads, reports and shell output followed the JVM default locale (#224).**
  On a ru-RU or de-DE host `jfr_summary` returned `"pct": "66,6%"` and `"topMethod": "... (34,9%)"`,
  `jfr_use` `"Heap 6,3% full after GC"` and `hdump_summary` `"heapSize": "8,9 MB"`, next to JSON
  numbers written with a dot, so a client parsing the strings failed or misread them. Every
  `String.format`, `formatted` and `printf` in the shipped modules now passes `Locale.ROOT`, and so
  does every fixed `DateTimeFormatter.ofPattern`. A `timerange(format=...)`/`asDateTime(format=...)`
  pattern is formatted in `Locale.US` on every machine: with `MMM` or `EEE` it printed "Aug." and
  "Di." under de-DE and Cyrillic names under ru-RU. Output is unchanged on an en-US machine; other
  English locales now get the US conventions too (`PM` rather than `pm`/`p.m.`, US week numbering
  for `w`/`W`/`Y`/`e`/`c`, US zone abbreviations). The time zone is still the machine's. Under a
  locale with non-ASCII digits (ar-EG, fa-IR, ...) jafar-processor's `%d` template generated
  `requireStorage(metadata, metaField, ٠, ...)`, which does not compile; it now writes ASCII
  digits. Arch rule (j) fails the build on a new default-locale call (`doc/agents/Gates.md`)
- **HdumpPath: `instanceof/<interface>` silently matched nothing, and `waste()` gave subclasses
  null columns that headed `top()` lists (#225).** A heap dump records each class's superclass but
  not its interfaces (HotSpot's `HPROF_GC_CLASS_DUMP` has no interface list), so
  `objects/instanceof/java.util.Map` returned 0 objects on a heap with thousands of maps. It now
  fails and says why when every class it matches looks like an interface (in the dump, with no
  instances, no instance fields and no subclasses; globs included), and `instanceof` on a name not
  in the dump fails with `no class named ...`. A field-less class with no live instances looks the
  same; the message names `objects/<class>` (without instanceof) for that case. Jafar's own hints recommended these queries; `hdump_report`,
  the `hdump_query` tool description, the MCP help and the docs now use `java.util.AbstractMap`,
  `java.util.AbstractCollection` or `java.util.HashMap`; `doc/hdumppath.md` lists what each
  abstract class covers and misses. `waste()` analyzes a subclass of a supported
  collection (an anonymous `HashMap`, say) through the fields it inherits, where it used to
  return null columns; `top()` and `sortBy(... desc)` put rows with a null value last instead of
  first; and rows after `waste()`, `cacheStats()`, string transforms and joins keep the
  `class`/`shallow`/`retained` aliases (`select(class, ...)` read `null` after them), and writing
  to an alias (`uppercase(class)`) changes the canonical column instead of adding a second one
- **Heap dumps over 2 GB (INDEXED mode) reported 0 instances for every class.** The two-pass
  parser never set `HeapClass.getInstanceCount()`, so `classes | select(name, instanceCount)` and
  `hdump_report`'s histogram and waste findings read 0 on any dump AUTO opened in INDEXED mode;
  `getTotalHeapSize()` was 0 too. Both now come from one pass over the object index (class-object
  entries skipped, primitive arrays counted under `[B`/`[I`/...). Streaming a type through the
  class-instances index also returned each class's own class object as an extra instance;
  `hdump_report`'s fallback heap total (instance count x instance size, no headers or arrays) is
  gone
- **HdumpPath on heaps over 5M objects: `top(n, field)` returned the n smallest values, in
  ascending order.** The bounded heap evicted its best row instead of its worst. The streaming
  groupBy sorts also put nulls first when descending. A pipeline whose leading `waste()`,
  `cacheStats()` or `filter()` steps reach `top`, `groupBy`, `count`, `sum` or `stats` is now
  streamed object by object; it used to run on 100 objects of the stream. Steps after a streamed
  aggregation get the session resolver, so `join(session=...)` works there; streamed `top()` and
  `sum()` fail on a missing field (and name columns, and order ties) as the in-memory ones do.
  `groupBy(...) | top(n)` no longer uses a bounded accumulator that dropped groups every 10K rows
  (approximate totals) and ranked by the aggregate before `top()`'s field. There is now one
  `groupBy` implementation for both paths: groups in first-seen order, values that are missing or
  not numbers skipped (the streamed path summed `NaN`), `null` for a group without values,
  `sortBy=value` on the aggregate column (in memory it sorted by a column that did not exist for
  `value=shallow`), groups without a value last, and `count` always a long, always named `count`.
  Without `value=`, each group aggregates one column (never an identifier such as a GC root's
  `threadSerial`, nor a column a heap-to-heap `join` adds such as `baseline.shallowSize`), so
  rows without it are skipped instead of mixed in. Streaming a primitive
  array type (`objects/byte[]`) in INDEXED mode found nothing, as the class-instances index holds
  no primitive arrays; those classes are now scanned. `doc/hdumppath.md`
  now documents what is streamed and what is capped at 100 objects
- **HdumpPath: `filter(baseline.exists = false)` after a `join` matched nothing.** The documented
  way to find classes only in the new dump (`classes | join(session=1) | filter(baseline.exists =
  false)`) read the dotted field only as a nested path, never as the flat column `join` writes, so
  no row matched either value. A dotted filter field now means that column when the row has it
- **`cacheStats()` never reported `isLruMode = true`.** The reader decodes a boolean field as
  `Boolean` and the check tested for `Number`; LinkedHashMap subclasses (the usual LRU cache) were
  also not recognised. On a JDK 25 dump with 50 access-order `LinkedHashMap` subclasses,
  `objects/instanceof/java.util.LinkedHashMap | cacheStats() | filter(isLruMode = true) | count`
  went from 0 to 50
- **HdumpPath: `groupBy(class, agg=sum)` summed object ids, and operators over a missing column
  returned results that read as measurements (#226).** Without `value=`, `sum`/`avg`/`min`/`max`
  took the first numeric column of an object row, which is `id`: on a heap with three `Foo` objects
  (ids 1000-1002) the "sum of shallow sizes" was 3003. They now aggregate `shallowSize`, as the
  documentation says, and never an identifier. `stats()` with no numeric value returned
  `min: Infinity, max: -Infinity`; `min`/`max` are now `null`. `stats`, `sum`, `top` and `sortBy`
  over a field no input row carries now fail with the available columns instead of returning
  `count: 0` or an unsorted list: `hdump_report`'s suggested
  `objects/<class> | groupBy(class) | stats(shallow)` had reported `count: 0` for a class with
  419 012 instances, because group rows carry only the key and the count. The suggestion is now
  `objects/<class> | stats(shallow)`. `groupBy(class)` itself did group correctly
- **Live `tail` passed struct arrays through as raw JDK objects (#196).** `stackTrace.frames` was
  an `Object[]` of `jdk.jfr.consumer.RecordedFrame`, so `tail --format json` printed
  `"frames":"[Ljava.lang.Object;@44f75083"`, the table format the same identity string once a
  pipeline lifted the array to the top level (`select(stackTrace/frames)`), and a
  `tail` filter on `stackTrace/frames[0]/...` matched nothing. Object arrays are now converted
  element by element into the containers of the `jafar` backend's resolved values (an `Object[]`
  of field maps; primitive arrays unchanged; leaf values stay the JDK API's, see
  `doc/cli/Backends.md`); JSON writes them as arrays and the table as `list(size=N)`. The JDK
  backend's `EventSource` returns the same shape; shell `events/...` queries do not use it
- **`jfr_compare` and `jfr-shell compare` treated a JVM-generated frame as a different frame in
  each recording.** Hidden classes carry a per-run address (`LambdaForm$MH/0x00007f2e141a1000`) and
  lambda classes a per-run number (`Foo$$Lambda$14`), so every such frame read as gone from one
  recording and new in the other: in a comparison of two JVM runs they took the top four
  inclusive rows at about 99 points each. Both parts are now left out of frame names, so the same
  frame keeps one name; lambdas of one class that differ only in them become one frame. So are
  javac's per-compilation numbers in synthetic accessors (`access$300`, for code compiled for Java
  8) and lambda bodies (`lambda$main$0`): between two builds of #250 the same accessor was
  `access$400` and then `access$300`, and read as -53 and +57 points
- **`jfr-shell`: a usage error no longer escapes as a stack trace.** A missing or malformed
  argument to any subcommand failed in the parse `main` runs before executing, with an uncaught
  picocli exception. It now prints the message and the command's usage and exits 2, as picocli's
  own handler does
- **`decorateByTime` decorated no sample by default.** Its default thread paths were
  `eventThread/javaThreadId` on both sides, which `jdk.ExecutionSample` does not have, so the
  documented `events/jdk.ExecutionSample | decorateByTime(jdk.JavaMonitorWait, ...)` matched
  nothing. Without `threadPath`/`decoratorThreadPath`, each event's own thread is now used, as in
  `jfr_tsa`: `sampledThread` for samples, else `eventThread`. For code reading a parsed query,
  `JfrPath.DecorateByTimeOp.threadPathPrimary`/`threadPathDecorator` are then empty lists (they
  held `eventThread/javaThreadId`)
- **`decorateByTime`/`decorateByKey` rejected a named parameter after `fields=`** with `Expected
  ')'`: `fields=monitorClass, threadPath=...` read `threadPath` as one more field. The tutorial's
  explicit-thread-path example failed this way
- **A recording path containing spaces was opened only up to the first space** (#233), in
  `jfr-shell show|metadata|chunks|constants <path> ...`, the same commands through `jafar-shell`,
  and the file given when starting the interactive shell or the TUI. The path was turned back into
  an `open <path>` line, which the dispatcher split at its spaces. The `open` command itself, typed
  or in a script, read only the path's first word in `jfr-shell` and kept quotes in `jafar-shell`.
  Both now take a path with spaces, unquoted or in quotes, and the transcript `ask` writes quotes
  such a path, so replaying it opens the recording. Behaviour changes in `jfr-shell`'s `open`:
  words after the path are part of it, so `open rec.jfr # main` now opens `rec.jfr` only when no
  file is named by the whole text, and prints a note saying the rest was ignored; `--alias` with no
  name is now an error instead of being dropped; a leading quote without a closing one is part of
  the file name
- **`TypeDiscovery.discoverTypes` always returned an empty map, after decoding every event.** It
  discarded the parser `withParserListener` returns, so its metadata listener was never installed.
  It now reads each chunk's metadata only and skips the events
- **JfrPath results were short and differed from run to run on multi-chunk recordings.** Chunks are
  parsed in parallel and every query's consumer updated plain shared state from the chunk threads:
  `events/T | count()` returned 316,700 to 317,233 for 320,000 events of a 32-chunk recording, and
  `sum`, `stats`, `groupBy`, plain row listings, projections, decorations and flame graphs shared
  the defect. The consumers now guard their state (#204)
- **Metadata of multi-chunk recordings: one class per name, every chunk's fields.** Each chunk
  carries its own metadata, and chunks can disagree (a recording can join chunks from different
  writers). `metadata` and `metadata/<type>` listed a class once per chunk, or showed whichever
  chunk's definition a parser thread happened to finish last, so fields that only some chunks
  declare came and went from run to run. The jafar backend now merges them: the union of fields,
  a `chunks` list on the class and on each field (`group:jdk.types.ThreadGroup [chunks: 1]` in
  `fields`), and `typesByChunk` / `superTypesByChunk` where chunks conflict
- **`chunks` lists chunks in file order.** Rows were collected from the parser's worker threads
  and came back in whatever order the chunks finished; `chunks --summary` was summed from those
  threads without synchronization
- **JFR constant-pool strings print as strings in CSV and JSON, and in every `jafar-shell`
  format.** Result values that the parser hands over as single-entry constants printed as their
  wrapper — `{name=G1New}`, `{cause=G1 Evacuation Pause}`, `{string=java/lang/Object}`: in
  jfr-shell's `--format csv` and `--format json` (`"name": {"name": "G1New"}`), and in every
  `jafar-shell` format, so `gc-analysis.jfrs` and `thread-profiling.jfrs` grouped and listed by
  `{name=G1New}` there. Both shells now unwrap those cells the way jfr-shell's table always has,
  for the results of `events/` and `constants/` queries, including `events/<type>/<field>` value
  lists. `metadata/` and `chunks/` output is unchanged, since a single-entry map there is data
  (`fieldsByName` of a one-field type such as `jdk.types.Symbol`), and so are heap dump, pprof and
  OTLP output and the rows passed to `explain`/`ask`. A script that read `.name.name` or
  `.key.string` from `--format json` output reads `.name` and `.key` now
- **`jafar-shell` honours a projected path.** `show events/jdk.GarbageCollection/cause` printed
  every column of every event, because the unified shell evaluated every JfrPath query as rows and
  the evaluator reads only the event type of such a path. It now prints the values the path names,
  as jfr-shell does, for `events/<type>/<path>`, `constants/<type>/<path>`,
  `metadata/<type>/fields` and `chunks/<n>/<path>`, and one field's metadata for
  `metadata/<type>/<field>`: a `value` column in tables and CSV, a plain array in JSON. Both shells
  route through one `ShowShape`, so a path means the same thing in each. `show ${v}` of a variable
  set to such a path prints the same values, though the variable itself still holds the rows its
  query returns (`${v[0]}`, `${v.size}`), and `explain` after either gets those values under the
  field's name (`cause`, `stackTrace/frames/0/lineNumber`) — not under the `value` header, which
  is in the default redact list. `ask` and cross-session joins still receive rows
- **`chunks/<n>/<field>` returns the field.** `chunks/1/size` printed `(no values)` in jfr-shell:
  the projection read `1` as a field of every chunk rather than as the chunk index `chunks/1`
  uses. It now projects from chunk `n`, and honours filters such as `chunks[compressed=true]`
- **Projected paths with an index no longer write debug output.** Any projection with a `0`
  segment — the documented `events/jdk.ExecutionSample/stackTrace/frames/0`, `chunks/1/size` —
  printed `[extractWithIndexing] DEBUG=false, proj = [...]` to stderr and appended a line to
  `/tmp/jfr-shell-debug.log` for every event projected, in both shells. The leftover debug hook
  (with its undocumented `jfr.shell.debug` / `JFR_SHELL_DEBUG` switch) is removed; the opt-in
  `-Djfr.shell.query.debug` filter tracing is unchanged
- **An `if`/`elif` condition that fails to evaluate no longer runs the `else` branch.** Both
  shells printed `Condition evaluation failed: ...` and treated the condition as `false`, so the
  `else` branch ran; in `jfr-shell` the script even ended `Script executed successfully` with exit
  status 0. A failed (or missing) condition is now an error of that line in both shells: no branch
  of the if-block runs (its `endif` still closes it), a script stops there with a non-zero exit,
  and with `--continue-on-error` it resumes after the `endif` with the error counted
- **`jfr-shell` scripts: stray keywords, missing `endif`, and leaking blocks.** `elif`/`else`/
  `endif` without an `if` were printed and counted as successful commands, and a script ending
  inside an `if` was silently accepted; both now fail the script. A script also runs with an
  if-block stack of its own (as in `jafar-shell`), so one that stopped inside a block no longer
  leaves the interactive shell silently skipping everything typed afterwards, and a stray `endif`
  in a script cannot close one of the caller's blocks
- **The `jfr-shell` TUI shows an open if-block.** The command input's title reads
  `Command ...(1, skipping until endif) >` inside a block that is skipping, as the CLI prompt shows
  `...(1)>`; commands typed there used to produce no output and no sign why
- **`empty()` in script conditions no longer reports every map as empty.** `if empty(m)` was
  true for any map variable — `set m = {"a": 1, "b": 2}` or a `toMap()` query result — because
  the condition evaluator handled only scalars and query results and treated every other value
  as empty, so `if empty(m)` took the empty branch while `${m.size}` printed `2`. A map is now
  empty only when it has no entries, in both jfr-shell and jafar-shell (which share the
  evaluator)
- **`exists()` and `empty()` resolve references the way `${...}` does.** A dotted argument such
  as `empty(cfg.db.host)` was looked up as one variable literally named `cfg.db.host`, which never
  exists, so `empty()` was always true and `exists()` always false while `${cfg.db.host}` printed
  `localhost`; an indexed argument (`exists(rows[1].thread)`) or a hyphenated setting
  (`exists(llm.base-url)`) did not parse at all, and the condition took the `else` branch. The
  argument now uses the same grammar and resolution as `${...}`: nested map fields, `[idx]` rows,
  `.size`, and first-row fields of query results. `llm.*` settings (case-insensitive, hyphens
  allowed) are checked as settings and never split into a variable plus a field, and a malformed
  reference (`cfg..db`, `rows[x]`) is an error instead of silently empty
- **`empty(name)` of a `jafar-shell` `toMap()` variable over no rows is true.** `jafar-shell`
  keeps a `toMap()` query lazy, and its result is one row holding the map, so `empty()` counted
  that row and answered false for a `toMap()` that matched nothing, while `${v.size}` (below) said
  0. It now asks the map, as `jfr-shell` does for the map it stores
- **`${v.size}` of a `toMap()` variable in `jafar-shell` counts entries, as in `jfr-shell`.** The
  unified shell keeps every query variable lazy, and `toMap()` returns one row holding the map, so
  `${v.size}` answered 1: `map-operations.jfrs` printed `GC stats entries: 1` in `jafar-shell` and
  `2` in `jfr-shell` on the same recording. A query ending in `toMap()` is now read as its map —
  `.size`, `.key`, `${v}` — while staying lazy. Whether a query produces a map is decided from the
  query (`QueryEvaluator.producesMap`, one definition shared with `jfr-shell`'s `set`), not from
  the rows: a `top(1)` result is also one row holding a map, and its `${v.size}` stays 1
- **`jafar-shell script <file>` runs in jafar-shell.** On the command line it was handed to
  jfr-shell, which reads only JFR recordings, so a script that opened a heap dump failed with
  "Unknown root: objects". It now runs in the unified shell with jfr-shell's arguments (`-` for
  stdin, positional `$1...`, `--continue-on-error`, `-b/--backend`), quiet output, errors on
  stderr and exit status 1 on failure. It needs no terminal and leaves the interactive history
  untouched. Tables use jafar-shell's layout; a JFR-only script gets the unified shell's semantics
  (the same data in another table layout; see
  [Scripting in jafar-shell](doc/cli/Scripting.md#in-jafar-shell)),
  and `jfr-shell script` keeps jfr-shell's. The `jfr-shell` jbang alias launches jfr-shell directly
  and is unaffected
- **`record` in `jafar-shell`.** `record start [path] | stop | status` saves the commands typed
  at the prompt as a script, for any format, to `~/.jafar-shell/recordings/` by default; the
  recording is saved on exit, and `jafar-shell script <file>` replays it. It is jfr-shell's
  recorder, moved to `shell-core` and shared. It leaves out `help` and `exit`/`quit` as jfr-shell
  does, and a `record` line in an `if` branch that is not running; unlike jfr-shell it keeps
  `script ...`, since the lines a script runs are not recorded and a replay would otherwise skip it
- **`session <id>` in `jafar-shell`**, jfr-shell's alias for `use`, which tab completion offered on
  a recording and the shell refused as an unknown command. Bare `open`, `use`, `session` and `show`
  print their usage instead of "Unknown command"
- **`metadata`, `chunks`, `chunk`, `constants`/`cp` and `backend` work at the `jafar-shell`
  prompt** on a recording, using jfr-shell's implementations; they were taken as malformed queries
  (`metadata --summary` failed with `Trailing characters at position 9`, so `jfr-shell`'s
  `basic-analysis.jfrs` example did not run in `jafar-shell`). In a heap dump, pprof or OTLP
  session, or with no session open, they say they need a JFR session
- **A script line that reports an error fails, in both shells.** A bad query, a missing session or
  file, `use` of an unknown session and the like are reported by printing them, and `ScriptRunner`
  only saw exceptions and unknown commands, so it counted those lines as successes: the script ran
  on past the error, ended with `Script executed successfully`, and `jfr-shell script` exited 0.
  `--continue-on-error` therefore had nothing to do for most failures. Each shell now records the
  errors it reports (`ScriptRunner.ErrorTally`), and a line that reported one fails — fail-fast by
  default, listed under `Script completed with errors:`, exit status 1 — which is what the scripting
  guides already described. This applies to `jfr-shell script`, `script` at either prompt, and
  `jafar-shell script`, and to `ask`/`as-query`/`explain`/`llm`, whose failures (no backend, no
  session, no query in the reply, a query that failed, nothing to explain) now go through a new
  `LlmCommands.Host.error`; `llm status` and dry runs are not failures. A script that relied on running past a failing line needs
  `--continue-on-error` (command line) now
- **`jafar-shell -f script` opens a file named `script`.** The value of `-f`/`--file` (and of a
  cluster such as `-qf`, and of `--backend`/`--plugin-dir`/`--install-plugin`) was taken for the
  first word of the command line, so it ran the script command, or jfr-shell's command line for
  `-f show`. The command is now the first word that is not an option or an option's value
- **Shebang scripts run.** The documented `#!/usr/bin/env -S jbang jfr-shell@btraceio script -`
  never worked as an executable: the kernel runs `... script - ./analyze.jfrs app.jfr`, so `-` read
  stdin (the terminal, or nothing) and `$1` was the script's own path — piped in, `open $1` opened
  the script as a recording. When the path is `-` and the first argument is a file starting with
  `#!`, both `jfr-shell script` and `jafar-shell script` now run that file with the remaining
  arguments as `$1`, `$2`, ...
- **Metadata type lists of multi-chunk recordings could be corrupted.** Chunks are parsed in
  parallel and `JFRSession` filled its type sets from several threads at once without a lock, so a
  set could lose entries from its size count and later fail with "Index N out of bounds for length
  N" (seen as an intermittent `metadata --summary` failure); per-event type counts were updated the
  same way, and the chunk-id and constant-pool-type scans collected from the chunk threads into an
  `ArrayList` and a `HashSet` (chunk ids could also come back out of order). All are now
  thread-safe, and chunk ids are sorted
- **A lazy JFR variable read while another thread invalidated it could return `null`.**
  `LazyQueryValue` kept "evaluated" and the rows in two separate volatile fields, so a read could
  see the flag of one state and the rows of the next; `copy()` could do the same. The cache is now
  one field, and an `invalidate()` or `release()` made while an evaluation is running is no longer
  undone when that evaluation finishes (it publishes only if nothing replaced the slot it started
  from). Shells dispatch commands on one thread, so this needed concurrent access to a variable to
  show
- **`elif` conditions are not evaluated when their branch cannot run**, in both shells. After a
  taken branch, or inside a skipped block, an `elif` was still evaluated: it could run an
  expensive lazy query (a heap dump `objects | count`) for nothing, or print "Condition evaluation
  failed" for a branch that was never going to execute
- **Integers in map literals are integers.** `set cfg = {"port": 5432}` stored `5432.0`, so
  `${cfg.port}` printed `5432.0` and `merge()` results carried doubles, in both shells. A
  conditional expression in the map parser promoted the `long` branch to `double`. Decimals are
  unchanged
- **The shipped example scripts run.** `gc-analysis.jfrs` and `thread-profiling.jfrs` used
  `top(N, by=sum(field))`, which JfrPath does not accept, and `thread-profiling.jfrs` grouped
  `jdk.ThreadAllocationStatistics` by a field it does not have; `map-operations.jfrs` echoed a
  `${...}` it never defined. The same queries were corrected in the scripting, script-execution and
  command-recording guides
- **The bundled plugin catalog is actually used now.** `PluginRegistry.get` never looked at the
  catalog bundled in the jar — the advertised offline fallback was dead data, so an offline user
  could not install backends at all unless the remote registry fetch happened to succeed. `get`
  now falls back to the bundled catalog, and `canInstallOffline` answers the ask-time install
  gate without any network
- **The plugin system resolves a plugin jar's Maven dependencies.** The installer used to
  download exactly one jar per plugin, silently assuming every plugin is dependency-free; a thin
  jar depending on a real library (now possible: `llm-anthropic` is a plugin) would fail at first
  use with `NoClassDefFoundError`. The installer now collects the dependency graph of the
  plugin's POM (compile and runtime scopes, nearest-wins conflicts, BOM-managed versions) and
  copies every dependency jar into the plugin's storage, where the plugin classloader already
  looks
- **A broken installed provider jar no longer takes down discovery (#216).** A provider that
  fails to load (a missing class, a failing static initializer, no usable constructor) threw
  `ServiceConfigurationError` past every handler, so one bad LLM or JFR backend jar broke every
  LLM command or JFR backend discovery at start-up. Broken providers are now skipped and reported:
  `llm status` and `backend list` print a "Failed to load" section, `auto` selection skips them,
  and an explicit selection of one says which providers failed to load
- **The JDK backend recovers chunk-local types on multi-chunk recordings (#203).** Recordings whose
  chunks reuse a type id for different types (Datadog profiler recordings, for example) collapsed
  under `RecordingFile`'s single id table, so `metadata class <name>` and
  `show metadata/<name>` reported such types missing. The JDK backend now recovers them from the
  event stream (a scan capped at 2M events) and warns once per recording, pointing at the jafar
  backend for exact per-chunk metadata
- **Heap dump dominators and retained sizes were wrong on long linked lists (#259).** The iterative
  dominator computation stopped at its stagnation guard on long doubly linked lists and left each
  node "dominated" by its predecessor (49,977 wrong `LinkedList` nodes on a 1.47M-object dump). It
  is now Lengauer-Tarjan on dense indexes, checked against a by-definition oracle, and the full
  dominator tree of that dump takes 573 ms instead of 36.3 s
- **`jafar-shell`: a bare query runs, and HdumpPath paths to root start at static fields (#126).**
  A query typed without `show` (`objects | count`) on the current session now runs as one, and
  `pathToRoot` reaches objects held only by a static field: the path starts at the referenced object,
  with `static <class>.<field>` as its field name

### Security
- **`llm.api-key` is no longer written or shown in full.** In both shells and the TUI: a line
  setting it is kept out of the history files (`~/.jfr-shell/history`, `~/.jafar-shell/history`),
  and a key line saved there by an earlier version is removed at the next start; a command
  recording writes it as a comment without the value; `set`'s confirmation, `vars` and
  `vars --info` show `<hidden, ends in "TAIL">`. The stored value is unchanged

### Repository and build
- **Release workflow: a bare `vX.Y.Z` tag (the shell plane) never published.** `release.yml`
  took the version as `${TAG##*/v}`, which strips a `<plane>/v` prefix but leaves `v0.30.0` as
  is, so the publish job compared the derived `0.30.0` with `v0.30.0` and stopped before
  publishing; it had not run on a shell tag since the plane split (#122). The plane and version
  now come from `scripts/release-tag.sh`, tested, and the GitHub release is created only after
  the plane's artifacts are published (it was created even when the publish failed). A tag
  whose run failed in the workflow is released again with the manual run's new `release_tag`
  input, which builds from the tag with the current workflow (RELEASING.md). The API gate's
  baseline (`scripts/api-baseline.sh`) falls back one release, saying so, when the newest
  release's jar is not on Maven Central (still syncing, or never published)
- **Work budgets** (`gradle/work-budgets.properties`, the `workTest` tasks of `parser-core` and
  `parser-codegen`) - a ratchet gate on how much work a parse does, counted rather than timed:
  chunks started and read, events read and decoded, varints read, values skipped, constant-pool
  entries indexed and decoded, for eight untyped and typed entry points on `tck-test.jfr` and
  `test-ap.jfr`. A test-only agent in `test-support` counts entries into named parser methods; no
  parser code changes. Counts are exact and identical across runs, chunk-pool sizes and JDKs; a
  count above its budget fails, one below fails with "re-tighten". Raising a count needs
  `Work-Budget: <reason>` in the PR body (`scripts/work-budget-check.sh`, the `work-budget` job).
  Catches algorithmic regressions such as a type filter decoding what it drops; constant-factor
  ones change no counter. See [doc/plans/work-budgets.md](doc/plans/work-budgets.md)
- **`perf-ab` workflow** (`.github/workflows/perf-ab.yml`, driver `scripts/perf_ab_run.sh`) - an
  advisory A/B performance report: a PR with the `perf-ab` label is benchmarked against its merge
  base on one runner, in base/head/head/base rounds (`QueryPushdownBenchmark`, 3 forks per round),
  `scripts/perf_ab.py` gives each benchmark a verdict, and a benchmark with a significant change
  gets one JFR-profiled fork per side (2048-frame stacks) compared with `jfr-shell compare`. The
  report goes to the job summary and the `perf-ab` artifact; it never fails on a timing result.
  Also on demand (`workflow_dispatch`, any two refs) and on `perf/*` branches. A benchmark class
  the PR changed is not compared. Until a calibration is committed every verdict reads
  `uncalibrated`. See [doc/plans/perf-ab.md](doc/plans/perf-ab.md)
- **`perf-ab` PR comment** (`.github/workflows/perf-ab-comment.yml`) - after a perf-ab run on a
  PR, one comment with the verdict table and the significant attributed frames, edited in place
  on later runs. It runs from the default branch and never runs the PR's code: the comment is
  rebuilt from the run's `report.json` and attribution JSON by `scripts/perf_ab_comment.py`, which
  type-checks every value and escapes every name, and `scripts/perf_ab_post.py` takes the PR from
  the run's metadata, never from the artifact. Active once merged: `workflow_run` fires only for
  workflows on the default branch
- **`scripts/perf_ab_calibrate.py`** - derives `perf_ab.py`'s calibration from at least 10 A/A
  perf-ab runs (base = head): per benchmark, `min_effect` = 1.5 x the largest |ratio - 1| seen and
  `noise_bound` = 1.5 x the largest spread of fork means, rounded up to 0.005. Refuses runs that
  are not A/A, too few runs, and inconsistent benchmark sets. The procedure is in
  [doc/plans/perf-ab.md](doc/plans/perf-ab.md), section 3.8; the calibration file follows once the
  runs exist on the runner
- **`scripts/perf-ab-calibration.json`** - the perf-ab calibration from ten A/A runs on GitHub
  runners (three AMD EPYC models, both round orders, no p < 0.01 in 60 tests): minimum effects of
  4-5% and noise bounds of 12.5-33.5% per `QueryPushdownBenchmark` method. perf-ab verdicts on PRs
  now read `slower`, `faster` or `no change detected` instead of `uncalibrated`
- **The build failed to configure on Gradle 9.9** (#228) with `Could not get unknown property
  'sourceSets' for project ':parser-core' of type ...DefaultProjectDependency`. Three build files
  read `project(':parser-core').sourceSets` inside `dependencies {}`; they now resolve it outside
- **Published fat jars no longer arrive twice on Maven Central.** Every shadow-jarred module
  (`jafar-shell`, `jfr-mcp`, `jafar-tools`, `jafar-parser`) published the identical fat jar as both
  the main artifact and the shadow plugin's `-all` classifier — measured `0.28.0` cost of that
  was about 77 MiB per release (the shell artifact published ~180 MB per release in total). The
  publication now carries one jar: the `-all` variant stays only where it is a genuinely
  different artifact (a self-contained installer jar for the LLM plugin), never a duplicate of
  the main one
- **Javadoc jars drop ~4 MiB each.** They were up to 90% javadoc's own bundled DejaVu web
  fonts; excluded at jar-packaging for every published module's docs

## [core/v0.30.0] - 2026-11-29

The core plane: `jafar-parser` (`parser-core`, `parser-codegen`), `jafar-tools` and
`jafar-gradle-plugin`, with the Go module tagged `go-parser/v0.30.0` at the same commit.

### Added
- **`@GenerateJfrType`: the typed interface generated from a `jdk.jfr.Event` class (#89)** - on a
  `jdk.jfr.Event` subclass, `jafar-processor` writes the `@JfrType` interface (`<Class>Jfr`, or
  the name given) with an accessor per recorded field: the class's non-static, non-transient fields
  and its superclasses' non-private ones, of a primitive type, `String` or `Thread`, named as JFR
  names them (a valid `@jdk.jfr.Name`, else the field's name), plus
  `startTime()`, `duration()` and `eventThread()`; `Thread` values use a `JfrThread` interface
  generated once per package. Its handler is generated as for any `@JfrType` interface, so events
  are read lazily into a reused instance: no event class instance is created. See the
  [README](README.md#or-generate-the-interface-from-your-jdkjfrevent-class).
- **`UntypedJafarParser.handleHeaders(TypeFilter, EventHeaderHandler)`** - a handler that receives
  each event's type, size and `startTime` without the event being decoded. An event only header
  handlers want is skipped like an unwanted one, except that its `startTime` is read: the fields
  before it are skipped and the value is converted as a decoded event's is, so the two are equal.
  A type without a `long startTime` field gets `UntypedJafarParser.EventHeaderHandler.NO_START_TIME`. Header and value
  handlers can share a parse. While a header handler is registered, a start-time range skips no
  chunk
- **`UntypedJafarParser.countEvents()` and `countEvents(TypeFilter)`** - event counts per type
  name, read from the headers; no event's payload is read, not even its `startTime`. On
  `QueryPushdownBenchmark`'s 124.8 MB, 32-chunk recording: 91 ms, against 451-477 ms when every
  event is decoded and counted in a handler
- **Go parser: `Options.OnEventHeader`, `Options.HeaderFilter` and `Parser.CountEvents`** - the same
  header delivery, with the same `startTime` rule (`jfr.NoStartTime`). On the same recording
  `CountEvents`, which reads no `startTime` either, took 140-161 ms in 23 of 24 runs (one 206 ms),
  decoding every event 1,883-2,032 ms. Skipping the `startTime` read made `CountEvents` 32% faster
  (`benchstat`, n=10, p=0.000)
- **`EventStream`, `EventStreamGenerated` and `UntypedEventStreamFactory.Sink` have a
  `select(context, typeId, type, size, ctl)` hook** next to the three-argument one, which it calls
  by default. It is called with the chunk's stream at the start of the event's payload, and an
  override may read from it. One that returns a selection must leave the stream there, since the
  event is decoded from there; one that returns `null` may leave it anywhere within the event, and
  the stream is put back at the payload's start before the chunk parser listener sees the event
- **`UntypedJafarParser.handle(TypeFilter, EventHandler)`** - registers a handler for the event
  types a filter accepts. An event is decoded only if some registered handler wants its type, so
  the others cost their header and nothing more. The filter is asked once per chunk and type. An
  undecodable event of a type nobody wants is no longer reported, because it is never decoded. The
  Go parser's `Options.TypeFilter` has done the same since it was written
- **`TypeFilter.named(...)`** - a filter accepting event types by exact name, for the common case
- **`UntypedJafarParser.handle(TypeFilter, TimeRange, EventHandler)` and `TimeRange`** - a handler
  can say which start times it wants, and the parser skips every chunk that ends before the range
  begins: such a chunk costs its header and metadata, and its constant pools and events are not
  read. The range is a hint, so the handler still checks `startTime`. Only the range's lower bound
  skips anything: an event is written when it is committed and can start long before its chunk
  (36 minutes, for `datadog.HeapLiveObject` in a Datadog recording), so a chunk that starts after
  the range is always read
- **Go parser: `Options.StartTime` and `Options.OnChunkSkipped`** - the same chunk skipping, with
  the same rule
- **`ParsingContext.withParallelism(int)`** - a context sharing the original's caches whose parsers
  read chunks on the given number of threads. `withParallelism(1)` delivers events one at a time, in
  file order, so handlers need no synchronization. The default is one thread per processor (see Changed)
- **`ParsingContext.parallelism()`** - the value given to `withParallelism`, or `0` for the default.
  `JFRSession`'s own scans (metadata, chunk ids, constant pool types) now size their chunk pool
  from it; they used the default pool whatever the session's context said
- **`HandlerRegistration` is `AutoCloseable`**: `close()` deregisters the handler without the
  parser argument `destroy(JafarParser)` needed. `destroy` is deprecated
- **`Values.resolvedDeepCollapsed(Map)` and `ComplexType.isSimpleType()`** (#108). Resolves
  constant-pool references to JFR simple types (`jdk.types.ThreadState`, ...) to their scalar, as
  the typed API does, decided by the recording's metadata rather than a `size() == 1` guess.
  `resolvedDeep` and `getValue()` are unchanged

### Changed
- **The parser uses one thread per processor by default** - `StreamingChunkParser.defaultParallelism()`
  was `max(availableProcessors - 2, 1)`, 2 threads on 4 processors; it is now
  `availableProcessors`. On a 4-processor machine and a 4.16 GB recording, 4 threads walked the
  headers, decoded one type and decoded every event 1.6-1.7x faster than 2, and 6 or 8 were no
  faster than 4. Pass `ParsingContext.withParallelism(n)` to keep processors free. The allocation
  gate now pins `-XX:ActiveProcessorCount=2` (still a 2-thread pool). See
  [doc/performance/ParserParallelism.md](doc/performance/ParserParallelism.md)
- **Varints are decoded by a loop the JIT inlines, and a header's `startTime` costs less.** The
  unrolled decoder (354 bytes of bytecode) was too large to inline, and in its compiled body the
  reads of bytes 2 to 9 stayed calls, so every multi-byte varint, a `startTime` among them, paid
  up to eight calls. Header handlers also look up the chunk's stream and timing once per chunk
  instead of once per event, and no longer put the stream back after reading `startTime` when
  nothing decodes the event. On `QueryPushdownBenchmark` (JDK 21, generated reader), two runs on
  one machine (2×2 and 2×3 forks), both with non-overlapping intervals: `handleHeaders` with
  start times 116 → 90-92 ms and 198 → 149 ms, `countEvents` 119-129 → 91 ms and 207 → 149 ms.
  Decoding every event was 436-453 → 378-388 ms in the first run but within the noise in the
  second; the skip-only path did not change measurably. Reading the 8 bytes at a varint's start at once and decoding them without branches
  was measured too and was slower than the loop
- **An undecodable event fails the untyped parse (#135).** Before, the event's half-built map was
  delivered and the rest of the chunk silently skipped (a corrupted string in event 7 of 20 lost
  12 events, and the parse returned normally). The parse now fails with the reason, or the event
  is skipped explicitly where a listener asks for that

### Fixed
- **Generated untyped deserializers returned timestamps and durations as raw ticks (#148).**
  Fields annotated `@Timestamp(TICKS)` or `@Timespan(TICKS)`, scalars and arrays, in events and
  in nested values, came back as ticks from the generated untyped path
  (`EventStreamGenerated`), while the generic reader returns epoch nanoseconds and nanosecond
  durations. On `jfr-shell-tck`'s `tck-test.jfr` all 78 event types decoded differently through
  the two paths. The generated path now converts as the generic one does; unannotated fields
  generate the same code as before
- **A closed recording could stay mapped (#227, #272, #316).** Two causes in the parser:
  - Resolving a constant-pool value after its chunk was closed cached a slice of the file in the
    resolving thread's `ThreadLocal`, which kept the file mapped (on Windows, locked) until that
    thread exited. `RecordingStream.close()` now empties every thread's cache, and a closed
    stream no longer caches.
  - `StreamingChunkParser.close()` shut its pool down without waiting: after a failed parse it
    could return while another chunk's task still ran on the file. `close()` now waits up to 5 s
    in all for the pool's threads to end, then interrupts what still runs and logs each thread
    still alive. An interrupted `close()` stops waiting and keeps the interrupt; a `close()` from
    one of the parser's own threads does not wait. The threads are named
    `jafar-chunk-parser-<n>`, numbered across parsers.

  The JDK unmaps a buffer only when it is collected, so the file is released at the next garbage
  collection after close
- **Docs: `jafar-processor` must be built from the parser's own version.** The README paired the
  0.29.0 parser with a processor built from `main`, whose generated factories do not compile
  against 0.29.0; it now builds the processor at the release tag, or publishes the parser from
  the same checkout. `@GenerateJfrType`, which 0.29.0 lacks, has a reproducible walk-through in
  the [Typed API tutorial](doc/parser/TypedAPITutorial.md#generating-the-interface-from-your-event-class).
- **jfr2pprof named a frame without a class `.sendto`** - with the default `{class}.{method}`
  format a native frame (no class) kept the separator. It is now `sendto`, the same as the name read
  from the recording; the text between `{class}` and `{method}` goes with a missing class in any
  format
- **`StreamingChunkParser.parse(InputStream)` failed on JDK 13 and later, and read only the first
  chunk on every JDK.** The Java 13 and 21 versions of `CustomByteBuffer` in the multi-release jar
  had no `wrap(byte[])`, so the call threw `NoSuchMethodError`; the tests, which run against the
  plain classes, never saw it. `MultiReleaseOverlayTest` now fails when a versioned class lacks a
  public or protected member of the class it replaces. On JDK 8, where it ran, the method
  returned after the first chunk (40,058 of `tck-test.jfr`'s 67,657 events), numbered every chunk
  1, and parsed nothing from a stream whose `available()` was 0, as a pipe's is while it waits
  for data. It now reads every chunk until the stream ends, and a stream that ends inside a chunk
  fails the parse. Each chunk's `ChunkHeader.offset` is its offset in the stream, as on the path
  parse; and a chunk's buffer grows as its bytes arrive, so a header declaring up to
  2 GiB on a short stream fails with an `IOException` instead of allocating the whole chunk first
  (an `OutOfMemoryError`, "Requested array size exceeds VM limit", for the largest size)
- **`jfr2pprof` lost samples, wrote malformed profiles or crashed on recordings of more than one
  chunk.** The parser calls the converter's handler from one thread per chunk at the same time, and
  the converter added samples to an unsynchronized builder. A 32-chunk recording converted to a
  profile that `go tool pprof` rejected ("multiple functions with same id"), or failed with a
  `ConcurrentModificationException`; a 9-chunk test recording counted 394,828 of its 400,000
  samples. The builder is now updated under a lock, with each stack resolved and rendered outside
  it. The converter now also decodes only the event types its mapping names, and takes
  `time_nanos` and `duration_nanos` from the chunk headers: the earliest chunk start, to the
  nanosecond, and the sum of all chunk durations, including chunks without a mapped event.
  `time_nanos` used to be the start, in whole milliseconds, of whichever chunk delivered an event
  first
- **A typed parse no longer returns `null` for a constant-pool field when another chunk of the
  recording does not declare the field's type.** The typed parser indexes only the constant pools
  of types its handlers reference, and kept that set of types, computed from one chunk's metadata,
  in a field shared by the threads parsing the chunks. When two chunks computed it at the same
  time, the set from a chunk without the type could be applied to the chunk that has it: its pool
  was skipped and every reference into it read as `null`, with no error (in `tck-test.jfr`, all
  1,892 `jdk.GCHeapSummary.when` values of an affected parse). The set is now computed per
  chunk. A side effect: chunks after the first are filtered too, where they used to
  index every pool
- **A typed parser made from `ParsingContextImpl.EMPTY` handed every handler a `null` event.** The
  constant was initialized before its class had looked up the deserializer factory, so its typed
  parses had none. `TypedJafarParser.open(path)` and `ParsingContext.create()` were not affected
- **A chunk's duration was converted as ticks; it is nanoseconds.** `Control.ChunkInfo.duration()`
  and the Go parser's `ChunkInfo.Duration()` multiplied the header's duration by the tick length.
  That is the same number only at 1e9 ticks per second: on a JDK 21 recording with a tick
  frequency of 2.1e9, a chunk that lasted 119.3 ms was reported as 56.8 ms. Both now return the
  header value. `jfr2pprof` sums these durations for the profile's duration, which was short by
  the same factor on such recordings
- **Untyped parsers made from one `ParsingContext` share their generated deserializers.** The
  context returned a new deserializer cache for every `run()`, so two untyped parsers of one
  context, or two runs of one parser, each generated every event deserializer again, although the
  documentation said the context shares them. The context now owns one cache for all its untyped
  parses, strategies and `withParallelism` views; it is emptied when it holds more than 4096
  deserializers. `UntypedJafarParser.open(path)`, which takes no context, keeps a cache per parse
- **A corrupted or truncated JFR recording is rejected with an `IOException` that says what is
  wrong with it.** The Java parser followed sizes, counts and offsets from the file without
  checking them, so a damaged recording failed with whatever the JDK threw on the way
  (`BufferUnderflowException`, `IllegalArgumentException`, `NullPointerException`,
  `NegativeArraySizeException`, a bare `RuntimeException("unexpected EOF")`), overflowed the stack
  on deeply nested metadata, or never returned: a chunk header declaring size 0 left the chunk
  loop reading the same header forever. It now checks, as the Go parser already did: the chunk
  header (enough bytes for a header, a size between the header and the bytes left, constant pool
  and metadata offsets inside the chunk), the checkpoint chain (offsets inside the chunk, no
  cycles), every count against the bytes that are left (string table, attributes, child elements,
  constant pools and their entries, arrays, string lengths), metadata nesting (64 levels) and
  inline value nesting (64 levels), and types and string indices the metadata does not declare.
  Reads past the end of the data are reported as `EOFException` ("Unexpected end of recording
  data: read of a varint at position 405 of 405"). `UntypedJafarParser.run()` and
  `TypedJafarParser.run()` still throw `IOException`; the message and the cause chain changed,
  the type did not. A metadata class without a `name` attribute is now rejected. Found by the
  nightly fuzz session; pinned by `MalformedRecordingTest` and `AdversarialOutcomeTest`
- **Deregistering a handler while `run()` is in progress** no longer fails the parse. With two or
  more handlers registered, a handler deregistering itself or another handler, or another thread
  deregistering one, made `run()` throw an `IOException` caused by a
  `ConcurrentModificationException`, in both the typed and the untyped parser. Handlers are now held
  in a copy-on-write array read once per event: the event being dispatched may still reach a
  deregistered handler, at most one per parsing thread, and no later event does. Handlers are also
  called in registration order now; the order was unspecified before
- **Registering a typed handler while `run()` is in progress**, or from two threads, wrote plain
  `HashMap`s the chunk threads were reading. The typed parser's type, factory and handler maps are
  concurrent now. Whether a handler registered mid-run receives events of that run is still
  unspecified; register before `run()`
- **The same untyped handler registered twice** occupied one slot, so closing either registration
  removed it for both. Registrations are counted: the handler is still called once per event and
  stays until every registration is closed
- **A parser and its `withParserListener` copies share their handlers.** Before, the typed copy
  shared the handler sets that existed when it was made but not later ones, and the untyped copy
  shared nothing, so a registration could not reliably deregister a handler from a copy. Now a
  handler registered or deregistered through any of them applies to all, and the handlers are
  released when the last of them is closed
- **Typed `HandlerRegistration.destroy`** called a second time, or after the parser was closed,
  threw a `NullPointerException`; it is idempotent now
- **Untyped `HandlerRegistration.destroy(wrongParser)`** removed the handler anyway unless
  assertions were enabled (then it threw an `AssertionError`); it does nothing now, as the typed
  parser already did and the Javadoc says
- **Documentation said handlers run "synchronously on the parser thread".** They run concurrently
  on the chunk parsing threads and must be thread-safe; README, Javadoc, tutorials, LIMITATIONS and
  PERFORMANCE now say so and state the ordering (file order within a chunk, none between chunks).
  The untyped examples that tested `Values.get(...) instanceof ArrayType` (never true: `Values.get`
  returns the backing array) and the `chunkInfo().convertTicks(...)` examples (no such method) are
  corrected, and the README gained a table of the Java value each JFR field type decodes to
- **The public untyped parser now honours `UntypedStrategy`** (#124). `UntypedJafarParserImpl.run()`
  always built the generic `EventStream`; the generated, strategy-aware `EventStreamGenerated`
  was reachable only from tests and benchmarks. It is now selected through an
  `UntypedEventStreamFactory` SPI (ServiceLoader) whenever `parser-codegen` is on the classpath,
  which was safe to do only after the generated path was made to match the generic one. Without
  `parser-codegen`, or with `-Djafar.untyped.generated=false`, the generic reader is used as
  before. `UntypedStrategyDispatchTest` observes which reader ran
- **Build-time handlers read inline structures and pooled strings.** Handlers generated by
  `jafar-processor` decide each field's read from the accessor's Java type, so they could not read
  `jdk.types.StackTrace.frames` (inline `StackFrame` structures in JVM recordings) or a `String`
  accessor for a pooled simple type (`Method.name` and `Class.name` as `jdk.types.Symbol`,
  `ExecutionSample.state` as `jdk.types.ThreadState`), and interfaces with such fields had to use
  runtime generation. The storage is now taken from the recording's metadata, once per metadata
  class: an inline value is read in place by the generated handler of the accessor's type, and a
  pooled simple type is resolved and unwrapped to its string. Every `jdk.ExecutionSample`'s thread,
  state and frames now match the runtime-generated handlers. A field no read handles still fails
  naming it. See [Build-Time Handler Generation](README.md#build-time-handler-generation)
- **`Control.abort()` stops the whole parse.** The abort flag was per thread, and chunks are
  parsed on parallel threads, so an abort stopped only its own chunk: on the two-chunk
  `tck-test.jfr` a handler aborting at its 5th event received 40,063 events with a multi-thread
  pool, and 6 with a one-thread pool (the next chunk delivered one event before checking the
  flag). The flag is now shared by every chunk of a run and checked at chunk start, at the
  metadata and checkpoint callbacks (so a chunk mid-way through its constant pools stops there),
  and before an event is decoded,
  in the typed parser and both untyped event streams; the untyped parser also stops calling the
  remaining handlers of an event once one aborts, as the typed parser always did. The contract,
  including the at-most-one in-flight event per other thread, is in the `Control.abort()` Javadoc
- **A failed parse says why.** Chunks are parsed on worker threads, so the cause reached the caller
  several wrappers deep, and both shells print only the outermost message: every corrupted
  recording was reported as a bare `Error occurred while parsing JFR recording`. The message now
  carries the cause, for example `Error occurred while parsing JFR recording: Constant pool
  jdk.types.Symbol, index 16778023: Unexpected string constant id: 127`. The prefix is unchanged
- **Untyped parsing decodes int arrays and stores primitive array elements unboxed (#133)**, in
  Java and Go, and the generated untyped path reads them as the generic path does
- **Constant pool gaps are reported, not silent (#143, #149, #157).** In Go, a reference to an
  entry after an unreadable one resolved to nil; it is now an event error, and a checkpoint's
  constant pool error reaches `OnError` once, not twice. In Java, a pool of a type the metadata does
  not declare fails the parse. Both parsers now check that a checkpoint's constant pools end where
  its size says (`Checkpoint at N: constant pools end at X, but the event size S says it ends at
  Y`), as the JDK does; that check exposed a `TypeSkipper` bug that skipped a `byte[]` field of a
  simple type as one byte
- **Typed parsing: build-time and runtime handlers on real recordings (#211, #214, #230, #231,
  #238, #239, #241, #243, #244, #245, #246, #251).** The referenced-type closure and pool type ids
  are resolved per chunk; a build-time factory no longer silences handlers of another interface;
  build-time handlers resolve pools and skip fields as the runtime generator does (a typed-parity
  gate now checks the two together); several accessors may read one JFR field, pooled or inline;
  an accessor may return a simple type's interface; interfaces from child class loaders are
  implemented; default methods are left alone and unreadable accessors get clear stubs; and
  `jafar-processor` emits straight-line reads for known field layouts

## [mcp/v0.30.0] - 2026-11-29

The `jfr-mcp` server. It embeds the updated shell-core and the parser 0.30.0: the JfrPath,
HdumpPath, pprof and OTLP query changes under v0.30.0 apply to `jfr_query`, `hdump_query`,
`pprof_query` and `otlp_query` as well, and the parser's under core/v0.30.0.

### Added
- **MCP tools for live streams: `jfr_stream_open`, `jfr_stream_next`, `jfr_stream_close` (#186)**
  jfr-mcp reads a running JVM's events, by `pid` on the server's machine or over `jmx`
  (`host:port`), with jfr-shell's `tail` filters. MCP has no push for tool results, so the client
  pulls: `jfr_stream_next` returns the events since the last call (up to `maxEvents`, waiting up
  to `waitMs`), or the aggregate over every matching event so far, with the drop count and
  whether the stream ended. A stream belongs to the client that opened it; a client may have 8 open, the server 32.
  The live-streaming classes (discovery, the live session, JMX attach) moved from jfr-shell to
  shell-core, and `tail` and the tools share one engine, `LiveQuery`. See
  [Live streams](doc/mcp/Tutorial.md#live-streams-jfr_stream_open-jfr_stream_next-jfr_stream_close).
- **Cross-format compare: `profile_compare` and pprof sides in `compare`** - a JFR recording or a
  pprof profile can be compared against either. The MCP tool `profile_compare` takes
  `{format: jfr|pprof, sessionId}` per side (each format numbers its sessions from 1), plus
  `sampleType`, `minDeltaPct`, `limit`, `inclusiveFrames` and `allowMixedSamplers`; `jfr_compare`
  is unchanged apart from dotted method names (see Changed). `compare` reads a pprof side when run
  from the `jafar-shell` jar, with `--sample-type`, `--baseline-sample-type`,
  `--candidate-sample-type`, `--allow-mixed-samplers` and `--list-sample-types` (a JFR side is
  listed by its bare event type, as `--event-type` takes it); misusing an option exits 2 with the
  usage. Shares come from the chosen sample type's values, the significance test from observation
  counts: the column itself when it counts samples, its producer partner (`samples/count` beside
  `cpu/nanoseconds`, `<x>-samples` beside `<x>-time`), or the summed values divided by the period
  once; allocation object counts (`alloc_objects`) are scaled estimates and never count as trials.
  With none of these nothing is called significant. Sample types named `cpu*` are CPU and `wall*`
  wall clock. With a pprof side, CPU against wall clock is refused unless allowed, allocation
  against CPU or wall always; two recordings are compared as `jfr_compare` compares them (a note,
  exit 0), by both `compare` and `profile_compare`. The default pprof sample type is the first CPU
  one, else the first, and the result says which and where its counts came from. Slashed Java names
  in a pprof profile are dotted only when the profile looks JVM-originated (a `<init>`, `<clinit>`,
  `$$Lambda` or `.java`/`.kt`/`.scala` function), so Go names such as `encoding/json.Marshal` stay
  as stored, and a trailing `:<line>` (jfr2pprof's `includeLineNumbers`) is not part of a frame's
  name. pprof records no truncation, so inclusive moves are judged with a note. The comparison is now `ProfileCompare` in
  `io.jafar.shell.core.compare`; `JfrCompare` reads recordings, `PprofProfileReader` (`pprof-shell`)
  reads profiles, and a module offers its reader through `ShellModule.profileReader()`. See
  [doc/plans/cross-format-compare.md](doc/plans/cross-format-compare.md)
- **OTLP profiles in `compare` and `profile_compare`** - an OTLP profiles file (`.otlp`) can be
  compared against a JFR recording, a pprof profile or another OTLP file: `compare` reads it from
  the `jafar-shell` jar, and `profile_compare` takes `{format: otlp, sessionId}` for a session
  `otlp_open` opened. `OtlpProfileReader` (`otlp-shell`) follows the pprof reader's rules. A file's
  sample types are its profiles' distinct `type/unit` pairs (`--list-sample-types`,
  `--sample-type`); the selected type reads every profile of that type. Counts come from a `count`
  sample type (not an allocation or lock one), one per sample timestamp, or values over the period.
  async-profiler's agent sample-type names (`perf_events` with a `perf_events/ns` period, `itimer`,
  `ctimer`, `wall`, `object_sampler`, `malloc_tracer`, `lock_tracer`) have their kinds, and its
  frame-type marks (`byte[]_[i]`, `_[k]`) are not part of a frame's name. Checked against real
  async-profiler 4.6 files (`otlp-shell/src/test/resources/real/`): one run as JFR, OTLP and pprof
  gives identical frames and counts
- **`pprof_open` reads uncompressed profiles (#128)**, detected from the file's first bytes rather
  than its name: Go writes gzip, other producers write the same protobuf uncompressed
- **The MCP guidance contract (#121)**: tool names, descriptions and schemas, prompts and resources
  are pinned in `jfr-mcp/src/test/resources/mcp-contract.json`, so a change to any of them is a
  reviewed diff

### Changed
- **`jfr_compare` calls a frame a regression only when its move is significant (#128).** A
  frame's change in share counts only when both recordings have at least 30 samples, the frame has
  at least 5 in one of them, and a two-proportion z score reaches 3; any other move has
  `direction: "inconclusive"`. Each frame row carries `significant`, and significant rows sort
  first. The result adds `sufficientSamples` and `minSamplesPerRecording`, and a recording below
  30 samples gives an `insufficient-samples` finding saying the comparison neither shows a
  regression nor rules one out
- **`jfr_compare` and `jfr-shell compare` report dotted class names** - a frame's `method` was the
  class name as the recording stores it, `java/lang/String.indexOf`; it is now
  `java.lang.String.indexOf`, so it matches the same frame read from a pprof profile. Native frames
  keep their symbol. A script that matches `method` values against slashed names must change
- **The MCP server jar drops from 38.2 MiB to 13.2 MiB.** Four cuts, all content-level (the jar
  stays self-contained for `java -jar` and the E2E harness): the heap tools depend on
  `it.unimi.dsi:fastutil-core` (the subset fastutil itself publishes — the full jar was 51% of
  the server jar); the embedded fastutil copy is then trimmed to the exact static closure of
  what the embedded code loads, derived by jdeps at build time over the runtime classpath and
  closed by actually loading every kept class and walking its hierarchy, field types and method
  signatures (first-generation trims missed the superclass and inner-class chains and
  `NoClassDefFoundError`'d in `hdump_open`/`hdump_summary`; the fixpoint derives on every build,
  so a newly referenced type cannot ship missing — the four-format E2E is the runtime net); the
  shells' jline terminal stack, which nothing the server loads references (its tools use the
  engine classes, and the `ShellModule.getCompleter` adapters are never initialized there); and
  the Maven resolver stack, which stays out of the server because the plugin install machinery
  inside `shell-core` now loads lazily — backend discovery only reads the plugin directory.
  jetty (the `--attach` SSE bridge) and the MCP SDK's jackson/reactor/schema stack remain by
  design
- **`jfr_open` counts events only with `scan=true` (#128)**: otherwise `totalEvents` is null and
  `countsNote` says how to get real counts

### Fixed
- **Docs: when a shared daemon releases a departed client's sessions.** doc/mcp/Daemon.md said a
  client's sessions close when it disconnects; they close when the next client connects, or when
  the daemon stops (the daemon learns which clients are gone only then). It now says so, and
  covers live streams too.
- **`jfr_use`'s summary called recordings healthy without grounds (#297).** `overallAssessment`
  weighed only the resources' saturation shares, which only the CPU section reports (thread-state
  blocking or container throttling, in percent). With none (a JDK recording outside a container,
  whose CPU saturation is not measured, or one without `jdk.CPULoad` whose samples are all RUNNABLE) it said `HEALTHY`,
  and the insights "system appears healthy"; and it said `HEALTHY` or `ACCEPTABLE` beside the
  bottlenecks the insights listed (memory pressure, contention, queue saturation). Any listed
  bottleneck now makes it `NEEDS_ATTENTION`, named in `summary.bottlenecks`; with no share and no
  bottleneck it is `UNKNOWN`, with a `note` pointing to each resource's utilization and assessment,
  and the insight says there is no verdict. A measured share of 0% with no bottleneck is still
  `HEALTHY`.
- **The thread-state analyses never matched a JDK recording's states (#276).** JDK recordings name
  HotSpot's thread statuses (`STATE_RUNNABLE`, `STATE_BLOCKED_ON_MONITOR_ENTER`, `STATE_SLEEPING`,
  ...), and `jfr_tsa` (and the `tsa` analysis of jfr-shell's `ask`), its thread assessments and
  `jfr_use`'s thread-state CPU fallback compared them with `RUNNABLE`, `BLOCKED`, `WAITING`, so
  nothing matched: without `jdk.CPULoad`, `jfr_use` reported 0% of samples runnable. A state is now
  named by the `Thread.State` it is (a sleep or a timed park or wait is `TIMED_WAITING`, a park or
  wait `WAITING`, a monitor enter `BLOCKED`), and so are the Datadog profiler's `CONTENDED`
  (`BLOCKED`), `PARKED` (`WAITING`) and `SLEEPING` (`TIMED_WAITING`); `jfr_tsa`'s
  `stateDistribution`, `topThreadsByState` and `stateBreakdown` keys change with them (`RUNNABLE`
  for `STATE_RUNNABLE`). HotSpot's samplers record running threads only, so a JDK recording's
  samples are all `RUNNABLE` whatever the threads did. When every sample is `RUNNABLE` the analyses
  no longer read anything into it: `jfr_tsa` adds a `stateNote`, reports each thread's assessment as
  `NOT_APPLICABLE`, emits no state pattern or problematic thread (the `jdk.JavaMonitorEnter`
  correlation still applies), and the `jfr_use` fallback reports utilization and saturation as `N/A`
  with the reason. JfrPath filters still compare the names the recording holds (#288). `jfr_use` on
  a recording that does not declare `jdk.CPULoad` at all (one not written by the JDK) failed with
  "Event type 'jdk.CPULoad' not found"; it now falls back to the thread states too (the memory and
  I/O sections still fail that way: #291).
- **`jfr-mcp --attach` waited out its handshake timeout when a reconnect's stream ended (#321).**
  If the daemon's stream ended while the bridge waited for the answer to its replayed `initialize`,
  nothing woke the wait: the client's request waited the whole timeout (10 seconds) before the bridge
  tried a new session. The wait now ends with the stream, and the retry follows at once.
- **OTLP: stacks, attributes and values of real files** - OtlpPath (`show samples`, the `otlp_*`
  MCP tools) took OTLP table indices as one-based and resolved every stack, location, function and
  attribute to the entry before it; opentelemetry-proto v1.10.0 puts each table's zero value at
  index 0 and async-profiler 4.6 writes it, so indices are absolute. A sample's value is now the sum
  of its values, or its timestamp count when it has none (`jfrconv -o otlp` writes one value per
  timestamp, or none), not its first value. The OTLP parser refuses older `v1development` layouts
  (opentelemetry-proto v1.7.0, which async-profiler 4.1 writes; v1.8.0 and v1.9.0 samples with
  attributes) instead of misreading them
- **Compare judged Go mutex and block profiles on scaled contention counts** - Go writes period 1
  for both whatever the sampling rate, and each sampled contention is already multiplied by the
  rate, so `contentions` divided by the period read as a count of samples (1,430 "samples" for 286
  sampled events at `SetMutexProfileFraction(5)`) and moves were called significant. Lock columns,
  like allocation ones, now never give counts: shares are reported, nothing is judged. Found on real
  Go 1.24 profiles, now fixtures in `pprof-shell/src/test/resources/real/`
- **async-profiler's allocation, lock and native-memory pprof columns had no sampler kind** -
  `jfrconv` (4.1) names them `allocations`, `locks` and `malloc`; read as `UNKNOWN`, an
  async-profiler allocation profile was compared against a CPU profile with a note instead of being
  refused. They are now allocation and lock kinds. The "observation counts unknown" reason and note
  no longer claim a count column or period is missing when the profile has one that does not count
  samples
- **`jfr-mcp --attach` could send the client a second response to its `initialize` (#318).** When
  the bridge reconnects after losing its session (a restarted daemon, a dropped stream) it replays
  the client's `initialize` and hides the daemon's reply. It kept one hidden id for all its
  connections and cleared it when a replay timed out, so a reply that came late, on the stream of
  the attempt that had given up, went to the client as a second response with the `initialize` id;
  read while the next attempt waited, it would have released that attempt before its own session was
  initialized. The hidden id and its wait now belong to each connection, and a timed-out attempt
  keeps hiding its late reply.
- **The jfr-mcp `leak-hunt` prompt's retained-size queries did not run (#289).** `classes` rows have
  no `retained` column, and step 3 (`classes | sortBy(retained desc) | top(20)`) failed with "Field
  'retained' is not available on classes". Step 6 joined classes `by=class` (on the `classes` root
  that names `className`, which a classes row does not have, so every `allocCount` was null) and
  then filtered on `retained > 10MB`, which returned no rows at all. Both now rank `objects |
  groupBy(className, agg=sum, value=retainedSize)`, and step 6 joins those groups `by=className` and
  keeps the classes with allocation samples. The same broken examples in the LLM language reference
  (`ask`), doc/cli/AskTutorial.md and doc/hdumppath.md are corrected.
- **jfr-mcp wrote the parser's wrappers as Java beans (#283).** `jfr_query` rows hold the untyped
  parser's `ArrayType` and `ComplexType`, which the result's Jackson mapper, and the MCP SDK for the
  structured content, wrote as beans: a stack trace's `frames` came out as `{"array": [...], "type":
  "[Ljava.lang.Object;"}` and every constant as `{"simpleType": ..., "value": ...}`. Every tool
  result is now made of plain values first: a wrapper becomes what it holds, an array becomes a
  list, map keys keep their order, and a non-finite `double` or `float` becomes `null` (Jackson
  wrote the string `"NaN"` or `"Infinity"` where a number belongs). Constants nested inside keep
  their wrapper maps (`"name": {"string": "libmPow"}`), as the cells of `show --format json` do
- **`jfr_use` memory and I/O failed on recordings that do not declare the JDK's types (#291).** A
  JfrPath query naming an event type the recording does not declare throws "Event type ... not
  found", and `jfr_use` queried `jdk.GCHeapSummary`, `jdk.GCPhasePause` and the four I/O types by
  name, so on a recording not written by the JDK the memory and I/O sections reported "Failed to
  analyze ..." instead of no data. They now query only the types the recording declares, and with no
  heap figures the memory section's `assessment` is `UNKNOWN` instead of `HEALTHY`. The CPU
  section's `jdk.CPULoad` query gets the same guard in PR #292.
- **Compare kept the hidden-class address in the form `Handler$$Lambda.0x00007fd6a823c220`** - the
  address after a dot, as `tck-test.jfr` stores hidden lambda classes, was not removed, so the same
  lambda had a different name in each run. It is now removed like the `/0x...` form
- **`jfr_use` and `jfr_diagnose` called a count "% of CPU time spent waiting or blocked" (#263).**
  `cpu.saturation.value` held the sum of the `jdk.ContainerCPUThrottling` counters
  (`"unit": "slices"`) or, without `jdk.CPULoad`, the number of samples in blocking states, and the
  insight and the finding read it as a percentage: on `test-dd.jfr` "Investigate thread blocking:
  16356.0% of CPU time spent waiting/blocked". The sum was wrong too: those counters are the
  cgroup's running totals, so throttling is the change between readings. The value is now a
  percentage (`"unit": "%"`) with `"source"` saying what it measures:
  - `"containerThrottling"`: the share of CFS periods throttled between the throttling readings
    nearest the window, which can cover more than the window (`measuredFromEpochNanos`/
    `measuredToEpochNanos`); on `test-dd.jfr` 84.3%, 506 of 600 periods over 59.9 s. Intervals
    with inconsistent counters (one decreased, more periods throttled than elapsed, or periods
    counted between two readings at the same instant) are skipped
    and counted in `intervalsSkipped`. The value is `"N/A"` for a window that ends before it
    starts, with fewer than two readable readings, when no interval covers the window, when every
    interval is skipped, or when no period elapsed.
  - `"threadStates"`: the share of samples in blocking states.

  Throttling is reported as such, with raising the container's CPU limit as the action, instead of
  sending the agent to `jfr_tsa`, and the summary's `overallAssessment` only weighs a saturation
  given in percent
- **Case-insensitive matching broke under a Turkish locale (#264).** Every `toLowerCase()` and
  `toUpperCase()` in the shipped modules used the JVM default locale, and under tr-TR `"I"`
  lower-cases to a dotless `"ı"` and `"i"` upper-cases to a dotted `"İ"`. `jfr_list_types` with
  `filter=initial` found no types (`jdk.InitialSystemProperty` became `jdk.ınitialsystemproperty`),
  and `gcroots/jni_global | count` gave 0: `JNİ_GLOBAL` names no root type, and the lookup
  swallows the error and returns no rows. All 155 calls in `*/src/main` (one of them in
  `test-recordings`) and the two `String::toLowerCase`/`toUpperCase` method references now pass
  `Locale.ROOT`, and arch rule (j) fails the build on a new case mapping without a locale
  (`doc/agents/Gates.md`)
- **`jfr_close` left the recording locked on Windows (#227).** In 0.29.0 a static cache keyed by
  metadata class (`TemporalNormalizer.NORM_CACHE`) kept the memory-mapped buffers of recordings
  that `jfr_summary` or `jfr_exceptions` had read reachable, so a closed `.jfr` stayed mapped, and
  on Windows could not be deleted, moved or overwritten, until the MCP server exited; `jcmd GC.run`
  did not help. #131 removed that cache. Three causes remained:
  - Resolving a constant-pool value after its chunk was closed (as `jfr_query` does for its result
    rows, or any caller that keeps events past `run()`) cached a slice of the file in the resolving
    thread's `ThreadLocal`, which kept the file mapped until that thread exited.
    `RecordingStream.close()` now empties every thread's cache, and a closed stream no longer
    caches.
  - A heap dump read on one thread and closed on another stayed mapped the same way: `HeapDump`
    kept each thread's view of the buffer in a `ThreadLocal` that `close()` cleared only for the
    closing thread. The MCP server runs tool calls on a pool of long-lived threads, so this was
    the usual case. `close()` now releases every thread's view.
  - A closed file stayed mapped until the next garbage collection, since the JDK unmaps a buffer
    only after one. `jfr_close` and `hdump_close` now request a collection, and so does the
    `--attach` server when it releases the sessions of clients that disconnected (which it does
    when the next client connects). The request is `System.gc()`: a full, stop-the-world
    collection with the default collector, which does nothing under `-XX:+DisableExplicitGC`.

  The buffer is not unmapped at close directly: event values resolve constant-pool entries from it
  lazily, and a read after an explicit unmap could crash the JVM
- **A closed recording could stay mapped after `jfr_close` (#279).** `CloseReleasesMappedFileTest`
  failed on CI: the file was still mapped after the collection `jfr_close` requests. It was not
  reproduced on demand (6 of 150 runs once, then 0 of 750), so the two changes below close the gaps
  found rather than a confirmed cause:
  - `StreamingChunkParser.close()` shut its chunk parsing pool down without waiting, so its worker
    threads, whose thread-locals hold the last parse's data, could outlive the call. When a parse
    failed, `close()` could return while another chunk's task was still running on the file.
    `close()` now waits up to 5 seconds in all for the pool to terminate and its threads to end,
    then interrupts the tasks still running and logs a warning for each thread still alive. An
    interrupted `close()` stops waiting and keeps the interrupt; a `close()` called from one of the
    parser's own threads (a listener) does not wait. The threads are now named
    `jafar-chunk-parser-<n>`, numbered across parsers.
  - `jfr_close`, `hdump_close` and the `--attach` server's release of disconnected clients' sessions
    request a follow-up collection 500 ms after the last close, on a daemon thread, in case a buffer
    was still briefly held while the first collection ran. It is requested on every close (closes
    within 500 ms of each other share one): there is no portable way to ask the JVM whether the file
    is still mapped
- **Numbers in tool payloads, reports and shell output followed the JVM default locale (#224).**
  On a ru-RU or de-DE host `jfr_summary` returned `"pct": "66,6%"` and `"topMethod": "... (34,9%)"`,
  `jfr_use` `"Heap 6,3% full after GC"` and `hdump_summary` `"heapSize": "8,9 MB"`, next to JSON
  numbers written with a dot, so a client parsing the strings failed or misread them. Every
  `String.format`, `formatted` and `printf` in the shipped modules now passes `Locale.ROOT`, and so
  does every fixed `DateTimeFormatter.ofPattern`. A `timerange(format=...)`/`asDateTime(format=...)`
  pattern is formatted in `Locale.US` on every machine: with `MMM` or `EEE` it printed "Aug." and
  "Di." under de-DE and Cyrillic names under ru-RU. Output is unchanged on an en-US machine; other
  English locales now get the US conventions too (`PM` rather than `pm`/`p.m.`, US week numbering
  for `w`/`W`/`Y`/`e`/`c`, US zone abbreviations). The time zone is still the machine's. Under a
  locale with non-ASCII digits (ar-EG, fa-IR, ...) jafar-processor's `%d` template generated
  `requireStorage(metadata, metaField, ٠, ...)`, which does not compile; it now writes ASCII
  digits. Arch rule (j) fails the build on a new default-locale call (`doc/agents/Gates.md`)
- **`jfr_compare` and `jfr-shell compare` treated a JVM-generated frame as a different frame in
  each recording.** Hidden classes carry a per-run address (`LambdaForm$MH/0x00007f2e141a1000`) and
  lambda classes a per-run number (`Foo$$Lambda$14`), so every such frame read as gone from one
  recording and new in the other: in a comparison of two JVM runs they took the top four
  inclusive rows at about 99 points each. Both parts are now left out of frame names, so the same
  frame keeps one name; lambdas of one class that differ only in them become one frame. So are
  javac's per-compilation numbers in synthetic accessors (`access$300`, for code compiled for Java
  8) and lambda bodies (`lambda$main$0`): between two builds of #250 the same accessor was
  `access$400` and then `access$300`, and read as -53 and +57 points
- **`jfr_tsa` put every execution sample under one thread named "unknown"** (#222). It read the
  thread from `eventThread`, which `jdk.ExecutionSample` and `jdk.NativeMethodSample` do not have;
  they carry `sampledThread`. Per-thread profiles, `totalThreads` and the active-thread count of
  `jfr_use` now follow the sampled thread, and events without `sampledThread` (such as
  `jdk.JavaMonitorEnter` in the blocking correlation) still use `eventThread`. `jfr_diagnose`
  merges `jfr_tsa`, so it was affected too
- **Stack profiles named a sample's thread differently from `jfr_tsa`.** They read `eventThread`
  before `sampledThread` and the OS name before the Java name; both now use the same rule
- **The time window of `jfr_use` and `jfr_tsa` selected nothing.** `startTime` and `endTime` are
  nanoseconds from the recording's start, and were compared with event start times, which are
  nanoseconds since the epoch, without converting: a `startTime` excluded nothing and an `endTime`
  excluded every event. They are now added to the recording's start. An epoch-nanosecond value,
  as in an event's `startTime`, is accepted too, and the result's `timeWindow` reports
  `recordingStartEpochNanos`, `startTimeEpochNanos` and `endTimeEpochNanos`, so the reading is
  visible
- **MCP server no longer loses a response when two are sent at once.** The stdio transport emitted
  into its Reactor sinks from whichever thread finished a request, and a sink accepts only one
  producer at a time: a concurrent emit failed with `FAIL_NON_SERIALIZED`, was logged as "Failed
  to enqueue message", and the response was dropped. The client then waited for its timeout.
  Two tool calls in flight together were enough to trigger it. Emission into both sinks is now
  serialized, so every response is written
- **`jfr-mcp --attach` failed a request it was redelivering after a dropped session (#153).** When
  the daemon dropped the session, the bridge could fail the client's next request while it was
  still being retried on a new session; it is now left to that retry

## [0.11.0 to 0.29.0]

Changes released in 0.11.0 through 0.29.0, which were cut without a section of their own.

### Added
- **`ask` — an LLM inside the shell** (`llm-anthropic` and `llm-openai` modules,
  `io.jafar.shell.core.llm` in `shell-core`)
  - `ask <question>` — shortcut `?`, word aliases `analyze` and `investigate` — runs several
    queries, reads each result and concludes; `as-query <question>` is the one-shot form, which
    turns a question into a single query, **prints it**, and runs it. `explain` describes the last
    result; `llm status` and `llm cost` cover setup and cost. Every verb takes `--dry-run` to print
    what would be sent without sending it
  - Wired into `jfr-shell` (JFR recordings) and the unified `jafar-shell`, which is the entry point
    that opens all four formats — they use whichever language the current session needs:
    JfrPath, HdumpPath, or the shared pprof/OTLP samples grammar
  - **Three backends, no privileged provider**: `anthropic` (Anthropic Java SDK), `openai` and
    `ollama` (OpenAI chat-completions over the JDK HTTP client, no provider SDK). `llm.backend`
    selects one; `auto` takes the first that reports ready. Each supplies its own default model, so
    there is no cross-provider default to get wrong
  - **`llm.base-url` reaches anything that speaks the same protocol** — vLLM, LM Studio, Groq,
    Together, OpenRouter, Ollama Cloud — without new code. A loopback endpoint is probed with
    `GET /models` so `llm status` says "reachable" or "cannot reach" instead of hanging later
  - **A local model means nothing leaves the machine.** `set llm.backend = ollama` and the question,
    the type names and the result rows all stay on loopback — the configuration for recordings you
    did not produce, and for environments where a hosted call is not allowed
  - **Both Anthropic authentication modes come from the SDK**: `ANTHROPIC_API_KEY`, or a keyless
    OAuth profile written by `ant auth login`. Jafar adds no auth code, only diagnostics — the SDK
    does not fail fast when credentials are missing, so `llm status` reports which source wins and
    catches the three traps (a stale key shadowing a profile, an empty-but-set key, both credentials
    at once). The OpenAI-compatible backends send no `Authorization` header at all when there is no
    key, because an empty bearer breaks several local servers
  - **The output ceiling adapts to reasoning models.** `llm.max-tokens` stays at 2048 — the size of
    an answer, and the cap on a runaway — but a model that reasons before answering spends that
    budget thinking, hits the ceiling mid-thought and returns no query, billing the full amount for
    nothing. When a reply stops on its token limit without a query, the shell raises the ceiling to
    16384, says so, retries, and remembers it for that model for the session. The trigger is the
    reply's stop reason rather than a list of model names. A ceiling you set yourself is never
    lowered
  - **A failure to find a query now says why.** Both backends read `finish_reason` and nothing
    consumed it, so a reply truncated mid-thought reported only "No query could be extracted from
    the model's reply" — with the token count that would have explained it sitting in the same
    output
  - **A generated query is validated before it runs**: parsed with the same parser that would
    execute it, and on rejection the parser's own error goes back to the model with a request to
    correct itself (`llm.max-retries`, default 1, capped at 3). `ask` prints the correction count
    with the token usage. This is what makes a small local model usable for the job
  - **`ask` no longer offers event types that hold no events.** JFR metadata declares every type the
    JVM registered, so a recording produced with an agent that ships its own sampler lists an empty
    `jdk.ExecutionSample` beside a vendor type carrying thousands of events — and a model told only
    the names picks the one it recognises and queries nothing. Events are now counted once per
    recording, cached across sessions under `$XDG_CACHE_HOME/jafar/event-counts` (keyed on path,
    size and modification time), and types with no events are collapsed into a single line the
    model is told not to query. The prompt also states that a type's package says nothing about its
    relevance. `llm.count-events = false` skips the pass
  - **`ask` tells the model what each event type is for.** A recording documents itself — JFR puts
    `@Label` and `@Description` on event classes — and that text is now sent with the type list, so
    a type is chosen on meaning rather than on a name that shares a word with the question. It sits
    in the cached prompt prefix, being fixed per recording, and stays inside the recording-data
    fence: a custom type is labelled by whoever produced the recording. Event counts are not
    included, because computing them means scanning the recording and `ask` is deliberately
    independent of recording size
  - **`analyze` runs the analyses, not just queries.** `ANALYSIS: diagnose` (also `use`, `tsa`,
    `summary`, `hotmethods`, `exceptions`) reaches the same implementations the MCP server exposes,
    so the model gets the USE and TSA passes, the thresholds and the capability gaps instead of
    rebuilding that judgement out of queries
  - **Fixed: the untyped parser's string wrapper was being redacted wholesale.** A string constant
    arrives as `{string=[B}`, and `string` is in the default redact list — so every wrapped
    constant reaching the model was replaced, class names and group-by keys included, while the
    redaction looked like it was working. The wrapper is now unwrapped before the decision, which is
    taken on the real field name; a wrapped value under a genuinely redacted field is still redacted
  - **`ask <question>` — an investigation, not a translation.** `as-query` turns a question into
    one query; `ask` runs several, reads each result and decides what to look at next, then
    concludes. Every query is printed as it runs, with the rows it returned underneath — the same
    rows the model was given, capped at `llm.max-rows` — and the sequence is written to a
    re-runnable `.jfrs` transcript, so a conclusion produced by a model leaves behind evidence a
    human can check. A following `explain` describes the last result it looked at. Bounded by
    `llm.max-steps` (6) and `llm.max-total-tokens` (200000); rows are redacted and truncated on
    every step, and `llm.confirm` turns it off, since a loop cannot show a query it has not decided
    on yet. It speaks the same line-prefixed text protocol as `as-query` rather than a provider's
    tool-calling API, so it works on every backend including a small local model
  - **`Finding` moved from `jfr-mcp` to `shell-core`** (`io.jafar.shell.core.findings`), so the
    shell and the MCP server share one output shape and a shell investigation can merge with an
    MCP one
  - **The model asks what fields a type has instead of guessing.** JFR is self-describing, so an
    event's fields are whatever the recording declares — unknowable from the type name, and for a
    custom event unknowable at all. A reply may be `FIELDS: <types>`, answered with those types'
    fields and the types those fields lead to, so `sampledThread/javaName` is read rather than
    invented. One extra round trip and ~1,200 characters, against ~9,800 tokens to send every
    type's fields up front. Capped at 8 types and one round
  - **The model never sees raw events.** It composes a query and the shell runs it, so a 900 MB
    recording costs the same as a 2 MB one. The query-language reference is the cacheable prompt
    prefix
  - **Egress control**: result rows are redacted by field name before leaving the process (paths,
    addresses, hosts, messages, string values), truncated to `llm.max-rows`, and `--dry-run` on
    either verb prints the exact bytes a real call would send without sending them
  - **Recording content is treated as untrusted input**: thread names, exception messages and heap
    string values are attacker-controllable when the recording came from a third party, so they are
    fenced in explicit data markers and the tool surface is read-only
  - Optional at runtime: the SPI is in `shell-core` with no new dependencies and backends are
    discovered via `ServiceLoader`, so a build without `llm-anthropic` and `llm-openai` carries no
    provider dependency at all and every other command is unchanged
  - Settings via `set`: `llm.enabled`, `llm.backend`, `llm.model`, `llm.base-url`, `llm.api-key`,
    `llm.max-tokens`, `llm.max-rows`, `llm.max-retries`, `llm.timeout`, `llm.confirm`, `llm.redact`,
    `llm.redact-fields`. `set` had to learn about them: it rejected every dotted name, since
    `${a.b}` means field access in an expression, so `set llm.backend = ollama` answered
    *"Invalid variable name"*. A setting's value is now stored as literal text rather than
    evaluated — a bare word was being read as a query (*"Unknown root: ollama"*) and a bare
    integer coerced to a double, so `set llm.max-rows = 20` stored `20.0` and silently fell back
    to the default. A name starting with `llm.` that is not a setting is reported as a typo with
    the real names listed
  - **A settings file**, `~/.config/jafar/llm.properties` (also `$JAFAR_LLM_CONFIG` or
    `$XDG_CONFIG_HOME/jafar/`), using the same key names `set` uses. An environment variable is a
    poor home for a long-lived credential — every child process inherits it, it appears in crash
    dumps and CI logs, and exporting it inline puts it in shell history. `llm status` names the
    file, warns when it is readable by anyone else, and reports which layer each setting came
    from, so a stale environment variable shadowing the file is visible rather than baffling.
    `llm.api-key` now reaches the Anthropic backend too — it previously worked only for the
    OpenAI-compatible ones, because that backend asked the SDK alone, so a key sitting in the
    settings file produced "No credentials found". A configured key takes precedence over
    `ANTHROPIC_API_KEY`, which may be left over from something else in the same terminal
  - **Tab completion and help**: `ask`, `as-query`, `explain` and `llm` complete as commands in
    both shells, `llm` completes its subcommands, `set llm.` completes every setting with
    descriptions, `help` lists them as subjects (including in the interactive shell's own `help`,
    which listed none of them), and `help ask` carries worked examples. A test reads
    `LlmConfig.java` and fails if a setting it reads is not offered, so the list cannot drift
  - Docs: [LlmSetup](doc/cli/LlmSetup.md), [AskTutorial](doc/cli/AskTutorial.md),
    [LlmPrivacy](doc/cli/LlmPrivacy.md), [WhenToUseWhich](doc/mcp/WhenToUseWhich.md), and
    [the handoff](doc/plans/llm-in-the-shell-handoff.md) describing the seams left for an agentic
    mode
  - `jafar-shell` has no `set` command yet, so settings there come from `JAFAR_LLM_*` environment
    variables. The whole path — including the correction loop — is verified in both built shells
    against a real recording and a real local HTTP server, but no hosted provider has been called
    from this repository; see the handoff, section 6
- **`jafar-perf` Claude Code plugin** - methodology layer over the MCP server, published from
  [btraceio/jafar-perf-box](https://github.com/btraceio/jafar-perf-box)
  - Nine skills: `triage`, `cpu`, `latency`, `gc`, `memory-leak`, `heap-diff`, `compare`, `jfrpath`, `report`
  - Seven agents: `perf-lead` coordinator, `perf-engineer`, and five specialists with narrow tool allowlists
  - Bundles `.mcp.json`, so installing the plugin registers the MCP server too
  - Kept in its own repository because `/plugin marketplace add` clones the marketplace repository:
    the plugin is 160 KB of Markdown and this repository is ~18 MB, 9.6 MB of it binary JFR test
    recordings
- **`jfr_compare` MCP tool** - compares a candidate recording against a baseline
  - Event counts normalised to per-second rates using each recording's own observed span; stack frames
    compared as a share of that recording's samples, so different sampling intervals stay comparable
  - Reports a `comparability` block (different profiler event types, durations differing by more than
    3x, low sample counts) rather than silently producing a plausible-looking number
  - Changes below a configurable noise floor (`minDeltaPct`, default 1.0 percentage points) are withheld
- **Unified findings model** (`io.jafar.mcp.findings.Finding`) - `jfr_diagnose`, `jfr_use`, `jfr_tsa`,
  `jfr_compare`, `pprof_use`, `otlp_use` and `hdump_report` now all return a `findings` array with a
  stable `id`, `severity`, `category`, `title`, `evidence`, `action` and follow-up `query`. Findings from
  different tools de-duplicate and merge (`Findings.merge`). Findings derived from heuristics — the
  keyword-inferred thread states in the pprof and OTLP tools — record `heuristic=true`.
- **MCP prompts and resources** - the server now advertises both capabilities
  - Prompts: `triage`, `compare`, `leak-hunt`, `latency` (surfaced as `/mcp__jafar__<name>` in Claude Code)
  - Resources: `jafar://sessions`, `jafar://help/jfrpath`, `jafar://help/hdumppath`, `jafar://help/tools`
- **JfrPath duration unit suffixes** - `ns`, `us`, `ms`, `s` in numeric literals, converting to
  nanoseconds (`events/jdk.GCPhasePause[duration>10ms]`). These were already documented in the MCP
  `jfr_help` output and in `doc/mcp/Tutorial.md`, but the parser rejected them. No minute suffix: `m`
  already means mebibytes. Size suffixes are unchanged.

### Changed
- **Release versioning is tag-derived** — the project version comes from git tags
  (`gradle/version-from-tag.gradle`), not from a number baked into `build.gradle`. A build exactly
  on `vX.Y.Z` reports `X.Y.Z`; any other build reports `<newest vX.Y.Z tag>-SNAPSHOT`. Releasing
  means cutting a tag; the manual version bumps in `build.gradle`,
  `jafar-gradle-plugin/build.gradle`, the post-release SNAPSHOT bump and the pre-tag
  `jfr-shell-plugins.json` edit are all gone — the release workflow commits the plugin catalog
  update to `main` itself
- **`jfr_diagnose` runs the analyses it previously only recommended** - it now executes the USE and TSA
  passes in-process and merges their findings. New `depth` parameter (`quick` skips both). The response
  keeps `recommendations` and moves the old human-readable strings to `headlines`; `findings` is now the
  structured array, matching `hdump_report`. New `capabilityGaps` lists what the recording cannot answer
  (for example allocation profiling not enabled), stated separately from findings.
- **`JfrQueryEvaluator` moved from `jfr-shell` to `shell-core`** (same package and FQN, no import changes)
  so that consumers without the interactive CLI can evaluate JfrPath against a JFR session.
- **`AGENTS.md` is now an entry point rather than a manual.** It was 544 lines, of which one section
  was 241; the areas it covered now live in `doc/agents/` and it links to them. New
  `doc/agents/Verification.md` records how to know a change works in this repository — eight rules,
  each with the case file that produced it, drawn from bugs that shipped or nearly shipped while
  their tests were green.
- **Modular structure / API-SPI separation** for the pprof and HPROF format support
  - Heap dump analysis operations (dominator tree, retained sizes, class-instances index)
    promoted to the `io.jafar.hdump.api.HeapDump` interface; `hdump-shell` no longer
    references `io.jafar.hdump.impl` classes
  - Protobuf wire-format decoding (`ProtoUtil`) moved from `shell-core` to `parser-core`
    (`io.jafar.utils`), removing the parser-on-shell dependency for pprof/OTLP readers
- **Backend plugin versioning** - Plugins now follow main project version
  - `jfr-shell-jdk` and `jfr-shell-jafar` sync with main project version
  - API compatibility enforced via japicmp for breaking change detection

### Fixed
- **`groupBy` on a field the event type does not have returned zero rows and no complaint.** An
  empty result reads exactly like "this recording has no such events", so the reader moves on
  rather than fixing the name. It now counts the events the key was offered and, when none of them
  yielded a key, names the key, the count and the fields the type does have:
  `groupBy: key 'gcType' matched nothing in 218 events of jdk.GarbageCollection. Available:
  [cause, duration, eventThread, gcId, longestPause, name, startTime, sumOfPauses]`. A group-by
  over a type with no events at all is still an empty result, so nothing that returns rows today
  can start failing
- **`sortBy(value)` and `top(n, by=value)` now read the aggregate column of a `groupBy` result.**
  `groupBy` names its output `key` and the aggregate after the function, so
  `groupBy(name, agg=sum, value=sumOfPauses) | sortBy(value)` was rejected with
  `field 'value' not found. Available: [sum, key]` — even though `groupBy`'s own `sortBy=`
  argument already spells that column `value`. `top` had the same gap and failed silently instead:
  an unresolved path yields null for every row, so the sort kept the input order and returned the
  first n rows as the top n. Both `top(10, by=value)` examples in the model-facing language
  reference were affected. The alias applies only where there is no real column of that name, so a
  recording's own `value` field is never shadowed
- **The MCP server reported the wrong version in its handshake.** `serverInfo.version` was a
  literal `"0.10.0"` that was never updated, so every release from 0.10.0 onwards - 0.26.2
  included - told clients it was 0.10.0, and anything gating on it was misled. The version is now
  read from the jar manifest (`Implementation-Version`, added to the shadow jar), which cannot go
  stale; outside a jar it reports `unknown` rather than a number that might be wrong
- `JfrQueryEvaluator.evaluate` now accepts a raw query string as well as a parsed
  `JfrPath.Query`, matching what the `QueryEvaluator` interface documents and what the Hdump, pprof
  and OTLP evaluators already did. It previously threw `Expected JfrPath.Query`, so a caller holding
  only the query text had to know which implementation it had
- **Heap-to-JFR correlation now works over MCP** - `hdump_query` was passed a bare `SessionResolver`, so
  `join(session=..., root="jdk.ObjectAllocationSample", by=class)` failed with "Cross-type join requires a
  CrossSessionContext" and the correlation was reachable only from `jafar-shell`. The server now supplies
  an `McpCrossSessionContext` spanning the heap and JFR registries.
- **Allocation correlation produced only null columns** - `AllocationAggregator` read
  `objectClass.name` as a plain string, but the untyped parser wraps string constants
  (`{objectClass: {name: {value: {string: "[B"}}}}`), so every real recording aggregated to an empty
  map and the heap-to-JFR join filled `allocCount`, `allocWeight`, `allocRate`, `topAllocSite` and
  `survivalRatio` with nulls for every class. Allocation-site extraction had the same problem with
  wrapped frame and type names. Verified end to end against a real recording and heap dump:
  `byte[]` now correlates to 3494 allocation samples with `topAllocSite` resolved. The existing
  tests missed this because they all fed a flattened `objectClass.name` string shape the parser
  never emits; regression tests now cover the real shape.
- **`by=class` was wrong in the documented cross-type join examples** - on the `classes` root the
  join key field is `name` (`by=class` applies to the `objects` root), so the documented queries
  silently matched nothing. The examples now let the key be inferred.
- **Documentation understated the MCP server** - `jfr-mcp/README.md` and `doc/mcp/Tutorial.md` listed 13
  JFR-only tools; the server registers 37 across JFR, HPROF, pprof and OTLP. `AGENTS.md` omitted the
  `hdump_*` family.
- **go-parser module** - Pure Go port of the untyped JFR parser (`github.com/btraceio/jafar/go-parser`)
  - Standalone Go module in `go-parser/`, kept out of the Gradle build; no external dependencies
  - Same value model as the Java untyped API: events as `map[string]any`, lazy per-chunk
    constant-pool resolution, `@Timestamp`/`@Timespan` tick normalisation
  - Parser only - no JfrPath, no shell, no CLI; the typed API is not ported
  - Benchmark suite mirroring the JMH untyped-parser workloads, plus the constant-pool
    resolution axis those do not isolate
  - Allocation work: memoised deep constant-pool resolution, metadata decoded straight into
    its target objects instead of an intermediate element tree, block-allocated constant-pool
    references, and an opt-in `Options.ReuseValues` that recycles the objects an event decodes
    into (93% fewer bytes and 1.76x faster on the reference recording), and a per-chunk
    decoded-string cache (Jafar's `CachedStringParser`, widened to a small table)
  - Benchmarks discover whatever recordings are present, including the larger ones
    `./get_resources.sh` downloads, and pick their workload event types per recording
  - Released as `go get github.com/btraceio/jafar/go-parser@vX.Y.Z`, versioned in step with the
    Java artifacts; the release workflow creates the `go-parser/vX.Y.Z` tag a subdirectory module
    needs, validating the module before tagging since a Go module version is immutable once
    published
- **pprof-parser module** - Standalone pprof profile parser extracted from `pprof-shell`
  - Public API in `io.jafar.pprof.api` (`PprofParser`, `PprofProfile`); wire decoding in `io.jafar.pprof.internal`
  - `pprof-shell`, `jfr-mcp`, and `jfr2pprof` now consume the parser API instead of shell internals
- **otlp-parser module** - Standalone OTLP profiling parser extracted from `otlp-shell`
  - Public API in `io.jafar.otlp.api` (`OtlpParser`, `OtlpProfile`); wire decoding in `io.jafar.otlp.internal`
- **CI dependency resolution** - `jfr-shell` now depends on the released `dev.tamboui:*:0.2.0`
  instead of the expired `0.2.0-SNAPSHOT`, which is no longer resolvable from any snapshot repository
- **jfr-mcp publishing** - Fixed Maven Central artifact to use shadowJar
  - Added mavenPublishing configuration to publish fat JAR as main artifact
  - jfr-mcp now includes all dependencies and proper Main-Class manifest
- **JBang catalog update** - Fixed workflow to preserve dev/snapshot entries
  - Changed from sed global replacement to jq precise JSON updates
  - `jfr-mcp` alias updated to releases, `jfr-mcp-dev` stays on SNAPSHOT
  - `jafar-shell-latest` alias updated to releases, `jafar-shell` stays on java file

## [0.10.0] - 2026-02-14

### Added
- **JFR Shell backend plugin system** - Extensible architecture for custom JFR backends (#48)
  - Plugin discovery and loading with version management
  - Plugin-specific backends with configurable settings
  - Remote plugin registry support with fallback to local registry
  - Command-line plugin management (`--plugin`, `--list-plugins`)
  - Comprehensive plugin API for third-party extensions
- **MCP server for AI-assisted JFR analysis** - Model Context Protocol server integration (#53, #54)
  - Natural language queries for JFR analysis
  - JfrPath query generation and execution
  - Session management with multiple concurrent recordings
  - Built-in diagnostic tools (USE method, TSA, flamegraphs, hotmethods)
  - Integration with Claude and other AI assistants
  - Comprehensive documentation and tutorials
- **Advanced map operations** - Enhanced variable system with map support (#38, #39)
  - `toMap()` function for converting lists to maps
  - `merge()` function for combining maps
  - Map variable support with nested operations
- **Time range support** - Query filtering by time ranges (#46)
  - Time range syntax for filtering events by timestamp
  - Duration-based queries
- **Comprehensive test coverage** - Extensive JFR Shell testing (#45)
  - Unit tests for shell commands and operations
  - Integration tests for complex workflows
  - Fuzzy testing for robustness (#46)

### Changed
- **JFR Shell completion system** - Major improvements to code completion (#47)
  - Context-aware completion for JfrPath queries
  - Field name completion from metadata
  - Function and operator suggestions
  - File path completion
- **Syntax highlighting** - Enhanced visual feedback in shell (#46)
  - Keyword highlighting
  - String and number coloring
  - Operator and function highlighting
- **Documentation restructure** - Organized documentation by component (#54)
  - Separate directories for parser, CLI, MCP, JBang
  - Improved navigation and discoverability
  - PascalCase naming convention for all docs

### Fixed
- **Array iteration** - Fixed array handling in JfrPath queries (#42)
- **Conditional flow** - Corrected parameter handling in shell conditionals (#43)
- **CI workflows** - Fixed protected branch handling and catalog updates (#49)
- **Plugin registry tests** - Prevented remote registry fetches during testing (#50, #51)

## [0.6.0] - 2026-01-04

### Added
- **Expression support in select()** - Computed field expressions with arithmetic, string operations, and functions (#37)
  - Arithmetic operators: `+`, `-`, `*`, `/`
  - String concatenation: `+`
  - String templates: `"${field} text ${expr}"` for cleaner string interpolation
  - Built-in functions: `if()`, `upper()`, `lower()`, `substring()`, `length()`, `coalesce()`
  - Expression AST with BinExpr, FuncExpr, FieldRef, Literal, StringTemplate
  - Examples: `select(bytes / 1024 as kb)`, `select("${path} (${bytes} bytes)" as info)`
- **Multi-event type queries** - Query multiple event types simultaneously (#37)
  - Pipe-separated syntax: `events/(Type1|Type2|Type3)`
  - Works with all query operations (filters, aggregations, select)
  - Tab completion for multiple event types
  - Examples: `events/(jdk.FileRead|jdk.FileWrite) | count()`
- **CSV output format** - Export-friendly format with session-level setting (#37)
  - `set output csv` to set CSV as default format
  - CSV format with proper escaping and quoting
  - Override per-query with `--format` flag
- **Nested field projection** - Better handling of nested fields in select() (#37)
  - Nested fields preserve parent structure in output
  - Leaf segment used as column name for flat projections
  - Tab completion for nested fields in select()

### Changed
- **JFR Shell UX improvements** - Various completion and pager fixes (#37)
  - Fixed completion for `decorateByTime()` and `decorateByKey()` functions
  - Fixed script command hanging on pager prompts
  - Added filesystem completion for `record start` command
  - Added type IDs to metadata views

## [0.5.0] - 2026-01-03

### Added
- **JFR Shell scripting support** - Full scripting capabilities for automated JFR analysis (#34)
  - Variable system with type inference (numbers, strings, lists, maps, booleans, null)
  - Conditional execution (`if/elif/else/endif`) with boolean expressions and nested conditions
  - Command recording (`record/endrecord`) for creating reusable command sequences
  - Script execution with `.jfrs` files and embedded example scripts
  - Variable substitution using `$variable` or `${variable}` syntax
  - Non-interactive mode enhancements for scripting and CI integration
  - Example scripts: `basic-analysis.jfrs`, `gc-analysis.jfrs`, `thread-profiling.jfrs`
  - Comprehensive scripting documentation and tutorials

### Changed
- **JfrPath completion** - Enhanced completion for scripting variables and control flow
- **Shell state management** - Added variable store and conditional state tracking

## [0.4.0] - 2025-12-28

### Added
- **Build-time handler generation** - New annotation processor for compile-time handler generation as alternative to runtime bytecode generation (#33)
  - 85% allocation reduction with equivalent throughput
  - ServiceLoader auto-discovery of generated factories
  - Thread-local caching for reduced allocations
  - Backward compatible with runtime generation fallback
  - New `jafar-processor` module with annotation processor
  - New `HandlerFactory<T>` interface for factory pattern
- **Event decoration query language** - JFR Shell now supports joining and correlating events (#32)
  - `decorateByTime()` for temporal event joins on same thread
  - `decorateByKey()` for correlation by matching keys
  - Decorator fields accessible via `$decorator.` prefix
  - Memory-efficient lazy evaluation

### Changed
- **JFR Shell completion framework redesign** - Reduced ShellCompleter from 1300+ lines to ~220 lines using Strategy pattern (#32)
  - 12 specialized completers for different contexts
  - Centralized CompletionContextAnalyzer for testable context detection
  - MetadataService with caching for metadata lookups
  - Support for chunk IDs, metadata subprops, nested filter paths
  - 41 comprehensive completion tests

### Fixed
- **Metadata search** - Improved error reporting for metadata scan failures
- **Tilde expansion** - Fixed path expansion for user home directory

## [0.3.12] - 2025-12-17

### Changed
- **JBang Java requirement** - Updated to require Java 25+ to match jafar-shell compilation target

## [0.3.11] - 2025-12-17

### Changed
- **Removed JitPack publishing** - All artifacts now published exclusively to Maven Central and GitHub Packages
- **Artifact naming consistency** - Renamed `jfr-shell` to `jafar-shell` for consistency with other artifacts
- **JBang catalog improvements** - Updated to use Maven Central instead of JitPack, automatic updates on release

## [0.3.10] - 2025-12-17

### Changed
- **Publishing system migration** - Switched from legacy OSSRH (nexus-publish plugin) to new Sonatype Central Portal (vanniktech maven-publish plugin)
- **Automatic signing** - All artifacts are now automatically signed with GPG
- **Complete POM metadata** - All publications now include required Maven Central metadata (license, developers, SCM)

## [0.3.9] - 2025-12-17

### Fixed
- **Maven Central compliance** - Added sources and javadoc JARs to jfr-shell (required for Maven Central validation)
- **Sonatype publishing** - Fixed close and release to run in same Gradle invocation

## [0.3.8] - 2025-12-17

### Fixed
- **Sonatype publishing** - Added automatic close and release of staging repositories to Maven Central

## [0.3.7] - 2025-12-17

### Changed
- **JFR Shell publishing** - Now published to Maven Central (io.btrace:jfr-shell) for public JBang access
- **JFR Shell groupId** - Changed from io.jafar to io.btrace to match other artifacts and enable Sonatype publishing
- **JBang catalog** - Updated to use Maven Central coordinates (io.btrace:jfr-shell)

## [0.3.6] - 2025-12-17

### Added
- **Automated release workflow** - Complete CI/CD pipeline for publishing releases (#32)
  - Single-command release process triggered by version tags
  - Automatic publishing to Maven Central, GitHub Packages, and JitPack
  - Automatic JBang catalog updates
  - GitHub Release creation with changelog extraction

### Changed
- **Gradle toolchain auto-provisioning** - Added Foojay resolver for automatic JDK downloads
  - Fixes JitPack builds requiring multiple Java versions
  - Enables seamless multi-module builds with different Java requirements

### Fixed
- **GitHub Packages publishing** - Use specific publication task to avoid Sonatype credential conflicts
- **CI workflow separation** - Snapshot publishing (main branch) now separate from release publishing (tags)

## [0.3.0] - 2024-12-16

### Added
- **JFR Shell** - New interactive CLI tool for exploring and analyzing JFR recordings with JfrPath query language (#31)
  - JfrPath query language for navigating events, metadata, chunks, and constant pools
  - Tab completion, command history, and multi-session management
  - Aggregations (groupBy, top, sum, stats) and filtering with boolean expressions
  - Non-interactive mode for scripting and CI integration
  - JBang distribution support for easy installation
  - Standalone jlink distribution with bundled JRE
- **Comprehensive tutorials** - Added detailed tutorials for Typed API, Untyped API, and JFR Shell (#31)
- **Demo applications** - Added DatadogProfilerDemo showcasing both typed and untyped API usage patterns (#31)
- **JBang publishing workflow** - Automated GitHub Actions workflow for publishing to JitPack (#31)

### Changed
- **TypeGenerator naming convention** - Generated type interfaces now include the full namespace to prevent collisions. For example, `jdk.ExecutionSample` generates `JFRJdkExecutionSample` and `datadog.ExecutionSample` generates `JFRDatadogExecutionSample`. This ensures distinct interfaces when multiple events share the same simple name across different namespaces (#30)

### Fixed
- **Circular type resolution in TypeGenerator** - Fixed infinite recursion when generating types with circular references (#29)
- **Irregular attribute names** - Fixed handling of field names containing dots (e.g., `_dd.trace.operation`) by sanitizing them to valid Java identifiers (#29)
- **Type filters in Java 21 TypeGenerator** - Added support for event type filters in Java 21 version of TypeGenerator (#29)
- **Simple type constant resolution** - Fixed resolution of simple type constants in untyped parser's constant pool accessor (#29)
- **String type skipping** - Fixed type skipping for strings and simple types in constant pools (#29)

## [0.2.0] - 2024-12-14

### Added
- **Iterator-style API** - New `ParsingContext.iterateEvents()` method for streaming JFR events without loading entire file into memory (#25)
- **Metadata fingerprinting** - Handler class reuse across parsing sessions with same metadata fingerprint for improved performance (#26)

### Changed
- **Multi-tier untyped parser optimization** - Adaptive strategy system automatically switches between optimized and generic parsers based on event complexity (#27)

### Fixed
- **Typed parser simple type unwrapping** - Fixed null values for simple types like `jdk.types.Symbol` by implementing transitive closure for type filtering (#28)

## [0.1.0] - 2024-12-04

### Added
- **Core typed parser API** - Define Java interfaces annotated with `@JfrType` and `@JfrField` for type-safe JFR event parsing
- **Core untyped parser API** - Parse JFR events as `Map<String, Object>` without pre-defining interfaces
- **Multi-Release JAR support** - Single JAR optimized for Java 8, 9, 13, and 21 runtimes
- **Dual constant pool access** - Access both resolved values and raw CP indices for the same field via `@JfrField(raw = true)`
- **Chunk-based parallel processing** - Parse large JFR files efficiently using multi-threaded chunk processing (#5)
- **Control API** - Abort parsing early, access chunk metadata, and query stream position from event handlers
- **ParsingContext reuse** - Reuse parsing context across multiple files for improved performance
- **Gradle plugin** - Automatically generate JFR type interfaces from JFR recordings (`io.jafar.jafar-gradle-plugin`)
- **Scrubbing tool** - Redact sensitive field values from JFR recordings
- **JMH benchmarks** - Performance benchmarking infrastructure for parser optimization
- **CI/CD pipeline** - GitHub Actions workflows testing on JDK 8 and 21
- **Synthetic test generation** - Generate JFR test files programmatically for edge case validation
- **ChunkInfo API** - Expose chunk ID and metadata to typed and untyped parsers
- **Time conversion utilities** - Convert JFR ticks to wall-clock timestamps (#21)

### Changed
- **Optimized handler code generation** - Reworked ASM-based bytecode generation for better performance (#7)
- **Optimized metadata parsing** - Reduced allocation and improved parsing speed for JFR metadata sections
- **Optimized constant pool loading** - Lazy rehydration of constant pools for memory efficiency
- **Optimized string parsing** - Improved performance for string deserialization
- **Optimized deserialization** - Reduced allocations during event deserialization
- **More flexible string parsing** - Enhanced robustness for various string encodings
- **Improved time conversion API** - More user-friendly tick-to-timestamp conversion (#21)
- **Consistent Control usage** - Unified Control object handling across typed and untyped APIs
- **Java 8 compatibility** - Parser module now targets Java 8 bytecode (#20)

### Fixed
- **parseLongSWAR overflow** - Fixed NumberFormatException for negative long values in optimized string parsing (Dec 3, 2024)
- **Null pointer protection** - Added safety checks for malformed JFR files (Dec 2, 2024)
- **Erroneous skipper bytecode** - Fixed incorrect bytecode generation in skip paths (Dec 1, 2024)
- **Local variable index tracking** - Corrected LVT indices in recursive skip bytecode generation (Dec 1, 2024)
- **Recursive type generation** - Fixed infinite loops in Gradle plugin for recursive JFR types (Dec 1, 2024)
- **Raw pointer support** - Fixed handling of raw constant pool pointers (Aug 17, 2024)
- **Untyped parser thread safety** - Create new ParsingContext per chunk to avoid race conditions (#17)
- **BytePackingTest** - Fixed test failures for byte packing utilities (Aug 12, 2024)

### Security
- **Large file handling** - Added support for very large JFR files (multi-GB)
- **Thread safety improvements** - Enhanced concurrency safety in parser internals

## Version History

This is the first public release of JAFAR.

[Unreleased]: https://github.com/btraceio/jafar/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/btraceio/jafar/releases/tag/v0.2.0
[0.1.0]: https://github.com/btraceio/jafar/releases/tag/v0.1.0
