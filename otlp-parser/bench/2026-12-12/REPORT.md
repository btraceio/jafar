# otlp-parser: the reader rewritten around one cursor — 2026-12-12

`OtlpReader` before and after, on the same machine in the same session. "Before" is the reader as
it was, kept unchanged in the tests as `ReferenceOtlpReader`; it is also the oracle that holds the
new reader to the same results (below).

## Environment and method

- Intel Xeon @ 2.30 GHz, 4 vCPUs (a shared cloud container), Linux 6.18, Ubuntu OpenJDK
  21.0.13.1+2, `-Xms2g -Xmx2g -XX:+UseSerialGC`.
- `./gradlew :otlp-parser:bench` and `./gradlew :otlp-parser:bench -Preader=reference`
  (`OtlpParseBench`, in the test sources), run alternately three times each. The input is read
  into memory first, so the file read is not in the figures.
- Parse time is the **best 10th percentile of three runs**. The "before" runs and the runs of
  steps 1-8 below were alternated. The final state (steps 9 and 10) was measured in three runs
  afterwards, not alternated with "before"; against step 8 it was alternated four times and
  showed no time difference outside the spread (the step 8 times were 19.1 ms, 11.3 ms, 27.4 µs
  and 14.7 µs). Run-to-run spread on this machine
  was up to 12% for one reader (19.1 to 21.1 ms on `real-x150`), so a single run each would not
  have ranked two close variants; every variant below was accepted or dropped on alternated runs.
  Allocated bytes (`ThreadMXBean.getThreadAllocatedBytes`) and retained bytes (heap in use after
  `System.gc()`, with the result held and without) were identical in all three runs.
- "Consume" is one pass over the result the way `otlp-shell` reads it
  (`OtlpPathEvaluator.value`, `OtlpProfileReader.frames`): per sample, the values summed, the
  attribute indices and the stack's location indices walked, every list by an enhanced `for`.

Inputs:

| Name | Bytes | What |
|---|---|---|
| `real-x150` | 13,850,100 | the eight readable async-profiler 4.6 files of `otlp-shell/src/test/resources/real`, concatenated 150 times. A valid `ProfilesData` (repeated fields append); 1,200 profiles, dominated by dictionaries (196,350 locations, 185,550 functions, 206,581 strings, 52,050 samples) |
| `samples` | 8,173,553 | built by the benchmark, seed 7: one profile, 150,000 samples, 25,000 stacks of 8-79 frames, 6,000 functions; one sample in ten carries 1-20 values and timestamps |
| `conv-multi-cpu` | 21,656 | `jfrconv -o otlp` output, as committed |
| `ap-cpu` | 10,411 | async-profiler agent output, as committed |

## Results

| Input | | Before | After | |
|---|---|---|---|---|
| `real-x150` | parse | 40.2 ms | 18.3 ms | 2.2x |
| | allocated per parse | 156,437,896 | 80,346,128 | −49% |
| | retained | 61,788,296 | 52,519,496 | −15% |
| | consume | 2.18 ms, 6,350,400 B | 1.13 ms, 0 B | |
| `samples` | parse | 41.5 ms | 11.6 ms | 3.6x |
| | allocated per parse | 139,770,576 | 29,021,624 | −79% |
| | retained | 57,547,704 | 25,209,288 | −56% |
| | consume | 41.7-64.6 ms, 19,200,032 B | 31.5-42.3 ms, 32 B | time too noisy to rank |
| `conv-multi-cpu` | parse | 51.8 µs | 28.4 µs | 1.8x |
| | allocated per parse | 257,064 | 140,896 | −45% |
| | retained | 99,824 | 85,912 | −14% |
| | consume | 2.88 µs, 10,912 B | 1.91 µs, 32 B | |
| `ap-cpu` | parse | 25.7 µs | 15.1 µs | 1.7x |
| | allocated per parse | 137,248 | 75,848 | −45% |
| | retained | 49,960 | 47,408 | −5% |
| | consume | 1.67 µs, 7,840 B | 1.16 µs, 32 B | |

The `samples` consume time is dominated by cache misses walking 25,000 stacks in random order and
moved between 23 and 65 ms across runs for both readers; only its allocation is a result.

Allocation budget (`otlp-parser.parse.minimal`, one sample): 4,272 bytes before on this JDK
build, 2,896 after.

## What changed, in the order it was tried

Each step was measured against the one before; the last column is what decided it.

