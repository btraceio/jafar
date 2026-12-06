package io.jafar.parser.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.testsupport.JfrCorpus;
import io.jafar.testsupport.ProcessorCount;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.zip.CRC32;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The recording index of a parse ({@code UntypedJafarParser.buildIndex()}) and its binary codec.
 * Test 1 of {@code doc/plans/jfr-sidecar-index.md} section 9: on every recording in the repository
 * that decodes, the built index equals the numbers computed by decoding every event.
 */
class RecordingIndexTest {

  /**
   * In the processor-count matrix (doc/agents/Gates.md): the index builder runs on every chunk
   * thread.
   */
  @BeforeAll
  static void assertProcessorCountMatrixReachedThisJvm() {
    ProcessorCount.assertExpected();
  }

  private static Path tck() {
    return JfrCorpus.TCK_TEST.path();
  }

  private static RecordingIndex build(Path recording) throws Exception {
    return build(recording, ParsingContext.create());
  }

  private static RecordingIndex build(Path recording, ParsingContext context) throws Exception {
    try (UntypedJafarParser parser = context.newUntypedParser(recording)) {
      return parser.buildIndex();
    }
  }

  /**
   * Test 1. On every recording that decodes, each chunk of the built index equals the reference:
   * counts and start-time bounds from the decoded events, byte totals from the chunk parser's event
   * sizes, position and timing from the header. A builder that stored the chunk's header bounds
   * instead of the events' own start times fails here on tck-test.jfr, whose datadog.HeapLiveObject
   * events start up to 36 minutes before their chunk.
   */
  @Test
  void theIndexEqualsADecodedScanOnEveryRecording() throws Exception {
    int compared = 0;
    List<String> refused = new ArrayList<>();
    for (Path recording : IndexFixtures.recordings()) {
      List<ChunkStats> reference;
      try {
        reference = IndexFixtures.decodedReference(recording);
      } catch (Exception undecodable) {
        // An adversarial seed the parser refuses: there is nothing to compare with. buildIndex()
        // must then refuse it too, never produce an index.
        refused.add(recording.getFileName() + " (" + undecodable + ")");
        assertThrows(Exception.class, () -> build(recording), recording.toString());
        continue;
      }
      RecordingIndex index = build(recording);
      assertEquals(reference, index.chunks(), recording.toString());
      assertEquals(Files.size(recording), index.recordingSize(), recording.toString());
      assertEquals(RecordingIndex.currentBuilder(), index.builder());
      RecordingIndex.Fingerprint fingerprint = RecordingIndex.fingerprint(recording);
      assertNull(index.mismatch(fingerprint), recording.toString());
      compared++;
    }
    // 10 when this was written: the three corpus recordings, start-time-shapes, two node-pool
    // fixtures, adv-valid-base and the three async-profiler recordings
    assertTrue(compared >= 10, "recordings compared: " + compared + ", refused: " + refused);
    System.out.println("index-vs-decoded: compared=" + compared + " refused=" + refused);
  }

  /** The case the design is built around, asserted directly on tck-test.jfr. */
  @Test
  void heapLiveObjectStartTimesAreTheEventsOwnNotTheChunkBounds() throws Exception {
    RecordingIndex index = build(tck());
    boolean before = false;
    for (ChunkStats chunk : index.chunks()) {
      int i = chunk.indexOf("datadog.HeapLiveObject");
      if (i >= 0 && chunk.minStartTime(i) < chunk.startNanos()) {
        before = true;
        // more than a minute before its chunk: no margin on the chunk bounds would cover it
        assertTrue(chunk.startNanos() - chunk.minStartTime(i) > 60_000_000_000L, chunk.toString());
      }
    }
    assertTrue(before, "no datadog.HeapLiveObject event before its chunk's start: " + index);
  }

