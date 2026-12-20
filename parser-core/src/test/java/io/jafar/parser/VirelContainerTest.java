package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.VirelContainer;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * VIREL containers ({@code VIRC}): the reader lists and extracts every stream byte-exactly, and the
 * parser reads a container's complete {@code virel} and {@code jfr} streams as one recording.
 *
 * <p>The containers were written by the VIREL reference container implementation ({@code
 * validators/virel_container.py}); {@code virel/make_fixtures.py} regenerates them and says what
 * each holds.
 */
class VirelContainerTest {

  @TempDir Path tmp;

  private static Path fixture(String name) throws Exception {
    return Paths.get(
        new File(VirelContainerTest.class.getClassLoader().getResource("virel/" + name).toURI())
            .getAbsolutePath());
  }

  private static byte[] bytes(String name) throws Exception {
    return Files.readAllBytes(fixture(name));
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

  @Test
  void listsAndExtractsEveryStreamByteExactly() throws Exception {
    VirelContainer c = VirelContainer.read(fixture("mixed.virc"));
    assertTrue(c.clean());
    assertTrue(c.damagedSpans().isEmpty());
    assertEquals(4, c.streams().size());
    assertEquals("virel", c.stream(1).format());
    assertEquals("fin.virl", c.stream(1).label());
    assertEquals("jfr", c.stream(2).format());
    assertEquals("x-notes", c.stream(3).format());
    for (VirelContainer.Stream s : c.streams()) {
      assertTrue(s.complete(), s.toString());
    }
    assertArrayEquals(bytes("fin.virl"), c.stream(1).extract());
    assertArrayEquals(bytes("ap-cpu.jfr"), c.stream(2).extract());
    assertEquals(
        "hello from a private stream\n", new String(c.stream(3).extract(), StandardCharsets.UTF_8));
    assertArrayEquals(bytes("stream.virl"), c.stream(4).extract());
    assertEquals(3, c.chunkStreams().size()); // virel, jfr, virel
  }

  /** A container reads as its chunk streams concatenated: the same events as the files framed. */
  @Test
  void parsesTheContainersChunkStreams() throws Exception {
    Map<String, Long> want =
        sum(
            sum(counts(fixture("fin.virl")), counts(fixture("ap-cpu.jfr"))),
            counts(fixture("stream.virl")));
    assertEquals(want, counts(fixture("mixed.virc")));
  }

  /** Records split and interleaved across streams, and a gzip-encoded stream, reassemble. */
  @Test
  void splitInterleavedAndGzipStreams() throws Exception {
    VirelContainer c = VirelContainer.read(fixture("split.virc"));
    assertEquals(2, c.stream(1).records());
    assertEquals(3, c.stream(2).records());
    assertEquals("gzip", c.stream(2).contentEncoding());
    assertArrayEquals(bytes("multi.virl"), c.stream(1).extract());
    assertArrayEquals(bytes("ap-cpu.jfr"), c.stream(2).decodedBytes());
    assertEquals(
        sum(counts(fixture("multi.virl")), counts(fixture("ap-cpu.jfr"))),
        counts(fixture("split.virc")));
  }

  /**
   * A live container - its last record still OPEN - is not clean and the open stream is incomplete;
   * its surviving records are read as well as the complete stream before it (spec §3.7). Here the
   * OPEN record holds the rest of multi.virl, so both of its chunks are read.
   */
  @Test
  void liveContainerReadsItsSurvivingRecords() throws Exception {
    VirelContainer c = VirelContainer.read(fixture("live.virc"));
    assertFalse(c.clean());
    assertTrue(c.stream(1).complete());
    assertFalse(c.stream(2).complete());
    // the surviving bytes of the incomplete stream are still extracted, in order
    assertArrayEquals(bytes("multi.virl"), c.stream(2).extract());
    assertEquals(
        sum(counts(fixture("fin.virl")), counts(fixture("multi.virl"))),
        counts(fixture("live.virc")));
  }

  /** A payload CRC mismatch keeps the record but makes its stream incomplete (spec §3.7). */
  @Test
  void payloadCrcMismatchMakesTheStreamIncomplete() throws Exception {
    byte[] d = bytes("mixed.virc");
    int at = indexOf(d, bytes("ap-cpu.jfr")) + 1000;
    d[at] ^= 0x55;
    Path p = tmp.resolve("crc.virc");
    Files.write(p, d);
    VirelContainer c = VirelContainer.read(p);
    assertTrue(c.clean());
    assertFalse(c.stream(2).complete());
    assertEquals(1, c.errors().size(), c.errors().toString());
    // the jfr stream is left out, the two virel streams are read
    assertEquals(sum(counts(fixture("fin.virl")), counts(fixture("stream.virl"))), counts(p));
  }

  /**
   * A damaged record header is skipped by scanning for the next valid record; the span is reported,
   * the stream whose record was lost has a gap.
   */
  @Test
  void recoveryScansPastADamagedRecord() throws Exception {
    byte[] d = bytes("split.virc");
    // the second record of stream 2 (sequence 1): corrupt its static header CRC
    int rec = nthRecord(d, 2, 2, 1);
    d[rec + 16] ^= 0x01;
    VirelContainer c = VirelContainer.read(d, d.length);
    assertEquals(1, c.damagedSpans().size());
    assertEquals(rec, c.damagedSpans().get(0)[0]);
    assertEquals(Arrays.asList(1L), c.stream(2).gaps());
    assertFalse(c.stream(2).complete());
    assertTrue(c.stream(1).complete());
    assertTrue(c.clean());
  }

  @Test
  void containerWithoutChunkStreamsIsRefusedByName() throws Exception {
    byte[] d = bytes("mixed.virc");
    // every chunk stream's only record fails its payload CRC, so no run survives: only the x-notes
    // stream is complete
    for (int i = 0; i < 2; i++) {
      int at = indexOf(d, i == 0 ? bytes("fin.virl") : bytes("stream.virl"));
      d[at + 100] ^= 0x55;
    }
    int jfr = indexOf(d, bytes("ap-cpu.jfr"));
    d[jfr + 100] ^= 0x55;
    Path p = tmp.resolve("none.virc");
    Files.write(p, d);
    IOException e = assertThrows(IOException.class, () -> counts(p));
    assertTrue(e.getMessage().contains("holds no readable virel or jfr stream"), e.getMessage());
  }

  @Test
  void containerWithAnEmptyCompleteStreamIsAnEmptyRecording() throws Exception {
    // the stream ended (STREAM_END, MANIFEST, END) before its first chunk
    assertTrue(counts(fixture("empty.virc")).isEmpty());
  }

  @Test
  void unknownContainerMajorIsRefused() throws Exception {
    byte[] d = bytes("mixed.virc");
    d[9] = 1;
    IOException e = assertThrows(IOException.class, () -> VirelContainer.read(d, d.length));
    assertTrue(e.getMessage().contains("major 1"), e.getMessage());
  }

  @Test
  void headerCrcIsChecked() throws Exception {
    byte[] d = bytes("mixed.virc");
    d[20] ^= 1; // container id
    IOException e = assertThrows(IOException.class, () -> VirelContainer.read(d, d.length));
    assertTrue(e.getMessage().contains("header CRC"), e.getMessage());
  }

  @Test
  void sniffing() throws Exception {
    assertTrue(VirelContainer.isContainer(fixture("mixed.virc")));
    assertFalse(VirelContainer.isContainer(fixture("fin.virl")));
    assertFalse(VirelContainer.isContainer(fixture("ap-cpu.jfr")));
    assertNull(VirelContainer.read(fixture("mixed.virc")).stream(99));
  }

  /** Offset of the DATA record of {@code stream}, {@code sequence}, counting record headers. */
  private static int nthRecord(byte[] d, int kind, long stream, long sequence) {
    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(d);
    int p = 32;
    while (p + 56 <= d.length) {
      int k = b.getShort(p + 4);
      long s = b.getInt(p + 8) & 0xFFFFFFFFL;
      long q = b.getInt(p + 12) & 0xFFFFFFFFL;
      if (k == kind && s == stream && q == sequence) {
        return p;
      }
      p += (b.getShort(p + 6) & 0xFFFF) + (int) b.getLong(p + 24);
    }
    throw new AssertionError("no such record");
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    if (needle.length == 0) {
      return 0;
    }
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < Math.min(needle.length, 256); j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    throw new AssertionError("not found");
  }
}
