# JFR sidecar index: persisted per-chunk statistics for a recording

Status: design accepted 2026-11-26; every decision in section 14 was taken as recommended. Phases
0 to 3 (section 13, tasks 0.1 to 3) are implemented: `RecordingIndex`, `ChunkStats`,
`buildIndex()` and `withIndex()` in parser-core; `io.jafar.shell.index` in shell-core; the `index`
and `index status` commands (jfr-shell's command line, both interactive shells, the TUI) and
`jfr_open`'s `index` argument; the ranged `count()` of section 8; the documentation pass
([JFRPath.md](../cli/JFRPath.md#the-recording-index), [Usage.md](../cli/Usage.md#the-recording-index)).
Phase 4 is not. Where the implementation went beyond or against this text: an index is also built
on a counting pass of named types (`count()`), not only of all types, since section 7.1 counts
`countEvents` among the passes that make it close to free; `StartTimeBounds` had to widen its
bounds by one double step (see the CHANGELOG), which the differential test of section 9 found, and
the ranged count narrows by the same step; a sidecar is read with `-Djafar.index.sidecar=true`
under the trust rule recorded in section 14 (the 2026-12-11 amendment); and a
chunk counted from the index is not decoded, so an event whose payload would fail to decode is
counted where the scan fails the query, as `count()` without a filter already did (section 9). Step 4 of "JFR as a query engine"; steps 1
and 2 (type filter, time-range chunk pruning) are implemented
([jfrpath-predicate-pushdown.md](jfrpath-predicate-pushdown.md), sections 10 and 11). The numbers
in section 3.3 come from throwaway code that was not committed; every other number is cited.

## 1. Why: the floor, with evidence

[MultiGbQueries.md](../performance/MultiGbQueries.md) measured JfrPath on a 4.16 GB recording of
real profiling events (4 CPUs, 2 chunk-parser threads, `MultiGbQueries.md:17-20`):

- Every query takes 7 to 40 s warm and 10.5 to 39 s cold (`MultiGbQueries.md:8-10`).
- The floor is the walk over event headers: about 1.5 s per GB warm and about 3 s per GB cold
  (`MultiGbQueries.md:54-56`). The rarest type's count is that floor: 6.96-7.54 s warm, 12.85 s
  cold (`MultiGbQueries.md:45`).
- Step 3 (constant-pool predicate rewriting) can at best bring a predicate on a pool field down to
  that floor (`MultiGbQueries.md:60-65`).

What an index can collapse, and what it cannot (`MultiGbQueries.md:67-72`):

| Query row (`MultiGbQueries.md:43-52`) | 4.16 GB warm | An index of counts and times |
|---|---|---|
| `events/jdk.ResidentSetSize \| count()` | 6.96-7.54 s | answered from the index |
| `events/jdk.ExecutionSample \| count()` | 12.38-12.82 s | answered from the index |
| `events/jdk.ThreadPark[duration>1ms] \| count()` | 7.70-8.25 s | unchanged: the predicate needs decoded values |
| `events/jdk.ExecutionSample[sampledThread/javaName=...] \| count()` | 16.03-18.74 s | unchanged, unless the index stores constant-pool sets (section 4.2) |
| the three `groupBy` rows | 14.17-39.85 s | unchanged: they group decoded values |

Chunk skipping by type pays only for types missing from most chunks; periodic and sampled events
are in every chunk of a continuous recording (`MultiGbQueries.md:70-72`).

## 2. Goals and non-goals

Goals:

1. Answer without reading the recording: event counts per type, presence of a type, the time
   bounds of a type, and the chunk list.
2. Skip chunks the index proves cannot hold a match, by type and by both time bounds.
3. Results identical to a full scan, always (section 9).
4. One store shared by jfr-shell (both shells), the TUI and jfr-mcp.

Non-goals: aggregates over decoded values (`groupBy`, `top`, stacks); constant-pool value sets in
the first version (section 4.2); recordings still being written (section 7.2); the JDK backend
(`jfr-shell-jdk`); live sessions (`jfr-shell/.../live/LiveJfrSession.java`); session-open metadata
(`JFRSession` reads every chunk's metadata at open, `shell-core/.../JFRSession.java:58-76`).

## 3. What exists to build on

### 3.1 In the parser

- A chunk header holds offset, size, constant-pool and metadata offsets, start (ns), duration
  (ns), start ticks, tick frequency and a features word:
  `parser-core/src/main/java/io/jafar/parser/internal_api/ChunkHeader.java:24-58`, 68 bytes
  (`:22`). It holds no per-type information.
- Chunk headers are read one after another on the calling thread; each chunk is then sliced and
  parsed on the pool (`StreamingChunkParser.java:408-443`). A listener skips a chunk before its
  metadata by returning `false` from `onChunkStart` (`StreamingChunkParser.java:293-298`), or
  after it from `onMetadata` (`:311-315`).
- Time pruning (#206) decides after the metadata, in `UntypedJafarParserImpl.java:346-378`, with
  one rule: skip a chunk that ends, plus a 1 s margin, before the range begins
  (`parser-core/.../impl/ChunkPruning.java:49-55`). The upper bound prunes nothing, because
  `datadog.HeapLiveObject` events in `tck-test.jfr` (no `duration` field) start up to 36 minutes
  before their chunk (`ChunkPruning.java:22-26`; `jfrpath-predicate-pushdown.md:443-447`;
  `doc/agents/DataShapes.md:298-310`). **So the index must store each type's real minimum and
  maximum `startTime` per chunk, never the chunk's header bounds.**
- Header handlers deliver each event's type, size and `startTime` without decoding it
  (`UntypedJafarParser.java:130-150`, `:395-433`); `countEvents` counts with one
  (`UntypedJafarParserImpl.java:194-221`). A header handler disables time pruning for that run
  (`UntypedJafarParser.java:416-417`).
- Gap: a header handler sees the chunk only through `Control.ChunkInfo`
  (`parser-core/.../api/Control.java:17-50`), whose `chunkId` is a JVM-wide counter
  (`ChunkInfoImpl.java:11`, `:28`), not the chunk's order or offset. The Go `EventHeader` carries
  its chunk (`go-parser/jfr/parser.go:66-80`), whose header has `Order` and `Offset`
  (`go-parser/jfr/chunk.go:21-24`).

### 3.2 In the shells

- Every query that reads events goes through `forEachMatching`
  (`shell-core/.../jfrpath/JfrPathEvaluator.java:212-229`); all three places that open a parser
  register through `handleTypes` (`JfrPathEvaluator.java:87-105`, callers `:353-354`, `:677-678`,
  `:786-793`). That is the one point where chunk skipping by index plugs in.
- `count()` has no header-only path: it decodes every event of the type
  (`shell-core/.../jfrpath/Aggregations.java:332-354`).
- `countAllEventTypes` decodes **every event of every type**
  (`JfrPathEvaluator.java:146-154`). It is called, uncached
  (`shell-core/.../analysis/JfrQuerySource.java:29`, `:46-47`), by `jfr_list_types` with `scan`
  (`jfr-mcp/.../jfr/JfrSessionTools.java:292-297`), by the summary analysis
  (`shell-core/.../analysis/JfrAnalyses.java:69`) and by each event-type detector
  (`JfrAnalyses.java:509`, `:708`, `:719`, `:734`): one analysis can pay several full decoding
  passes before its own query.
- `TypeDiscovery.getTypeCounts` (`shell-core/.../TypeDiscovery.java:114-118`) and the TUI summary
  (`jfr-shell/.../JfrTuiAdapter.java:159-173`) use the header-only `countEvents`.
- `validateEventTypes` checks declared types from metadata, not counts
  (`JfrPathEvaluator.java:702-720`).

### 3.3 Measured for this document

Throwaway code on 2026-11-26, same machine and files as `MultiGbQueries.md`, `jfr-shell` fat jar
built at `6e7e8c6a` plus that document's fix; times are in-process (no JVM start-up).

| What | 1.03 GB, 170 chunks | 4.16 GB, 690 chunks |
|---|---|---|
| Walk the 68-byte chunk headers (Python, `seek`+`read`) | not run | 39.9 ms cold, 0.94-1.39 ms warm |
| `countEvents()` | 2.13-2.92 s (3 runs) | 8.18-10.40 s (2 runs) |
| Build the index of section 4.1 with `handleHeaders` (start times on) | 2.98-3.36 s (3 runs) | 12.15-12.78 s (2 runs) |
| (chunk, type) entries; serialized size, uncompressed | 15,980; 583,561 bytes | 64,860; 2,361,961 bytes |

The realistic file is one 6.0 MB recording repeated (`MultiGbQueries.md:31-37`), so all 94 event
types are in every chunk (15,980 = 170 x 94); `jfr summary` of the source recording lists 96 of its
196 types with events. The builder used one `ConcurrentHashMap` lookup and a lock per event, so
its time is an upper bound for a parser-internal builder.

### 3.4 Precedents for a persisted index

| | `hdump-parser/.../index/` | `jfr-shell/.../cli/EventCountCache.java` |
|---|---|---|
| Location | a directory `<dump>.idx` beside the dump, created unconditionally (`HeapDumpImpl.java:244-246`) | `$XDG_CACHE_HOME/jafar/event-counts`, else `~/.cache/...`, never beside the recording, because recordings sit in read-only or shared directories (`EventCountCache.java:24-28`, `:109-119`) |
| Format | binary, big-endian `DataOutputStream`; header `[magic:4][version:4][entryCount:8][flags:4]` (`IndexFormat.java:72-79`, `IndexWriter.java:66-75`); ASCII magics `J...` (`IndexFormat.java:46-68`) | `java.util.Properties` (`EventCountCache.java:45-48`, `:78-81`) |
| Versioning | one `FORMAT_VERSION` (`IndexFormat.java:41-42`); a mismatch rebuilds (`HeapDumpImpl.java:526-535`) | none |
| Invalidation | magic and version only (`HeapDumpImpl.java:425-540`): **nothing ties the index to the dump**, so a dump replaced under the same name reuses a stale index | key = digest of absolute path, size and mtime (`EventCountCache.java:95-107`) |
| Writes | temp file, then `ATOMIC_MOVE` + `REPLACE_EXISTING` (`IndexWriter.java:63`, `:136-141`) | in place (`EventCountCache.java:80`): a concurrent reader can load a truncated file |
| Failure | rebuild | silent, "never ... a wrong number" (`EventCountCache.java:30-32`, `:53-56`) |

Reused: big-endian binary with magic, version and flags (hdump); temp file plus atomic rename
(hdump); a user cache directory and a source identity check (EventCountCache); every failure
degrades to a scan. Not reused: hdump's missing identity check, and the in-place write.

## 4. Contents

### 4.1 Per chunk (version 1)

| Field | Source |
|---|---|
| order, offset, size | `ChunkHeader.order`, `.offset`, `.size` |
| startNanos, durationNanos, startTicks, frequency | `ChunkHeader` (`:45-55`) |
| per event type with at least one event: count | header walk |
| per type: min and max `startTime` | the header handler's value, the same a decoded event carries (`UntypedJafarParser.java:144-147`); absent for `NO_START_TIME` types |
| per type: total bytes | the header handler's `size` (`:143`); free, and gives `jfr summary`'s size column |

Type names go in one string table. The decoded `startTime` value is stored, in whatever unit the
decoded event has, so comparing it with a query's bound needs neither the 1 s margin nor the
timestamp-kind check of `ChunkPruning.java:29-34`, `:79-82`. It must be produced by the same
conversion code as decoding (rule R7), which `handleHeaders` already is.

### 4.2 Optional: constant-pool value sets (for step 3)

Per chunk, the set (or a Bloom filter) of thread names, class names or other strings would let
`[sampledThread/javaName="no-such-thread"]` return 0 without reading the file, the row that costs
17.48-18.74 s (`MultiGbQueries.md:49`). Costs: every pool entry of every chunk must be decoded,
where today pools are indexed and decoded on demand (the separate `constants.indexed` and
`constants.decoded` work counters, `doc/agents/Gates.md:305-317`); a size proportional to the
pools, not measured; and an invalidation hazard: `tools/.../Scrubber.java:165-172` rewrites
strings in place at the same length, so a scrubbed copy has identical size and chunk headers but
different strings. Version 1 leaves them out (decision O5). Measured in section 16.4 ("P3
measured"): not worth building.

## 5. Ownership: which module

Rule (a) of the architecture gate: only `parser-core` and `parser-codegen` may depend on
`io.jafar.parser.impl..` or `io.jafar.parser.internal_api..` (`doc/agents/Gates.md:95-96`).
Building needs `ChunkHeader` (internal API) or chunk order and offset that the public `ChunkInfo`
does not expose (section 3.1), and skipping a chunk before its metadata needs `onChunkStart`
(internal API). The pushdown work hit the same wall and moved pruning into the parser
(`jfrpath-predicate-pushdown.md:438-442`). So:

- **parser-core**, public API in `io.jafar.parser.api`: an immutable `RecordingIndex` of
  `ChunkStats` (plain longs and strings), `UntypedJafarParser.buildIndex()`, the binary codec
  (`write(OutputStream)`, `read(InputStream)`), and `withIndex(RecordingIndex)`, which skips a
  chunk when no registered `FilteredHandler` can match in it. With a `TypeFilter.named` filter
  (`parser-core/.../TypeFilter.java:30-32`) the decision is made in `onChunkStart`; with any other
  filter, in `onMetadata`, by testing each class and looking its name up. An unfiltered handler or
  a header handler reads every chunk. Implementation under `parser/impl`, with per-chunk arrays
  keyed by type id instead of the shared map of section 3.3.
- **shell-core**, new package `io.jafar.shell.index`: where the file lives, identity checks,
  opt-in, trust (sections 6 to 12). jfr-shell and jfr-mcp reach it through shell-core, the
  allowed direction (rule d, `Gates.md:104-106`). `EventCountCache` moves onto it.

The chunk-skip and answer-only paths apply only to `DefaultEventSource`
(`JfrPathEvaluator.java:767`); a substituted `EventSource` keeps today's behaviour.

## 6. File format and location

One file, big-endian, written with `DataOutputStream` like hdump:

```
header    magic "JFRI" (0x4A465249) u4 | formatVersion u4 | flags u4
identity  recordingSize u8 | mtimeMillis u8 | chunkCount u4 | chunkHeaderDigest (SHA-256 of
          every chunk's 68 header bytes, in order) 32 bytes | builder (Jafar version) UTF
strings   count u4, then count x (UTF)
chunks    per chunk: order u4 | offset u8 | size u8 | startNanos u8 | durationNanos u8 |
          startTicks u8 | frequency u8 | typeCount u4, then typeCount x
          (typeName u4 | count u8 | minStart u8 | maxStart u8 | bytes u8)
trailer   CRC-32 of everything above u4
```

Format version 2 (2026-12-13, section 16.4) adds the flag bit 0, *partial*: the index covers the
finished chunks of a recording still being written, and `recordingSize` is the end of its last
finished chunk. Other flag bits are refused. A version-1 file is refused as another format version
and rebuilt.

At the measured density this is about 3.4 KB per chunk, 0.06% of the file (section 3.3).

Location (decision O2): by default `$XDG_CACHE_HOME/jafar/jfr-index/<digest>.jfri`, else
`~/.cache/jafar/jfr-index/`, with `<digest>` derived from the absolute path as in
`EventCountCache.java:95-107`. A sidecar `<recording>.jfri` is written only on request and read
only when trusted (section 11). An unwritable cache directory means no index and a scan; it is
reported at debug level, as pruning is (`jfrpath-predicate-pushdown.md:414`), and by an
`index status` command, so the fallback is visible (rule R3).

## 7. Building, invalidation, growing files

### 7.1 Build cost

One full header walk with start times: 12.15-12.78 s on 4.16 GB against 8.18-10.40 s for
`countEvents` (section 3.3). Not free during a normal query: a query skips chunks by time and
decodes only its types, and registering a header handler beside it disables time pruning
(`UntypedJafarParser.java:416-417`). It is close to free when the pass already reads every event
header of every chunk: `countEvents`, the TUI summary, `TypeDiscovery.getTypeCounts`, and
`countAllEventTypes` once it uses headers (task 0.2). Those build it as a by-product.

### 7.2 Invalidation

An index is used only if, at query time: magic, format version and trailer CRC match; the builder
version equals the running Jafar version; the recording's size and mtime equal the stored ones; and
the digest of the chunk headers, recomputed by walking them (39.9 ms cold, about 1 ms warm for 690
chunks, section 3.3), matches. Any mismatch: ignore the file, scan, rebuild if allowed.

Recordings still being written: a JFR repository chunk that is not finished has zero metadata and
constant-pool offsets, and the parser refuses it (`StreamingChunkParser.java:299-310`); a header
with no duration cannot be pruned (`ChunkPruning.java:50-52`). Rule: never write an index when any
chunk has `duration == 0` or the chunk sizes do not add up to the file size. A file that grows
changes size and mtime and misses. Extending an index by the chunks appended since is phase 4.
Amended by phase 4 (section 16.4, "Extension as built"): a recording whose last chunk is
unfinished gets a partial index of its finished chunks, and a grown file's index is extended.

### 7.3 Concurrency

Writers build into a temp file in the target directory and rename it with `ATOMIC_MOVE` and
`REPLACE_EXISTING` (`IndexWriter.java:136-141`); two concurrent builders produce equal files and
the last rename wins. Readers read the whole file (megabytes) and check the CRC, so a torn read
fails closed. The builder's per-chunk state is chunk-local: chunks are parsed on several threads
(`StreamingChunkParser.java:62-69`), and the race fixed in #204 came from shared state
(`jfrpath-predicate-pushdown.md:426-427`). The builder joins the processor-count matrix
(`doc/agents/Gates.md:628`).

### 7.4 Versioning

`formatVersion` changes with the layout, as hdump's (`IndexFormat.java:41-42`). The builder version
covers value semantics: an index built by a Jafar that converted a time differently would answer
differently from a scan by the running one. A rebuild costs one header walk, so a new release
rebuilding every index is acceptable (decision O4).

## 8. Which queries change (expected, not measured)

| Caller | Today | With a valid index |
|---|---|---|
| `events/T \| count()`, no predicate (`Aggregations.java:332-354`) | decodes T: 6.96-12.82 s at 4.16 GB | sum of the index's counts: start-up plus reading the index and walking the chunk headers |
| `events/T[startTime...] \| count()`, bounds only | prunes by lower bound only | chunks wholly inside the range add their count; chunks wholly outside are skipped; only straddling chunks are read |
| any query on a type with 0 events | full scan for no rows | empty result without parsing |
| any filtered query on T | lower-bound pruning | skips chunks without T and chunks whose T `[min, max]` misses either bound; the predicates still run on every event read |
| `countAllEventTypes` and its five callers (section 3.2) | full decoding pass each | the index |
| `TypeDiscovery.getTypeCounts`, TUI summary, `ask`'s counts (`CommandDispatcher.java:562-585`) | header pass, or `EventCountCache` | the index |
| `chunks/` root (`shell-core/.../providers/ChunkProvider.java:58-60`) | parses | could read the index (not required) |
| `groupBy`, `top`, stack queries, non-time predicates on every-chunk types | 14-40 s | unchanged |

## 9. Correctness rule and the differential test

**Rule: any answer or skip from the index equals what the same query returns with the index
off.** Skipping may only remove chunks the index proves have no matching event; predicates still
run on every event read, as for pruning (`jfrpath-predicate-pushdown.md:292-293`).

Tests, in the pattern of `TypePushdownTest.timeFilteredResultsEqualTheUnprunedReference`
(`shell-core/src/test/java/io/jafar/shell/jfrpath/TypePushdownTest.java:164`), which caught the
`HeapLiveObject` loss (`DataShapes.md:308-309`):

1. **Index equals a decoded scan.** For every corpus recording (`tck-test.jfr`, the generated
   recordings, the adversarial seeds that parse), the built index equals one computed by decoding
   every event and aggregating its `startTime` and count from the decoded maps.
2. **Queries equal the reference.** For every type, `count()`, presence and
   `[startTime>=t]`, `[startTime<=t]`, `between` with `t` taken from every chunk boundary and every
   per-type min and max plus and minus 1 ns, results with the index equal results under a
   test-only `jafar.index=false` (like `jafar.jfrpath.pushdown`, `JfrPathEvaluator.java:71-80`),
   on both untyped readers.
3. **R5.** The test of 2 fails when the builder stores chunk bounds instead of per-type min and
   max: `tck-test.jfr`'s `datadog.HeapLiveObject` count under an upper bound goes wrong.
4. **Stale and hostile files miss.** Appended chunk, truncation, same-size rewrite with other
   headers, changed mtime, wrong version, flipped byte, truncated index, oversized counts: each
   gives the scan's answer, never another one.
5. **Work budget.** A new cell: `count()` with a valid index reads 0 chunks (`Gates.md:305-317`).

## 10. Default or opt-in

Recommended (decision O1): using a valid index from the user cache directory is on by default
once tests 1 to 4 pass; building happens as a by-product of full header passes (section 7.1) and
through an explicit `index` command in jfr-shell and an `index` argument to jfr-mcp's `jfr_open`.
No background build in version 1: it would compete with the query for the two parser threads of a
4-CPU machine (`MultiGbQueries.md:74-76`).

## 11. Security

An index is a set of claims about a recording, and a wrong count is worse than none, "because the
model acts on it" (`EventCountCache.java:53-56`). The identity check of section 7.2 binds an index
to the chunk headers but does not authenticate the counts: anyone who can write the index can make
it lie. Hence:

- Read from the user's own cache directory by default; refuse it when it is not owned by the user
  or is writable by others.
- Never read a sidecar beside the recording by default: recordings arrive in shared or untrusted
  directories (`EventCountCache.java:24-28`). Read it only when the user names it or turns on a
  setting, and say in the result that the answer came from it.
- The reader is a parser of untrusted input: check every length against the file size before
  allocating, require `chunkCount` and every order and offset to match the header walk, and fail
  closed. It joins the Jazzer corpus (`Gates.md:411`).

## 12. Go parser parity

The parity gate watches `parser-core/src/main/java/io/jafar/parser/(impl|internal_api)/` and
`go-parser/jfr/` (`scripts/parity-check.sh:42-43`), so the builder and `withIndex` under
`parser/impl` trip it. The Go module is a parser only, with no query language or CLI
(`AGENTS.md:112`), and it already exposes what a Go index would need without a parser change
(section 3.1). Proposed statement: `Parity: not applicable — the index serves JfrPath and jfr-mcp,
which have no Go counterpart; the Go EventHeader already carries its chunk's order and offset`,
plus a line under "Differences from the Java parser" (`go-parser/README.md:326`). If the file
format is meant to be shared with Go later, section 6 is already language-neutral (decision O6).

## 13. Plan

Each task is one commit with its tests (section 9 numbers them). Phase 0 needs no index; it takes
the wins section 3.2 shows.

| Task | Module | What | Tests |
|---|---|---|---|
| 0.1 | shell-core | `count()` without predicates uses `countEvents(TypeFilter.named(types))` | existing count tests, both readers |
| 0.2 | shell-core | `countAllEventTypes` counts headers (an `EventSource` method with a decoding default); `JfrAnalyses` counts once per analysis, not once per detector | equal counts before and after |
| 1.1 | parser-core | `ChunkStats`, `RecordingIndex`, `buildIndex()`, codec | 1, 3; Jazzer target for the reader; allocation and work budget cells |
| 1.2 | parser-core | `withIndex(RecordingIndex)`: chunk skipping, in `onChunkStart` for named filters | parser-level form of 2 |
| 2.1 | shell-core | `io.jafar.shell.index`: location, identity checks, atomic write, trust rules | 4 |
| 2.2 | shell-core | `handleTypes`/`forEachMatching` pass the index; `count()`, `countAllEventTypes`, `TypeDiscovery`, TUI summary answer from it | 2 on both readers; 5 |
| 2.3 | jfr-shell | `EventCountCache` moves onto the store and is deleted | its test, retargeted |
| 3 (done) | jfr-shell, jfr-mcp, docs | `index`, `index status`; `jfr_open` argument; `doc/cli/JFRPath.md`, changelog; the ranged `count()` of section 8; the sidecar setting | R1: the queries of section 8 typed into the fat jars and timed on the 4.16 GB file against `MultiGbQueries.md` section 2 (done: its section 7.2) |
| 4 | later | incremental extension for grown files; constant-pool sets (4.2); designed in section 16, decided 2026-12-12 (P1 to P4 as recommended) | section 16.5 |

## 14. Decisions

**Decided 2026-11-26 with the maintainer: every recommendation below, O1 to O9, as written.**

**Amended 2026-12-06 with the maintainer (O1):** the index is also built on a counting pass for named
types (`count()` of one or more types), not only on full header passes. Phase 2 needed it: without it
a plain `count()` never creates an index before phase 3's explicit `index` command.

**Amended 2026-12-11 with the maintainer (phase 3; open decisions 2 and 3 of #363, as recommended):**
a `count()` whose filter tests only `startTime` counts the chunks wholly inside its range from the
index (section 8), deciding on each type's own minimum and maximum start time in the chunk and
narrowing the range by the double step the filter cannot resolve; and a setting,
`jafar.index.sidecar`, off by default, reads a sidecar when the cache has no valid index. Trust
rule, chosen while implementing phase 3 and decided by the maintainer on 2026-12-11: the sidecar
must pass every check a cached index passes, be a regular file, and let nobody write it who cannot
already write the recording (owned by the user or the recording's owner; group- or world-writable
only where the recording is, for the group the same group). On a file system without POSIX
permissions (NTFS, for one) who may write a sidecar cannot be told, so no sidecar is believed
there; the cache index still answers. The result
names the index that answered (`index status`, the debug log).

| # | Question | Recommendation |
|---|---|---|
| O1 | Default or opt-in? | Use by default once the differential tests pass; build only on full header passes and on request. |
| O2 | Cache directory or sidecar? | Cache directory by default; sidecar only on request, for both writing and reading. |
| O3 | Key the cache by path or by content (size plus header digest)? | By path, and check size, mtime and header digest: a copied file rebuilds once, and a same-headers rewrite such as the scrubber's never answers from the original's index. |
| O4 | Tie validity to the Jafar version? | Yes; a rebuild is one header walk. |
| O5 | Constant-pool sets in version 1? | No; measure their size and build cost first, and key them on a digest of each chunk's pool bytes. |
| O6 | Port the index or `withIndex` to Go? | No; state parity not applicable and keep the format language-neutral. |
| O7 | Per-type byte totals? | Yes; 8 bytes per entry, free in the header walk. |
| O8 | Background build on open? | No in version 1; revisit after the parallel-path work of `MultiGbQueries.md:74-76`. |
| O9 | Do phase 0 first? | Yes; it needs no format, removes repeated full decoding passes from jfr-mcp analyses, and sets the baseline the index is judged against. |

## 16. Phase 4 design: grown files and constant-pool sets (2026-12-12)

### 16.1 Which files grow, with evidence

- **async-profiler writes one file chunk by chunk.** In `async-profiler` v4.1
  (`src/flightRecorder.cpp`), `Recording` starts its chunk at `lseek(_fd, 0, SEEK_END)` (`:477`),
  so a new session appends to an existing file. `switchChunk()` (`:592`), called when the chunk
  reaches `chunksize` or `chunktime` (`:611`) and by `FlightRecorder::flush()` (`:1441`), finishes
  the chunk and starts the next. `finishChunk()` (`:538-590`) patches only that chunk's header
  with `pwrite` at `_chunk_start + 8` (size, constant-pool offset, metadata offset, start, duration,
  ticks, frequency). A chunk being written carries a placeholder header (`writeHeader`, `:755-768`):
  size 1 GiB ("for JMC to skip incomplete chunk"), offsets 0 and duration 0. Finished chunks are
  not written again.
- **Concatenation.** A JFR file is a sequence of chunks, so `cat a.jfr b.jfr` or a tool that
  appends chunks gives a file whose prefix is the old file. The JDK itself writes one chunk per file
  in its repository and a complete file on dump. That was not checked further here.

### 16.2 What happens today

- **Parsing a file with an unfinished trailing chunk fails.** `StreamingChunkParser` throws when a
  chunk declares more bytes than are left (`StreamingChunkParser.java:490-502`), which the 1 GiB
  placeholder does in any file under 1 GiB past that chunk. It also throws on a zero metadata or
  constant-pool offset (`:327-334`). So a query on an async-profiler file still being written fails
  today, index or not.
- **The index of a grown file is `STALE`.** `RecordingIndex.mismatch` compares size, mtime and the
  digest of every chunk header (section 7.2), so a grown file always misses. `Fingerprint.of` stops
  at the first chunk that runs past the end of the file and marks the recording incomplete
  (`RecordingIndex.java:383-387`). `mismatch` then reports "the recording is not complete"
  (`:217-219`), and `store` refuses to write the index (`RecordingIndexStore.java:423-428`).
  A grown, finished file is rebuilt in full, about 12 s for 4.16 GB (section 7.1).

### 16.3 Proposed extension

1. **Prefix check.** A stored index of N chunks and S bytes is a prefix of the file now when all of
   the following hold:
   - the file is longer than S;
   - its first N chunks have the stored offsets and sizes, and the last of them ends at S;
   - the SHA-256 of their 68-byte headers equals the stored digest. `Fingerprint.of` already
     reads every header, and it can keep the digest after each chunk (a `MessageDigest.clone()`
     per chunk, or one digest per prefix length asked for).
   
   mtime is not compared, because appending changes it. Magic, format version, CRC and builder
   version are checked as for any index (section 7.2).
2. **Build only the new chunks.** `UntypedJafarParser.buildIndex(RecordingIndex prefix)` returns
   the prefix's chunk stats plus a header walk of chunks N+1 onward. The walk skips chunks 1 to N in
   `onChunkStart`, as `withIndex` already skips by order. The cost is one header walk of the
   appended bytes plus the fingerprint walk (39.9 ms cold for 690 chunks, section 3.3).
3. **Status.** `RecordingIndexStore.lookup` returns a new `EXTENDABLE` status with the prefix in
   place of `STALE` when the prefix check passes. The counting pass that would rebuild (O1 as
   amended) extends instead, and saves the result under the usual rules. `index status` names the
   status.
4. **Trust.** The prefix's counts, start times and bytes are trusted on its headers alone. The
   index's version-1 contents depend only on event headers and the chunk header's time fields, so
   a rewrite that keeps every header byte and every event's size and type changes none of them. The
   scrubber writes a separate output file (`demo/.../Scrubber.java:11`), and a copy at another path
   has no index (O3). Constant-pool sets (4.2) are different: they would need a digest of the pool
   bytes (O5), and an extension would recheck it for every prefix chunk.

### 16.4 Decisions

**Decided 2026-12-12 with the maintainer: P1 (b), P2 (a), P3 (b), and so P4 (a).** Order of work:
the parser reads the finished chunks of a recording whose last chunk is unfinished (a parser task
of its own, with its parity statement or Go port), then the extension with format version 2, then
the constant-pool-set measurement.

**P1 as built (2026-12-13).** Both parsers apply one rule (`ChunkHeader.isUnfinishedTail` in Java,
the same method in Go). A chunk is *marked* unfinished when its duration is 0 (async-profiler's
placeholder) or its file-state byte, the first byte of the features word, is non-zero (the JVM's;
the JDK's reader treats a non-zero state as not finished, `jdk.jfr.internal.consumer.ChunkHeader
.refresh()` in JDK 21). A marked chunk is skipped only as the tail: when it declares more bytes than
are left, or has a payload, a zero metadata or constant-pool offset, and ends exactly at the end
of the data (a header-only chunk keeps each parser's old handling).
The parse reads every chunk before it. An unfinished chunk followed by another chunk, and a
finished chunk cut off (duration and file state say finished), stay errors with their old
messages.

**Extension as built (2026-12-13), P2 (a) and P4 (a).** `formatVersion` 2 with flag bit 0,
*partial* (section 6). `RecordingIndex.Fingerprint` stops at an unfinished tail (the
`isUnfinishedTail` rule of P1): the tail is neither counted nor digested. The digest of the first
N chunks (`Fingerprint.prefixDigest`) is computed when asked for, by reading those N headers
again, and is `null`, failing the check, when one of them is no longer the chunk the fingerprint
saw. Keeping a digest per chunk (a `MessageDigest.clone()` each) cost the index build 2,408 bytes
more than its allocation budget on tck-test.jfr (`allocationTest`, JDK 8 and 21), so it was
dropped.

- *Answering.* When the index is partial or the file has an unfinished tail, an index answers when
  its chunks are exactly the file's finished chunks: count, positions, sizes and header digest.
  Size and mtime are not compared, since the unfinished chunk changes both. A complete index of
  chunks that are now followed by an unfinished chunk therefore still answers: the parse reads
  exactly those chunks (P1). A partial index of a file that has since finished does not.
- *Extending.* `RecordingIndex.isPrefixOf(fingerprint)`: same builder, fewer chunks than the
  file's finished chunks, and the same positions, sizes and prefix digest.
  `UntypedJafarParser.buildIndex(RecordingIndex prefix)` checks it against the fingerprint taken
  before the parse; when it holds, `onChunkStart` returns `false` for chunks 1 to N (they end as
  skipped and no event of theirs is visited) and their `ChunkStats` come from the prefix.
  Otherwise the whole file is read. A live file's fingerprints before and after the parse must
  agree on the finished chunks only.
- *Store.* `RecordingIndexStore` returns `EXTENDABLE`, with the stored index, where it returned
  `STALE` and the prefix check passes. `IndexedCounts` (the counting pass) and the `index` command
  extend from it and store the result; a partial index is stored like a complete one.
- *Tests.* `IndexExtensionTest` (parser-core): the extended index equals a full build for "A" grown
  to "A B" and "A B A" (tck-test.jfr's chunks); a prefix whose first chunk claims twice its events
  keeps that claim, chunk 1 ends skipped, and the events visited are exactly chunk 2's; a changed
  chunk header, another first chunk, an equal chunk count and a shrunk file are not extended; a
  partial index of a file ending in async-profiler's placeholder survives the codec, answers while
  the placeholder grows and the mtime moves, and is extended when a chunk finishes and when the
  recording finishes. `RecordingIndexStoreTest`: `EXTENDABLE` from the store, the `index`
  command and the counting pass extend and store, a partial index is stored and extended. Each of
  the four mechanisms (reuse, the prefix check before reuse, the skip of reused chunks, the live
  comparison) was reverted once and a named test failed.
- *Not done.* The work-counter budget cell of 16.5 (the listener check above stands in for it);
  a Jazzer seed with a placeholder chunk; a parse racing a writer that finishes a chunk mid-parse
  (the before/after comparison then fails the build with "changed while it was being indexed", by
  reasoning, not by a test). Go has no recording index, so there is nothing to port.

**P3 measured (2026-12-13).** Program: [`doc/performance/cp-sets/CpSets.java`](../performance/cp-sets/CpSets.java),
which decodes every constant-pool entry of every chunk at chunk end (as `JafarSources.loadEntries`
does) and collects the distinct strings found directly in the entries and the `javaName` of every
`java.lang.Thread` entry. Exact sets, UTF-8 bytes; Bloom filters were not measured. Same machine
as section 3.3 (4 processors), warm page cache.

Two recordings:
- **4.16 GB, 690 chunks.** The `MultiGbQueries.md` file: 690 copies of one 6.0 MB, 96 s chunk
  (`MultiGbQueries.md:31-37`).
- **11.4 MB, 9 chunks, 87 s.** Recorded for this: one jfr-shell JVM running the eight queries of
  `MultiGbQueries.md` section 2 over the 1.03 GB file 14 times with `-Djafar.index=false`,
  `settings=profile`, `jdk.ExecutionSample#period=2ms` and `maxchunksize=1M`, the same kind of
  workload as the 6.0 MB source. Its chunks differ.

| | 4.16 GB, per chunk (6.0 MB) | 11.4 MB, per chunk (0.48-1.46 MB, median 1.36 MB) |
|---|---|---|
| pool entries | 8,805 | 3,964-7,119 (median 4,407) |
| distinct strings | 3,588 | 2,080-3,384 (median 2,187) |
| their UTF-8 bytes | 118,300 (2.0% of the chunk) | 54,532-110,571 (median 56,808, 4.2% of the median chunk) |
| thread names | 42, 468 bytes | 39-76 (median 72), 759-1,599 bytes |

- **Size.** Exact string sets would add about 81.6 MB to the 4.16 GB file's index, against about
  2.3 MB for the version-1 contents (3.4 KB per chunk, section 6), so 35 times the index. Thread
  names alone add 323 KB.
- **Build cost on 4.16 GB, three runs each, alternating.**
  - A pass that reads metadata and checkpoints and decodes every pool entry: 14.04-15.84 s. Five
    more runs gave 12.03-15.85 s.
  - The same pass decoding only `java.lang.Thread` entries: 1.08-1.26 s.
  - `countEvents`, for scale: 3.18-3.38 s, plus one cold run of 40.18 s after the page cache was
    evicted.
  
  Decoding every entry takes 4.2-5.0 times the `countEvents` header walk measured alongside it (an
  index build is a header walk with start times, somewhat above `countEvents`, section 7.1). Thread-name sets cost at
  most a 1.1-1.3 s pass, measured on its own; folded into the header walk, the extra cost was not
  measured.
- **Hit rate on the `MultiGbQueries.md` rows.** Of the eight rows (`MultiGbQueries.md:45-52`),
  only two filter on a pooled string by equality: `sampledThread/javaName="main"` (row 48) and
  `="no-such-thread"` (row 49). Counts are already answered by the index (phase 3), and
  `ThreadPark[duration>1ms]` and the `groupBy` rows need decoded values.
  - `"main"` is in every chunk of both recordings, so no chunk can be skipped.
  - `"no-such-thread"` is in none, so every chunk can be skipped and the count is 0 without reading
    the file. It costs 7.23-7.48 s warm on 4.16 GB today (`MultiGbQueries.md:137`); with a set it
    would cost a fingerprint walk, about 1 ms warm (section 3.3). Expected, not measured.
- **How names spread over chunks (11.4 MB).** 466 distinct thread names; a name that exists is
  absent from 85.6% of the chunks on average. That average comes from Jafar's own worker threads:
  452 of the names are `jafar-chunk-parser-N` (`StreamingChunkParser.java:36`, numbered by a global
  counter), each in one or two chunks. Of the 14 other names, 12 are in every chunk (main, the JDK's
  system threads, the JFR threads); the two that are not are a third compiler thread and the
  JFR shutdown hook. In a JVM with long-lived threads, a name filter can skip chunks only for a name
  that is absent, or that belongs to a short-lived thread.

**P3 conclusion.** Do not build string sets. Full sets multiply the index size by 35, cost 4.2-5.0
header walks to build, and speed up one row of eight, only when the name is absent. A
thread-name-only set (about 0.5-1.6 KB and at most 1.3 s per 4.16 GB) is the only variant whose
cost is small. It is worth building only if absent-name lookups or short-lived threads turn out
to be common in real queries; this measurement has no evidence of that. Section 4.2 and decision O5
stand.

While measuring, the 4.16 GB file gave a few chunks with different strings in 6 of 8 runs, though
its chunks are identical. A data race in the reader of files over 2 GiB (`SplicedMappedByteBuffer`
bulk reads moved a position shared by all slices) let a string read copy bytes from elsewhere in
the file. It is fixed in the same branch (CHANGELOG, Fixed). The numbers above are from the fixed
reader.

| # | Question | Options | Recommendation |
|---|---|---|---|
| P1 | Should a recording with an unfinished trailing chunk be read? | (a) No, unchanged: the parse fails, and extension serves only files that grew and finished (concatenation, an async-profiler session that ended). (b) Yes: the parser reads the finished chunks and stops at an unfinished last chunk (placeholder size past EOF, or zero offsets, or duration 0), saying so; the index covers the finished prefix and is extended as chunks finish. | (b), as a separate parser task first: without it a live async-profiler file cannot be queried at all, and the extension's main case is that file. It is a parser behaviour change, so it needs the Go parity statement or a Go port, and "unfinished" must mean the last chunk only: an unfinished chunk in the middle stays an error. |
| P2 | Prefix trust: headers only, or a content digest per chunk? | (a) Headers, offsets and sizes (16.3, step 4). (b) Also a CRC-32C of each chunk's bytes, stored at build and rechecked on extension: reading the whole prefix again, at a cost not measured. | (a) for version-1 contents; (b) only together with constant-pool sets. |
| P3 | Constant-pool sets (4.2)? | (a) Build them. (b) Measure first: size per chunk, build cost on the 4.16 GB file, and the hit rate on the `MultiGbQueries.md` rows, then decide. (c) Drop them. | (b), as O5 already says; build nothing until the numbers exist. |
| P4 | File format? | (a) `formatVersion` 2 with a flag bit, "covers a prefix of a longer file" (with P1 (b)). (b) Keep version 1 and store only indexes of whole files. | (a) if P1 is (b); otherwise (b), since an extended index of a finished file is an ordinary version-1 index. |

### 16.5 Tests, if built

- **Differential (rule of section 9):** for a fixture concatenated with itself, and with a second
  fixture, the extended index answers every query of tests 1 to 3 as a scan does, on both readers.
- **Extension builds only the new chunks:** a work-counter cell (chunks walked equals appended
  chunks) next to the existing budget cells.
- **Prefix check fails closed:** a changed byte in any prefix chunk header, a changed prefix chunk
  size, a shrunk file, and a file whose first chunk differs each give a full rebuild, never an
  extension.
- **With P1 (b):** an async-profiler-shaped trailing chunk (placeholder header) is skipped with a
  message and gets no index entry; an unfinished chunk in the middle still fails; the Jazzer index
  target is unchanged, and a parser fuzz seed with a placeholder chunk is added.

## 15. What I did not verify

- No index code exists; sections 5 to 13 are design statements. The "with index" column of section
  8 is expected, not measured.
- The build and header-walk times come from throwaway code, two or three runs, one machine, on
  concatenated copies of one recording in which every type is in every chunk; a real long
  recording has more varied chunks, so the per-chunk entry count and the index size will differ.
  A parser-internal builder was not measured; section 3.3's, with per-event locking, is an upper
  bound.
- Whether `countEvents`'s header pass costs the same as the header walk under the type-filtered
  count of `MultiGbQueries.md` (8.18-10.40 s here against 6.96-7.54 s there) was not explained:
  different process (in-JVM against whole CLI) and a different session.
- Phase 0's gains and the size and cost of constant-pool sets (4.2) were not measured.
- The behaviour of JDK repository files while being written (header fields during a write, the
  features word) was not examined beyond the parser's existing checks.
- That a concurrent reader of `EventCountCache` can see a truncated file is read from the code
  (`EventCountCache.java:80`), not reproduced.
- `hdump-parser`'s missing identity check was read from `HeapDumpImpl.checkValidIndexes`; I did not
  check whether another layer guards it.
