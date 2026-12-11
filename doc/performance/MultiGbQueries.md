# JfrPath queries on multi-GB recordings

Measured 2026-11-26, to settle the condition the brainstorm put on steps 3 and 4 of "JFR as a
query engine" (constant-pool predicate rewriting and a per-chunk sidecar index): build them "only
if multi-GB recordings are still not interactive". Until now every benchmark used the 124.8 MB
generated recording (`doc/plans/jfrpath-predicate-pushdown.md`, section 3).

**Answer: they are not interactive.** On a 4.1 GB recording of real profiling events, every query
takes 7 to 40 s with a warm page cache and 10.5 to 39 s cold. The floor is the walk over event
headers, about 1.5 s per GB warm, which neither step 3 nor a faster decoder removes.

Measuring also found a bug that made every filtered query 3.4x slower than it needed to be. It is
fixed in the same change (section 4).

## 1. Method

- **Machine.** 4 processors (Intel Xeon @ 2.10 GHz), 15 GB RAM, so a 4.1 GB file fits in the page
  cache. The chunk parser uses `max(availableProcessors - 2, 1)` threads by default
  (`StreamingChunkParser.java:78`), 2 here, so a larger machine
  will be faster on everything except the single-threaded parts.
- **Build.** `jfr-shell` and the `jafar` backend built from `main` at `6e7e8c6a`, plus the fix in
  section 4 where noted, run on JDK 25 with an empty plugin directory and
  `-Djfr.shell.backend.jars` pointing at the built backend.
- **Timing.** The wall time of a whole `jfr-shell show <file> <query>` process, three runs per
  cell. It includes JVM start-up, which is about 0.9 s (the 120 MB rare-type row). There is no
  error estimate beyond the spread of the three runs.
- **Cold runs.** One run per query, after `sync; echo 3 > /proc/sys/vm/drop_caches`.
- **Synthetic recordings.** `PushdownRecording` (the generator `QueryPushdownBenchmark` uses)
  with 32, 256 and 1024 segments: 124.9 MB, 1.01 GB and 4.14 GB. Per segment: 100,000
  `bench.Common`, 10,000 `bench.Sampled` (with stack traces) and 10 `bench.Rare` events.
- **Realistic recordings.** One 6.0 MB, 96 s recording of a busy JVM made with `settings=profile`
  and `jdk.ExecutionSample#period=2ms`: jfr-shell itself running queries over the 1 GB synthetic
  file. It holds 71,718 execution samples, 27,293 allocation samples, 2,322 park events and 95
  `jdk.ResidentSetSize` events. It was concatenated 20, 170 and 690 times, giving 120.7 MB,
  1.03 GB and 4.16 GB. A JFR chunk is self-contained, so concatenation gives a valid recording,
  which is also how `jfr assemble` works. The copies repeat the same constant pools and
  timestamps, which no query below depends on.

## 2. Realistic recordings

Seconds, three warm runs, then one cold run on 4.16 GB. Built with the fix in section 4.

| Query | 120.7 MB | 1.03 GB | 4.16 GB warm | 4.16 GB cold |
|---|---|---|---|---|
| `events/jdk.ResidentSetSize \| count()` (rarest type) | 0.97-1.08 | 2.37-2.61 | 6.96-7.54 | 12.85 |
| `events/jdk.ThreadPark[duration>1ms] \| count()` | 0.91-1.07 | 2.23-2.66 | 7.70-8.25 | 10.56 |
| `events/jdk.ExecutionSample \| count()` | 1.01-1.25 | 3.82-4.06 | 12.38-12.82 | 16.34 |
| `events/jdk.ExecutionSample[sampledThread/javaName="main"] \| count()` | 1.38-1.43 | 4.48-4.95 | 16.03-16.65 | 19.83 |
| `events/jdk.ExecutionSample[sampledThread/javaName="no-such-thread"] \| count()` | 1.29-1.48 | 4.70-5.23 | 17.48-18.74 | 20.36 |
| `events/jdk.ObjectAllocationSample \| groupBy(objectClass/name, ...)` | 1.29-1.34 | 4.16-4.36 | 14.17-14.46 | 17.70 |
| `events/jdk.ExecutionSample \| groupBy(sampledThread/javaName, ...)` | 1.38-1.53 | 5.30-5.71 | 19.01-21.04 | 21.69 |
| `events/jdk.ExecutionSample \| groupBy(stackTrace/frames[0]/method/name, ...)` | 1.91-2.41 | 9.80-11.53 | 37.08-39.85 | 38.71 |

Every query is linear in the file size. The rarest type's count rises by 4.83 s between 1.03 GB
and 4.16 GB, so the header walk alone costs about 1.5 s per GB warm and, from the cold column,
about 3 s per GB when the file has to be read from disk.

## 3. What this says about steps 3 and 4

