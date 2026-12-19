package io.jafar.virel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes the four recordings {@code virel-writer/examples/demo.c} writes, with the same types,
 * events and options, so the Java and Rust writers can be compared byte for byte:
 *
 * <ul>
 *   <li>{@code fin.virl}: two finalized chunks (50 and 30 events), to a file;
 *   <li>{@code stream.virl}: one streaming chunk (40 events), to an output stream;
 *   <li>{@code mem.virl}: a streaming (20) and a finalized (10) chunk, in memory, then saved;
 *   <li>{@code cont.virc}: two streaming chunks (15 and 5) in a container (id 0xC0FFEE, stream 1,
 *       label {@code demo}), to a file.
 * </ul>
 *
 * <p>Each chunk: events {@code demo.event} (sequence i, startTime 1000 + 10i, label key i % 4 with
 * 0 = null, note BYTES {0x01, 0xff} when i % 3 == 0 else "inline"); then one snapshot defining
 * labels 1..3, methods main and work, and stack 7 (work@13, main@5), after the events that cite it,
 * at tick 1000 + 10n; then two {@code demo.sample} events citing stack 7. FINAL-CHUNK on each
 * recording's last chunk.
 */
final class Demo {
  static final long T_LONG = 100;
  static final long T_STRING = 101;
  static final long T_METHOD = 102;
  static final long T_STACK = 103;
  static final long T_FRAME = 104;
  static final long T_EVENT = 1073741824;
  static final long T_SAMPLE = 1073741825;

  private static final byte[] NOTE_BYTES = {0x01, (byte) 0xff};

  private Demo() {}

  static void define(VirelWriter w) {
    w.defineClass("long", T_LONG);
    w.defineClass("virel.String", T_STRING);
    w.defineEvent(
        "demo.event",
        T_EVENT,
        VirelField.of("startTime", T_LONG),
        VirelField.of("sequence", T_LONG),
        VirelField.of("label", T_STRING).pooled(),
        VirelField.of("note", T_STRING));
    w.defineClass("demo.Method", T_METHOD, null, VirelField.of("name", T_STRING));
    w.defineClass("demo.StackTrace", T_STACK, null, VirelField.of("frames", T_FRAME).array());
    w.defineClass(
        "demo.Frame",
        T_FRAME,
        null,
        VirelField.of("method", T_METHOD).pooled(),
        VirelField.of("bci", T_LONG));
    w.defineEvent(
        "demo.sample",
        T_SAMPLE,
        VirelField.of("startTime", T_LONG),
        VirelField.of("stackTrace", T_STACK).pooled());
    w.defineEvent("virel.eos", VirelWriter.TYPE_END_OF_PARTITION);
  }

  static void chunk(VirelWriter w, boolean streaming, int n, long startNanos, boolean last)
      throws IOException {
    w.beginChunk(
        ChunkOptions.builder()
            .startNanos(startNanos)
            .startTicks(987654321)
            .ticksPerSecond(1_000_000_000)
            .writerId(0x1234)
            .streaming(streaming)
            .build());
    for (int i = 0; i < n; i++) {
      w.beginEvent(T_EVENT).putLong(1000 + i * 10L).putLong(i).putStringRef(i % 4);
      if (i % 3 == 0) {
        w.putBytes(NOTE_BYTES, 0, NOTE_BYTES.length);
      } else {
        w.putString("inline");
      }
      w.endEvent();
    }
    // defined after the events that cite it: a forward reference within the chunk
    w.beginSnapshot(1000 + n * 10L, false).beginPool(T_STRING);
    for (int k = 1; k <= 3; k++) {
      w.poolEntry(k).putString("label-" + k);
    }
    w.beginPool(T_METHOD);
    w.poolEntry(1).putString("main");
    w.poolEntry(2).putString("work");
    w.beginPool(T_STACK);
    w.poolEntry(7).putLong(2).putRef(2).putLong(13).putRef(1).putLong(5);
    w.endSnapshot();
    for (int i = 0; i < 2; i++) {
      w.beginEvent(T_SAMPLE).putLong(5000 + i).putRef(7).endEvent();
    }
    w.endChunk(123456, !streaming, last);
  }

  /** Writes the four files into {@code dir}. */
  static void writeAll(Path dir) throws IOException {
    try (VirelWriter w = new VirelWriter(VirelSink.file(dir.resolve("fin.virl")))) {
      define(w);
      chunk(w, false, 50, 1700000000000000000L, false);
      chunk(w, false, 30, 1700000001000000000L, true);
    }
    try (OutputStream out = Files.newOutputStream(dir.resolve("stream.virl"));
        VirelWriter w = new VirelWriter(VirelSink.stream(out))) {
      define(w);
      chunk(w, true, 40, 1700000002000000000L, true);
    }
    MemorySink mem = VirelSink.memory();
    try (VirelWriter w = new VirelWriter(mem)) {
      define(w);
      chunk(w, true, 20, 1700000003000000000L, false);
      chunk(w, false, 10, 1700000004000000000L, true);
    }
    Files.write(dir.resolve("mem.virl"), mem.toByteArray());
    ContainerOptions c =
        ContainerOptions.builder().containerId(0xC0FFEE).streamId(1).label("demo").build();
    try (VirelWriter w =
        new VirelWriter(new ContainerSink(VirelSink.file(dir.resolve("cont.virc")), c))) {
      define(w);
      chunk(w, true, 15, 1700000005000000000L, false);
      chunk(w, true, 5, 1700000006000000000L, true);
    }
  }

  /** Writes the four files into the directory given as the argument. */
  public static void main(String[] args) throws IOException {
    writeAll(java.nio.file.Paths.get(args[0]));
  }
}
