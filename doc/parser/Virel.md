# Reading VIREL recordings

[VIREL](https://github.com/btraceio/virel) (spec:
[`doc/TraceContainerFormat.md`](https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md),
draft 0.1) defines
two file kinds. Jafar reads both, in the Java parser (typed and untyped), `jafar-shell` and
`jfr-shell`, and the Go untyped parser. Nothing has to be configured: the parser tells them apart
from JFR by their magic.

| File | Magic | What Jafar does |
|------|-------|-----------------|
| `.virl` native chunk stream | `VIRL` | Parses its chunks like JFR chunks (below). VIRL and JFR chunks may be concatenated in one file. |
| `.virc` container | `VIRC\r\n\x1a\n` | Parses its `virel` and `jfr` streams, concatenated in stream id order; an incomplete one by its surviving records. Other streams are left out. |

```java
try (UntypedJafarParser p = UntypedJafarParser.open(Paths.get("recording.virl"))) { // or .virc
  p.handle((type, value, ctl) -> System.out.println(type.getName() + " " + value));
  p.run();
}
```

```bash
jfr-shell
jfr> open recording.virc
jfr> show events/jdk.ExecutionSample | count()
```

To write VIREL recordings from native code, see `virel-writer/` (Rust, C ABI) and its
README.

## Native chunks (`VIRL`)

A native chunk is the JFR chunk grammar with these differences (spec §3.9, §4), all handled:

* **76-byte header**: the JFR header plus a 64-bit writer id. Native major 0 is read.
* **Foreign chunks** (spec §3.9.5): a `VIRL` chunk of another native major or without the native
  signature bit, or an `FLR\0` chunk of a JFR major other than 1 or 2, is not read. The parser
  bridges over it: it scans on for the next `FLR\0` or `VIRL` header of an implemented class
  (`VIRL` with the signature and major 0, or `FLR\0` with the signature clear and major 1 or 2) and
  reads on from there, or stops at the end of the data. The span skipped is logged as a warning
  (Go: `Parser.Diagnostics`). A recording that is only foreign chunks has no chunk to read and is
  not an error. At a chunk boundary the JFR signature bit is not checked, so no JFR recording read
  before is refused for it; a scan candidate must have it clear.
* **Streaming chunks**: a header with size 0 and the STREAMING flag. Its extent is found by walking
  its events through `END_OF_PARTITION` (type id 8, `virel.eos`). An "event" no larger than its own
  size field is not an event: the walk stops there, and the chunk is read as cut short.
* **Cut chunks** (spec §3.9.4: "its content up to the last parseable event SHALL be consumed"): a
  native chunk the data ends inside - a streaming chunk without `END_OF_PARTITION`, or a finalized
  chunk that declares more bytes than are left - is read up to its last whole event.
  `ChunkHeader.truncated` (Go: `Truncated`) is set and `size` runs to the end of that event; its
  constant pools are the last whole state snapshot's. The torn rest of the data is not read as
  another chunk. If the metadata event is lost too, nothing in the chunk can be decoded and it is
  left out. A warning is logged (Go: `Parser.Diagnostics`). Unlike a JFR chunk the JVM is still
  writing, such a chunk is not reported through `onUnfinishedChunk` (Go: `UnfinishedChunk()`).
* **Chunk-relative ticks**: event tick values count from the chunk start, so
  `Control.ChunkInfo.asEpochNanos` converts them against `startNanos` with no `startTicks` bias.
* **Metadata**: the metadata event names its encoding; only encoding 0 (xml-v2) is read. The
  string type `virel.String` is read as `java.lang.String`. A `constantPool` attribute marks a
  pooled field whatever its value; pooled string fields keep their string encoding.
* **State snapshots** (checkpoints): the flag byte (FLUSH, TYPE_SUMMARY_PRESENT) is honoured and
  the type summary skipped. A chunk may have no snapshot. Pool key 0 is null.
* **Mid-finalization** (spec §3.9.6): a chunk whose size is written while its STREAMING flag is
  still set and its last-snapshot offset is still 0 has its last state snapshot found by walking
  its events, as for a streaming chunk, so its pools are read.
* **Unresolved pool references** (spec §4.4): in a native chunk, a reference to a pool key no state
  snapshot defines - for example one defined in the lost tail of a cut chunk - reads as null and
  is reported, once per pool, as a warning (Go: `Parser.Diagnostics`); it does not fail the parse.
  String references that do not resolve stay an error, as in JFR chunks.
