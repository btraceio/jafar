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
- Parse time is the **best 10th percentile of the three runs**. Run-to-run spread on this machine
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
| `real-x150` | parse | 40.2 ms | 19.1 ms | 2.1x |
| | allocated per parse | 156,437,896 | 82,083,176 | −48% |
| | retained | 61,788,296 | 54,255,896 | −12% |
| | consume | 2.18 ms, 6,350,400 B | 1.30 ms, 0 B | |
| `samples` | parse | 41.5 ms | 11.3 ms | 3.7x |
| | allocated per parse | 139,770,576 | 32,622,688 | −77% |
| | retained | 57,547,704 | 28,809,288 | −50% |
| | consume | 41.7-64.6 ms, 19,200,032 B | 23.1-42.2 ms, 32 B | time too noisy to rank |
| `conv-multi-cpu` | parse | 51.8 µs | 27.4 µs | 1.9x |
| | allocated per parse | 257,064 | 144,312 | −44% |
| | retained | 99,824 | 89,520 | −10% |
| | consume | 2.88 µs, 10,912 B | 1.94 µs, 32 B | |
| `ap-cpu` | parse | 25.7 µs | 14.7 µs | 1.7x |
| | allocated per parse | 137,248 | 77,800 | −43% |
| | retained | 49,960 | 49,360 | −1% |
| | consume | 1.67 µs, 7,840 B | 1.19 µs, 32 B | |

The `samples` consume time is dominated by cache misses walking 25,000 stacks in random order and
moved between 23 and 65 ms across runs for both readers; only its allocation is a result.

Allocation budget (`otlp-parser.parse.minimal`, one sample): 4,272 bytes before on this JDK
build, 2,944 after.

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

Steps 2, 3, 6 and 7 are the case file of
[R12](../../../doc/agents/Verification.md#r12-time-the-reader-of-a-structure-not-only-the-code-that-builds-it).

## Same results as before

`OtlpReaderDifferentialTest` runs both readers on the nine real files, two built profiles and
20,000 seeded mutations of them, and requires equal data (both directions, `hashCode` and
`toString` too) or the same exception class with the same message. During the work the same
comparison ran on 410,000 mutated inputs (seeds 42, 7, 1 and 99) without a difference; about a
third of them still parse and two thirds fail.

That includes what the previous reader does with a malformed file, which this change keeps on
purpose and does not endorse: a length is not checked against the enclosing message or the file, so
a file cut inside a skipped field reads without error, and a string length past the end of the file
fails with `StringIndexOutOfBoundsException` rather than `IOException` (about 12% of the failing
mutations).

## What is left

After the change, per parse of `samples`: 28.8 MB is the result, 8.2 MB the file, and about
3.8 MB the growth of the sample, stack and location spines (`ArrayList`, then `List.copyOf`). A
count pass could remove most of that last part; it was not tried. On `real-x150` the retained
bytes are the model's own (a `Location`, a `Line`, a one-element list and a `Function` per frame,
and the strings), which only a change to `OtlpProfile` could shrink.

Not measured: any other JDK build or collector, a machine with a quiet CPU, and the file read
(`Files.readAllBytes`), which is unchanged.
