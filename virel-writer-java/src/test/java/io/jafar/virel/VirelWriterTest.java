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
      assertEquals(0x01 | 0x02, b.get(p + 67), "varint + FINAL, STREAMING clear");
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
    w.defineClass("long", 1);
    assertThrows(IllegalArgumentException.class, () -> w.defineClass("again", 1));
    assertThrows(IllegalStateException.class, () -> w.beginEvent(1));
    assertThrows(IllegalStateException.class, () -> w.beginSnapshot(false));
    assertThrows(IllegalStateException.class, () -> w.endChunk(0));
    w.beginChunk(ChunkOptions.builder().build());
    assertThrows(IllegalStateException.class, () -> w.defineClass("late", 2));
    assertThrows(IllegalStateException.class, () -> w.beginChunk(ChunkOptions.builder().build()));
    assertThrows(IllegalStateException.class, w::endEvent);
    assertThrows(IllegalStateException.class, () -> w.beginPool(1));
    w.beginSnapshot(false);
    assertThrows(IllegalStateException.class, () -> w.poolEntry(1));
    w.beginPool(1);
    assertThrows(IllegalArgumentException.class, () -> w.poolEntry(0));
    assertThrows(IllegalStateException.class, () -> w.endChunk(0));
    w.endSnapshot();
    w.beginEvent(1);
    assertThrows(IllegalStateException.class, w::flush);
    assertThrows(IllegalStateException.class, () -> w.beginEvent(1));
    w.abortEvent();
    w.endChunk(0);
    assertThrows(
        IllegalArgumentException.class, () -> ChunkOptions.builder().ticksPerSecond(0).build());
    assertThrows(
        IllegalArgumentException.class, () -> ContainerOptions.builder().streamId(0).build());
  }

  /** A writer with its types: long 1, string 2, event 100 {startTime, value long, text string}. */
  private static VirelWriter textWriter(VirelSink sink, int bufferSize) {
    VirelWriter w = new VirelWriter(sink, bufferSize);
    w.defineClass("long", 1);
    w.defineClass("java.lang.String", 2);
    w.defineEvent(
        "t.Text",
        100,
        VirelField.of("startTime", 1),
        VirelField.of("value", 1),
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
      w.beginSnapshot(false).beginPool(2).poolEntry(5).putString("dropped too");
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
      w.beginSnapshot(true).beginPool(2).poolEntry(1).putString("a").endSnapshot();
      w.beginEvent(100).putLong(1).putLong(1).putString("between").endEvent();
      second = w.chunkPosition();
      w.beginSnapshot(false).beginPool(2).poolEntry(2).putString("b").endSnapshot();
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
}