* **`BYTES` string encoding** (tag 6): read as a string with one char per byte (ISO-8859-1), so
  `getBytes(StandardCharsets.ISO_8859_1)` gives the bytes back.

## Containers (`VIRC`)

`io.jafar.parser.api.VirelContainer` (Go: `jfr.ReadContainer`) reads a container: header CRC,
records with their static, dynamic and payload CRC-32C, recovery past damaged records (reported in
`damagedSpans()`), stream descriptors, gaps and completeness. A stream is complete when it holds
sequences 0..n without gaps, no record is truncated or fails its CRC, and the last record carries
STREAM_END. `stream.extract()` returns a stream's bytes as stored, `decodedBytes()` with its
`content-encoding` removed (`identity`, `gzip`).

Hostile or damaged input is bounded:

* A record whose length runs past the end of the file, however large, is read as cut short.
* `gaps()` lists at most the first 1000 missing sequence numbers (`Stream.MAX_LISTED_GAPS`; Go:
  `MaxListedGaps`) and `missing()` counts them all: one record with sequence 2^32-1 would otherwise
  list 4 billion numbers. Completeness is decided without listing them.
* `decodedBytes()` stops with an error once gzip output passes 1 GiB, or the system property
  `jafar.virel.maxDecodedBytes` (Go: the variable `MaxDecodedBytes`); `decodedBytes(limit)` (Go:
  `DecodedBytesLimit`) takes the limit as an argument.
* A length outside the array passed to `isContainer(byte[], int)` or `read(byte[], int)` is an
  `IllegalArgumentException`.
* An OPEN record is valid only as the last record (spec §3.7). One with a valid record header after
  it is damage: recovery re-attaches at that header and the span is in `damagedSpans()`. A
  container stored as the payload of a trailing OPEN record would look the same and is read as
  damage too.

A container is cleanly closed (`clean()`, Go: `Clean`) when its last record is a valid END record:
CLOSED and intact, stream id 0, a 56-byte header and an 8-byte payload (spec §3.3.1). An END whose
manifest offset names no MANIFEST record right before it still closes the container; the
disagreement is listed in `errors()` (Go: `Errors`), where every problem is listed once.

When a container is parsed, each chunk is read within the stream that holds it: an unterminated
streaming chunk at the end of one stream ends there instead of running into the next. Streams whose
content encoding is not supported or does not decode are skipped with a warning.

An incomplete chunk stream (a sequence gap, a payload CRC mismatch, a truncated last record, no
closing record) is read from its surviving records, as spec §3.7 allows: "An incomplete stream
extracts as the surviving records' payloads in order, with its gaps reported". The surviving DATA
records are split into runs of consecutive sequence numbers (`Stream.runs()`, Go: `Stream.Runs()`);
a record whose payload CRC fails is a gap, a repeated sequence number keeps its first record, and
the record after a truncated one starts a new run. Each run is read as its own bounded stream:

* a chunk that lies wholly inside a run is read as usual;
* a VIREL native chunk that a gap cuts is read up to its last whole event, as when the data ends
  inside it (spec §3.9.4);
* where a run has no readable chunk (it starts inside a chunk, a chunk header is damaged, a JFR
  chunk runs past the run's end, or the run ends inside an unfinished chunk), the reader moves to
  the next VIREL or JFR chunk header in the run and warns (Go: `Parser.Diagnostics`) with the byte
  span it left unread;
* a `gzip` stream decodes only from its first record (sequence 0): a run after a gap cannot be
  decoded and is skipped with a warning, and a first run that is cut short keeps the output decoded
  before the cut.

A run's bytes are not byte-exact against the file the producer wrote: the bytes in the gaps are
missing. A container with no readable chunk stream is an error that lists its streams. A complete
stream that holds no chunk (one ended before its first chunk) is readable: a container with only
such streams is an empty recording, with no events.

## Writing

[`virel-writer-java/`](../../virel-writer-java/README.md) (`io.btrace:jafar-virel-writer`) writes
native chunks, finalized or streaming, to a file, an output stream or memory, optionally in a
container.

## Limits

* `zstd` content encoding is not supported: such a stream is skipped.
* In an incomplete container stream, the events after a gap inside a chunk are not read, nor are
  any of a JFR chunk a gap cuts or of a `gzip` run after a gap: the reader resumes at the next chunk
  header it finds.
* The container manifest is not consulted; streams are found by walking the records.
* A container is read fully into memory, also when it is parsed from an `InputStream`. Chunk offsets
  reported for a container refer to its concatenated chunk streams, not to the file.
* `RecordingIndex` does not fingerprint VIREL files as chunk sequences.
