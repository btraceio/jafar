# Reading VIREL recordings

[VIREL](https://github.com/btraceio/virel) (spec: `doc/TraceContainerFormat.md`, draft 0.1) defines
two file kinds. Jafar reads both, in the Java parser (typed and untyped), the jfr-shell, and the Go
untyped parser. Nothing has to be configured: the parser tells them apart from JFR by their magic.

| File | Magic | What Jafar does |
|------|-------|-----------------|
| `.virl` native chunk stream | `VIRL` | Parses its chunks like JFR chunks (below). VIRL and JFR chunks may be concatenated in one file. |
| `.virc` container | `VIRC\r\n\x1a\n` | Parses its complete `virel` and `jfr` streams, concatenated in stream id order. Other streams are left out. |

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

* **76-byte header**: the JFR header plus a 64-bit writer id. Native major 0 is read; a chunk of
  another native major, or without the native signature bit, is an error (the spec's foreign-chunk
  bridging, §3.9.5, is not implemented).
* **Streaming chunks**: a header with size 0 and the STREAMING flag. Its extent is found by walking
  its events through `END_OF_PARTITION` (type id 8, `virel.eos`). A streaming chunk without that
  terminator is still being written: as a last chunk it is skipped as an unfinished chunk, like a JFR
  chunk the JVM is still writing; its events are not read.
* **Chunk-relative ticks**: event tick values count from the chunk start, so
  `ChunkInfo.asEpochNanos` converts them against `startNanos` with no `startTicks` bias.
* **Metadata**: the metadata event names its encoding; only encoding 0 (xml-v2) is read. The
  string type `virel.String` is read as `java.lang.String`. A `constantPool` attribute marks a
  pooled field whatever its value; pooled string fields keep their string encoding.
* **State snapshots** (checkpoints): the flag byte (FLUSH, TYPE_SUMMARY_PRESENT) is honoured and
  the type summary skipped. A chunk may have no snapshot. Pool key 0 is null.
* **`BYTES` string encoding** (tag 6): read as a string with one char per byte (ISO-8859-1), so
  `getBytes(StandardCharsets.ISO_8859_1)` gives the bytes back.

## Containers (`VIRC`)

`io.jafar.parser.api.VirelContainer` (Go: `jfr.ReadContainer`) reads a container: header CRC,
records with their static, dynamic and payload CRC-32C, recovery past damaged records (reported in
`damagedSpans()`), stream descriptors, gaps and completeness. A stream is complete when it holds
sequences 0..n without gaps, no record is truncated or fails its CRC, and the last record carries
STREAM_END. `stream.extract()` returns a stream's bytes as stored, `decodedBytes()` with its
`content-encoding` removed (`identity`, `gzip`).

When a container is parsed, incomplete chunk streams are skipped with a warning; a container with
no complete chunk stream is an error that lists its streams.

## Writing

[`virel-writer-java/`](../../virel-writer-java/README.md) (`io.btrace:jafar-virel-writer`) writes
native chunks, finalized or streaming, to a file, an output stream or memory, optionally in a
container.

## Limits

* `zstd` content encoding is not supported.
* The container manifest is not consulted; streams are found by walking the records.
* A container is read fully into memory, also when it is parsed from an `InputStream`. Chunk offsets
  reported for a container refer to its concatenated chunk streams, not to the file.
* `RecordingIndex` does not fingerprint VIREL files as chunk sequences.
