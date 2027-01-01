# jafar go-parser

A pure Go implementation of the Jafar **untyped** JFR (JDK Flight Recorder) parser.

This module is deliberately narrow: it parses recordings and hands the events to
a callback. It carries no query language, no shell, no CLI — those live in the
Java modules of this repository (`jfr-shell`, `jfr-mcp`, …).

* Import path: `github.com/btraceio/jafar/go-parser/jfr`
* No external dependencies — Go standard library only
* Go 1.21+

```bash
go get github.com/btraceio/jafar/go-parser@v0.27.0
```

The module is versioned in step with the Java artifacts, so `go-parser@v0.27.0` is the same commit
as `io.btrace:jafar-parser:0.27.0`. Because the module lives in a subdirectory, its git tags carry
the directory prefix (`go-parser/v0.27.0`); the release workflow creates them. Only the module
subtree is downloaded — the recordings and the Java sources are not part of it.

## Why only the untyped parser

The Java parser has two front ends. The typed API binds JFR types to annotated
Java interfaces and generates a deserializer per type with ASM at run time (or
with an annotation processor at build time). That design is tied to the JVM and
does not port: Go has no equivalent of loading a generated class for an
interface discovered at run time.

The untyped API has no such dependency. It walks the chunk metadata and builds a
`map[string]any` per event, which maps onto Go directly. That is what this module
implements.

## Usage

```go
parser, err := jfr.Open("recording.jfr")
if err != nil {
    log.Fatal(err)
}

err = parser.Parse(func(e *jfr.Event) error {
    if e.Type.Name != "jdk.ExecutionSample" {
        return nil
    }
    thread, _ := jfr.GetString(e.Values, "sampledThread", "javaName")
    method, _ := jfr.GetString(e.Values, "stackTrace", "frames", 0, "method", "name", "string")
    fmt.Println(thread, method)
    return nil
})
```

Skipping the events you do not care about is much cheaper than decoding and
discarding them, and a handler that keeps nothing can let the parser recycle
what it decodes into:

```go
opts := jfr.Options{
    TypeFilter:  func(t *jfr.ClassType) bool { return t.Name == "jdk.ExecutionSample" },
    ReuseValues: true, // events are only valid until the handler returns
}
err = parser.ParseWith(opts, handler)
```

To read only the events from some point in time on, give the parser the range and it skips the
chunks that ended before it:

```go
from := jfr.Since(startOfInterest) // epoch nanoseconds, the unit of an event's startTime
opts := jfr.Options{
    StartTime: from,
    OnError:   jfr.FailOnError,
}
err = parser.ParseWith(opts, func(e *jfr.Event) error {
    if !from.Contains(e.Values["startTime"].(int64)) {
        return nil // a hint, not a filter: the chunks that are read deliver everything
    }
    // ...
    return nil
})
```

Only the lower bound skips chunks: an event is written when it is committed and can start long
before the chunk it was written to, so `jfr.Until(t)` skips nothing. A skipped chunk is reported
to `Options.OnChunkSkipped`, not to `OnChunkStart` or `OnChunkEnd`.

Returning `jfr.ErrStop` from the handler ends parsing successfully - the whole
recording, not only the current chunk; no event is delivered after it. Any other
error aborts it and is returned from `Parse` unchanged.

To count events, or look only at their type, size and start time, read each event's header
without decoding it. `CountEvents` does it for the common case:

```go
counts, err := parser.CountEvents(nil) // map[type name]count; nil counts every type
```

`Options.OnEventHeader` receives a `jfr.EventHeader` for every event `Options.HeaderFilter`
accepts (every event when it is nil), before the event is decoded and whether or not it is. With a
`TypeFilter` that rejects every type nothing is decoded. `StartTime` in the header is the decoded
event's `startTime` (epoch nanoseconds for a `jdk.jfr.Timestamp(TICKS)` field), read by skipping
the fields before it, or `jfr.NoStartTime` when the type has no `long startTime` field:

