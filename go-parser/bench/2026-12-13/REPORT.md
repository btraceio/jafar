# go-parser/jfr: compiled skip plans, fast varints, dense pool offsets — 2026-12-13

## Environment and method

- Shared 4-vCPU Linux container (Intel Xeon @ 2.30 GHz), go1.24.7 linux/amd64. Each benchmark
  binary pinned to one CPU (`taskset -c 1`).
- Base: `go-parser` at `main` 92f5e87. New: this change. Both built with `go test -c ./jfr`; the
  two binaries ran alternately, base then new, in each round.
- Benchmarks of `go-parser/jfr/bench_test.go`, with
  `JAFAR_BENCH_JFR=tck-test.jfr:test-ap.jfr` (`jfr-shell-tck/src/main/resources/tck-test.jfr`,
  2.2 MiB, 67,657 events; `test-ap.jfr` from `./get_resources.sh`, 179 MB async-profiler recording,
  2,914,799 events):

  ```
  ./jfr.test -test.run '^$' -test.benchmem -test.benchtime 3x \
    -test.bench 'Scan$|CountOnly$|CountOnlyReused|FullIteration$|FilteredReused|ResolveTopFrame|ResolveDeep|StringHeavy|Nested'
  ```

  5 alternated rounds; the table gives each side's median of the five. `ResolveTopFrame` and
  `ResolveDeep` skip themselves on `test-ap.jfr` (they do not fit in memory, see the README).
- The decoding benchmarks on `tck-test.jfr` allocate 45 MB per parse and moved by up to 50%
  between rounds of one binary (`CountOnly`: base 39.0–60.4 ms, new 33.0–49.2 ms). Their two rows
  were measured again with `-test.benchtime 2s`, 7 alternated rounds; both results are given.

## Results

| benchmark | recording | base | new | Δ | B/op base | B/op new |
|---|---|---:|---:|---:|---:|---:|
| `Scan` (headers only) | tck-test.jfr | 4.45 ms | 2.76 ms | −38% | 1,667,269 | 1,732,544 |
| | test-ap.jfr | 1,092 ms | 358 ms | −67% | 77,795,106 | 66,930,485 |
| `CountOnly` (decode, read nothing) | tck-test.jfr | 41.2 ms | 42.3 ms | +3% | 44,957,861 | 45,023,173 |
| | tck-test.jfr, 2s × 7 | 43.3 ms | 37.4 ms | −14% | 44,957,908 | 45,023,223 |
| | test-ap.jfr | 1,835 ms | 1,133 ms | −38% | 1,317,566,368 | 1,306,701,757 |
| `FullIteration` | tck-test.jfr | 40.2 ms | 35.3 ms | −12% | 44,957,861 | 45,023,173 |
| | tck-test.jfr, 2s × 7 | 61.1 ms | 57.1 ms | −7% | 44,957,908 | 45,023,224 |
| | test-ap.jfr | 2,009 ms | 1,104 ms | −45% | 1,317,553,301 | 1,306,701,757 |
| `CountOnlyReused` | tck-test.jfr | 26.4 ms | 16.7 ms | −37% | 3,471,133 | 3,530,669 |
| | test-ap.jfr | 1,439 ms | 638 ms | −56% | 101,371,464 | 90,494,781 |
| `FilteredReused` | tck-test.jfr | 9.32 ms | 7.08 ms | −24% | 1,913,504 | 1,978,576 |
| | test-ap.jfr | 1,722 ms | 743 ms | −57% | 101,066,554 | 90,202,504 |
| `ResolveTopFrame` | tck-test.jfr | 18.3 ms | 15.5 ms | −15% | 18,167,224 | 18,232,584 |
| `ResolveDeep` | tck-test.jfr | 39.2 ms | 34.2 ms | −13% | 34,693,522 | 34,795,485 |
| `StringHeavy` | tck-test.jfr | 9.76 ms | 7.69 ms | −21% | 6,275,160 | 6,340,440 |
| | test-ap.jfr | 1,150 ms | 364 ms | −68% | 77,798,088 | 66,958,853 |
| `Nested` | tck-test.jfr | 8.31 ms | 6.36 ms | −24% | 5,981,069 | 6,046,381 |
| | test-ap.jfr | 1,238 ms | 357 ms | −71% | 80,259,368 | 69,382,437 |

