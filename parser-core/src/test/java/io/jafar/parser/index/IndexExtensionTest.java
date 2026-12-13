package io.jafar.parser.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.testsupport.JfrCorpus;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Index format version 2 (doc/plans/jfr-sidecar-index.md section 16, decisions P2 and P4): an index
 * of a recording still being written ({@link RecordingIndex#isPartial()}), and extending an index
 * of a recording that grew ({@link UntypedJafarParser#buildIndex(RecordingIndex)}) instead of
 * reading it all again.
 *
 * <p>The recordings are built from tck-test.jfr's two chunks (A, B): the file "A" grows to "A B"
 * and "A B A"; a still-written file ends in async-profiler's placeholder chunk (size 1 GiB, offsets
 * 0, duration 0), as written by {@code flightRecorder.cpp} {@code writeHeader} in v4.1.
 */
class IndexExtensionTest {

  @TempDir Path dir;

  private byte[] a;
  private byte[] b;

  @BeforeEach
  void chunks() throws Exception {
    byte[] tck = Files.readAllBytes(JfrCorpus.TCK_TEST.path());
    int first = (int) ByteBuffer.wrap(tck).getLong(8);
    a = Arrays.copyOfRange(tck, 0, first);
    b = Arrays.copyOfRange(tck, first, tck.length);
  }

  /** The extended index of "A" grown to "A B" equals the index a full build gives. */
  @Test
  void anExtendedIndexEqualsAFullBuild() throws Exception {
    Path file = write("rec.jfr", a);
    RecordingIndex before = build(file, null);
    assertEquals(1, before.chunks().size());

    write("rec.jfr", concat(a, b));
    RecordingIndex.Fingerprint grown = RecordingIndex.fingerprint(file);
    assertNotEquals(null, before.mismatch(grown));
    assertTrue(before.isPrefixOf(grown));
    RecordingIndex extended = build(file, before);
    assertEquals(build(file, null), extended);
    assertTrue(extended.describes(grown));

    // and once more: "A B" grown to "A B A"
    write("rec.jfr", concat(a, b, a));
    RecordingIndex twice = build(file, extended);
    assertEquals(3, twice.chunks().size());
    assertEquals(build(file, null), twice);
  }

  /**
   * The prefix's chunks are taken from it, not read: a prefix whose first chunk claims twice its
   * events keeps that claim in the extended index, while a full build gives the real count.
   */
  @Test
  void thePrefixChunksAreNotRead() throws Exception {
    Path file = write("rec.jfr", a);
    RecordingIndex before = build(file, null);
    RecordingIndex doctored = withFirst(before, doubled(before.chunks().get(0)));
    write("rec.jfr", concat(a, b));

    RecordingIndex extended = build(file, doctored);
    assertEquals(doctored.chunks().get(0), extended.chunks().get(0));
    RecordingIndex full = build(file, null);
    assertNotEquals(full.chunks().get(0), extended.chunks().get(0));
    assertEquals(full.chunks().get(1), extended.chunks().get(1));

    // and the parse walks no event of chunk 1: it ends skipped, only chunk 2's events are visited
    Map<Integer, AtomicLong> events = new ConcurrentHashMap<>();
    Map<Integer, Boolean> ends = new ConcurrentHashMap<>();
    ChunkParserListener counter =
        new ChunkParserListener() {
          @Override
          public boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
            context.put(Order.class, new Order(chunkIndex));
            return true;
          }

          @Override
          public boolean onEvent(
              ParserContext context, long typeId, long eventStartPos, long rawSize, long size) {
            Order order = context.get(Order.class);
            events.computeIfAbsent(order.value, k -> new AtomicLong()).incrementAndGet();
            return true;
          }

          @Override
          public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean skipped) {
            ends.put(chunkIndex, skipped);
            return true;
          }
        };
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(file)) {
      UntypedJafarParser listened = parser.withParserListener(counter);
      listened.buildIndex(doctored);
    }
    assertEquals(Boolean.TRUE, ends.get(1), "chunk 1 ends skipped");
    assertEquals(Boolean.FALSE, ends.get(2), "chunk 2 is read");
    assertEquals(null, events.get(1), "no event of chunk 1 is visited");
    long chunk2Events = 0;
    ChunkStats second = full.chunks().get(1);
    for (int t = 0; t < second.typeCount(); t++) {
      chunk2Events += second.count(t);
    }
    assertEquals(chunk2Events, events.get(2).get(), "every event header of chunk 2");
  }

  /** A chunk's order, kept in its parser context. */
  private static final class Order {
    final int value;

    Order(int value) {
      this.value = value;
    }
  }

  /**
   * An index that is not the file's first chunks is not extended: the whole file is read, so a
   * doctored count does not survive. Covered: a changed chunk header, a file that shrank, a file
   * with as many chunks, and a file whose first chunk is another one.
   */
  @Test
  void aPrefixThatDoesNotMatchIsNotTrusted() throws Exception {
    Path file = write("rec.jfr", a);
    RecordingIndex before = build(file, null);
    RecordingIndex doctored = withFirst(before, doubled(before.chunks().get(0)));

    // chunk A's header changed (its start ticks), same size and position
    byte[] changed = concat(a, b);
    changed[55] ^= 0x01;
    write("rec.jfr", changed);
    assertFalse(doctored.isPrefixOf(RecordingIndex.fingerprint(file)));
    assertEquals(build(file, null), build(file, doctored));

    // another first chunk: "B A"
    write("rec.jfr", concat(b, a));
    assertFalse(doctored.isPrefixOf(RecordingIndex.fingerprint(file)));
    assertEquals(build(file, null), build(file, doctored));

    // as many chunks as the index: not grown
    write("rec.jfr", a);
    assertFalse(doctored.isPrefixOf(RecordingIndex.fingerprint(file)));
    assertEquals(build(file, null), build(file, doctored));

    // shrank: an index of "A B" against "A"
    write("rec.jfr", concat(a, b));
    RecordingIndex two = build(file, null);
    write("rec.jfr", a);
    assertFalse(two.isPrefixOf(RecordingIndex.fingerprint(file)));
  }

  /**
   * A recording still being written: its index is partial, covers the finished chunks, survives the
   * codec, and keeps describing the file while only the unfinished chunk grows, whatever the
   * modification time. When a chunk finishes it stops describing the file and can be extended.
   */
  @Test
  void aPartialIndexFollowsARecordingBeingWritten() throws Exception {
    Path file = write("live.jfr", concat(a, b, placeholder(0)));
    RecordingIndex.Fingerprint fp = RecordingIndex.fingerprint(file);
    assertTrue(fp.hasUnfinishedTail());
    assertEquals(2, fp.chunkCount());
    RecordingIndex live = build(file, null);
    assertTrue(live.isPartial());
    assertTrue(live.isComplete());
    assertEquals(a.length + b.length, live.recordingSize());
    assertEquals(2, live.chunks().size());
    assertEquals(live, roundTrip(live));
    assertTrue(roundTrip(live).isPartial());
    assertNull(live.mismatch(fp));

    // the unfinished chunk grows; the modification time moves
    write("live.jfr", concat(a, b, placeholder(5000)));
    Files.setLastModifiedTime(file, FileTime.fromMillis(live.mtimeMillis() + 60_000));
    assertNull(live.mismatch(RecordingIndex.fingerprint(file)));

    // a chunk finished and another started: "A B A" and the placeholder
    write("live.jfr", concat(a, b, a, placeholder(100)));
    RecordingIndex.Fingerprint grown = RecordingIndex.fingerprint(file);
    assertEquals("recording has 3 finished chunks, indexed 2", live.mismatch(grown));
    assertTrue(live.isPrefixOf(grown));
    RecordingIndex extended = build(file, live);
    assertTrue(extended.isPartial());
    assertEquals(build(file, null), extended);

    // the recording finished: "A B A" alone
    write("live.jfr", concat(a, b, a));
    RecordingIndex.Fingerprint done = RecordingIndex.fingerprint(file);
    assertEquals(
        "the recording was still being written when it was indexed, and is finished now",
        live.mismatch(done));
    assertTrue(live.isPrefixOf(done));
    RecordingIndex finished = build(file, live);
    assertFalse(finished.isPartial());
    assertEquals(build(file, null), finished);
    // with as many chunks as the file, a partial index of the same chunks does not answer either
    assertFalse(extended.describes(done));
    assertFalse(extended.isPrefixOf(done));
  }

  /**
   * A complete index still answers once an unfinished chunk is appended after its chunks: a parse
   * of the file reads exactly the indexed chunks (decision P1), and they are trusted on their
   * headers (P2).
   */
  @Test
  void aCompleteIndexAnswersWhileAnUnfinishedChunkFollows() throws Exception {
    Path file = write("rec.jfr", concat(a, b));
    RecordingIndex complete = build(file, null);
    write("rec.jfr", concat(a, b, placeholder(10)));
    RecordingIndex.Fingerprint fp = RecordingIndex.fingerprint(file);
    assertNull(complete.mismatch(fp));
    assertFalse(complete.isPrefixOf(fp));
    assertEquals(complete.counts(), build(file, null).counts());
  }

  // ---- helpers ----

  private Path write(String name, byte[] data) throws Exception {
    return Files.write(dir.resolve(name), data);
  }

  private static RecordingIndex build(Path file, RecordingIndex prefix) throws Exception {
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(file)) {
      return prefix == null ? parser.buildIndex() : parser.buildIndex(prefix);
    }
  }

  private static RecordingIndex roundTrip(RecordingIndex index) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    index.write(out);
    return RecordingIndex.read(new ByteArrayInputStream(out.toByteArray()));
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] part : parts) {
      n += part.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }

  /** async-profiler's placeholder chunk header and {@code payload} bytes after it. */
  private static byte[] placeholder(int payload) {
    byte[] chunk = new byte[68 + payload];
    ByteBuffer h = ByteBuffer.wrap(chunk);
    h.put(new byte[] {'F', 'L', 'R', 0});
    h.putShort(4, (short) 2); // major 2, minor 0
    h.putLong(8, 1024L * 1024 * 1024); // size: 1 GiB
    h.putLong(32, 1_700_000_000_000_000_000L); // start nanos
    h.putLong(48, 1L); // start ticks
    h.putLong(56, 1_000_000_000L); // ticks per second
    h.putInt(64, 1); // features
    return chunk;
  }

  private static RecordingIndex withFirst(RecordingIndex index, ChunkStats first) {
    List<ChunkStats> chunks = new ArrayList<>(index.chunks());
    chunks.set(0, first);
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks,
        index.isPartial());
  }

  /** {@code chunk} with its first type's count doubled. */
  private static ChunkStats doubled(ChunkStats chunk) {
    int n = chunk.typeCount();
    String[] names = new String[n];
    long[] counts = new long[n];
    long[] mins = new long[n];
    long[] maxs = new long[n];
    long[] bytes = new long[n];
    for (int i = 0; i < n; i++) {
      names[i] = chunk.typeName(i);
      counts[i] = chunk.count(i) * (i == 0 ? 2 : 1);
      mins[i] = chunk.minStartTime(i);
      maxs[i] = chunk.maxStartTime(i);
      bytes[i] = chunk.bytes(i);
    }
    return new ChunkStats(
        chunk.order(),
        chunk.offset(),
        chunk.size(),
        chunk.startNanos(),
        chunk.durationNanos(),
        chunk.startTicks(),
        chunk.frequency(),
        names,
        counts,
        mins,
        maxs,
        bytes);
  }
}
