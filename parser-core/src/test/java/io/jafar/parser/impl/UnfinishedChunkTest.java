package io.jafar.parser.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.jafar.parser.TimeRange;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.TypedJafarParser;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.UntypedStrategy;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.StreamingChunkParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A recording whose last chunk is still being written is read up to that chunk (decision P1 of
 * {@code doc/plans/jfr-sidecar-index.md}, section 16): the finished chunks give their events, the
 * unfinished one is skipped with a message and an {@link ChunkParserListener#onUnfinishedChunk}
 * call, and an unfinished chunk anywhere but at the end stays an error.
 *
 * <p>The finished chunk is the committed fuzz seed {@code adv-valid-base} (405 bytes, one chunk).
 * The unfinished chunks are built here in the two shapes producers write:
 *
 * <ul>
 *   <li>async-profiler's placeholder ({@code flightRecorder.cpp} {@code writeHeader}, v4.1): size 1
 *       GiB, constant-pool and metadata offsets 0, duration 0, features 1;
 *   <li>the JVM's chunk before its first metadata: offsets 0, a size that matches the bytes
 *       written, a non-zero duration and a non-zero file-state byte (the first byte of the features
 *       word), which the JDK's reader takes as "not finished".
 * </ul>
 */
class UnfinishedChunkTest {

  @TempDir Path dir;

  private static final int SIZE_FIELD = 8;
  private static final int CP_OFFSET_FIELD = 16;
  private static final int META_OFFSET_FIELD = 24;
  private static final int DURATION_FIELD = 40;
  private static final int FEATURES_FIELD = 64;

  @Test
  void anAsyncProfilerPlaceholderChunkAtTheEndIsSkipped() throws Exception {
    byte[] base = validBase();
    byte[] data = concat(base, placeholder(200));
    assertEquals(eventCount(base), eventCount(data), "the finished chunk's events, all of them");
    Seen seen = parseFile(data);
    assertEquals(2, seen.unfinished.get().order);
    assertEquals(405, seen.unfinished.get().offset);
    assertEquals(1, seen.chunks.get(), "chunk 1 only");
  }

  @Test
  void aJvmChunkWithoutMetadataYetIsSkipped() throws Exception {
    byte[] base = validBase();
    byte[] data = concat(base, jvmUnfinished(150));
    assertEquals(eventCount(base), eventCount(data));
    Seen seen = parseFile(data);
    assertEquals(2, seen.unfinished.get().order);
    assertEquals(0x02, seen.unfinished.get().fileState);
  }

  @Test
  void thePlaceholderHeaderAloneIsSkipped() throws Exception {
    // async-profiler writes the header before any event: the file may end right after it.
    byte[] base = validBase();
    byte[] data = concat(base, placeholder(0));
    assertEquals(eventCount(base), eventCount(data));
  }

  @Test
  void anUnfinishedChunkWithAChunkAfterItIsStillAnError() throws Exception {
    byte[] base = validBase();
    byte[] data = concat(concat(base, jvmUnfinished(150)), base);
    IOException e = assertThrows(IOException.class, () -> eventCount(data));
    assertTrue(
        chain(e).contains("Chunk 2 has no metadata offset; the chunk is incomplete"), chain(e));
    IOException fromStream = assertThrows(IOException.class, () -> parseStream(data));
    assertTrue(
        chain(fromStream).contains("Chunk 2 has no metadata offset; the chunk is incomplete"),
        chain(fromStream));
  }

  @Test
  void aFinishedChunkCutOffIsStillAnError() throws Exception {
    // Truncation of a chunk with a duration and a zero file state is damage, not a live recording.
    byte[] base = validBase();
    assertTrue(getLong(base, DURATION_FIELD) != 0, "the seed's chunk is finished");
    byte[] data = concat(base, Arrays.copyOf(base, base.length - 10));
    IOException e = assertThrows(IOException.class, () -> eventCount(data));
    assertTrue(chain(e).contains("declares size 405 but only 395 byte(s) are left"), chain(e));
    IOException fromStream = assertThrows(IOException.class, () -> parseStream(data));
    assertTrue(
        chain(fromStream).contains("Unexpected end of stream while reading chunk 2"),
        chain(fromStream));
  }

  @Test
  void theTypedParserReportsTheTailBeforeTheRecordingEnds() throws Exception {
    Path file = Files.write(dir.resolve("typed.jfr"), concat(validBase(), placeholder(0)));
    Seen seen = new Seen();
    try (TypedJafarParser root = ParsingContext.create().newTypedParser(file);
        TypedJafarParser parser = root.withParserListener(seen)) {
      parser.run();
    }
    seen.assertTailReported();
  }

  @Test
  void theUntypedParserReportsTheTailWhenBuildingAnIndex() throws Exception {
    Path file = Files.write(dir.resolve("indexed.jfr"), concat(validBase(), jvmUnfinished(150)));
    Seen building = new Seen();
    RecordingIndex index;
    try (UntypedJafarParser root = ParsingContext.create().newUntypedParser(file);
        UntypedJafarParser parser = root.withParserListener(building)) {
      assertEquals(generatedReader(), ((UntypedJafarParserImpl) parser).usesGeneratedReader());
      index = parser.buildIndex();
    }
    assertTrue(index.isPartial());
    assertEquals(1, index.chunks().size());
    building.assertTailReported();
  }

  @Test
  void theTailReachesTheListenerThroughBothIndexAndTimeRangeFilters() throws Exception {
    Path file = Files.write(dir.resolve("filtered.jfr"), concat(validBase(), placeholder(100)));
    RecordingIndex index;
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(file)) {
      index = parser.buildIndex();
    }

    Seen reading = new Seen();
    try (UntypedJafarParser root = ParsingContext.create().newUntypedParser(file);
        UntypedJafarParser parser = root.withParserListener(reading)) {
      parser.withIndex(index);
      // A bounded range puts the pruning listener inside the index-skipping listener.
      parser.handle(type -> true, TimeRange.since(1L), (type, event, ctl) -> {});
      parser.run();
    }
    reading.assertTailReported();
  }

  boolean generatedReader() {
    return false;
  }

  @Test
  void theStreamPathSkipsBothShapesToo() throws Exception {
    byte[] base = validBase();
    Seen whole = parseStream(base);
    assertNull(whole.unfinished.get());
    for (byte[] tail : new byte[][] {placeholder(200), placeholder(0), jvmUnfinished(150)}) {
      Seen seen = parseStream(concat(base, tail));
      assertEquals(whole.events.get(), seen.events.get());
      assertEquals(2, seen.unfinished.get().order);
    }
  }

  // ---------------------------------------------------------------------------------------------

  /** async-profiler's header of a chunk being written, followed by {@code payload} bytes. */
  private static byte[] placeholder(int payload) {
    byte[] chunk = header(68 + payload);
    putLong(chunk, SIZE_FIELD, 1024L * 1024 * 1024);
    putInt(chunk, FEATURES_FIELD, 1);
    return chunk;
  }

  /** The JVM's chunk before its first metadata: exact size, a duration, file state 2. */
  private static byte[] jvmUnfinished(int payload) {
    byte[] chunk = header(68 + payload);
    putLong(chunk, SIZE_FIELD, chunk.length);
    putLong(chunk, DURATION_FIELD, 1_000_000L);
    putInt(chunk, FEATURES_FIELD, 0x02000001);
    return chunk;
  }

  private static byte[] header(int length) {
    byte[] chunk = new byte[length];
    chunk[0] = 'F';
    chunk[1] = 'L';
    chunk[2] = 'R';
    chunk[3] = 0;
    chunk[5] = 2; // major 2, minor 0
    putLong(chunk, CP_OFFSET_FIELD, 0);
    putLong(chunk, META_OFFSET_FIELD, 0);
    putLong(chunk, 32, 1_700_000_000_000_000_000L); // start nanos
    putLong(chunk, 48, 1L); // start ticks
    putLong(chunk, 56, 1_000_000_000L); // ticks per second
    return chunk;
  }

  private long eventCount(byte[] data) throws Exception {
    Path file = Files.write(Files.createTempFile(dir, "rec", ".jfr"), data);
    long count = -1;
    for (UntypedStrategy strategy : UntypedStrategy.values()) {
      AtomicInteger events = new AtomicInteger();
      try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(file, strategy)) {
        parser.handle((type, event, ctl) -> events.incrementAndGet());
        parser.run();
      }
      if (count >= 0) {
        assertEquals(count, events.get(), strategy + " counts as the other strategies do");
      }
      count = events.get();
    }
    return count;
  }

  private Seen parseFile(byte[] data) throws Exception {
    Path file = Files.write(Files.createTempFile(dir, "rec", ".jfr"), data);
    Seen seen = new Seen();
    try (StreamingChunkParser p =
        new StreamingChunkParser(
            ((ParsingContextImpl) ParsingContext.create()).untypedContextFactory())) {
      p.parse(file, seen);
    }
    return seen;
  }

  private static Seen parseStream(byte[] data) throws Exception {
    Seen seen = new Seen();
    try (StreamingChunkParser p =
        new StreamingChunkParser(
            ((ParsingContextImpl) ParsingContext.create()).untypedContextFactory())) {
      p.parse(new ByteArrayInputStream(data), seen);
    }
    return seen;
  }

  /** Counts chunks and events, and keeps the unfinished chunk reported. */
  private static final class Seen implements ChunkParserListener {
    final AtomicInteger chunks = new AtomicInteger();
    final AtomicInteger events = new AtomicInteger();
    final AtomicReference<ChunkHeader> unfinished = new AtomicReference<>();
    private ParserContext recordingContext;
    private ChunkHeader tailAtRecordingEnd;
    private int recordingEnds;

    @Override
    public void onRecordingStart(ParserContext context) {
      recordingContext = context;
    }

    @Override
    public void onRecordingEnd(ParserContext context) {
      assertSame(recordingContext, context);
      recordingEnds++;
      tailAtRecordingEnd = unfinished.get();
    }

    void assertTailReported() {
      ChunkHeader tail = unfinished.get();
      assertNotNull(tail);
      assertEquals(1, recordingEnds);
      assertSame(tail, tailAtRecordingEnd);
      assertEquals(2, tail.order);
      assertEquals(405, tail.offset);
      assertEquals(1, chunks.get());
    }

    @Override
    public boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
      chunks.incrementAndGet();
      return true;
    }

    @Override
    public boolean onEvent(
        ParserContext context, long typeId, long eventStartPos, long rawSize, long payloadSize) {
      events.incrementAndGet();
      return true;
    }

    @Override
    public void onUnfinishedChunk(ParserContext context, ChunkHeader header) {
      assertSame(recordingContext, context);
      if (!unfinished.compareAndSet(null, header)) {
        fail("reported twice");
      }
    }
  }

  private static String chain(Throwable t) {
    StringBuilder sb = new StringBuilder();
    for (Throwable c = t; c != null; c = c.getCause()) {
      sb.append(c.getMessage()).append(" <- ");
    }
    return sb.toString();
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static void putLong(byte[] data, int offset, long value) {
    for (int i = 0; i < 8; i++) {
      data[offset + i] = (byte) (value >>> (8 * (7 - i)));
    }
  }

  private static void putInt(byte[] data, int offset, int value) {
    for (int i = 0; i < 4; i++) {
      data[offset + i] = (byte) (value >>> (8 * (3 - i)));
    }
  }

  private static long getLong(byte[] data, int offset) {
    long v = 0;
    for (int i = 0; i < 8; i++) {
      v = (v << 8) | (data[offset + i] & 0xFF);
    }
    return v;
  }

  private static byte[] validBase() {
    String name = "/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/parseUntyped/adv-valid-base";
    try (InputStream in = UnfinishedChunkTest.class.getResourceAsStream(name)) {
      if (in == null) {
        fail("seed " + name + " is missing from the test classpath");
      }
      byte[] data = in.readAllBytes();
      assertEquals(405, data.length, "adv-valid-base changed size; re-measure this test");
      return data;
    } catch (IOException e) {
      throw new AssertionError("failed to read " + name, e);
    }
  }
}
