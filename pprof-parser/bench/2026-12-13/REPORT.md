# pprof-parser: string table first, records built once — 2026-12-13

## Environment and method

- Shared 4-vCPU Linux container, Ubuntu OpenJDK 21.0.13.1+2, `-Xms2g -Xmx2g -XX:+UseSerialGC`,
  the benchmark pinned to one CPU (`taskset -c 1`). Another benchmark of this repository was
  running on the other CPUs at the same time.
- `./gradlew :pprof-parser:bench` (the reader) and `./gradlew :pprof-parser:bench
  -Preader=reference` (the reader before this change, kept as `ReferencePprofReader` in the test
  sources). Each was run three times, alternating, and the table takes each reader's best 10th
  percentile. The 10th percentile moved by up to 10% between the three runs of one reader; the
  byte figures moved by at most 40 bytes.
- The inputs are described in `PprofParseBench`. "gzip only" is the time to decompress the file
  with `GZIPInputStream.readAllBytes()` and do nothing else.

## Results

| input | file bytes | parse before | parse after | allocated before | allocated after | retained | gzip only |
|---|---|---|---|---|---|---|---|
| `go-cpu.pb.gz` | 5,624 | 70.5 µs | 51.7 µs | 179,264 B | 75,320 B | 46,216 B | 43.7 µs |
| `ap-cpu.pb.gz` | 5,201 | 69.9 µs | 51.8 µs | 193,976 B | 85,984 B | 55,376 B | 43.2 µs |
| `samples.pprof` (uncompressed) | 8,183,232 | 29.9 ms | 21.0 ms | 69,255,104 B | 51,635,792 B | 41,208,488 B | — |
| `samples.pb.gz` | 6,414,029 | 63.2 ms | 56.2 ms | 85,689,016 B | 58,116,760 B | 41,208,488 B | 38.0 ms |
| `real-x500.pb.gz` | 9,397,303 | 156.2 ms | 140.1 ms | 273,836,760 B | 168,860,704 B | 120,309,480 B | 102.3 ms |

What the result retains is unchanged: the model is the same.

Reading the table: a gzip profile spends most of its parse time in `inflate`, which this change
does not touch. With the "gzip only" time taken off, the rest goes from about 26 to about 8 µs on
the small profiles, from 25 to 18 ms on `samples.pb.gz`, and from 54 to 38 ms on `real-x500.pb.gz`.
That subtraction is approximate: the control opens the file and allocates its own buffers.

The median of the reference reader on `real-x500.pb.gz` was 251 to 259 ms against a 10th percentile
of 156 ms: at 274 MB allocated per parse in a 2 GB heap, about half of its parses included a
collection. The new reader's median was 144 to 151 ms.

## What changed

1. **The file is read once.** The reader opened a gzip file three times (the magic bytes, the
   size hint in the trailer, the stream) and an uncompressed one twice. It now reads the file into
   memory, looks at the first two bytes and the last four there, and decompresses from the array
   with a stream buffer no larger than the file instead of 64 KiB. A file over 1 GiB takes the old
   streaming path.
2. **A decompression buffer the size hint sized exactly is not doubled.** The loop grew the buffer
   whenever it was full before asking the stream for more, so a correct hint always cost a second
   buffer of twice the size and a copy of the whole profile, just to learn that the stream had
   ended. It now reads one byte first. On `samples.pb.gz` the second buffer was 16.4 MB (twice the
   8.2 MB content) of the 85.7 MB allocated.
3. **The string table is read first.** One walk over the top-level fields (a tag and a length
   each) reads the strings and counts samples, locations, functions and mappings. The decode then
   builds each record once, with its strings, into an array of the counted size. The flat `long[]`
   stores that held functions, mappings, value types and labels until the string table was known
   are gone, and so are the three per-sample lists and the pass that turned them into samples.
4. **One- and two-byte varints** are decoded without the loop.
5. Smaller things: an empty stack or value list shares one empty array, a location with one line
   and a sample with one label build their list without a temporary array.

## Tried and dropped

- **Sharing equal labels between samples** through a 256-entry cache keyed by the four wire
  values: 3.4 MB less allocated and retained on an earlier 10.3 MB built profile (41.3 → 37.9 MB
  retained),
  but its best 10th percentile was 2 to 5% slower in three alternated rounds (24.3 vs 25.5 ms
  uncompressed, 69.2 vs 70.9 ms gzip). Not kept; it is the one change here that would reduce what
  the result retains.
- **All samples' labels in one flat store** instead of one array per sample (before the pre-scan):
  allocation went up, 71.5 → 77.6 MB, because the store doubles as it grows.

## Equivalence

- `PprofReaderDifferentialTest` holds the reader to `ReferencePprofReader`: equal profile, hash and
  text, or the same exception class and message, over the nine real gzip profiles, one built
  profile and 20,000 seeded mutations of them (3,986 still read, 16,024 refused), and through the
  file entry point over 2,000 mutated files, on the in-memory and the streaming path.
- Outside the test, the same comparison over 60,000 mutated messages and 6,000 mutated files with
  each of seeds 42 and 7 found no difference.
- Every refusal in those runs was an `IOException` (`ZipException` and `EOFException` from the gzip
  layer included). The reader was already checking every length against its enclosing message;
  nothing about what it accepts or refuses changed.

## What is left

- Decompression: 68 to 84% of the parse time of a gzip profile after this change.
- Of the 51.6 MB one parse of `samples.pprof` allocates, 41.2 MB is the result and 8.2 MB the file.
- The result itself: one `long[]` per sample for the stack and one for the values, a `Label` per
  label. Reducing that changes the public model (`PprofProfile.Sample`).

## Not measured

- Other JDK builds, other machines, a quiet machine.
- Profiles over 1 GiB, and the streaming path's speed (only its results are tested).
- Real profiles larger than 6 KB: the repository has none; the large inputs are built or
  concatenated.
- JMH (`:pprof-parser:jmh`): its dependencies were not in the local Gradle cache.