**Step 3, constant-pool predicate rewriting, saves at most about a third.** It would turn
`sampledThread/javaName = "no-such-thread"` into an empty set of thread ids and skip the type's
events without decoding them. The best that can give is the cost of walking those events' headers.
That is between the rarest-type count (6.96-7.54 s) and the count of the same type (12.38-12.82 s),
against 17.48-18.74 s today: still 7 to 13 s on 4.16 GB. Step 3 does not make the query
interactive, and it helps only predicates on constant-pool fields.

**Step 4, a per-chunk sidecar index, removes the floor only for what it stores.** It can answer
counts by type, the presence of a type and per-chunk time bounds without reading the recording,
so those queries would cost little more than start-up (expected, not measured). It does not help a `groupBy` over decoded values, the 14 to 40 s
rows, unless the index also stores those aggregates. One more limit: chunk skipping by type pays
only for types that are absent from most chunks. Periodic and sampled events appear in every
chunk of a continuous recording, as they do in every chunk here.

**What would move every row** is the per-event cost on the parallel path: the parser ran 2 chunk
threads on this 4-processor machine, so neither the header walk nor decoding used half the CPUs.
That was not measured here.
It has since been measured: [ParserParallelism.md](ParserParallelism.md). The default became one
thread per processor, and four aggregations stopped serializing on a lock.

## 4. Found while measuring: filters threw an exception per event

On the 1 GB synthetic file, `events/bench.Common[bucket=7] | count()` took 27.1-29.4 s, but
`events/bench.Common | groupBy(bucket)`, which reads the same field from the same events, took
7.9-8.7 s. A JFR profile of the filtered query, compared with `jfr-shell compare`, put
`Integer.parseInt` and `NumberFormatException` construction on 26% of the stacks, under
`PathValues.buildPathTokens`. A filter resolves its field path for every event it tests, and
`buildPathTokens` told a field name from an index by calling `Integer.parseInt` and catching the
exception: one throw per path segment per event. `groupBy` builds its tokens once per query
(`Aggregations.java:575`), so it never paid this.

The fix checks the characters before parsing. Synthetic recordings, seconds, three runs each:

| Query | File | Before | After |
|---|---|---|---|
| `events/bench.Common[bucket=7] \| count()` | 124.9 MB | 4.34-4.43 | 1.77-1.96 |
| | 1.01 GB | 27.09-29.45 | 7.99-8.33 |
| | 4.14 GB | 110.6-117.1 | not re-run |
| `events/bench.Common[payload="payload-7-no-such"] \| count()` | 124.9 MB | 4.09-4.37 | 1.72-2.10 |
| | 1.01 GB | 23.64-24.34 | 8.13-8.73 |
| | 4.14 GB | 107.8-118.6 | not re-run |

The counts are the same before and after (12,512 and 100,096 matches; 0 for the payload filter).
In the same session, the unaffected `groupBy(bucket)` on 1.01 GB took 9.38-9.80 s after the
change against 7.92-8.66 s before it. Its code did not change, so that spread is how much two
sessions on this machine differ, and it bounds how exact the "after" numbers above are.

The same profile comparison exposed a second bug: `JfrCompare.stableName` kept the per-JVM
`/0x...` address of hidden classes whose name has no `$`, such as Jafar's generated
`UntypedDeserializer_<type>_<n>` classes, so `jfr-shell compare` and perf-ab attribution showed
each of them as removed on one side and new on the other. It is fixed in the same change.

## 5. Not verified

- Recordings from real production services. The realistic file is one JVM's 96 s of profiling,
  repeated; a service with more threads, deeper stacks or more event types will decode
  differently.
- Larger machines. Every number comes from one 4-processor machine with 2 parser threads.
- Files larger than the page cache. 4.16 GB fit in 15 GB of RAM; a cold run is the only case
  where reading from disk was measured, and only once per query.
- The peak resident set sizes (up to 6.8 GB for the 4.14 GB file) were read from `wait4` and were
  not broken down. Mapped file pages would count toward them; whether the heap grows with the file
  was not checked.
- The JDK backend (`jfr-shell-jdk`) was not measured.

## 6. Re-measured 2026-12-06

The same 8 queries on the same 4.16 GB realistic recording, with the same harness (whole `jfr-shell
show` processes, 3 warm runs, then 1 cold run after `drop_caches`), on `main` at `babef3ed` plus
`028b81dc` (a compare change that no query below uses). Seconds:

| Query | 2026-11-26, warm | 2026-12-06, warm | 2026-12-06, cold |
|---|---|---|---|
| `events/jdk.ResidentSetSize \| count()` (rarest type) | 6.96-7.54 | 3.77-3.95 | 6.40 |
| `events/jdk.ThreadPark[duration>1ms] \| count()` | 7.70-8.25 | 4.05-4.19 | 5.87 |
| `events/jdk.ExecutionSample \| count()` | 12.38-12.82 | 4.18-4.57 | 6.00 |
| `events/jdk.ExecutionSample[sampledThread/javaName="main"] \| count()` | 16.03-16.65 | 7.09-7.60 | 8.25 |
| `events/jdk.ExecutionSample[sampledThread/javaName="no-such-thread"] \| count()` | 17.48-18.74 | 7.23-7.48 | 8.62 |
| `events/jdk.ObjectAllocationSample \| groupBy(objectClass/name, ...)` | 14.17-14.46 | 5.98-6.47 | 8.12 |
| `events/jdk.ExecutionSample \| groupBy(sampledThread/javaName, ...)` | 19.01-21.04 | 7.05-7.88 | 9.29 |
| `events/jdk.ExecutionSample \| groupBy(stackTrace/frames[0]/method/name, ...)` | 37.08-39.85 | 16.20-17.14 | 18.19 |