| # | Change | Outcome | Evidence |
|---|---|---|---|
| 1 | One cursor: a varint is decoded once (was `readVarint` then `varintLen` over the same bytes). No `Raw*` object per message: `Sample`, `Stack`, `Location`, `Line` are built as their message ends; functions, mappings and attributes wait for the string table as numbers in `long[]` stores. Repeated numbers are collected in scratch arrays reused for the whole file | kept | `real-x150` 57 → 33 ms, allocation 170.3 → 108.3 MB (file read included in these two) |
| 2 | Lists over `long[]`/`int[]` for three elements and more, `List.of(...)` below | **dropped** | parse −17%, but consume 2.3 → 5.9 ms and 6.35 → 14.6 MB a pass: three list classes at one call site |
| 3 | One list class for every size, the empty list included, with its own iterator | kept | consume 1.55 ms, 0 B; retained −10% |
| 4 | One- and two-byte fast path in `varint()` | kept | parse −8 to −11% on all four inputs |
| 5 | Packed `int32` loop on a local cursor with the one-byte case inlined | **dropped** | `samples` 14.9 → 16.5 ms on alternated runs; no gain elsewhere |
| 6 | A separate class for a one-element list | **dropped** | `samples` retained 36.5 → 26.4 MB, but consume allocation back to 3.5 MB (`real-x150`) and 10.8 MB (`samples`) a pass |
| 7 | One class with two shapes: a single number in a field, or an array | kept | `samples` retained 36.5 → 28.8 MB, parse −11%, consume still 0 B |
| 8 | Scratch arrays and stores start at 2-8 elements instead of 16-64 | kept | minimal profile 4,864 → 2,944 B a parse; no time change on alternated runs |
| 9 | The scratch of a packed field grows as elements arrive; steps 1-8 sized it from the field's declared length | kept, for correctness | found by review: a length is not checked against the file, so 6 MB of `0xff` in a packed `values` field asked for a 48 MB array and ended in `OutOfMemoryError` at `-Xmx64m` where the previous reader reports `IOException: Malformed protobuf: varint exceeds 64 bits`. Now the same `IOException`. `samples` 13.8 → 14.4 ms together with step 10, inside the spread |
| 10 | One-element lists of small numbers (an `int` below 1,024, a `long` below 128) are shared instances | kept | suggested and first measured by the review; `samples` retained 28.8 → 25.2 MB, allocated 32.6 → 29.0 MB; consume still 0 B |

Steps 2, 3, 6 and 7 are the case file of
[R12](../../../doc/agents/Verification.md#r12-time-the-reader-of-a-structure-not-only-the-code-that-builds-it).

## Same results as before

`OtlpReaderDifferentialTest` runs both readers on the nine real files, two built profiles and
20,000 seeded mutations of them, and requires equal data (both directions, `hashCode` and
`toString` too) or the same exception class with the same message. During the work the same
comparison ran on 560,000 mutated inputs (seeds 42, 7, 1 and 99 before step 9, seed 5 on the
final state) without a difference; about a third of them still parse and two thirds fail.

An independent review of the state after step 8 compared the two readers on inputs mutation of
real files does not reach: 26.7 million nested messages with lengths placing the cursor around
`Integer.MAX_VALUE`, 15.3 million enumerated field/wire-type/payload combinations, 1.6 million
structure-aware random messages and 119,000 hand-built edge cases. It found no difference in
results, and the heap-dependent one that step 9 removes. Those suites were not re-run on the
final state.

Two things the comparison cannot hold equal, both from that review:

- Once a throw site is JIT-compiled, HotSpot hands out a preallocated
  `ArrayIndexOutOfBoundsException` without a message, and it does so at a different call count
  for each reader. A cursor driven negative by an overflowing length leaks that exception from
  both readers; its message is equal only with `-XX:-OmitStackTraceInFastThrow`, which the
  module's tests now set.
- The lists differ from `List.copyOf` lists at the edges of the `List` contract: `contains(null)`
  and `indexOf(null)` answer `false`/`-1` instead of throwing `NullPointerException`; a `subList`
  or `listIterator` lets a call that changes nothing return instead of throwing; an index out of
  range is an `ArrayIndexOutOfBoundsException` for some sizes; they are not `Serializable`; and
  `List.copyOf(list)` copies. No caller in the repository depends on any of these (audited:
  `otlp-shell`, `jfr-mcp`, the tests).

That includes what the previous reader does with a malformed file, which this change keeps on
purpose and does not endorse: a length is not checked against the enclosing message or the file, so
a file cut inside a skipped field reads without error, and a string length past the end of the file
fails with `StringIndexOutOfBoundsException` rather than `IOException` (about 12% of the failing
mutations).

## What is left

After the change, per parse of `samples` (the bench parses from memory, so the file's 8.2 MB is
not in its figure): 25.2 MB is the result and about 3.8 MB the growth of the sample, stack and location spines (`ArrayList`, then `List.copyOf`). A
count pass could remove most of that last part; it was not tried. On `real-x150` the retained
bytes are the model's own (a `Location`, a `Line`, a one-element list and a `Function` per frame,
and the strings), which only a change to `OtlpProfile` could shrink.

A file above about 1 GB was not tried with either reader; the scratch and store sizes are `int`
arithmetic and are not guarded against overflow there.

Not measured: any other JDK build or collector, a machine with a quiet CPU, and the file read
(`Files.readAllBytes`), which is unchanged.