  /** Counts from the index equal countEvents(), which counts the same headers. */
  @Test
  void countsEqualCountEvents() throws Exception {
    for (JfrCorpus entry : JfrCorpus.values()) {
      SortedMap<String, Long> counted;
      try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(entry.path())) {
        counted = parser.countEvents();
      }
      RecordingIndex index = build(entry.path());
      assertEquals(counted, index.counts(), entry.fixtureName());
      for (String type : counted.keySet()) {
        assertEquals(counted.get(type).longValue(), index.count(type));
      }
      assertEquals(0, index.count("no.such.Type"));
    }
  }

  /** Chunks are parsed concurrently; one thread or sixteen, the index is the same. */
  @Test
  void theIndexDoesNotDependOnTheThreadCount() throws Exception {
    for (JfrCorpus entry : JfrCorpus.values()) {
      RecordingIndex one = build(entry.path(), ParsingContext.create().withParallelism(1));
      RecordingIndex many = build(entry.path(), ParsingContext.create().withParallelism(16));
      assertEquals(one, many, entry.fixtureName());
    }
  }

  /** A chunk whose events were not read gives no index, rather than an index without it. */
  @Test
  void aSkippedChunkGivesNoIndex() throws Exception {
    ChunkParserListener skipFirst =
        new ChunkParserListener() {
          @Override
          public boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
            return chunkIndex != 1;
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(tck()).withParserListener(skipFirst)) {
      IOException e = assertThrows(IOException.class, parser::buildIndex);
      assertTrue(e.getMessage().contains("chunk(s) [1]"), e.getMessage());
    }
  }

  /** An aborted parse gives no index. */
  @Test
  void anAbortedParseGivesNoIndex() throws Exception {
    try (UntypedJafarParser parser =
        ParsingContext.create().withParallelism(1).newUntypedParser(tck())) {
      parser.handle((type, value, ctl) -> ctl.abort());
      assertThrows(IOException.class, parser::buildIndex);
    }
  }

  @Test
  void roundTripsThroughTheCodec() throws Exception {
    for (JfrCorpus entry : JfrCorpus.values()) {
      RecordingIndex index = build(entry.path());
      byte[] bytes = bytes(index);
      RecordingIndex read = RecordingIndex.read(new ByteArrayInputStream(bytes));
      assertEquals(index, read, entry.fixtureName());
      // deterministic: the same index serializes to the same bytes
      assertArrayEquals(bytes, bytes(read));
      assertArrayEquals(bytes, bytes(build(entry.path())), entry.fixtureName());
    }
  }

  @Test
  void theFormatIsTheDocumentedOne() throws Exception {
    RecordingIndex index = build(tck());
    ByteBuffer b = ByteBuffer.wrap(bytes(index));
    assertEquals(0x4A465249, b.getInt(), "magic JFRI");
    assertEquals(RecordingIndex.FORMAT_VERSION, b.getInt());
    assertEquals(0, b.getInt(), "flags");
    assertEquals(Files.size(tck()), b.getLong());
    assertEquals(Files.getLastModifiedTime(tck()).toMillis(), b.getLong());
    assertEquals(2, b.getInt(), "tck-test.jfr has 2 chunks");
    byte[] digest = new byte[32];
    b.get(digest);
    assertArrayEquals(index.chunkHeaderDigest(), digest);
  }

  /** Every flipped byte fails the checksum or the structure; none gives an index. */
  @Test
  void aFlippedByteIsRefused() throws Exception {
    byte[] bytes = bytes(build(tck()));
    int step = Math.max(1, bytes.length / 2000);
    for (int i = 0; i < bytes.length; i += step) {
      byte[] copy = bytes.clone();
      copy[i] ^= 0x10;
      int at = i;
      assertThrows(
          IOException.class,
          () -> RecordingIndex.read(new ByteArrayInputStream(copy)),
          "flipped byte " + at);
    }
  }

  /** Every truncation is refused. */
  @Test
  void aTruncatedIndexIsRefused() throws Exception {
    byte[] bytes = bytes(build(tck()));
    for (int length = 0; length < bytes.length; length++) {
      byte[] cut = Arrays.copyOf(bytes, length);
      int at = length;
      assertThrows(
          IOException.class,
          () -> RecordingIndex.read(new ByteArrayInputStream(cut)),
          "truncated to " + at);
    }
  }

  /**
   * Well-formed and checksummed, but lying: counts or byte totals that the chunk cannot hold, a
   * chunk that does not start where the previous one ended, an unfinished chunk, an unknown format
   * version or flag. Each is refused.
   */
  @Test
  void anIndexThatCannotDescribeAFileIsRefused() throws Exception {
    RecordingIndex index = build(tck());
    ChunkStats first = index.chunks().get(0);
    ChunkStats second = index.chunks().get(1);

    assertRefused(
        withFirst(index, scaled(first, first.size(), 1)), "a count the chunk cannot hold");
    assertRefused(withFirst(index, scaled(first, 1, first.size())), "bytes the chunk cannot hold");
    byte[] bytes = bytes(index);
    assertRefused(movedSecondChunk(bytes, second), "a chunk not where the previous one ended");

    assertRefused(patched(bytes, 4, RecordingIndex.FORMAT_VERSION + 1), "another format version");
    assertRefused(patched(bytes, 8, 1), "an unknown flag");
    assertRefused(patched(bytes, 0, 0x4A465250), "another magic");
    // chunk count field (after magic, version, flags, size, mtime): claims more chunks than fit
    assertRefused(patched(bytes, 28, Integer.MAX_VALUE), "a chunk count beyond the input");
    assertRefused(patched(bytes, 28, 3), "a chunk count beyond the chunks");
  }

  /** An index of a recording that is not complete is never written. */
  @Test
  void anIncompleteIndexIsNotWritten() throws Exception {
    RecordingIndex index = build(tck());
    RecordingIndex partial =
        new RecordingIndex(
            index.recordingSize(),
            index.mtimeMillis(),
            index.chunkHeaderDigest(),
            index.builder(),
            Collections.singletonList(index.chunks().get(0)));
    assertFalse(partial.isComplete());
    assertThrows(IllegalStateException.class, () -> partial.write(new ByteArrayOutputStream()));
    ChunkStats unfinished = finished(index.chunks().get(1), 0);
    RecordingIndex open =
        new RecordingIndex(
            index.recordingSize(),
            index.mtimeMillis(),
            index.chunkHeaderDigest(),
            index.builder(),
            Arrays.asList(index.chunks().get(0), unfinished));
    assertFalse(open.isComplete());
    assertThrows(IllegalStateException.class, () -> open.write(new ByteArrayOutputStream()));
  }

  /**
   * The fingerprint ties an index to its file: an appended chunk, a truncation, a same-size rewrite
   * of a chunk header and a changed modification time each make the index stop describing it.
   */
  @Test
  void anIndexStopsDescribingAChangedFile(@TempDir Path dir) throws Exception {
    Path copy = dir.resolve("copy.jfr");
    Files.copy(tck(), copy);
    RecordingIndex index = build(copy);
    assertTrue(index.describes(RecordingIndex.fingerprint(copy)));
    FileTime mtime = Files.getLastModifiedTime(copy);

    // changed modification time only
    Files.setLastModifiedTime(copy, FileTime.fromMillis(mtime.toMillis() + 1000));
    assertTrue(index.mismatch(RecordingIndex.fingerprint(copy)).contains("modified"));
    Files.setLastModifiedTime(copy, mtime);
    assertTrue(index.describes(RecordingIndex.fingerprint(copy)));

    // same size, same mtime, another chunk header: the second chunk's start ticks
    ChunkStats second = index.chunks().get(1);
    byte[] original = Files.readAllBytes(copy);
    byte[] rewritten = original.clone();
    rewritten[(int) second.offset() + 55] ^= 0x01;
    Files.write(copy, rewritten);
    Files.setLastModifiedTime(copy, mtime);
    assertEquals("chunk headers differ", index.mismatch(RecordingIndex.fingerprint(copy)));

    // an appended chunk
    Files.write(copy, original);
    try (OutputStream out = Files.newOutputStream(copy, StandardOpenOption.APPEND)) {
      out.write(original, 0, (int) index.chunks().get(0).size());
    }
    Files.setLastModifiedTime(copy, mtime);
    assertTrue(index.mismatch(RecordingIndex.fingerprint(copy)).contains("size"));
    RecordingIndex grown = build(copy);
    assertEquals(3, grown.chunks().size());

    // truncated to the first chunk
    Files.write(copy, Arrays.copyOf(original, (int) index.chunks().get(0).size()));
    Files.setLastModifiedTime(copy, mtime);
    assertNotEquals(null, index.mismatch(RecordingIndex.fingerprint(copy)));

    // bytes after the last chunk: not a complete recording
    Files.write(copy, Arrays.copyOf(original, original.length + 10));
    assertFalse(RecordingIndex.fingerprint(copy).isComplete());
  }

  // ---- helpers ----

  static byte[] bytes(RecordingIndex index) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    index.write(out);
    return out.toByteArray();
  }

  private static void assertRefused(RecordingIndex index, String what) throws IOException {
    assertRefused(bytes(index), what);
  }

  private static void assertRefused(byte[] bytes, String what) {
    assertThrows(
        IOException.class, () -> RecordingIndex.read(new ByteArrayInputStream(bytes)), what);
  }

  /** {@code bytes} with the int at {@code at} replaced, and the trailer CRC recomputed. */
  private static byte[] patched(byte[] bytes, int at, int value) {
    byte[] copy = bytes.clone();
    ByteBuffer.wrap(copy).putInt(at, value);
    CRC32 crc = new CRC32();
    crc.update(copy, 0, copy.length - 4);
    ByteBuffer.wrap(copy).putInt(copy.length - 4, (int) crc.getValue());
    return copy;
  }

  private static RecordingIndex withFirst(RecordingIndex index, ChunkStats first) {
    List<ChunkStats> chunks = new ArrayList<>(index.chunks());
    chunks.set(0, first);
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks);
  }

  /** {@code chunk} with its first type's count and bytes multiplied. */
  private static ChunkStats scaled(ChunkStats chunk, long countFactor, long bytesFactor) {
    return rebuilt(chunk, chunk.offset(), chunk.durationNanos(), countFactor, bytesFactor);
  }

  /**
   * {@code bytes} with the second chunk's offset one byte further, CRC recomputed: the record is
   * found by its order (2) followed by its offset.
   */
  private static byte[] movedSecondChunk(byte[] bytes, ChunkStats second) {
    ByteBuffer b = ByteBuffer.wrap(bytes);
    for (int at = 0; at + 12 <= bytes.length; at++) {
      if (b.getInt(at) == 2 && b.getLong(at + 4) == second.offset()) {
        byte[] copy = bytes.clone();
        ByteBuffer.wrap(copy).putLong(at + 4, second.offset() + 1);
        CRC32 crc = new CRC32();
        crc.update(copy, 0, copy.length - 4);
        ByteBuffer.wrap(copy).putInt(copy.length - 4, (int) crc.getValue());
        return copy;
      }
    }
    throw new AssertionError("chunk 2's record not found");
  }

  private static ChunkStats finished(ChunkStats chunk, long duration) {
    return rebuilt(chunk, chunk.offset(), duration, 1, 1);
  }

  private static ChunkStats rebuilt(
      ChunkStats chunk, long offset, long duration, long countFactor, long bytesFactor) {
    int n = chunk.typeCount();
    String[] names = new String[n];
    long[] counts = new long[n];
    long[] mins = new long[n];
    long[] maxs = new long[n];
    long[] bytes = new long[n];
    for (int i = 0; i < n; i++) {
      names[i] = chunk.typeName(i);
      counts[i] = chunk.count(i) * (i == 0 ? countFactor : 1);
      mins[i] = chunk.minStartTime(i);
      maxs[i] = chunk.maxStartTime(i);
      bytes[i] = chunk.bytes(i) * (i == 0 ? bytesFactor : 1);
    }
    return new ChunkStats(
        chunk.order(),
        offset,
        chunk.size(),
        chunk.startNanos(),
        duration,
        chunk.startTicks(),
        chunk.frequency(),
        names,
        counts,
        mins,
        maxs,
        bytes);
  }
}
