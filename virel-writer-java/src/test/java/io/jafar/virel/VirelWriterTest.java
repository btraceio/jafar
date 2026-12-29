package io.jafar.virel;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ArrayType;
import io.jafar.parser.api.ComplexType;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.VirelContainer;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Writes recordings of every shape and reads them back with Jafar's parser (parser-core), and
 * checks the bytes the parser does not look at (header fields, container records) directly.
 */
class VirelWriterTest {
  @TempDir static Path dir;

  @BeforeAll
  static void writeDemo() throws Exception {
    Demo.writeAll(dir);
  }

  /** One event as the parser decodes it: type name, then fields as text, by field name. */
  private static List<String> read(Path file) throws Exception {
    List<String> out = Collections.synchronizedList(new ArrayList<>());
    try (UntypedJafarParser p = UntypedJafarParser.open(file)) {
      p.handle(
          (type, value, ctl) -> {
            StringBuilder sb = new StringBuilder(type.getName());
            for (Map.Entry<String, Object> e : new TreeMap<>(value).entrySet()) {
              sb.append(' ').append(e.getKey()).append('=').append(format(e.getValue()));
            }
            out.add(sb.toString());
          });
      p.run();
    }
    List<String> sorted = new ArrayList<>(out);
    Collections.sort(sorted);
    return sorted;
  }

  private static String format(Object raw) {
    Object v = raw instanceof ComplexType ? ((ComplexType) raw).getValue() : raw;
    if (raw instanceof ArrayType) {
      v = ((ArrayType) raw).getArray();
    }
    if (v instanceof Map) {
      StringBuilder sb = new StringBuilder("{");
      for (Map.Entry<?, ?> e : new TreeMap<>((Map<?, ?>) v).entrySet()) {
        sb.append(e.getKey()).append('=').append(format(e.getValue())).append(';');
      }
      return sb.append('}').toString();
    }
    if (v != null && v.getClass().isArray()) {
      StringBuilder sb = new StringBuilder("[");
      for (int i = 0; i < Array.getLength(v); i++) {
        sb.append(format(Array.get(v, i))).append(',');
      }
      return sb.append(']').toString();
    }
    if (v instanceof List) {
      StringBuilder sb = new StringBuilder("[");
      for (Object o : (List<?>) v) {
        sb.append(format(o)).append(',');
      }
      return sb.append(']').toString();
    }
    return String.valueOf(v);
  }

  /** An event line as {@link #read} formats it, from name/value pairs in any order. */
  private static String line(String type, Object... kv) {
    TreeMap<String, Object> m = new TreeMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    StringBuilder sb = new StringBuilder(type);
    for (Map.Entry<String, Object> e : m.entrySet()) {
      sb.append(' ').append(e.getKey()).append('=').append(e.getValue());
    }
    return sb.toString();
  }

  /** What {@link Demo#chunk} writes, as {@link #read} formats it. */
  private static List<String> expected(int... chunkEvents) {
    List<String> out = new ArrayList<>();
    for (int n : chunkEvents) {
      for (int i = 0; i < n; i++) {
        String label = i % 4 == 0 ? "null" : "label-" + (i % 4);
        String note = i % 3 == 0 ? "\u0001\u00ff" : "inline";
        out.add(
            line(
                "demo.event",
                "startTime",
                1000 + 10 * i,
                "sequence",
                i,
                "label",
                label,
                "note",
                note));
      }
      for (int i = 0; i < 2; i++) {
        out.add(
            line(
                "demo.sample",
                "startTime",
                5000 + i,
                "stackTrace",
                "{frames=[{bci=13;method={name=work;};},{bci=5;method={name=main;};},];}"));
      }
      out.add("virel.eos");
    }
    Collections.sort(out);
    return out;
  }

  @ParameterizedTest
  @CsvSource({"fin.virl, 50 30", "stream.virl, 40", "mem.virl, 20 10"})
  void parserReadsEveryEventAndValue(String file, String chunks) throws Exception {
    int[] n = java.util.Arrays.stream(chunks.split(" ")).mapToInt(Integer::parseInt).toArray();
    assertEquals(expected(n), read(dir.resolve(file)));
  }

  @Test
  void parserReadsTheContainer() throws Exception {
    assertEquals(expected(15, 5), read(dir.resolve("cont.virc")));
  }