Every result is the same as on 2026-11-26. In between came the parser's thread-per-processor default
and the lock-free aggregations ([ParserParallelism.md](ParserParallelism.md), #315), the header-only
`count()` (#271), parsing each filter path once (#317), and other JfrPath fixes (#310-#316) that were
not measured separately; the table shows their sum, not any one's share.

The floor (section 2) is now about 3.8 s warm for the rarest type, of which about 0.9 s is JVM
start-up: the sidecar index ([jfr-sidecar-index.md](../plans/jfr-sidecar-index.md)) would be judged
against these numbers.

Not verified for this section: it ran on a different virtual machine than sections 2-4 (same CPU
model string, 4 processors, 15 GB RAM; another kernel build), so part of the difference may be the
machine; the load average was not logged, though no other job was started during the runs.

## 7. With the recording index (2026-12-06)

Phases 1 and 2 of [jfr-sidecar-index.md](../plans/jfr-sidecar-index.md) on the same machine type,
files and harness shape as section 6: whole `jfr-shell show` processes (JVM start-up included),
built from this branch's jars on JDK 25 with an empty plugin directory. jafar-mcp's
`jfr_list_types` with `scan=true` (which runs `countAllEventTypes`) is timed as the tool call alone,
after `initialize` and `jfr_open`, one server per run. Three configurations, interleaved in a
rotating order in each of 3 rounds: **off** (`-Djafar.index=false`), **build** (index on, empty cache
directory: the run builds and stores the index), **valid** (index on, cache holding a valid index).
The 1-minute load average, logged before each run, was 1.9 to 4.7; nothing but these runs was
started. Seconds, 3 runs each, warm page cache:

| Query | 4.16 GB off | 4.16 GB build | 4.16 GB valid | 1.03 GB off | 1.03 GB build | 1.03 GB valid |
|---|---|---|---|---|---|---|
| `events/jdk.ResidentSetSize \| count()` | 3.54-5.11 | 4.62-4.90 | 1.22-1.36 | 1.59-1.62 (one cold run: 43.4) | 1.89-2.07 | 0.58-0.76 |
| `events/jdk.ExecutionSample \| count()` | 4.09-4.12 | 4.57-5.19 | 1.20-1.25 | 1.69-1.85 | 1.84-2.13 | 0.71-0.75 |
| `events/jdk.ThreadPark[duration>1ms] \| count()` (control) | 3.69-4.00 | 3.88-4.06 | 4.01-4.39 | 1.63-1.76 | 1.59-1.68 | 1.73-1.88 |
| `jfr_list_types` `scan=true`, the call only | 3.31-3.43 | 3.41-3.82 | 0.074-0.097 | 0.97-1.02 | 1.04-1.07 | 0.034-0.039 |

Index files: 2,375,876 bytes for the 4.16 GB file (690 chunks, 0.057%), 587,076 bytes for 1.03 GB
(170 chunks). Every result is the same in every configuration.

- **A valid index** answers `count()` in 1.2-1.4 s on 4.16 GB, of which about 0.9 s is JVM start-up
  (section 1), and `countAllEventTypes` in under 0.1 s. The rest is reading the index (2.4 MB, CRC,
  the chunk-header walk) in a cold JVM.
- **Building it** is the counting pass with start times: 0.1 to 1 s more than the pass without an
  index on 4.16 GB, once.
- **The control query** cannot use the index (its predicate needs decoded values, and
  `jdk.ThreadPark` is in every chunk), and it was 0.1 to 0.4 s slower with a valid index in every
  round on both files: the lookup reads and checks the whole index before the parse. Broken down
  on 2026-12-11 (below): a per-process cache would not remove it.
- The 43.4 s run is the first read of the 1.03 GB file after the 4.16 GB runs had evicted it from
  the page cache; it is not an index effect, and it is excluded from the range.

Not verified for this section: cold runs (no `drop_caches`), the TUI summary and `ask` paths (they
share `IndexedCounts` with `count()`), `jafar-shell` (the second shell; it uses the same
`JfrPathEvaluator`), and machines other than this 4-processor one.

### 7.1 The lookup's cost, measured (2026-12-11)

On `main` at `b534f29e`, with the 4.16 GB recording's index (2,375,876 bytes) in a scratch cache:

- **What one lookup costs.** A harness calling the store directly, six rounds in one JVM: reading
  and decoding the index took 28.3 ms the first time and 11.6-22.9 ms after; the chunk-header walk
  (the fingerprint) 14.1 ms the first time and 1.1-2.5 ms after; the whole `lookup` 26.0 ms the
  first time and 14.1-18.7 ms after. So about 45 ms in a cold JVM and about 15 ms in a warm one.
- **How many lookups a query makes.** One. With the store's debug log on, `show` of
  `events/jdk.ThreadPark[duration>1ms] | count()` and of `events/jdk.ExecutionSample | count()` each
  logged one lookup.
- **The control query again**, `events/jdk.ThreadPark[duration>1ms] | count()`, whole `jfr-shell show`
  processes, index off (`-Djafar.index=false`) against a valid index, 8 alternating rounds: median
  3.55 s off (3.23-4.61), 3.69 s with the index (3.51-4.45); the indexed run was faster in 21 of the
  64 pairs, load average about 3.7. A difference of about 0.14 s that this sample cannot separate
  from noise, of the size a cold-JVM lookup and the index classes' loading would explain.

So a per-process cache of the decoded index (open decision 1 of #363) would not help a one-shot
query, which looks the index up once, and would save at most about 15 ms per query in a long-lived
process (the MCP server, the interactive shell). It was not built; reading the index lazily
(decoding only the types a query names) would be the remedy if the cold-JVM cost ever matters.


### 7.2 Ranged counts with the index (2026-12-11)

Phase 3 of [jfr-sidecar-index.md](../plans/jfr-sidecar-index.md): a `count()` whose filter tests
only `startTime` counts the chunks in which every event of the type starts inside the range from
the index, and reads only the chunks the range cuts through. Whole `jfr-shell show` processes from
the `index-phase3` branch's jars (commit `deb6b566` plus documentation), JDK 25, empty plugin
directory, a scratch index directory holding a valid index of each file; **off** is
`-Djafar.index=false`. One warm-up round, then 3 rounds, each query run off and with the index
alternately (the order alternating between queries and rounds). 1-minute load average 2.47-4.32
before the runs. Seconds, 3 runs each; every result was the same in both configurations:

| File | Query (`events/T[...] \| count()`) | Off | With the index | Chunks counted / read / skipped (debug log) |
|---|---|---|---|---|
| 4.16 GB, 690 chunks | `jdk.ExecutionSample`, a range holding every chunk (`startTime >= S-60s and startTime <= E+60s`) | 6.50-7.28 | 1.18-1.38 | 690 / 0 / 0 |
| | `jdk.ExecutionSample[startTime >= S+47.9s]` (the second half of every chunk) | 6.06-6.46 | 5.68-6.65 | 0 / 690 / 0 |
| | `jdk.ExecutionSample[startTime <= S+10s]` (a bound inside every chunk) | 6.46-6.87 | 5.99-7.09 | 0 / 690 / 0 |
| 1.03 GB, 170 chunks | the range holding every chunk | 2.51-3.01 | 0.79-0.88 | 170 / 0 / 0 |
| | the second half of every chunk | 2.43-2.52 | 2.36-2.55 | 0 / 170 / 0 |
| | a bound inside every chunk | 2.23-2.70 | 2.39-2.61 | 0 / 170 / 0 |
| 125 MB, 32 chunks (`p32.jfr`) | `bench.Common`, a range over the middle half of the recording | 1.49-1.87 | 0.47-0.56 | 16 / 0 / 16 |
| | `bench.Common[startTime <= <middle of chunk 17>]` | 1.26-1.84 | 0.56-0.77 | 16 / 1 / 15 |

(`S` and `E` are the chunks' common start and end.) **The two realistic files cannot show a range
over half the recording:** they are one 6 MB recording repeated (section 1), so every chunk has the
same start, duration and per-type start times, and any time range holds every chunk, misses every
chunk, or cuts through every chunk. "Half of the recording" in time is therefore the second half
of every chunk, which the index cannot count, and those rows are within noise of the scan (the
lookup's cost, section 7.1, is in them). The half-recording and bound-inside-one-chunk cases were
run on `p32.jfr`, a generated 32-chunk recording of three event types with distinct chunk times:
the chunks inside the range are counted, those outside are skipped, and the one chunk the bound
cuts through is read. Not measured: cold runs, other machines, and a real long recording whose
chunks differ.
