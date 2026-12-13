# JFR reader: constant-pool indexing and lookup — 2026-12-13

The JFR reader (`parser-core`, `parser-codegen`) before and after, on the same machine in the same
session. "Before" is `main` at `c58ce61`; both were built as jars and run alternately.

## Environment and method

- Intel Xeon @ 2.30 GHz, 4 vCPUs (a shared cloud container), 16 GB of memory, Linux 6.18, Ubuntu OpenJDK
  21.0.13.1+2, `-Xmx8g` for the large recordings and `-Xmx2g` for `tck-test.jfr`, default
  collector and compilers.
- The harness is a scratch program, **not committed**: one JVM per run; one shared
  `ParsingContext`; warm-up parses, then measured parses; wall time per parse, and allocated bytes
  per parse from `com.sun.management.ThreadMXBean.getThreadAllocatedBytes` summed over the
  calling thread and the parser's pool threads. Three workloads:
  - **untyped count**: `newUntypedParser(file)`, one handler for every type that counts the event
    (no value is read, so constant-pool entries are indexed and never decoded);
  - **untyped touch**: the same, and the handler walks every value of the event map to depth 8,
    which decodes the referenced constant-pool entries;
  - **typed**: `newTypedParser(file)` with handlers for `jdk.ExecutionSample`,
    `datadog.ExecutionSample` and `jdk.GCHeapSummary` that read the start time, the thread and
    every frame of the stack trace.
- A "pair" is one run of the old jars followed by one of the new. The figure per run is the
  minimum over its measured parses for the large recordings (3 to 6 parses) and the 10th
  percentile for `tck-test.jfr` (200 parses; 20 for touch). The table gives the best run of each
  side and the range of the per-pair differences. One new-side run of `test-jfr.jfr` measured
  1,102 ms against 831 ms in the other pair: the machine is shared, and single runs are not
  comparable.

Inputs:

| Name | Bytes | Events | What |
|---|---|---|---|
| `test-ap.jfr` | 178,962,375 | 2,914,799 | the async-profiler recording `./get_resources.sh` downloads (doc/agents/Build.md) |
| `test-jfr.jfr` | 1,775,607,494 | 12,972,157 | the JDK recording from the same script |
| `tck-test.jfr` | 2,318,517 | 67,657 | committed, `jfr-shell-tck/src/main/resources`, two chunks |

## Results

| Input | Workload | Before | After | Best vs best | Per pair |
|---|---|---|---|---|---|
| `test-ap.jfr` | untyped count | 746.0 ms | 519.0 ms | −30% | −25% to −32% (3 pairs) |
| `test-jfr.jfr` | untyped count | 1,320.4 ms | 831.4 ms | −37% | −20%, −37% |
| `test-ap.jfr` | typed | 5,343.7 ms | 4,425.0 ms | −17% | −11%, −23% |
| `tck-test.jfr` | typed | 8.52 ms | 6.72 ms | −21% | −17% to −24% (3 pairs) |
| `tck-test.jfr` | untyped touch | 193.6 ms | 177.6 ms | −8% | −8% to −10% (3 pairs) |
| `tck-test.jfr` | untyped count | 6.72 ms | 6.44 ms | within the spread | −4%, −3%, −1% |

Allocated bytes per parse in this harness did not change: `test-ap.jfr` untyped count
1,057,415,168 to 1,057,415,264 before and 1,057,415,768 after; `test-jfr.jfr` 6,273,607,248 and 6,273,651,672
before (two runs), 6,273,641,432 and 6,273,641,464 after; `tck-test.jfr` untyped count 35,471,920 to 35,502,160
before (three runs), 35,471,952 after. The allocation gate, which pins the JVM to C1, measures
about 131 KB less per parse of `tck-test.jfr` (below).

## What changed, and what each part is for

A profile of the old reader (JFR execution samples) put 63 to 67% of an untyped count of the large
recordings in indexing the constant pools, 43 to 60% of it inside `TypeSkipper.skip`, and 44% of
the typed parse in constant-pool lookup.

1. **Runs of varints are skipped in one call.** `TypeSkipper` executed one instruction and one
   `RecordingStream.readVarint()` per numeric field of every constant-pool entry. It now knows,
   per instruction, how many varint instructions follow without a break, and skips a run with
   `RecordingStream.skipVarints(n)`: one loop over the buffer by absolute index, with one position
   update at the end. An array whose element is all varints (a stack trace's frames) is skipped as
   `count × parts` varints, and so are the characters of a UTF-16 string. Buffers spliced from
   several mappings keep the old one-at-a-time loop. Measured alone, as a prototype: untyped count
   of `test-ap.jfr` 709, 735 and 696 ms before, 535, 519 and 489 ms after.
2. **A constant-pool lookup probes the decoded entries first.** `MutableConstantPool.get` probed
   the offset table, then the entry table; every lookup after the first of an entry now takes one
   probe. Measured alone, as a prototype: typed parse of `test-ap.jfr` 5,758, 5,608 and 5,597 ms
   before, 4,705, 5,222 and 4,540 ms after.
3. **No compare-and-set, and no allocation, per indexed entry.** `MetadataClass.skipDirect` ran
   `updateAndGet` with a lambda capturing `this` for every entry; it reads the field first.
   `CheckpointEvent` recorded an entry's offset with `containsKey` and then `put`, two probes; it
   uses one `putIfAbsent`. Measured alone, once, as a prototype: about −6% on the untyped count;
   under C1 the lambda
   was 16 bytes per entry, which is the 131 KB of the allocation gate (8,466 entries × 16 =
   135,456 bytes; with only this change reverted, `parser-core.untyped.tck-test.jfr.jdk21`
   measures 44,219,896 against 44,085,064).

Tried and dropped: decoding every event into a lazy map allocated 42 to 45% less on the untyped
count but was slower for a consumer that iterates the map.

## Gates

- Work budgets: `varints.read` fell in every cell (untyped `tck-test.jfr`: 811,261 to 730,157),
  because varints skipped in bulk are not `readVarint` calls. No other counter moved. The bytes
  scanned are the same: this counter no longer sees the numeric fields of indexed entries
  (doc/plans/work-budgets.md, section 8).
- Allocation budgets: every JFR key re-tightened, JDK 21 and JDK 8
  (`gradle/allocation-budgets.properties`, the note dated 2026-12-13).

## Not measured

- JMH (`:parser-core:jmh`, `:parser-codegen:jmh`) was not run.
- Other JDK builds, other collectors, and a machine that is not shared.
- Recordings read through `SplicedMappedByteBuffer` (files larger than one mapping): they keep the
  old per-varint skip, so gain there is limited to parts 2 and 3. `test-jfr.jfr` at 1.78 GB is
  below that size.