  @Test
  void finalizedChunkHeadersArePatched() throws Exception {
    ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("fin.virl")));
    long first = b.getLong(8);
    assertTrue(first > 76);
    for (long at : new long[] {0, first}) {
      int p = (int) at;
      assertEquals("VIRL", new String(b.array(), p, 4, StandardCharsets.US_ASCII));
      assertEquals(0, b.getShort(p + 4)); // native major
      assertEquals(1, b.getShort(p + 6)); // minor
      assertTrue(b.getLong(p + 8) > 76, "size");
      long lastSnapshot = b.getLong(p + 16);
      assertTrue(lastSnapshot > 76 && lastSnapshot < b.getLong(p + 8), "last snapshot offset");
      assertEquals(1, b.get(p + (int) lastSnapshot + 4), "a state snapshot (type 1) is there");
      assertEquals(76, b.getLong(p + 24), "metadata offset");
      assertEquals(123456, b.getLong(p + 40), "duration");
      assertEquals(987654321, b.getLong(p + 48));
      assertEquals(1_000_000_000, b.getLong(p + 56));
      assertEquals(0, b.get(p + 64), "state: finished");
      assertEquals((byte) 0x80, b.get(p + 66), "native signature");
      assertEquals(
          at == 0 ? 0x01 : 0x01 | 0x02,
          b.get(p + 67),
          "varint, FINAL on the last chunk only, STREAMING clear");
      assertEquals(0x1234, b.getLong(p + 68));
    }
    assertEquals(b.capacity(), first + b.getLong((int) first + 8), "two chunks fill the file");
  }

  @Test
  void streamingChunkKeepsSizeZero() throws Exception {
    ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("stream.virl")));
    assertEquals(0, b.getLong(8), "size");
    assertEquals(0, b.getLong(16), "last snapshot");
    assertEquals(0, b.get(64), "state");
    assertEquals(0x01 | 0x04, b.get(67), "varint + STREAMING");
    // the chunk ends with END_OF_PARTITION: padded size 3, type 8
    int n = b.capacity();
    assertArrayEquals(
        new byte[] {(byte) 0x83, 0, 8},
        java.util.Arrays.copyOfRange(b.array(), n - 3, n),
        "END_OF_PARTITION last");
  }

  @Test
  void containerIsCleanAndComplete() throws Exception {
    VirelContainer c = VirelContainer.read(dir.resolve("cont.virc"));
    assertTrue(c.clean(), c.errors().toString());
    assertEquals(0xC0FFEEL, c.containerId());
    assertEquals(1, c.streams().size());
    VirelContainer.Stream s = c.stream(1);
    assertEquals("virel", s.format());
    assertEquals("demo", s.label());
    assertTrue(s.complete(), s.errors().toString());
    assertTrue(s.gaps().isEmpty());
  }

  @Test
  void crc32cCheckValue() {
    // the standard check value for CRC-32C over "123456789" (RFC 3720, B.4)
    byte[] b = "123456789".getBytes(StandardCharsets.US_ASCII);
    assertEquals(0xE3069283, Crc32c.of(b, 0, b.length));
  }

  @Test
  void finalizedChunkNeedsAPatchableSink() throws Exception {
    VirelWriter w = new VirelWriter(VirelSink.stream(new ByteArrayOutputStream()));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> w.beginChunk(ChunkOptions.builder().build()));
    assertTrue(e.getMessage().contains("streaming"), e.getMessage());
    // and the writer still works with a streaming chunk
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    w.endChunk(0);
  }

  @Test
  void callsOutOfSequenceAreRejected() throws Exception {
    VirelWriter w = new VirelWriter(VirelSink.memory());
    w.defineClass("long", 10);
    assertThrows(IllegalArgumentException.class, () -> w.defineClass("again", 10));
    assertThrows(IllegalStateException.class, () -> w.beginEvent(10));
    assertThrows(IllegalStateException.class, () -> w.beginSnapshot(0, false));
    assertThrows(IllegalStateException.class, () -> w.endChunk(0));
    w.beginChunk(ChunkOptions.builder().build());
    assertThrows(IllegalStateException.class, () -> w.defineClass("late", 2));
    assertThrows(IllegalStateException.class, () -> w.beginChunk(ChunkOptions.builder().build()));
    assertThrows(IllegalStateException.class, w::endEvent);
    assertThrows(IllegalStateException.class, () -> w.beginPool(10));
    w.beginSnapshot(0, false);
    assertThrows(IllegalStateException.class, () -> w.poolEntry(1));
    w.beginPool(10);
    assertThrows(IllegalArgumentException.class, () -> w.poolEntry(0));
    assertThrows(IllegalStateException.class, () -> w.endChunk(0));
    w.endSnapshot();
    w.beginEvent(10);
    assertThrows(IllegalStateException.class, w::flush);
    assertThrows(IllegalStateException.class, () -> w.beginEvent(10));
    w.abortEvent();
    w.endChunk(0);
    assertThrows(
        IllegalArgumentException.class, () -> ChunkOptions.builder().ticksPerSecond(0).build());
    assertThrows(
        IllegalArgumentException.class, () -> ContainerOptions.builder().streamId(0).build());
  }

  /** A writer with its types: long 10, string 2, event 100 {startTime, value long, text string}. */
  private static VirelWriter textWriter(VirelSink sink, int bufferSize) {
    VirelWriter w = new VirelWriter(sink, bufferSize);
    w.defineClass("long", 10);
    w.defineClass("java.lang.String", 2);
    w.defineEvent(
        "t.Text",
        100,
        VirelField.of("startTime", 10),
        VirelField.of("value", 10),
        VirelField.of("text", 2));
    return w;
  }

  @Test
  void bigEventsGrowTheBufferAndStringsKeepTheirCharacters() throws Exception {
    Path file = dir.resolve("big.virl");
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 100_000; i++) {
      big.append((char) ('a' + i % 26));
    }
    String[] texts = {"żółw ∑ 😀", big.toString(), "", null, "plain"};
    long[] values = {Long.MIN_VALUE, -1, 0, 127, Long.MAX_VALUE};
    try (VirelWriter w = textWriter(VirelSink.file(file), 256)) {
      w.beginChunk(ChunkOptions.builder().build());
      for (int i = 0; i < texts.length; i++) {
        w.beginEvent(100).putLong(i).putLong(values[i]).putString(texts[i]).endEvent();
      }
      w.endChunk(1);
    }
    List<String> got = read(file);
    List<String> want = new ArrayList<>();
    for (int i = 0; i < texts.length; i++) {
      want.add(line("t.Text", "startTime", i, "value", values[i], "text", texts[i]));
    }
    want.add("virel.eos");
    Collections.sort(want);
    assertEquals(want, got);
  }

  @Test
  void abortedEventsAreDropped() throws Exception {
    MemorySink mem = VirelSink.memory();
    try (VirelWriter w = textWriter(mem, 256)) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      w.beginEvent(100).putLong(1).putLong(1).putString("kept").endEvent();
      w.beginEvent(100).putLong(2).putLong(2).putString("dropped");
      w.abortEvent();
      w.beginSnapshot(0, false).beginPool(2).poolEntry(5).putString("dropped too");
      w.abortSnapshot();
      w.beginEvent(100).putLong(3).putLong(3).putString("kept too").endEvent();
      w.endChunk(0);
    }
    Path file = dir.resolve("abort.virl");
    Files.write(file, mem.toByteArray());
    assertEquals(
        java.util.Arrays.asList(
            line("t.Text", "startTime", 1, "value", 1, "text", "kept"),
            line("t.Text", "startTime", 3, "value", 3, "text", "kept too"),
            "virel.eos"),
        read(file));
  }

  @Test
  void closeEndsAnOpenChunk() throws Exception {
    Path file = dir.resolve("open.virl");
    VirelWriter w = textWriter(VirelSink.file(file), 256);
    w.beginChunk(ChunkOptions.builder().build());
    w.beginEvent(100).putLong(1).putLong(7).putString("x").endEvent();
    w.beginEvent(100).putLong(2); // unfinished: dropped
    w.close();
    w.close(); // repeated close does nothing
    ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(file));
    assertEquals(b.capacity(), b.getLong(8), "size patched");
    assertEquals(0x01 | 0x02, b.get(67), "FINAL");
    assertEquals(
        java.util.Arrays.asList(
            line("t.Text", "startTime", 1, "value", 7, "text", "x"), "virel.eos"),
        read(file));
    assertThrows(IllegalStateException.class, () -> w.beginChunk(ChunkOptions.builder().build()));
  }

  @Test
  void snapshotsChainBackwards() throws Exception {
    MemorySink mem = VirelSink.memory();
    long second;
    try (VirelWriter w = textWriter(mem, 256)) {
      w.defineClass("t.Ref", 3, null, VirelField.of("text", 2));
      w.beginChunk(ChunkOptions.builder().build());
      long first = w.chunkPosition();
      w.beginSnapshot(0, true).beginPool(2).poolEntry(1).putString("a").endSnapshot();
      w.beginEvent(100).putLong(1).putLong(1).putString("between").endEvent();
      second = w.chunkPosition();
      w.beginSnapshot(0, false).beginPool(2).poolEntry(2).putString("b").endSnapshot();
      w.endChunk(5);
      ByteBuffer b = mem.asByteBuffer();
      assertEquals(second, b.getLong(16), "header points at the last snapshot");
      // [size 4][type 1][start 0][duration 0][delta][flags]: the second points back to the first
      int p = (int) second + 4;
      assertEquals(1, b.get(p));
      assertEquals(0, b.get(p + 1));
      assertEquals(0, b.get(p + 2));
      long delta = 0;
      int shift = 0;
      int q = p + 3;
      for (int i = 0; i < 9; i++) {
        int x = b.get(q++) & 0xff;
        if (i == 8) {
          delta |= (long) x << 56;
          break;
        }
        delta |= (long) (x & 0x7f) << shift;
        shift += 7;
        if (x < 0x80) {
          break;
        }
      }
      assertEquals(first - second, delta, "a backward delta to the first snapshot");
      assertEquals(0, b.get(q), "flags: not FLUSH");
      assertEquals(1, b.get((int) first + 4 + 4), "the first snapshot is a FLUSH");
    }
  }

  @Test
  void containerSplitsIntoRecordsPerFlushAndStillReads() throws Exception {
    Path file = dir.resolve("many.virc");
    int n = 5_000;
    ContainerOptions o = ContainerOptions.builder().streamId(9).build();
    try (VirelWriter w = textWriter(new ContainerSink(VirelSink.file(file), o), 256)) {
      for (int c = 0; c < 3; c++) {
        w.beginChunk(ChunkOptions.builder().streaming(true).startNanos(c).build());
        for (int i = 0; i < n; i++) {
          w.beginEvent(100).putLong(i).putLong(c).putString("e" + i).endEvent();
        }
        w.flush();
        w.endChunk(0);
      }
    }
    VirelContainer c = VirelContainer.read(file);
    assertTrue(c.clean(), c.errors().toString());
    VirelContainer.Stream s = c.stream(9);
    assertTrue(s.complete());
    assertNull(s.label());
    assertTrue(s.records() > 100, "records: " + s.records());
    List<String> got = read(file);
    assertEquals(3 * n + 3, got.size());
    assertEquals(3, got.stream().filter(e -> e.equals("virel.eos")).count());
  }

  @Test
  void streamSinkFlushesTheOutputStream() throws Exception {
    int[] flushes = {0};
    ByteArrayOutputStream bytes =
        new ByteArrayOutputStream() {
          @Override
          public void flush() {
            flushes[0]++;
          }
        };
    VirelWriter w = textWriter(VirelSink.stream(bytes), 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    w.beginEvent(100).putLong(1).putLong(1).putString("live").endEvent();
    assertEquals(0, bytes.size(), "buffered");
    w.flush();
    assertTrue(bytes.size() > 76, "handed over");
    assertEquals(1, flushes[0]);
    w.close();
    assertFalse(w.inChunk());
  }

  // ------------------------------------------------------------------ contract checks

  /** Records the bytes as first written (patches not applied) and every patch, in order. */
  private static final class Spy implements VirelSink {
    final ByteArrayOutputStream written = new ByteArrayOutputStream();
    final List<long[]> patches = new ArrayList<>(); // offset, length
    final List<byte[]> patchBytes = new ArrayList<>();
    int writes;
    int failWrites; // the next writes that fail
    int failWriteAt; // n > 0: the n-th write from now fails
    int failPatches; // the next patches that fail
    boolean failClose;
    boolean closed;

    @Override
    public void write(byte[] b, int off, int len) throws java.io.IOException {
      if (failWrites > 0) {
        failWrites--;
        throw new java.io.IOException("spy: failing write");
      }
      if (failWriteAt > 0 && --failWriteAt == 0) {
        throw new java.io.IOException("spy: failing write");
      }
      writes++;
      written.write(b, off, len);
    }

    @Override
    public boolean canPatch() {
      return true;
    }

    @Override
    public void patch(long offset, byte[] b, int off, int len) throws java.io.IOException {
      if (failPatches > 0) {
        failPatches--;
        throw new java.io.IOException("spy: failing patch");
      }
      patches.add(new long[] {offset, len});
      patchBytes.add(java.util.Arrays.copyOfRange(b, off, off + len));
    }

    /** The bytes written, with every patch applied. */
    byte[] applied() {
      byte[] out = written.toByteArray();
      for (int i = 0; i < patches.size(); i++) {
        byte[] p = patchBytes.get(i);
        System.arraycopy(p, 0, out, (int) patches.get(i)[0], p.length);
      }
      return out;
    }

    @Override
    public void close() throws java.io.IOException {
      closed = true;
      if (failClose) {
        throw new java.io.IOException("spy: failing close");
      }
    }
  }

  /** The number of END_OF_PARTITION events (83 00 08) in {@code out}. */
  private static int endsOfPartition(byte[] out) {
    int ends = 0;
    for (int i = 0; i + 3 <= out.length; i++) {
      if ((out[i] & 0xff) == 0x83 && out[i + 1] == 0 && out[i + 2] == 8) {
        ends++;
      }
    }
    return ends;
  }

  /** Container records as {offset, kind, flags, length}. */
  private static List<int[]> records(byte[] data) {
    ByteBuffer b = ByteBuffer.wrap(data);
    List<int[]> recs = new ArrayList<>();
    int p = 32;
    while (p < b.capacity()) {
      int len = (int) b.getLong(p + 24);
      recs.add(new int[] {p, b.getShort(p + 4), b.get(p + 21), len});
      p += 56 + len;
    }
    return recs;
  }

  @Test
  void bootstrapReservedAndEndOfPartitionIdsAreRefused() throws Exception {
    MemorySink mem = VirelSink.memory();
    VirelWriter w = textWriter(mem, 1024);
    for (long id : new long[] {0, 1, 1L << 62, -1, Long.MIN_VALUE}) {
      assertThrows(IllegalArgumentException.class, () -> w.defineClass("x", id), "id " + id);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> w.defineEvent("virel.eos", 8, VirelField.of("v", 10)),
        "END_OF_PARTITION with fields");
    assertThrows(IllegalArgumentException.class, () -> w.defineClass("my.eight", 8));
    w.defineClass("dyn", (1L << 62) - 1);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    assertThrows(
        IllegalArgumentException.class, () -> w.beginEvent(VirelWriter.TYPE_END_OF_PARTITION));
    w.endChunk(0);
    assertEquals(1, endsOfPartition(mem.toByteArray()));
  }

  @Test
  void endChunkAfterAFailedWriteTakesNoRecordsAndRetriesOnce() throws Exception {
    Spy spy = new Spy();
    VirelWriter w = textWriter(spy, 1024);
    w.beginChunk(ChunkOptions.builder().build());
    w.beginEvent(100).putLong(1).putLong(2).putString("x").endEvent();
    spy.failWrites = 1;
    assertThrows(java.io.IOException.class, () -> w.endChunk(5, true, true));
    assertThrows(IllegalStateException.class, () -> w.beginEvent(100), "after END_OF_PARTITION");
    assertThrows(IllegalStateException.class, () -> w.beginSnapshot(0, false));
    w.endChunk(5, true, true);
    byte[] out = spy.applied();
    assertEquals(1, endsOfPartition(out));
    ByteBuffer b = ByteBuffer.wrap(out);
    assertEquals(out.length, b.getLong(8), "size");
    assertEquals(0x02, out[67] & 0x06, "FINAL-CHUNK set, STREAMING cleared");
    Path file = writeTemp("retry.virl", out);
    assertEquals(
        java.util.Arrays.asList(
            line("t.Text", "startTime", 1, "value", 2, "text", "x"), "virel.eos"),
        read(file));
  }

  @Test
  void endChunkAfterAFailedPatchRetriesThePatch() throws Exception {
    Spy spy = new Spy();
    VirelWriter w = textWriter(spy, 1024);
    w.beginChunk(ChunkOptions.builder().build());
    for (int n = 1; n <= 2; n++) {
      // the first patch (size, FINAL) or the second (STREAMING cleared) fails
      spy.failPatches = n;
      assertThrows(java.io.IOException.class, () -> w.endChunk(5, true, true), "patch " + n);
      spy.failPatches = 0;
    }
    w.endChunk(5, true, true);
    assertFalse(w.inChunk());
    byte[] out = spy.applied();
    ByteBuffer b = ByteBuffer.wrap(out);
    assertEquals(out.length, b.getLong(8), "size");
    assertEquals(5, b.getLong(40), "duration");
    assertEquals(0x02, out[67] & 0x06, "FINAL-CHUNK set, STREAMING cleared");
  }

  @Test
  void closeMarksTheLastFinalizedChunkFinal() throws Exception {
    MemorySink mem = VirelSink.memory();
    try (VirelWriter w = textWriter(mem, 1024)) {
      for (int i = 0; i < 2; i++) {
        w.beginChunk(ChunkOptions.builder().build());
        w.beginEvent(100).putLong(1).putLong(2).putString("x").endEvent();
        w.endChunk(5);
      }
    }
    byte[] out = mem.toByteArray();
    int second = (int) ByteBuffer.wrap(out).getLong(8);
    assertEquals(0, out[67] & 0x06, "the first chunk is not final");
    assertEquals(0x02, out[second + 67] & 0x06, "the last chunk is FINAL-CHUNK on close");
  }

  @Test
  void aTypeCheckCacheMissAllocatesNothing() throws Exception {
    MemorySink mem = VirelSink.memory();
    try (VirelWriter w = new VirelWriter(mem, 1 << 20)) {
      w.defineClass("long", 10);
      // 1000 and 1016 share a cache slot: every event misses
      w.defineEvent("t.A", 1000, VirelField.of("startTime", 10));
      w.defineEvent("t.B", 1016, VirelField.of("startTime", 10));
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      for (int i = 0; i < 20_000; i++) {
        w.beginEvent((i & 1) == 0 ? 1000 : 1016).putLong(i).endEvent();
      }
      com.sun.management.ThreadMXBean t =
          (com.sun.management.ThreadMXBean)
              java.lang.management.ManagementFactory.getThreadMXBean();
      long tid = Thread.currentThread().getId();
      long before = t.getThreadAllocatedBytes(tid);
      for (int i = 0; i < 1000; i++) {
        w.beginEvent((i & 1) == 0 ? 1000 : 1016).putLong(i).endEvent();
      }
      long allocated = t.getThreadAllocatedBytes(tid) - before;
      assertTrue(allocated < 1024, "allocated " + allocated + " bytes for 1000 events");
      w.endChunk(0);
    }
  }

  @Test
  void aBufferTooLargeIsRefusedAndTheSinkClosed() {
    Spy spy = new Spy();
    assertThrows(IllegalArgumentException.class, () -> new VirelWriter(spy, Integer.MAX_VALUE));
    assertTrue(spy.closed);
  }

  @Test
  void aValueOverTheRecordLimitIsRefusedBeforeItIsWritten() throws Exception {
    MemorySink mem = VirelSink.memory();
    VirelWriter w = textWriter(mem, 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    w.beginEvent(100).putLong(1).putLong(2);
    byte[] big = new byte[(1 << 28) + 1];
    assertThrows(IllegalArgumentException.class, () -> w.putBytes(big, 0, big.length));
    assertThrows(IllegalArgumentException.class, () -> w.putStringUtf8(big, 0, big.length));
    w.putString("kept").endEvent();
    w.endChunk(0);
    Path file = writeTemp("big.virl", mem.toByteArray());
    assertEquals(
        java.util.Arrays.asList(
            line("t.Text", "startTime", 1, "value", 2, "text", "kept"), "virel.eos"),
        read(file));
  }

  @Test
  void aNameOverTheMetadataLimitIsRefusedAndChangesNothing() throws Exception {
    MemorySink a = VirelSink.memory();
    MemorySink b = VirelSink.memory();
    VirelWriter wa = textWriter(a, 1024);
    VirelWriter wb = textWriter(b, 1024);
    char[] c = new char[(1 << 28) / 3 + 1];
    java.util.Arrays.fill(c, '\u0800'); // 3 bytes each in UTF-8: over 256 MiB
    String name = new String(c);
    assertThrows(IllegalArgumentException.class, () -> wa.defineClass(name, 300));
    assertThrows(
        IllegalArgumentException.class,
        () -> wa.defineClass("t.N", 301, null, VirelField.of(name, 10)));
    for (VirelWriter w : new VirelWriter[] {wa, wb}) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      w.endChunk(0);
    }
    assertArrayEquals(b.toByteArray(), a.toByteArray(), "the failed declarations left nothing");
  }

  @Test
  void stringsAroundTheAsciiFastPathReadBack() throws Exception {
    MemorySink mem = VirelSink.memory();
    String a127 = new String(new char[127]).replace('\0', 'a');
    String[] values = {
      "", a127, a127 + "a", a127 + "\u00e9", "\u00e9" + a127 + a127, "x\ud800", "\u007f\u0080"
    };
    try (VirelWriter w = textWriter(mem, 1024)) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      for (int i = 0; i < values.length; i++) {
        w.beginEvent(100).putLong(i).putLong(i).putString(values[i]).endEvent();
      }
    }
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < values.length; i++) {
      String v = values[i].replace("\ud800", "\ufffd");
      expected.add(line("t.Text", "startTime", i, "value", i, "text", v));
    }
    expected.add("virel.eos");
    Collections.sort(expected);
    assertEquals(expected, read(writeTemp("ascii.virl", mem.toByteArray())));
  }

  @Test
  void aChunkRecordRetriedAfterAFailedWriteKeepsResync() throws Exception {
    Spy inner = new Spy();
    ContainerSink c = new ContainerSink(inner, ContainerOptions.builder().build());
    VirelWriter w = textWriter(c, 1024);
    for (int i = 0; i < 2; i++) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      w.beginEvent(100).putLong(1).putLong(2).putString("x").endEvent();
      if (i == 1) {
        inner.failWrites = 1;
        assertThrows(java.io.IOException.class, () -> w.endChunk(5, false, true));
      }
      w.endChunk(5, false, i == 1);
    }
    w.close();
    byte[] data = inner.written.toByteArray();
    int starts = 0;
    for (int[] r : records(data)) {
      if (r[1] == 2 && r[3] >= 4 && data[r[0] + 56] == 'V' && data[r[0] + 57] == 'I') {
        starts++;
        assertEquals(8, r[2] & 8, "RESYNC on a chunk start");
      }
    }
    assertEquals(2, starts);
  }

  @Test
  void finishingAContainerAfterAFailedManifestWriteCompletesIt() throws Exception {
    Spy inner = new Spy();
    ContainerSink c = new ContainerSink(inner, ContainerOptions.builder().build());
    inner.failWriteAt = 2; // STREAM_END goes through, MANIFEST and END fail
    assertThrows(java.io.IOException.class, c::finish);
    c.finish();
    int[] kinds = records(inner.written.toByteArray()).stream().mapToInt(r -> r[1]).toArray();
    assertArrayEquals(new int[] {1, 2, 3, 4}, kinds, "STREAM, STREAM_END, MANIFEST, END");
  }

  @Test
  void closeKeepsTheFirstFailureAndSuppressesTheSinkCloseFailure() throws Exception {
    Spy spy = new Spy();
    VirelWriter w = textWriter(spy, 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    spy.failWrites = 10;
    spy.failClose = true;
    java.io.IOException e = assertThrows(java.io.IOException.class, w::close);
    assertEquals("spy: failing write", e.getMessage());
    assertEquals(1, e.getSuppressed().length);
    assertEquals("spy: failing close", e.getSuppressed()[0].getMessage());
    Spy inner = new Spy();
    ContainerSink c = new ContainerSink(inner, ContainerOptions.builder().build());
    inner.failWrites = 10;
    inner.failClose = true;
    java.io.IOException f = assertThrows(java.io.IOException.class, c::close);
    assertEquals("spy: failing write", f.getMessage());
    assertEquals("spy: failing close", f.getSuppressed()[0].getMessage());
  }

  @Test
  void aFinalizedChunkIsWrittenStreamingFirstAndClearsStreamingLast() throws Exception {
    Spy spy = new Spy();
    VirelWriter w = textWriter(spy, 1024);
    w.beginChunk(ChunkOptions.builder().build());
    w.beginEvent(100).putLong(1).putLong(2).putString("x").endEvent();
    w.endChunk(9, true, true);
    ByteBuffer b = ByteBuffer.wrap(spy.written.toByteArray());
    // as first written: the streaming state (spec 3.9.6), readable if the writer dies here
    assertEquals(0, b.getLong(8), "size 0");
    assertEquals(0x01 | 0x04, b.get(67), "STREAMING set");
    assertEquals(0, b.get(64), "file state COMPLETE");
    assertEquals(1, spy.writes, "the whole chunk in one write");
    // size and the other fields first (STREAMING still set), STREAMING cleared last
    assertEquals(2, spy.patches.size());
    assertArrayEquals(new long[] {8, 60}, spy.patches.get(0));
    byte[] fields = spy.patchBytes.get(0);
    assertEquals(b.capacity(), ByteBuffer.wrap(fields).getLong(0), "size");
    assertEquals(0x01 | 0x02 | 0x04, fields[67 - 8], "FINAL set, STREAMING still set");
    assertArrayEquals(new long[] {67, 1}, spy.patches.get(1));
    assertArrayEquals(new byte[] {0x01 | 0x02}, spy.patchBytes.get(1), "STREAMING cleared last");
  }

  @Test
  void finalChunkFlagOnlyWhenAskedAndNoChunkAfterIt() throws Exception {
    MemorySink mem = VirelSink.memory();
    VirelWriter w = textWriter(mem, 1024);
    w.beginChunk(ChunkOptions.builder().build());
    w.endChunk(1, true, false);
    long second = mem.size();
    w.beginChunk(ChunkOptions.builder().build());
    w.endChunk(1, true, true);
    assertThrows(
        IllegalStateException.class,
        () -> w.beginChunk(ChunkOptions.builder().streaming(true).build()),
        "no chunk after the final one");
    ByteBuffer b = mem.asByteBuffer();
    assertEquals(0x01, b.get(67));
    assertEquals(0x01 | 0x02, b.get((int) second + 67));
  }

  @Test
  void typeIdsAreDeclaredOnceAndBeforeUseAndAFailedDeclarationChangesNothing() throws Exception {
    MemorySink mem = VirelSink.memory();
    VirelWriter w = new VirelWriter(mem);
    w.defineClass("long", 10);
    assertThrows(IllegalArgumentException.class, () -> w.defineClass("again", 10));
    assertThrows(
        IllegalArgumentException.class,
        () -> w.defineClass("t.Bad", 50, null, VirelField.of("a", 10), null));
    assertFalse(w.isDeclared(50), "a declaration that throws declares nothing");
    w.defineEvent("t.E", 100, VirelField.of("startTime", 10), VirelField.of("s", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> w.beginChunk(ChunkOptions.builder().build()),
        "a field of an undeclared type");
    w.defineClass("java.lang.String", 2);
    w.beginChunk(ChunkOptions.builder().build());
    assertTrue(w.isDeclared(VirelWriter.TYPE_END_OF_PARTITION), "virel.eos declared");
    assertThrows(IllegalArgumentException.class, () -> w.beginEvent(999), "undeclared event");
    w.beginSnapshot(0, false);
    assertThrows(IllegalArgumentException.class, () -> w.beginPool(999), "undeclared pool");
    w.beginPool(2).poolEntry(1).putString("one").endSnapshot();
    w.beginEvent(100).putLong(1).putStringRef(1);
    assertThrows(IllegalStateException.class, w::endSnapshot);
    w.abortEvent();
    w.endChunk(0);
    Path file = dir.resolve("types.virl");
    Files.write(file, mem.toByteArray());
    assertEquals(java.util.Arrays.asList("virel.eos"), read(file));
  }

  @Test
  void valuesOutsideAnEventOrEntryThrowAndWriteNothing() throws Exception {
    MemorySink mem = VirelSink.memory();
    VirelWriter w = textWriter(mem, 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    assertThrows(IllegalStateException.class, () -> w.putLong(1));
    assertThrows(IllegalStateException.class, () -> w.putString("x"));
    w.beginSnapshot(0, false).beginPool(2);
    assertThrows(IllegalStateException.class, () -> w.putString("before any entry"));
    w.poolEntry(1).putString("one").endSnapshot();
    w.beginEvent(100).putLong(1).putLong(2);
    byte[] small = new byte[4];
    assertThrows(IndexOutOfBoundsException.class, () -> w.putBytes(small, 2, 5));
    w.putString("kept").endEvent(); // the failed value left the event as it was
    w.endChunk(0);
    Path file = dir.resolve("values.virl");
    Files.write(file, mem.toByteArray());
    assertEquals(
        java.util.Arrays.asList(
            line("t.Text", "startTime", 1, "value", 2, "text", "kept"), "virel.eos"),
        read(file));
  }

  @Test
  void stringsAreUtf8WithoutAllocationAndLoneSurrogatesBecomeReplacementCharacters()
      throws Exception {
    MemorySink mem = VirelSink.memory();
    String lone = "a\ud800b\udc00c";
    try (VirelWriter w = textWriter(mem, 1 << 20)) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      w.beginEvent(100).putLong(1).putLong(1).putString(lone).endEvent();
      // allocation: none per event, non-ASCII included (after warm-up)
      String s = "żółw ∑ 😀";
      for (int i = 0; i < 20_000; i++) {
        w.beginEvent(100).putLong(i).putLong(i).putString(s).endEvent();
      }
      com.sun.management.ThreadMXBean t =
          (com.sun.management.ThreadMXBean)
              java.lang.management.ManagementFactory.getThreadMXBean();
      long tid = Thread.currentThread().getId();
      long before = t.getThreadAllocatedBytes(tid);
      for (int i = 0; i < 1000; i++) {
        w.beginEvent(100).putLong(i).putLong(i).putString(s).endEvent();
      }
      long allocated = t.getThreadAllocatedBytes(tid) - before;
      assertTrue(allocated < 1024, "allocated " + allocated + " bytes for 1000 events");
      w.abortEvent();
      w.endChunk(0);
    }
    byte[] want = "a\ufffdb\ufffdc".getBytes(StandardCharsets.UTF_8);
    byte[] all = mem.toByteArray();
    boolean found = false;
    for (int i = 0; i + want.length <= all.length && !found; i++) {
      found = java.util.Arrays.equals(java.util.Arrays.copyOfRange(all, i, i + want.length), want);
    }
    assertTrue(found, "unpaired surrogates written as U+FFFD");
  }

  @Test
  void memorySinkResetKeepsOffsets() throws Exception {
    MemorySink mem = VirelSink.memory(256);
    VirelWriter w = textWriter(mem, 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    w.endChunk(0);
    mem.reset(); // the first chunk handed on elsewhere
    w.beginChunk(ChunkOptions.builder().build());
    w.beginEvent(100).putLong(1).putLong(1).putString("x").endEvent();
    w.endChunk(3, true, true);
    ByteBuffer b = mem.asByteBuffer();
    assertEquals("VIRL", new String(mem.toByteArray(), 0, 4, StandardCharsets.US_ASCII));
    assertEquals(b.capacity(), b.getLong(8), "the second chunk's header patched in place");
    assertThrows(java.io.IOException.class, () -> mem.patch(0, new byte[1], 0, 1));
  }

  @Test
  void aFailedConstructorClosesTheSink() throws Exception {
    Spy spy = new Spy();
    assertThrows(IllegalArgumentException.class, () -> new VirelWriter(spy, 100));
    assertTrue(spy.closed);
    Spy inner = new Spy();
    inner.failWrites = 1;
    assertThrows(
        java.io.IOException.class,
        () -> new ContainerSink(inner, ContainerOptions.builder().build()));
    assertTrue(inner.closed);
  }

  @Test
  void endChunkRetriesWithoutASecondEndOfPartitionAndCloseAlwaysClosesTheSink() throws Exception {
    Spy spy = new Spy();
    VirelWriter w = textWriter(spy, 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    spy.failWrites = 1;
    assertThrows(java.io.IOException.class, () -> w.endChunk(0));
    w.endChunk(0);
    byte[] out = spy.written.toByteArray();
    int ends = 0;
    for (int i = 0; i + 3 <= out.length; i++) {
      if ((out[i] & 0xff) == 0x83 && out[i + 1] == 0 && out[i + 2] == 8) {
        ends++;
      }
    }
    assertEquals(1, ends, "one END_OF_PARTITION");
    Spy failing = new Spy();
    VirelWriter v = textWriter(failing, 1024);
    v.beginChunk(ChunkOptions.builder().streaming(true).build());
    failing.failWrites = 10;
    assertThrows(java.io.IOException.class, v::close);
    assertTrue(failing.closed, "closed although ending the chunk failed");
    assertThrows(IllegalStateException.class, v::flush, "closed");
    assertThrows(IllegalStateException.class, () -> v.defineClass("late", 7), "closed");
  }

  @Test
  void containerHasOneRecordPerChunkWithResyncTimesAndAManifest() throws Exception {
    Spy inner = new Spy();
    ContainerSink c =
        new ContainerSink(inner, ContainerOptions.builder().streamId(3).label("t").build());
    long start = 1_700_000_000_000_000_000L;
    try (VirelWriter w = textWriter(c, 4096)) {
      w.beginChunk(ChunkOptions.builder().streaming(true).startNanos(start).build());
      w.beginEvent(100).putLong(1).putLong(1).putString("x").endEvent();
      w.endChunk(777);
    }
    c.finish(); // again: nothing more
    ByteBuffer b = ByteBuffer.wrap(inner.written.toByteArray());
    assertEquals(
        4, inner.writes, "header+STREAM, the chunk, STREAM_END, MANIFEST+END: a write each");
    List<int[]> recs = new ArrayList<>(); // offset, kind, flags, length
    int p = 32;
    while (p < b.capacity()) {
      int len = (int) b.getLong(p + 24);
      recs.add(new int[] {p, b.getShort(p + 4), b.get(p + 21), len});
      p += 56 + len;
    }
    int[] kinds = recs.stream().mapToInt(r -> r[1]).toArray();
    assertArrayEquals(new int[] {1, 2, 2, 3, 4}, kinds, "STREAM, DATA, STREAM_END, MANIFEST, END");
    int[] chunk = recs.get(1);
    assertEquals(2 | 8, chunk[2], "PAYLOAD_CRC | RESYNC");
    assertEquals(start, b.getLong(chunk[0] + 32));
    assertEquals(start + 777, b.getLong(chunk[0] + 40));
    int[] end = recs.get(4);
    assertEquals(recs.get(3)[0], b.getLong(end[0] + 56), "END names the MANIFEST");
    VirelContainer vc = VirelContainer.read(writeTemp("one.virc", b.array()));
    assertTrue(vc.clean(), vc.errors().toString());
  }

  private static Path writeTemp(String name, byte[] b) throws Exception {
    Path f = dir.resolve(name);
    Files.write(f, b);
    return f;
  }

  @Test
  void crc32cImplementationsAgree() {
    java.util.Random r = new java.util.Random(42);
    java.util.zip.Checksum jdk = Crc32c.create();
    for (int len : new int[] {0, 1, 7, 8, 9, 63, 64, 1000, 4097}) {
      byte[] b = new byte[len + 3];
      r.nextBytes(b);
      jdk.reset();
      jdk.update(b, 3, len);
      assertEquals((int) jdk.getValue(), Crc32c.of(b, 3, len), "length " + len);
    }
  }

  @Test
  void anEventOverTheSizeLimitIsDropped() throws Exception {
    MemorySink mem = VirelSink.memory();
    try (VirelWriter w = textWriter(mem, 1024)) {
      w.beginChunk(ChunkOptions.builder().streaming(true).build());
      w.flush();
      int before = mem.size();
      byte[] big = new byte[(1 << 28) - 4]; // a value under the limit, an event over it
      w.beginEvent(100).putLong(1).putLong(1).putStringUtf8(big, 0, big.length);
      assertThrows(IllegalArgumentException.class, w::endEvent);
      w.flush();
      assertEquals(before, mem.size(), "nothing of it written");
      w.endChunk(0);
      assertEquals(before + 3, mem.size(), "only END_OF_PARTITION after it");
    }
  }

  @Test
  void channelSinkWritesFromItsPositionAndPatchesThere() throws Exception {
    Path file = dir.resolve("channel.virl");
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(
            file,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
      ch.write(ByteBuffer.wrap("prefix".getBytes(StandardCharsets.US_ASCII)));
      try (VirelWriter w = textWriter(VirelSink.channel(ch), 1024)) {
        w.beginChunk(ChunkOptions.builder().build());
        w.beginEvent(100).putLong(1).putLong(1).putString("x").endEvent();
        w.endChunk(4, true, true);
      }
      assertTrue(ch.isOpen(), "a channel sink leaves the channel open");
    }
    byte[] all = Files.readAllBytes(file);
    assertEquals("prefix", new String(all, 0, 6, StandardCharsets.US_ASCII));
    ByteBuffer b = ByteBuffer.wrap(all, 6, all.length - 6).slice();
    assertEquals(all.length - 6, b.getLong(8), "size patched relative to the start position");
    assertEquals(0x01 | 0x02, b.get(67));
  }

  /** A full disk: takes part of the write in the file, then fails. */
  @Test
  void aShortFileWriteIsOverwrittenByTheRetry() throws Exception {
    byte[][] files = new byte[2][];
    for (int i = 0; i < 2; i++) {
      Path file = dir.resolve("short-" + i + ".virl");
      try (java.nio.channels.FileChannel ch =
          java.nio.channels.FileChannel.open(
              file,
              java.nio.file.StandardOpenOption.CREATE,
              java.nio.file.StandardOpenOption.WRITE)) {
        ShortChannel channel = new ShortChannel(ch);
        VirelWriter w = textWriter(VirelSink.channel(channel), 1024);
        w.beginChunk(ChunkOptions.builder().build());
        w.beginEvent(100).putLong(1).putLong(2).putString("text").endEvent();
        if (i == 1) {
          channel.fail = 2;
          assertThrows(java.io.IOException.class, () -> w.endChunk(5, true, true));
          assertTrue(ch.size() > 0, "part of the write is in the file");
        }
        w.endChunk(5, true, true);
        w.close();
      }
      files[i] = Files.readAllBytes(file);
    }
    assertArrayEquals(files[0], files[1]);
  }

  /** Bytes a stream may have taken are not sent again. */
  @Test
  void nothingFollowsAFailedStreamWrite() throws Exception {
    ByteArrayOutputStream got = new ByteArrayOutputStream();
    boolean[] fail = {false};
    java.io.OutputStream out =
        new java.io.OutputStream() {
          @Override
          public void write(int b) {
            got.write(b);
          }

          @Override
          public void write(byte[] b, int off, int len) throws java.io.IOException {
            if (fail[0]) {
              fail[0] = false;
              got.write(b, off, len / 2);
              throw new java.io.IOException("half sent");
            }
            got.write(b, off, len);
          }
        };
    VirelWriter w = textWriter(VirelSink.stream(out), 1024);
    w.beginChunk(ChunkOptions.builder().streaming(true).build());
    w.beginEvent(100).putLong(1).putLong(2).putString("text").endEvent();
    fail[0] = true;
    assertThrows(java.io.IOException.class, () -> w.endChunk(5));
    int sent = got.size();
    assertThrows(java.io.IOException.class, () -> w.endChunk(5));
    assertThrows(java.io.IOException.class, w::close);
    assertEquals(sent, got.size());
  }

  /** close() went back to mark a chunk the sink had forgotten, and threw. */
  @Test
  void closeAfterAMemorySinkResetLeavesTheForgottenChunkAlone() throws Exception {
    MemorySink mem = VirelSink.memory(256);
    VirelWriter w = textWriter(mem, 1024);
    w.beginChunk(ChunkOptions.builder().build());
    w.endChunk(1);
    mem.reset();
    w.close();
    assertEquals(0, mem.size());
  }

  /** Delegates; {@code fail = 2} takes half of the next write and fails the one after. */
  private static final class ShortChannel extends java.nio.channels.FileChannel {
    private final java.nio.channels.FileChannel ch;
    int fail;

    ShortChannel(java.nio.channels.FileChannel ch) {
      this.ch = ch;
    }

    @Override
    public int write(ByteBuffer src) throws java.io.IOException {
      if (fail == 2) {
        fail = 1;
        ByteBuffer half = src.duplicate();
        half.limit(src.position() + src.remaining() / 2);
        int n = ch.write(half);
        src.position(src.position() + n);
        return n;
      }
      if (fail == 1) {
        fail = 0;
        throw new java.io.IOException("No space left on device");
      }
      return ch.write(src);
    }

    @Override
    public int write(ByteBuffer src, long position) throws java.io.IOException {
      return ch.write(src, position);
    }

    @Override
    public long position() throws java.io.IOException {
      return ch.position();
    }

    @Override
    public java.nio.channels.FileChannel position(long p) throws java.io.IOException {
      ch.position(p);
      return this;
    }

    @Override
    public void force(boolean metaData) throws java.io.IOException {
      ch.force(metaData);
    }

    @Override
    protected void implCloseChannel() throws java.io.IOException {
      ch.close();
    }

    @Override
    public int read(ByteBuffer dst) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int read(ByteBuffer dst, long position) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long size() {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.FileChannel truncate(long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferTo(
        long position, long count, java.nio.channels.WritableByteChannel target) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }
  }
}
