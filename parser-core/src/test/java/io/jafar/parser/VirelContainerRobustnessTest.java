package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.VirelContainer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * VIREL containers that are damaged, hostile or unusual: the reader neither crashes nor exhausts
 * memory, and the parser reads every stream it can (VIREL spec sections 3.4, 3.7, 3.9.4;
 * https://github.com/btraceio/virel, doc/TraceContainerFormat.md). The containers are written
 * record by record with {@link VircBuilder}.
 */
class VirelContainerRobustnessTest {

  @TempDir Path tmp;

  private static byte[] fixture(String name) throws Exception {
    return Files.readAllBytes(
        Paths.get(
            new File(
                    VirelContainerRobustnessTest.class
                        .getClassLoader()
                        .getResource("virel/" + name)
                        .toURI())
                .getAbsolutePath()));
  }

  private Path write(String name, byte[] data) throws IOException {
    Path p = tmp.resolve(name);
    Files.write(p, data);
    return p;
  }

  /** Event counts by type name, as the untyped parser delivers them. */
  private static Map<String, Long> counts(Path p) throws Exception {
    Map<String, AtomicLong> c = new ConcurrentHashMap<>();
    try (UntypedJafarParser parser = UntypedJafarParser.open(p)) {
      parser.handle(
          (type, value, ctl) ->
              c.computeIfAbsent(type.getName(), k -> new AtomicLong()).incrementAndGet());
      parser.run();
    }
    Map<String, Long> out = new TreeMap<>();
    c.forEach((k, v) -> out.put(k, v.get()));
    return out;
  }

  private static Map<String, Long> sum(Map<String, Long> a, Map<String, Long> b) {
    Map<String, Long> out = new TreeMap<>(a);
    b.forEach((k, v) -> out.merge(k, v, Long::sum));
    return out;
  }

  /**
   * A record length near 2^63 overflows when added to the record's offset; it must read as a record
   * cut short, not as a negative extent.
   */
  @Test
  void recordLengthThatOverflowsIsCutShort() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr")
                .record(VircBuilder.DATA, 1, 0, 0, new byte[0], 0x7FFFFFFFFFFFFFF0L, false)
                .bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    VirelContainer.Stream s = c.stream(1);
    assertEquals(1, s.records());
    assertEquals(0, s.bytes());
    assertFalse(s.complete());
    assertArrayEquals(new byte[0], s.extract());
  }

  /**
   * One DATA record with sequence 2^32-1 opens a gap of 4 billion numbers: completeness is decided
   * without enumerating it, and the listed gaps stop at the cap.
   */
  @Test
  void hugeSequenceGapIsCountedNotEnumerated() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr")
                .data(1, 0xFFFFFFFFL, true, new byte[] {1, 2, 3, 4})
                .end()
                .bytes();
    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> {
          VirelContainer c = VirelContainer.read(d, d.length);
          VirelContainer.Stream s = c.stream(1);
          assertFalse(s.complete());
          assertEquals(0xFFFFFFFFL, s.missing());
          assertEquals(VirelContainer.Stream.MAX_LISTED_GAPS, s.gaps().size());
          assertEquals(Long.valueOf(0), s.gaps().get(0));
          assertTrue(s.toString().contains("4294967295 missing"), s.toString());
        });
  }

  /** Repeated and missing sequences still make a stream incomplete. */
  @Test
  void repeatsAndGapsAreIncomplete() throws Exception {
    byte[] a = {1};
    byte[] repeat =
        new VircBuilder()
            .stream(1, "format", "jfr").data(1, 0, false, a).data(1, 0, true, a).bytes();
    assertFalse(VirelContainer.read(repeat, repeat.length).stream(1).complete());
    byte[] gap =
        new VircBuilder()
            .stream(1, "format", "jfr").data(1, 0, false, a).data(1, 2, true, a).bytes();
    VirelContainer.Stream s = VirelContainer.read(gap, gap.length).stream(1);
    assertFalse(s.complete());
    assertEquals(Arrays.asList(1L), s.gaps());
    assertEquals(1, s.missing());
  }

  /** A gzip stream that expands past the limit stops with an error that names the limit. */
  @Test
  void gzipOutputIsCapped() throws Exception {
    ByteArrayOutputStream z = new ByteArrayOutputStream();
    try (GZIPOutputStream g = new GZIPOutputStream(z)) {
      g.write(new byte[8 << 20]); // 8 MiB of zeros, about 8 KiB compressed
    }
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr", "content-encoding", "gzip")
                .data(1, 0, true, z.toByteArray())
                .end()
                .bytes();
    VirelContainer.Stream s = VirelContainer.read(d, d.length).stream(1);
    IOException e = assertThrows(IOException.class, () -> s.decodedBytes(1 << 20));
    assertTrue(e.getMessage().contains("more than 1048576 bytes"), e.getMessage());
    assertEquals(8 << 20, s.decodedBytes().length);
  }

  /**
   * An OPEN record is valid only as the last record (spec section 3.7): one with records after it
   * is damage, and recovery re-attaches at the next record instead of the OPEN payload swallowing
   * the rest of the file.
   */
  @Test
  void openRecordBeforeOtherRecordsIsDamage() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel")
                .record(VircBuilder.DATA, 1, 0, 0, new byte[] {1, 2, 3}, 3, true)
                .stream(2, "format", "virel")
                .data(2, 0, true, fin)
                .end()
                .bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    assertEquals(1, c.damagedSpans().size(), c.toString());
    assertTrue(c.stream(2).complete(), c.toString());
    assertTrue(c.clean(), c.toString());
    assertEquals(counts(write("fin.virl", fin)), counts(write("open.virc", d)));
  }

  /** A trailing OPEN record is the live record still being written: it stays valid. */
  @Test
  void trailingOpenRecordIsValid() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr")
                .record(VircBuilder.DATA, 1, 0, 0, new byte[] {1, 2, 3}, 0, true)
                .bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    assertTrue(c.damagedSpans().isEmpty(), c.toString());
    assertEquals(3, c.stream(1).bytes());
  }

  /** A stream in an encoding the reader cannot undo is left out; the other streams are read. */
  @Test
  void unsupportedEncodingSkipsOnlyThatStream() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel", "content-encoding", "zstd")
                .data(1, 0, true, new byte[] {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd, 0})
                .stream(2, "format", "virel")
                .data(2, 0, true, fin)
                .end()
                .bytes();
    assertEquals(counts(write("fin.virl", fin)), counts(write("zstd.virc", d)));
  }

  /**
   * Each chunk is read within its own stream: a streaming chunk that lacks its END_OF_PARTITION at
   * the end of one stream ends there (spec section 3.9.4) and does not run into the next stream.
   */
  @Test
  void streamsJoinedForParsingKeepTheirBounds() throws Exception {
    byte[] stream = fixture("stream.virl");
    byte[] cut = Arrays.copyOf(stream, stream.length - 3); // without END_OF_PARTITION
    byte[] fin = fixture("fin.virl");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel").data(1, 0, true, cut).stream(2, "format", "virel")
                .data(2, 0, true, fin)
                .end()
                .bytes();
    Map<String, Long> expected =
        sum(counts(write("cut.virl", cut)), counts(write("fin.virl", fin)));
    assertTrue(expected.get("virel.bench.event") > 0);
    assertEquals(expected, counts(write("joined.virc", d)));
  }

  /** The streams are sorted out in linear time: 20000 streams parse in seconds. */
  @Test
  void manyStreamsAreSortedOutInLinearTime() throws Exception {
    VircBuilder b = new VircBuilder();
    for (int i = 1; i <= 20000; i++) {
      b.stream(i, "format", "x-notes").data(i, 0, true, new byte[] {'n'});
    }
    byte[] fin = fixture("fin.virl");
    b.stream(20001, "format", "virel").data(20001, 0, true, fin).end();
    Path p = write("many.virc", b.bytes());
    Map<String, Long> expected = counts(write("fin.virl", fin));
    assertTimeoutPreemptively(Duration.ofSeconds(30), () -> assertEquals(expected, counts(p)));
  }

  /**
   * A record whose payload CRC is wrong, right after damage, is the record recovery re-attaches at;
   * its mismatch is listed once.
   */
  @Test
  void crcMismatchAfterDamageIsListedOnce() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr")
                .raw("XXXX".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .data(1, 0, true, new byte[] {1, 2, 3})
                .end()
                .bytes();
    d[d.length - 64 - 1] ^= (byte) 0xFF; // the DATA record's last payload byte, before the END
    VirelContainer c = VirelContainer.read(d, d.length);
    assertEquals(1, c.damagedSpans().size(), c.toString());
    assertEquals(1, c.errors().size(), c.errors().toString());
    assertTrue(c.errors().get(0).contains("payload CRC mismatch"), c.errors().toString());
  }

  /** An END record is valid only with stream id 0, a 56-byte header and an 8-byte payload. */
  @Test
  void endRecordIsCheckedWhole() throws Exception {
    byte[][] bad = {
      base().record(VircBuilder.END, 1, 0, 0, new byte[8], -1, false).bytes(),
      base().record(VircBuilder.END, 0, 0, 0, new byte[0], -1, false).bytes(),
      base().record(VircBuilder.END, 0, 0, 0, new byte[9], -1, false).bytes(),
    };
    for (byte[] d : bad) {
      assertFalse(VirelContainer.read(d, d.length).clean());
    }
    byte[] d = base().end().bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    assertTrue(c.clean());
    assertTrue(c.errors().isEmpty(), c.errors().toString());
  }

  /**
   * An END whose manifest offset names no MANIFEST record before it still closes the container; the
   * disagreement is listed (spec §3.5).
   */
  @Test
  void endNamingNoManifestIsListed() throws Exception {
    byte[] end = java.nio.ByteBuffer.allocate(8).putLong(32).array();
    byte[] d = base().record(VircBuilder.END, 0, 0, 0, end, -1, false).bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    assertTrue(c.clean());
    assertEquals(1, c.errors().size(), c.errors().toString());
    assertTrue(c.errors().get(0).contains("names a MANIFEST record @32"), c.errors().toString());
  }

  private static VircBuilder base() {
    return new VircBuilder().stream(1, "format", "jfr").data(1, 0, true, new byte[] {1});
  }

  /** A length outside the array is an argument error, not an index or allocation failure. */
  @Test
  void lengthsOutsideTheArrayAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> VirelContainer.isContainer(new byte[4], 8));
    assertThrows(IllegalArgumentException.class, () -> VirelContainer.isContainer(new byte[4], -1));
    assertThrows(IllegalArgumentException.class, () -> VirelContainer.read(new byte[1], -1));
    assertThrows(IllegalArgumentException.class, () -> VirelContainer.read(new byte[1], 2));
  }

  /** The damaged spans a caller is given are copies: changing them changes nothing else. */
  @Test
  void damagedSpansAreCopies() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr")
                .raw(new byte[] {1, 2, 3, 4})
                .data(1, 0, true, new byte[] {1})
                .end()
                .bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    long[] first = c.damagedSpans().get(0).clone();
    c.damagedSpans().get(0)[0] = -1;
    assertArrayEquals(first, c.damagedSpans().get(0));
  }

  // ---- finding 10: incomplete streams are read as their surviving records (spec §3.7) ----

  /**
   * A gap between two whole chunks: the chunks on either side of it are read, which the reader used
   * to refuse ("holds no complete virel or jfr stream").
   */
  @Test
  void gapBetweenChunksReadsBothSides() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] stream = fixture("stream.virl");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel")
                .data(1, 0, false, fin)
                // sequence 1 is lost
                .data(1, 2, true, stream)
                .end()
                .bytes();
    VirelContainer c = VirelContainer.read(d, d.length);
    assertFalse(c.stream(1).complete());
    assertEquals(2, c.stream(1).runs().size());
    assertEquals(
        sum(counts(write("fin.virl", fin)), counts(write("stream.virl", stream))),
        counts(write("gap.virc", d)));
  }

  /**
   * A gap inside a chunk: the chunk before it is read up to its last whole event (spec §3.9.4), the
   * bytes after the gap are skipped up to the next chunk header, and that chunk is read whole.
   */
  @Test
  void gapInsideAChunkResyncsAtTheNextChunk() throws Exception {
    byte[] multi = fixture("multi.virl");
    int first = (int) java.nio.ByteBuffer.wrap(multi).getLong(8); // the first chunk's size
    assertTrue(first > 3000 && first < multi.length, "fixture layout: " + first);
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel")
                .data(1, 0, false, Arrays.copyOfRange(multi, 0, 1000))
                // sequence 1, bytes 1000..2000 of the first chunk, is lost
                .data(1, 2, true, Arrays.copyOfRange(multi, 2000, multi.length))
                .end()
                .bytes();
    Map<String, Long> cutFirst = counts(write("cut.virl", Arrays.copyOfRange(multi, 0, 1000)));
    Map<String, Long> second =
        counts(write("second.virl", Arrays.copyOfRange(multi, first, multi.length)));
    assertTrue(second.getOrDefault("virel.bench.event", 0L) > 0, second.toString());
    assertEquals(sum(cutFirst, second), counts(write("gapchunk.virc", d)));
  }

  /**
   * A JFR chunk with a gap in it cannot be read: it is skipped, and the other streams are read
   * without an error.
   */
  @Test
  void jfrChunkWithAGapIsSkipped() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] jfr = fixture("ap-cpu.jfr");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel").data(1, 0, true, fin).stream(2, "format", "jfr")
                .data(2, 0, false, Arrays.copyOfRange(jfr, 0, 5000))
                .data(2, 2, true, Arrays.copyOfRange(jfr, 10000, jfr.length))
                .end()
                .bytes();
    assertEquals(counts(write("fin.virl", fin)), counts(write("jfrgap.virc", d)));
  }

  /**
   * A gzip stream cut short decodes from its start up to where its bytes stop; what decoded is read
   * (here the whole of fin.virl and the start of stream.virl).
   */
  @Test
  void gzipStreamCutShortDecodesItsStart() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] stream = fixture("stream.virl");
    ByteArrayOutputStream z = new ByteArrayOutputStream();
    try (GZIPOutputStream w = new GZIPOutputStream(z)) {
      w.write(fin);
      w.write(stream);
    }
    byte[] gz = z.toByteArray();
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel", "content-encoding", "gzip")
                .data(1, 0, false, Arrays.copyOfRange(gz, 0, gz.length * 9 / 10))
                .end()
                .bytes();
    VirelContainer.Run run = VirelContainer.read(d, d.length).stream(1).runs().get(0);
    byte[] decoded = run.decodedBytes(1 << 20);
    assertTrue(decoded.length > fin.length && decoded.length < fin.length + stream.length);
    Map<String, Long> got = counts(write("gzcut.virc", d));
    assertTrue(got.getOrDefault("virel.bench.event", 0L) > 300, got.toString());
  }

  /**
   * Runs: a gap starts a new one, a record that fails its payload CRC counts as a gap, a repeated
   * sequence number keeps its first record, and a gzip run after a gap does not decode.
   */
  @Test
  void runsSplitAtGapsAndBadRecords() throws Exception {
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "virel", "content-encoding", "gzip")
                .data(1, 0, false, new byte[] {0})
                .data(1, 1, false, new byte[] {1})
                .data(1, 1, false, new byte[] {9})
                .data(1, 3, false, new byte[] {3})
                .data(1, 4, false, new byte[] {4})
                .data(1, 5, true, new byte[] {5})
                .end()
                .bytes();
    // each 1-byte record is 57 bytes; before the 64-byte END: sequence 5, then 4
    d[d.length - 64 - 57 - 1] ^= (byte) 0xFF; // the payload of sequence 4
    VirelContainer.Stream s = VirelContainer.read(d, d.length).stream(1);
    List<VirelContainer.Run> runs = s.runs();
    assertEquals("[sequences 0..1, sequences 3..3, sequences 5..5]", runs.toString());
    assertArrayEquals(new byte[] {0, 1}, runs.get(0).extract());
    assertTrue(runs.get(2).endsStream());
    IOException e = assertThrows(IOException.class, () -> runs.get(1).decodedBytes(1 << 20));
    assertTrue(e.getMessage().contains("after a gap"), e.getMessage());
  }

  /** async-profiler's placeholder header: a chunk still being written. */
  private static byte[] unfinishedJfrChunk() {
    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(100);
    b.put(new byte[] {'F', 'L', 'R', 0}).putShort((short) 2);
    b.putLong(8, 1L << 30).putLong(32, 1L).putLong(48, 1L).putLong(56, 1_000_000_000L);
    b.putInt(64, 1);
    return b.array();
  }

  /** The unfinished chunk ended the whole parse: the streams after its own were not read. */
  @Test
  void anUnfinishedChunkEndsOnlyItsOwnStream() throws Exception {
    byte[] fin = fixture("fin.virl");
    byte[] d =
        new VircBuilder()
            .stream(1, "format", "jfr").data(1, 0, true, unfinishedJfrChunk()).stream(
                    2, "format", "virel")
                .data(2, 0, true, fin)
                .end()
                .bytes();
    assertEquals(counts(write("fin.virl", fin)), counts(write("unfinished.virc", d)));
  }

  /** The error listed every stream of a container in words: 100,000 of them took gigabytes. */
  @Test
  void theErrorForNothingReadableListsAFewStreams() throws Exception {
    VircBuilder v = new VircBuilder();
    for (int i = 1; i <= 2000; i++) {
      v.stream(i, "format", "x-notes")
          .data(i, 0, false, new byte[] {1})
          .data(i, 5000, true, new byte[] {1});
    }
    Path p = write("notes.virc", v.end().bytes());
    Throwable e = assertThrows(Exception.class, () -> counts(p));
    while (e.getCause() != null && !String.valueOf(e.getMessage()).contains("holds no readable")) {
      e = e.getCause();
    }
    assertTrue(e.getMessage().contains("stream 1: "), e.getMessage());
    assertTrue(e.getMessage().contains("and 1990 more"), e.getMessage());
    assertTrue(e.getMessage().length() < 4000, "length " + e.getMessage().length());
  }
}
