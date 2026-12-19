# virel-writer-java

A writer for [VIREL](https://github.com/btraceio/virel) recordings in Java: native chunks
(`.virl`), finalized or streaming, optionally in a VIRC container (`.virc`). Published as
`io.btrace:jafar-virel-writer` on the core plane, with the parser. Java 8 bytecode, no dependencies.
Jafar's parsers read what it writes.

The native counterpart is [`virel-writer/`](../virel-writer/README.md) (Rust, C ABI). For the same
calls both write the same bytes. `Demo` in the tests writes the four recordings that
`virel-writer/examples/demo.c` writes, and the plain files are byte-identical. In a container only
the record boundaries differ, because each writer hands bytes over at different points.

## Shapes

| Sink | Finalized chunks | Streaming chunks |
|---|---|---|
| `VirelSink.file(path)`, `VirelSink.channel(fileChannel)` | yes: the header is filled in at `endChunk` | yes |
| `VirelSink.memory()` (`MemorySink`) | yes | yes |
| `VirelSink.stream(outputStream)` (socket, pipe, compressor) | no: `beginChunk` throws | yes |
| `new ContainerSink(sink, options)` (VIRC around any sink) | no | yes: one DATA record per flush |

A streaming chunk's header is written once with size 0. Readers find its end by walking to its
END_OF_PARTITION event, so a live reader can follow it. `flush()` hands the buffered events to the
sink and flushes it. On a sink that can patch, `endChunk(duration, true, ...)` finalizes a
streaming chunk too.

## Use

```java
try (VirelWriter w = new VirelWriter(VirelSink.file(Paths.get("app.virl")))) {
  w.defineClass("long", 1);
  w.defineClass("java.lang.String", 2);
  w.defineEvent("app.Request", 100,
      VirelField.of("startTime", 1),           // ticks since the chunk start
      VirelField.of("duration", 1),
      VirelField.of("path", 2).pooled());      // a key into the string pool
  long start = System.nanoTime();
  w.beginChunk(ChunkOptions.builder()
      .startNanos(System.currentTimeMillis() * 1_000_000L)
      .startTicks(start)
      .build());                               // ticks are nanoseconds by default
  w.beginEvent(100).putLong(System.nanoTime() - start).putLong(1200).putStringRef(1).endEvent();
  w.beginSnapshot(false).beginPool(2).poolEntry(1).putString("/index.html").endSnapshot();
  w.endChunk(System.nanoTime() - start);
}
```

- Types are declared before the chunk that uses them, and apply to every later chunk. Primitives
  are types without fields, named as in JFR (`long`, `int`, `boolean`, `double`, ...). Event types
  have super type `jdk.jfr.Event` (`defineEvent`). `virel.eos` (END_OF_PARTITION, id 8) is
  declared for you.
- Fields are written in declaration order. `putLong` covers every integral type.
  - `putString` writes an inline string.
  - `putStringRef` and `putRef` write pool keys; 0 means null.
  - `putBytes` writes VIREL BYTES (string tag 6).
- Pool entries (state snapshots) may follow the events that cite them, within the same chunk.
- Errors:
  - A sink failure is an `IOException`.
  - A call out of sequence is an `IllegalStateException`. Examples: an event outside a chunk, a
    type declared inside one, a finalized chunk on a sink that cannot patch.
  - A bad value is an `IllegalArgumentException`. Examples: a duplicate type id, pool key 0, an
    event over 256 MiB, which is dropped.
- `close()` drops an unfinished event or snapshot, ends an open chunk as the final chunk with
  duration 0, and closes the sink (a `ContainerSink` writes its STREAM_END and END records).
- Not thread-safe: one writer per thread, or synchronize around each event.

## Cost

Measured on a 2.1 GHz Xeon, JDK 25, in a single thread, into a sink that discards the bytes. Not
checked by CI.

- 9.5–11 ns per event with three longs and a pooled string. That is 20 million events per round
  over six rounds, at 19.9 bytes per event.
- No allocation per event, except for a string with non-ASCII characters. After warm-up, 10
  million events with an inline ASCII string allocated 0 bytes (`ThreadMXBean.getThreadAllocatedBytes`).

The buffer (64 KiB by default, `new VirelWriter(sink, bufferSize)`) sets how often the sink is
written. An event larger than the buffer grows it.

## Development

```bash
./gradlew :virel-writer-java:test
```

The tests write every shape and read it back with parser-core. They also check the header fields,
the backward snapshot chain, and the container records and CRC-32C.