```go
sizes := map[string]int64{}
err = parser.ParseWith(jfr.Options{
    TypeFilter: func(*jfr.ClassType) bool { return false }, // decode nothing
    OnEventHeader: func(h jfr.EventHeader) error {
        sizes[h.Type.Name] += h.Size
        return nil
    },
}, nil)
```

While `OnEventHeader` is set, `Options.StartTime` skips no chunk. Returning `jfr.ErrStop` from
`OnEventHeader` ends parsing as it does from the handler. `CountEvents` passes over recoverable
problems (an undeclared event type, a checkpoint that cannot be followed) as `ParseWith` does
without `OnError`, so such events are not counted; Java's `countEvents` fails on an undeclared
event type unless an `onDecodeError` handler skips it. To fail here too, count in `OnEventHeader`
with `OnError: jfr.FailOnError`.

## Value model

Event fields arrive in `Event.Values` keyed by field name:

| JFR type              | Go type                                    |
|-----------------------|--------------------------------------------|
| `boolean`             | `bool`                                     |
| `byte`                | `int8`                                     |
| `char`                | `uint16`                                   |
| `short`               | `int16`                                    |
| `int`                 | `int64` (sign extended from 32 bits)       |
| `long`                | `int64`                                    |
| `float`               | `float32`                                  |
| `double`              | `float64`                                  |
| `java.lang.String`    | `string`, or `nil` for a null string       |
| inline complex value  | `map[string]any`                           |
| constant pool value   | `*jfr.Ref`                                 |
| array                 | `*jfr.Array` (see [Arrays](#arrays))       |

Fields annotated `@Timestamp(TICKS)` and `@Timespan(TICKS)` are normalised:
timestamps become nanoseconds since the epoch and timespans become nanosecond
durations, so callers never handle raw ticks. `ChunkInfo` exposes the same
conversions for values you convert yourself.

### Arrays

An array field decodes to a `*jfr.Array` whose `Elems` field holds the elements
in a slice. Its Go type follows the element type, so numeric elements are stored
unboxed and decoding them allocates nothing per element:

| `ElementType`  | `Elems`     | Elements                                             |
|----------------|-------------|------------------------------------------------------|
| `int`, `long`  | `[]int64`   | normalised like a scalar field of the type           |
| `float`        | `[]float32` |                                                      |
| `double`       | `[]float64` |                                                      |
| `short`        | `[]int16`   |                                                      |
| `char`         | `[]uint16`  |                                                      |
| anything else  | `[]any`     | each with the Go type of a scalar field of the type  |

Constant pool references are always `*Ref` elements in an `[]any`, whatever
their type. Switch on `Elems` to read the elements in bulk; `Len` and `At` work
on any array, but `At` boxes a numeric element:

```go
if arr, ok := e.Values["values"].(*jfr.Array); ok {
    switch elems := arr.Elems.(type) {
    case []int64:
        for _, v := range elems { /* int64, no allocation */ }
    case []any:
        for _, v := range elems { /* *jfr.Ref, map[string]any, string, ... */ }
    }
}
```

`Get` indexes arrays through `At`, and `ResolveDeep` turns a numeric array into
a copy of its slice and any other array into an `[]any`.

Arrays inside constant pool entries are allocated 64 at a time, as long-lived
as their pool. An event's arrays are allocated individually, so keeping one
keeps nothing else alive.

### Constant pool references

Most of a JFR recording's payload — threads, stack traces, methods, classes,
symbols — lives in per-chunk constant pools. A field pointing into one decodes to
a `*Ref` which resolves on demand and caches the result per pool entry, so a
stack trace shared by ten thousand samples is decoded once.

```go
ref := e.Values["eventThread"].(*jfr.Ref)
thread := ref.Map()          // map[string]any, or nil when the entry is missing
name := thread["javaName"]
```

`Get`, `GetString`, `GetInt` and `GetMap` walk paths of field names and array
indices, resolving references as they go. `ResolveDeep` materialises a whole
value graph into plain maps and slices, breaking the reference cycles that JFR
constant pools routinely contain.

A `*Ref` stays resolvable after `Parse` returns, and it keeps its chunk's bytes
alive for as long as it is reachable.

## Performance

`Options.ReuseValues` recycles the maps, arrays and references an event decodes
into, per event type. After the first event of a type, decoding it allocates
almost nothing:

| Workload (tck-test.jfr, 67 657 events) | ns/op | B/op | allocs/op |
|---|---:|---:|---:|
| Decode every event | 66 981 347 | 44 502 849 | 504 661 |
| Decode every event, `ReuseValues` | 37 963 037 | 3 015 857 | 217 077 |
| One event type, two fields | 23 477 273 | 12 575 478 | 116 785 |
| One event type, two fields, `ReuseValues` | 18 692 524 | 1 458 193 | 45 507 |

The same shape holds on larger recordings, and cost scales linearly with them -
a 61 MB, 2.2 M event recording costs 8.07x the time and 8.0x the allocations of
the 7.6 MB, 276 k event recording it is eight copies of:

| Workload (7.6 MB, 275 972 events) | ns/op | B/op | allocs/op |
|---|---:|---:|---:|
| Decode every event | 163 738 400 | 119 392 558 | 1 897 483 |
| Decode every event, `ReuseValues` | 114 632 376 | 11 217 370 | 1 051 854 |

It comes with a contract: an `Event` and everything reachable from its `Values`
are only valid until the handler returns. Leave it off if you keep events, and
it is off by default. Values resolved from a constant pool are cached in their
pool and stay valid either way.

### On large recordings

Measured on the benchmark corpus `./get_resources.sh` downloads, on a GitHub
`ubuntu-latest` runner (AMD EPYC 7763), one iteration per benchmark:

| Recording | Size | Events | Decode every event | …with `ReuseValues` |
|---|---:|---:|---|---|
| `tck-test.jfr` | 2.2 MiB | 67 657 | 44.8 ms, 44.5 MB, 505 k allocs | 35.3 ms, **3.0 MB**, 217 k allocs |
| `test-ap.jfr` | 171 MiB | 2 914 799 | 2.27 s, 1.26 GB, 11.7 M allocs | 1.94 s, **45 MB**, 3.0 M allocs |
| `test-jfr.jfr` | 1.65 GiB | 12 972 157 | 15.98 s, 5.89 GB, 67.9 M allocs | 14.74 s, **486 MB**, 28.6 M allocs |

These figures predate the skip plans of
[`bench/2026-12-13/REPORT.md`](bench/2026-12-13/REPORT.md), which index constant pools 2–3×
faster; on a shared 4-vCPU machine that change took decoding every event of `test-ap.jfr` from
1.83 s to 1.13 s, and with `ReuseValues` from 1.44 s to 0.64 s. They have not been re-measured on
the runner.

Per-event cost stays flat as the recording grows — 663, 778 and 1232 ns/event
respectively — and `ReuseValues` removes 92–96% of the bytes at every size. That
is the property that matters.

One thing does not scale, and it is worth knowing before you write a consumer:

**Resolving a constant pool reference on every event pulls the whole pool into
memory.** Entries are cached for the life of the chunk, so reading one stack
frame per event materialises the entire stack trace, frame, method and symbol
graph and keeps it there. The same one-line access costs 23 ms and 153 k
allocations on `tck-test.jfr` (14 202 events), **12 s and 11 GB** on
`test-ap.jfr` (2.9 M events), and **69 s and 69 GB** on `test-jfr.jfr` (10.7 M
events). `ResolveDeep` additionally retains a materialised copy per entry, and
exhausted a 16 GB CI runner on the 171 MiB recording.

The caching is what makes the common case fast — a stack trace shared by ten
thousand events is decoded once — but it is unbounded and scales with the pool,
not with the work you asked for. If you need stack traces from a subset of
events, filter the events down first (`TypeFilter`, or a predicate in the
handler) and resolve only what survives. If you need them from all events of a
multi-gigabyte recording, budget the memory for the whole pool.

Two other things matter more than they look:

* **Filter early.** `TypeFilter` skips an event before it is decoded. On the
  reference recording, filtering to one type is 3× faster than decoding
  everything and then ignoring most of it.
* **`ResolveDeep` is memoised but not free.** It materialises everything an
  event transitively references. Prefer `Get`/`GetString`/`GetInt` for the few
  fields you actually need.

Run `go test -bench . ./...` to reproduce. Every benchmark runs once per
available recording, and picks its workload event types per recording rather
than by name, so the numbers stay comparable across files. Run
`./gradlew :test-recordings:generateTestRecordings` (or `./get_resources.sh` for
the real ones) from the repository root first to add the larger recordings;
set `JAFAR_BENCH_JFR` to benchmark one specific file, for example one made with
`./gradlew :test-recordings:generateBenchmarkRecording -Pchunks=400 -Poutput=/tmp/large.jfr`.

## Error handling

Problems that leave the parser without a resynchronisation point — a bad chunk
magic, an out-of-range chunk size, undecodable chunk metadata, broken event
framing (an event whose size runs past its chunk, or a chunk that ends inside an
event's size or type) — always abort parsing. The Java parsers fail on broken
framing too (`TestBrokenEventFramingFailsTheParse` here, `BrokenEventFramingTest`
in `parser-core`).

Recoverable problems — a checkpoint chain that cannot be followed, a constant
pool referring to an undeclared type or holding an entry that cannot be read, a
single event that fails to decode (a reference to a string pool entry that does
not exist included) — are reported through `Options.OnError`. An unreadable pool
entry ends that checkpoint: the entries indexed before it stay usable, and each
reference to a later one is reported as an event error. When `OnError` is nil they are ignored and
parsing continues, which is what reading a non-conforming recording on a
best-effort basis needs; a chunk cut off in the middle of its events is not among
them and fails. Pass `jfr.FailOnError` to turn them into failures:

```go
err := parser.ParseWith(jfr.Options{OnError: jfr.FailOnError}, handler)
```

A checkpoint problem that can leave entries unindexed is remembered for the
chunk. From then on, an event holding a reference from any pooled field (a
string, a thread, a stack trace, a class) to an entry missing from its pool
fails to decode, for example with `constant pool reference 3 to test.Node does
not resolve: the pool has no such entry (constant pool indexing stopped early in
this chunk: ...)`. The indexing failure is wrapped, so `errors.Is`/`errors.As`
reach it. The indices writers use for an absent value stay a `*Ref` that
resolves to nil: 0 from HotSpot, and `math.MinInt64` from the JMC writer, which
writes a null value that way. So does a dangling reference in a chunk that was
indexed completely, as in the JDK's reader (strings excepted: a string
reference that does not resolve is always an error).

An indexed entry whose own pooled field refers to an abandoned entry is found
when it is resolved rather than when the event is decoded: it cannot be decoded,
so `Ref.Value` returns nil and `Ref.Err` returns the error, which wraps the
indexing failure. The error is kept per entry and returned again without
decoding the entry again. `ResolveDeep` resolves such an entry to nil, as it
does any entry that cannot be decoded; check `Err` on the references where that
matters. Pinned by `TestReferenceToUnindexedPoolEntryIsReportedNotResolvedToNil`
(with `ReuseValues` off and on),
`TestUndeclaredPoolTypeFailsEveryReferenceIntoTheAbandonedPools`,
`TestUndecodableEntryFailsOnResolutionTheSameWayEachTime` and
`TestDanglingReferenceInIntactChunkResolvesToNil`, which read the same
recordings as the Java parser's `UnindexedPoolReferenceTest`
([jfr/testdata](jfr/testdata/README.md)).

## Differences from the Java parser

* **Simple-type references are not collapsed.** Java now offers
  `Values.resolvedDeepCollapsed`, which turns a reference to a JFR simple type into its scalar.
  Here such a reference still decodes to the one-entry map `{field: value}` and no helper collapses
  it; not ported yet (btraceio/jafar#108).
* **Only dimension 1 is an array here.** `Field.Dimension != 1` is read and skipped as a scalar,
  as Java's `GenericValueReader` reads it; Java's `TypeSkipper` and both typed generators take any
  positive dimension as an array. A field of dimension 2 or more would be framed differently by
  the two skippers.
* **An unfinished last chunk: reported by a method here, a listener callback in Java, same rule.**
  A recording whose last chunk is still being written gives its finished chunks on both sides: a
  chunk marked unfinished (duration 0, or a non-zero file-state byte, the first byte of the
  features word) that declares more bytes than are left, or that has a payload but no metadata or
  constant pool offset and ends at the end of the data, is not read. Here `Parser.UnfinishedChunk()` returns its
  header after the walk; Java logs a warning and calls `ChunkParserListener.onUnfinishedChunk`.
  Both parsers reject chunk sizes above 2,147,483,647 bytes even for an unfinished tail.
  A chunk exactly the size of its header (68 bytes for JFR, 76 for VIREL native) gets the usual
  chunk start and end callbacks with no events. A JFR header alone, even if marked unfinished,
  can precede another chunk in Go and in Java's file and buffer readers. Java's raw `InputStream`
  reader can consume the first byte of the next chunk when it checks for more data after such
  a marked header. Go has no stream reader. An unfinished chunk with a payload and missing
  metadata before another chunk is still an error. See `unfinished_test.go` here and
  `UnfinishedChunkTest` in Java.
* **Skipped VIREL container streams are silent here; incomplete ones are reported on both sides.**
  Both read an incomplete chunk stream by its runs of surviving records and resync to the next chunk
  header where a run has no readable chunk; the incomplete stream, each run that does not decode and
  each unread span go to `Parser.Diagnostics` here and to the log in Java. A stream in an
  unsupported or undecodable content encoding, or with no run that decodes, is skipped on both
  sides: Java logs a warning for it (and a debug line for a non-chunk stream), here it is only named
  in the error when no chunk stream is readable. A complete stream with no chunk counts as readable
  on both sides: a container with only such streams is an empty recording.
* **A cut VIREL chunk with no whole event is left out here, delivered empty in Java.** A native
  chunk cut before its first whole event has no metadata to decode: Go skips it, Java calls
  `onChunkStart` and `onChunkEnd` for it as for any header-only chunk. Both read every whole event
  of a cut chunk that has one.
* **Unresolved VIREL pool references are reported to `Parser.Diagnostics` here, logged in Java.**
  Both read such a reference in a native chunk as nil (Java: null), report it once per pool, and
  go on parsing.
* **Untyped only.** No typed API, no code generation, no annotation processor.
* **The type filter is per parse here, per handler in Java.** `Options.TypeFilter` governs the one
  `EventFunc` of a `ParseWith` call. Java's `UntypedJafarParser.handle(TypeFilter, EventHandler)`
  attaches a filter to each handler, because a Java parser can have several; an event is decoded
  when any handler wants its type. Both skip a rejected event before decoding it, so neither
  reports an undecodable event of a rejected type.
* **The start-time range is per parse here, per handler in Java, with the same rule.**
  `Options.StartTime` and Java's `handle(TypeFilter, TimeRange, EventHandler)` both skip a chunk
  that ends more than a second before the range begins, and never one that starts after it; both
  read an unfinished chunk and one whose wanted `startTime` is not a tick timestamp. In Java a
  chunk is skipped only when every registered handler has a range that rules it out. A skipped
  chunk reaches `OnChunkSkipped` here; a Java parser listener sees `onChunkStart`, `onMetadata`
  and `onChunkEnd(skipped = true)`. Pinned by `TestStartTime*` here and `UntypedTimeRangeTest` and
  `ChunkPruningTest` in Java.
* **Event headers: an option here, a handler in Java, with the same values.**
  `Options.OnEventHeader` and Java's `UntypedJafarParser.handleHeaders(TypeFilter,
  EventHeaderHandler)` deliver an event's type, size (header included) and `startTime` without
  decoding it, and both skip the fields before `startTime` to read it. Here the header is
  delivered whether or not `TypeFilter` lets the event be decoded; in Java an event is decoded
  only when a value handler wants it. Both run the header callback before decoding, keep every
  chunk while it is set, and give `NoStartTime` (Java:
  `UntypedJafarParser.EventHeaderHandler.NO_START_TIME`; both `math.MinInt64` / `Long.MIN_VALUE`)
  to a type without a `long startTime` field. `CountEvents`
  returns an unordered map here, a `SortedMap` in Java, and passes over recoverable problems as
  `ParseWith` does without `OnError`, where Java's `countEvents` fails on an undeclared event
  type by default. Pinned by `header_test.go` here and
  `UntypedHeaderHandlerTest` in Java, which check the same `jfr summary` sizes for test-ap.jfr.
* **No recording index here.** Java's `UntypedJafarParser.buildIndex()` builds per-chunk
  statistics (counts, real min/max `startTime`, bytes per type) and `withIndex(RecordingIndex)`
  skips chunks by them; they serve JfrPath and jfr-mcp, which have no Go counterpart, so they are
  not ported (decision O6 of `doc/plans/jfr-sidecar-index.md`). A Go index needs no parser change:
  the `EventHeader` already carries its chunk, whose header has `Order` and `Offset`, and the file
  format (big-endian, documented in that plan's section 6) is language-neutral. A Go reader of it
  must accept only what the Java writer produces, as `RecordingIndexCodec` does: names in strictly
  ascending order and in canonical modified UTF-8 (no raw zero byte, no overlong form), and per
  type either both start times unknown or both known and in order (both found by fuzzing).
* **Sequential.** The Java parser hands chunks to a thread pool and calls
  handlers from those threads. This one decodes chunks in recording order and
  calls the handler on the calling goroutine, so events arrive in file order.
  It also makes stopping exact: `ErrStop` and Java's `Control.abort()` both end
  the whole recording, but in Java another chunk's thread may still deliver the
  one event it was already dispatching, while here nothing follows `ErrStop`.
* **In memory.** `Open` reads the whole file rather than memory-mapping it. Use
  `NewParser` when you already hold the bytes.
* **An undecodable event is skipped by default.** Here a nil `Options.OnError`
  ignores it and parsing resumes at the next event, using the event size the
  parser has already read. The Java untyped parser fails the parse by default
  (`EventDecodingException`, naming the type, chunk and position) and skips only
  when `UntypedJafarParser.onDecodeError` returns `true`, the counterpart of an
  `OnError` that returns nil. Neither delivers the bad event, even partially.
  Pinned by `TestUndecodableEventIsReportedAndSkipped` here and
  `EventDecodeFailureTest` in `parser-core`.
* **Both reject a malformed recording with an error that names the defect; the checks are the
  same, the strictness is not.** The size, count, offset, nesting-depth and undeclared-type checks
  in `forEachChunk`, `readChunkHeader`, `readElement`, `readCheckpoints` and `readValue` have
  Java counterparts with the same bounds (64 levels of metadata and of value nesting, counts
  bounded by the bytes that are left, 1024 zero type ids). Two things differ. A metadata class
  without a `name` is kept here with an empty name; Java rejects the recording, because it
  dispatches on type names. And a checkpoint chain that cannot be followed is recoverable here
  (see the next point) while it fails the parse in Java. Pinned by `MalformedRecordingTest` in
  `parser-core`; the same corruption sweep was run against this parser when the Java checks
  were added (2367 inputs, no panic, no hang) but is not a committed test here.
* **A corrupted constant pool entry is recoverable here.** Go reports it
  through `Options.OnError` and keeps the entries indexed before it; Java fails
  the parse, naming the pool and index, even with a decode error handler, since
  that handler is about one event. The same holds for a pool of a type the
  chunk metadata does not declare. So only Go can see a partially indexed pool,
  and only Go needs the per-reference check described under
  [Error handling](#error-handling).
* **An undecodable constant pool entry resolves to nil.** Resolving a reference
  to an entry that cannot be decoded returns nil here, with the reason in
  `Ref.Err`. The Java parser throws from `getValue()` instead. Both decode such
  an entry once and keep the failure: later resolutions return the same error
  here and rethrow the same exception there. Pinned by
  `TestReferenceToUnindexedPoolEntryIsReportedNotResolvedToNil` here and
  `UnindexedPoolReferenceTest` in `parser-core`. Both refuse to skip an entry whose string
  encoding is unknown, and both report a reference to a missing string entry
  instead of reading it as null. Pinned by
  `TestCorruptedPoolStringIsReportedNotMisaligned` and
  `TestDanglingStringReferenceIsReported` here.
* **A misframed checkpoint is recoverable here.** Both parsers check that a
  checkpoint's constant pools end exactly where the event's size says, as the
  JDK's own reader does, and both name the checkpoint (`checkpoint at N:
  constant pools end at X, but the event size S says it ends at Y`). This
  parser also stops at an entry that runs past the event. It reports either
  through `Options.OnError` and carries on: since the entry that went wrong
  cannot be known, a checkpoint whose pools end short keeps none of the entries
  it indexed, and references into them fail their events with the framing error
  as the cause. The Java parser fails the parse. Pinned by
  `TestCheckpointPoolsEndingShortOfTheEventSizeAreReported` here and
  `CheckpointFramingTest` in `parser-core`.
* **Type IDs are chunk-scoped**, as they are in the format. A recording whose
  chunks come from different producers can map the same type ID to different
  type names, and each chunk is decoded against its own metadata.
* **`ResolveDeep` breaks reference cycles and memoises what it resolves.** The
  Java `Values.resolvedDeep` does neither: it re-materialises the shared
  constant pool graph for every event, and follows a cyclic class/class loader
  graph until the stack runs out. No recording in this repository contains such
  a cycle, so the Java behaviour is a latent risk rather than an observed bug.
* **Decoded strings are cached per chunk**, so a recording that repeats a string
  - a GC phase name, a flag name, a thread state - holds one copy of it rather
  than one per event. This is Jafar's `CachedStringParser` widened from its
  single entry to a small direct-mapped table.
* **Unboxed arrays are typed slices.** The Java parser stores `int`/`long`,
  `float`, `double`, `short` and `char` array elements in a `long[]`,
  `float[]`, `double[]`, `short[]` or `char[]` behind `ArrayType`; this one
  stores an `[]int64`, `[]float32`, `[]float64`, `[]int16` or `[]uint16` in
  `Array.Elems`. Same elements, same values; neither boxes them. `byte` and
  `boolean` elements go in an `[]any` (Java: `byte[]`, `boolean[]` filled by
  boxing): converting a single-byte value to an interface never allocates in
  Go, and every `Byte` and `Boolean` box is cached in Java.
* **Optimizations that do not port.** The typed API and the generated untyped
  deserializers (`UntypedStrategy`, `LazyEventMap`) rest on run-time bytecode
  generation. `LazyEventMap` in particular works because Java lets a lazy object
  implement `Map`; Go's `map[string]any` is a builtin, so the equivalent would
  have to change the type of `Event.Values`. `ReuseValues` takes the other route
  and recycles the map instead. Jafar's reusable `MultiTypeStack` has no Go
  counterpart either: recursion over the goroutine stack allocates nothing.

## VIREL recordings

`Open` and `NewParser` also read [VIREL](https://github.com/btraceio/virel) native chunk streams
(`VIRL` magic) and VIREL containers (`VIRC`), with the same rules as the Java parser
(`../doc/parser/Virel.md`; spec:
[`doc/TraceContainerFormat.md`](https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md)). A container is replaced by its complete `virel` and `jfr` streams,
concatenated in stream id order, on the first walk; `Parser.Container()` then returns it.
`ReadContainer` lists, checks and extracts a container's streams. `ChunkHeader.Native`,
`WriterID`, `Streaming`, `StreamingComplete` and `Truncated` describe a native chunk. A cut native
chunk is read up to its last whole event, and a foreign chunk is bridged over; set
`Parser.Diagnostics` to receive a line for each (Java logs them as warnings). Tests:
`virel_test.go` and `virel_robust_test.go`, on the fixtures shared with the Java tests in
`parser-core/src/test/resources/virel`.

## Not supported

* Chunk payloads that do not use the compressed (varint) integer encoding. Every
  JVM-written recording does; the parser reports the chunk feature flags when
  one does not.
* Compressed recording files (gzip, LZ4, zstd). The parser detects them and says
  how to decompress.
* VIREL: metadata encodings other than 0, `zstd` container streams (skipped), and
  the container manifest; same as Java.

## Development

```bash
cd go-parser
go test ./...            # unit tests plus the recordings checked into the repo
go test -short ./...     # skips the slowest end-to-end comparison
go test -bench . ./...   # throughput and allocation benchmarks
go vet ./...
gofmt -l .
```

The tests and benchmarks pick up whatever recordings are present.
`./gradlew :test-recordings:generateTestRecordings` in the repository root
generates them into `parser-core/src/test/resources/` and
`demo/src/test/resources/` (`./get_resources.sh` downloads the real ones to the
same place); both the suite and the benchmarks find them there and report each
file separately. Without them they fall back to the recordings checked into the
repository.

The **Go Parser Benchmarks** GitHub Actions workflow does this download and runs
the benchmarks on demand, weekly, and on pushes to `main`, publishing the numbers
to the job summary. Run it manually to benchmark a branch, optionally against a
baseline ref for a benchstat diff. A branch that has not been merged yet cannot
be dispatched - GitHub only offers `workflow_dispatch` for workflows already on
the default branch - so push it as `bench/<something>`, which the workflow also
triggers on.

The tests are in two groups. `parser_test.go` and `reader_test.go` build JFR
chunks byte by byte (see `testrecording_test.go`) and need no fixtures.
`recording_test.go` parses the recordings checked into the repository —
`jfr-shell-tck/src/main/resources/tck-test.jfr` and the stripped dd-trace-java
fixtures under `parser-core/src/test/resources/` — and skips itself when the
module is built outside the repository tree.

The event counts pinned by `recording_test.go` were cross-checked against the
JDK's own `jfr summary` tool.

`internal/differential` is a harness, not API: it is the Go half of the
Java/Go differential gate that [doc/agents/Gates.md](../doc/agents/Gates.md)
in the repository root documents. `differential.Dump` renders a recording
into the canonical dump format shared with the Java side's `JfrCanonicalDump`
(one sorted line per event, constant pools resolved deep, floats as IEEE-754
bit patterns, a header naming the side, the fixture's sha256 and the event
count), and `internal/differential/cmd/jfrdump` is the thin command the
Java-side `:parser-core:differentialTest` task invokes
(`go run ./internal/differential/cmd/jfrdump`). It lives outside `jfr/` on
purpose — being test tooling, not parser production code, the Java/Go parity
rules that track production changes to the untyped parsers do not apply to
it — and nothing in this module's public surface depends on it.