The first `CountOnly` row on `tck-test.jfr` is within that benchmark's noise (see method); the
longer run of the same two binaries puts it at −14%.

On the 1.78 GB JDK recording `test-jfr.jfr` (`./get_resources.sh`), a program that counts events
per type with `ParseWith` and hashes the counts took 8.46 s and 7.58 s at base and 3.14 s and
3.19 s new (two runs each, pinned), with the same result: 86 types, 12,972,157 events, digest
`1523f1a3f9d740ef`.

Allocation: about 65 KB more per parse on `tck-test.jfr` (the dense offset slices and the type
table, +4% on `Scan`), 10.9 MB less on `test-ap.jfr`, where the offset maps were large.

## What changed

Profiling `Scan` on `test-ap.jfr` at base: 73% of the CPU time in `skipTypeBody`, `skipField` and
`readVarint`. Indexing a checkpoint skips every constant pool entry once to record its offset, and
the skip walked each value field by field, comparing type names. After skip plans the pool offset
map was the next 18%.

1. **Skip plans** (`jfr/skipplan.go`). A type's inline encoding is compiled once, on first use,
   into a flat list of operations: runs of varints merged into one count, fixed-width fields merged
   into one width, strings, and arrays with a plan for their element. Java's `TypeSkipper` does the
   same (#369). A type whose fields do not all resolve, that contains itself through an array, or
   whose nesting passes `maxValueDepth` is not compiled and keeps the interpreted skip. A plan that
   fails replays the failing fixed-width run field by field, so the error and the reader position
   are those of the interpreted skip. Alone, this took `Scan` on `test-ap.jfr` from 1,054 to 440 ms
   (median of three alternated runs).
2. **Varints** (`jfr/reader.go`). `readVarint` decodes without per-byte bounds or error checks when
   nine bytes remain; `skipVarints` skips a run.
3. **Pool offsets** (`jfr/offsetindex.go`). Entry offsets are kept in a slice indexed by id
   (ids in JFR pools are small and dense), with a map for ids far beyond the entries seen so far and
   for offsets that do not fit in 31 bits. Sized from the pool's declared entry count.
4. **Smaller lookups** (`jfr/metadata.go`, `temporal.go`, `arena.go`). Class by id through a dense
   slice built once per metadata; each field caches whether it carries a timestamp or duration;
   each type holds its own arena (with `ReuseValues`). Each replaces a map lookup per value.

## Tried and dropped

- **4,096 entries of slack in the dense offset slice**, and growing the type slice on each new
  type: 590 KB more allocated per `Scan` of `tck-test.jfr`. Now 64 entries of slack, sized from the
  declared count, and the type slice built once after the metadata is read.
- **Moving map entries into the dense slice when it grows**: no behaviour change (a mutant without
  it survived every test, and lookups consult both), so the code was removed.

## Equivalence

- `TestSkipPlansSkipWhatTheFieldWalkSkips` and `TestSkipPlansFailWhereTheFieldWalkFails` hold the
  plans to a copy of the old interpreted skip kept in the test: from every constant pool entry and
  every event payload of nine recordings (when present), the same end position; and from seeded
  damaged copies (bytes changed near each site, some truncated), the same position or the same
  error. On `tck-test.jfr`: 75,958 values skipped alike; 10,852 damaged sites compared, 2,579 of
  them failing on both sides.
- `TestOffsetIndexAnswersAsAMap` drives the index and a map with the same 600,000 random operations
  (adds, removes, lookups, negative and huge ids). It found two bugs in a draft (an id in the dense
  range stored in the map was not found, and could be added twice); both fixed.
- Mutants, each run against the new tests: ninth varint byte not final (3 tests fail), fast
  `readVarint` with a wrong ninth byte (14), fixed run not replayed on failure (2), varint runs not
  merged (10), array element depth taken from the plan rather than its owner (1), no depth guard
  (1), recursive type compiled (1), lookups not falling back to the map (1).
- Output: the canonical dump of `internal/differential` is byte-equal at base and new on
  `tck-test.jfr`. On `test-ap.jfr`, the full dump does not fit in memory at either version (the
  deep-resolve cache, see the README), so every event's canonical line was rendered with pool
  references unresolved, and every 997th event (2,924) fully resolved, and hashed in parse order:
  equal sha256 over 2,914,799 events.
- `./gradlew :parser-core:differentialTest --rerun`: the Java/Go differential passes (7 tests).
