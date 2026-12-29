# virel-writer-java

A writer for [VIREL](https://github.com/btraceio/virel) recordings in Java: native chunks
(`.virl`), finalized or streaming, optionally in a VIRC container (`.virc`). Published as
`io.btrace:jafar-virel-writer` on the core plane, with the parser. Java 8 bytecode, no dependencies.
Jafar's parsers read what it writes.

The native counterpart is [`virel-writer/`](../virel-writer/README.md) (Rust, C ABI). For the same
calls both write the same bytes, except that they may split a container's chunk that is larger
than half the buffer into DATA records at different events. `Demo` in the tests writes the four recordings that
`virel-writer/examples/demo.c` writes, and all four, the container included, are byte-identical
(`RustParityTest`; CI checks that its fixtures are what the Rust demo writes).

## Shapes

| Sink | Finalized chunks | Streaming chunks |
|---|---|---|
| `VirelSink.file(path)`, `VirelSink.channel(fileChannel)` | yes: the header is filled in at `endChunk` | yes |
| `VirelSink.memory()`, `VirelSink.memory(capacity)` (`MemorySink`) | yes | yes |
| `VirelSink.stream(outputStream)` (socket, pipe, compressor) | no: `beginChunk` throws | yes |
| `new ContainerSink(sink, options)` (VIRC around any sink) | no | yes: one DATA record per chunk that fits the buffer, RESYNC on its first record, a MANIFEST before END |

Every chunk's header is first written in the streaming state, with size 0. Readers find a
streaming chunk's end by walking to its END_OF_PARTITION event, so a live reader can follow it,
and a chunk cut short by a crash stays readable. A finalized chunk gets its size, last snapshot,
duration and FINAL-CHUNK patched in when it ends, and STREAMING cleared last (spec section
3.9.6). `flush()` hands the buffered events to the sink and flushes it. On a sink that can patch,
`endChunk(duration, true, ...)` finalizes a streaming chunk too. Do not give `VirelSink.channel`
a channel opened with `APPEND`: the sink cannot tell, and where its header patches go is
system-dependent (on Linux, at the end of the file).

## Use

```java
try (VirelWriter w = new VirelWriter(VirelSink.file(Paths.get("app.virl")))) {
  w.defineClass("long", 10);
  w.defineClass("java.lang.String", 2);
  w.defineEvent("app.Request", 100,
      VirelField.of("startTime", 10),          // ticks since the chunk start
      VirelField.of("duration", 10),
      VirelField.of("path", 2).pooled());      // a key into the string pool
  long start = System.nanoTime();
  w.beginChunk(ChunkOptions.builder()
      .startNanos(System.currentTimeMillis() * 1_000_000L)
      .startTicks(start)
      .build());                               // ticks are nanoseconds by default
  w.beginEvent(100).putLong(System.nanoTime() - start).putLong(1200).putStringRef(1).endEvent();
  w.beginSnapshot(System.nanoTime() - start, false)  // ticks, like events
      .beginPool(2).poolEntry(1).putString("/index.html").endSnapshot();
  w.endChunk(System.nanoTime() - start, true, true);  // finalized, the final chunk
}
```

- Types are declared before the chunk that uses them, and apply to every later chunk. Primitives
  are types without fields, named as in JFR (`long`, `int`, `boolean`, `double`, ...). Event types
  have super type `jdk.jfr.Event` (`defineEvent`). `virel.eos` (END_OF_PARTITION, id 8) is
  declared for you. A type id is declared once; a field may name a type declared later, but every
  field's type must be declared when a chunk starts; events and pools of undeclared types are
  refused. Ids 0 and 1 (bootstrap) and ids from 2^62 (reserved) are refused (spec section 5.3);
  id 8 is `virel.eos` only, written by `endChunk`. A declaration that throws changes nothing.
- Fields are written in declaration order. `putLong` covers `long`, `int`, `short` and `char`
  (varints); `putByte`, `putBoolean`, `putFloat` and `putDouble` cover the rest.
  - `putString` writes an inline string as UTF-8 (an unpaired surrogate as U+FFFD).
  - `putStringRef` and `putRef` write pool keys; 0 means null.
  - `putBytes` writes VIREL BYTES (string tag 6).
- Pool entries (state snapshots) may follow the events that cite them, within the same chunk.
- Errors:
  - A sink failure is an `IOException`.
  - A call out of sequence is an `IllegalStateException`. Examples: an event outside a chunk, a
    type declared inside one, a field value outside an event or pool entry, a chunk after the
    final one, a finalized chunk on a sink that cannot patch, any call after `close()`.
  - A bad value is an `IllegalArgumentException`. Examples: a duplicate, undeclared or reserved
    type id, pool key 0, a value over 256 MiB, an event over 256 MiB, which is dropped.
  - A value that throws is checked before any of its bytes are written: the event stays as it
    was.
  - After a sink failure in `endChunk` the chunk takes no more events or snapshots; calling
    `endChunk` again retries, header patches included, without writing END_OF_PARTITION twice.
    `ContainerSink.finish()` retried after a failure writes the records still missing. A file is
    moved back over the part a failed write left, so the retry overwrites it. An output stream
    cannot be retried: a failed write may have sent part of its bytes, so every later write to it
    throws. A `VirelSink` of your own must take all the bytes of a write or none.
- `FINAL-CHUNK` (`endChunk(d, finalize, true)`) goes on the last chunk only.
- `close()` drops an unfinished event or snapshot, ends an open chunk as the final chunk with
  duration 0, and closes the sink, also when ending the chunk fails (a `ContainerSink` writes its
  STREAM_END, MANIFEST and END records); the first failure is thrown, a later one added to it as
  suppressed. With no chunk open, it marks the last chunk FINAL-CHUNK when that chunk was
  finalized on a sink that can patch, so the stream reads as ended cleanly. The writer owns its
  sink: a constructor that throws closes it.
- `MemorySink.reset()` forgets the bytes held but keeps counting offsets, so the writer goes on;
  reset between chunks. `close()` leaves the FINAL-CHUNK mark out when the last chunk was
  forgotten.
- Not thread-safe: one writer per thread, or synchronize around each event.

## Cost

Measured on a 2.1 GHz Xeon, JDK 25, in a single thread, into a sink that discards the bytes. Not
checked by CI.

- 10–15 ns per event with three longs and a pooled string: 20 million events per round, six
  rounds after two of warm-up, three JVMs. The version before the type and frame checks measured
  9.6–13 ns in the same session; the ranges overlap.
- No allocation per event, non-ASCII strings included: after warm-up, 1000 events with a
  non-ASCII inline string allocate under 1 KiB in total (`ThreadMXBean.getThreadAllocatedBytes`,
  checked by a test).
- Container records: CRC-32C is `java.util.zip.CRC32C` on Java 9 and later, a slice-by-8 table
  on Java 8.

The buffer (64 KiB by default, `new VirelWriter(sink, bufferSize)`) sets how often the sink is
written. An event larger than the buffer grows it.

## Development

```bash
./gradlew :virel-writer-java:test
```

The tests write every shape and read it back with parser-core. They also check the header fields
and the order of the header patches, the backward snapshot chain, the container records (RESYNC,
times, MANIFEST, END) and CRC-32C, the API contract (undeclared types, values outside a frame,
closing), and byte parity with the Rust writer.
