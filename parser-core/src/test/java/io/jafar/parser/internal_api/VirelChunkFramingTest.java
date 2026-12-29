package io.jafar.parser.internal_api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParserContext;
import io.jafar.parser.impl.UntypedParserContextFactory;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Chunk framing of VIREL native ({@code VIRL}) recordings: the same chunks and events are found
 * through each way the parser takes a recording in (file, buffer, input stream), streaming chunks
 * are sized by walking to END_OF_PARTITION, and chunks concatenate.
 *
 * <p>The fixtures are described in {@code io.jafar.parser.VirelNativeChunkTest}.
 */
class VirelChunkFramingTest {

  @TempDir Path tmp;

  private static Path fixture(String name) throws Exception {
    return Paths.get(
        new File(VirelChunkFramingTest.class.getClassLoader().getResource("virel/" + name).toURI())
            .getAbsolutePath());
  }

  /** Per chunk, in order: the header and the event count per type id. */
  private static final class Recorder implements ChunkParserListener {
    final Map<Integer, ChunkHeader> headers = new TreeMap<>();
    final Map<Integer, Map<Long, Integer>> events = new TreeMap<>();
    final List<ChunkHeader> unfinished = new ArrayList<>();

    @Override
    public synchronized boolean onChunkStart(
        ParserContext context, int chunkIndex, ChunkHeader header) {
      headers.put(chunkIndex, header);
      events.put(chunkIndex, new TreeMap<>());
      return true;
    }

    @Override
    public boolean onEvent(
        ParserContext context, long eventType, long position, long size, long payloadSize) {
      synchronized (this) {
        events.get(context.getChunkIndex()).merge(eventType, 1, Integer::sum);
      }
      return true;
    }

    @Override
    public synchronized void onUnfinishedChunk(ParserContext context, ChunkHeader header) {
      unfinished.add(header);
    }

    String summary() {
      StringBuilder sb = new StringBuilder();
      headers.forEach(
          (i, h) ->
              sb.append(i)
                  .append(": size=")
                  .append(h.size)
                  .append(" native=")
                  .append(h.isNative)
                  .append(" streaming=")
                  .append(h.streaming)
                  .append(" writer=")
                  .append(Long.toHexString(h.writerId))
                  .append(" events=")
                  .append(events.get(i))
                  .append('\n'));
      return sb.toString();
    }
  }

  private static Recorder parseFile(Path p) throws Exception {
    Recorder r = new Recorder();
    try (StreamingChunkParser parser =
        new StreamingChunkParser(new UntypedParserContextFactory())) {
      parser.parse(p, r);
    }
    return r;
  }

  private static Recorder parseBuffer(byte[] data) throws Exception {
    Recorder r = new Recorder();
    try (StreamingChunkParser parser =
        new StreamingChunkParser(new UntypedParserContextFactory())) {
      parser.parse(ByteBuffer.wrap(data), r);
    }
    return r;
  }

  private static Recorder parseStream(byte[] data) throws Exception {
    Recorder r = new Recorder();
    try (StreamingChunkParser parser =
        new StreamingChunkParser(new UntypedParserContextFactory())) {
      parser.parse(new ByteArrayInputStream(data), r);
    }
    return r;
  }

  @ParameterizedTest
  @ValueSource(strings = {"fin", "stream", "multi", "deferred", "samples"})
  void everyEntryPointFindsTheSameChunksAndEvents(String name) throws Exception {
    Path p = fixture(name + ".virl");
    byte[] data = Files.readAllBytes(p);
    Recorder file = parseFile(p);
    assertFalse(file.headers.isEmpty());
    assertEquals(file.summary(), parseBuffer(data).summary());
    assertEquals(file.summary(), parseStream(data).summary());
    long total = 0;
    for (ChunkHeader h : file.headers.values()) {
      assertTrue(h.isNative);
      assertEquals(ChunkHeader.NATIVE_SIZE, h.headerSize());
      total += h.size;
    }
    // the chunks cover the whole file: a streaming chunk's walked extent is exact
    assertEquals(data.length, total);
    // every chunk ends with END_OF_PARTITION (type 8), once
    for (Map<Long, Integer> e : file.events.values()) {
      assertEquals(Integer.valueOf(1), e.get(ChunkHeader.END_OF_PARTITION), file.summary());
    }
  }

  @Test
  void streamingChunkIsSizedByWalkingToEndOfPartition() throws Exception {
    Path p = fixture("stream.virl");
    byte[] data = Files.readAllBytes(p);
    assertEquals(0, ByteBuffer.wrap(data).getLong(8), "the fixture's header declares size 0");
    ChunkHeader h = parseFile(p).headers.get(1);
    assertTrue(h.streaming);
    assertTrue(h.streamingComplete);
    assertEquals(data.length, h.size);
  }

  @Test
  void concatenatedFilesAreOneRecording() throws Exception {
    byte[] a = Files.readAllBytes(fixture("stream.virl"));
    byte[] b = Files.readAllBytes(fixture("fin.virl"));
    byte[] both = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, both, a.length, b.length);
    Path p = tmp.resolve("both.virl");
    Files.write(p, both);
    Recorder r = parseFile(p);
    assertEquals(2, r.headers.size());
    assertEquals(a.length, r.headers.get(1).size);
    assertEquals(b.length, r.headers.get(2).size);
    assertEquals(r.summary(), parseStream(both).summary());
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  private static int eventCount(Map<Long, Integer> events) {
    int n = 0;
    for (int c : events.values()) {
      n += c;
    }
    return n;
  }

  /** The summary of a parse through the file, buffer and input stream entry points, if equal. */
  private Recorder parseEveryWay(String name, byte[] data) throws Exception {
    Path p = tmp.resolve(name);
    Files.write(p, data);
    Recorder file = parseFile(p);
    assertEquals(file.summary(), parseBuffer(data).summary(), "buffer");
    assertEquals(file.summary(), parseStream(data).summary(), "input stream");
    return file;
  }

  /**
   * A chunk the data ends inside is read up to its last whole event (VIREL spec §3.9.4: "its
   * content up to the last parseable event SHALL be consumed"), streaming or finalized, through
   * every entry point. Cutting off only the END_OF_PARTITION event loses exactly that event.
   */
  @ParameterizedTest
  @ValueSource(strings = {"stream", "fin"})
  void chunkCutBeforeEndOfPartitionKeepsEveryOtherEvent(String name) throws Exception {
    byte[] data = Files.readAllBytes(fixture(name + ".virl"));
    Map<Long, Integer> full = parseFile(fixture(name + ".virl")).events.get(1);
    Recorder r = parseEveryWay("cut-" + name, Arrays.copyOf(data, data.length - 3));
    assertEquals(1, r.headers.size(), r.summary());
    assertTrue(r.headers.get(1).truncated, r.summary());
    assertTrue(r.unfinished.isEmpty());
    Map<Long, Integer> expected = new TreeMap<>(full);
    expected.remove(ChunkHeader.END_OF_PARTITION);
    assertEquals(expected, r.events.get(1));
  }

  /**
   * A chunk cut inside an event keeps the events before it; the torn event and the rest of the data
   * are not read as another chunk.
   */
  @ParameterizedTest
  @ValueSource(strings = {"stream", "fin"})
  void chunkCutInsideAnEventKeepsTheEventsBeforeIt(String name) throws Exception {
    byte[] data = Files.readAllBytes(fixture(name + ".virl"));
    int full = eventCount(parseFile(fixture(name + ".virl")).events.get(1));
    Recorder r = parseEveryWay("torn-" + name, Arrays.copyOf(data, data.length - 10));
    assertEquals(1, r.headers.size(), r.summary());
    assertTrue(r.headers.get(1).truncated);
    int got = eventCount(r.events.get(1));
    assertTrue(got > full / 2 && got < full, got + " of " + full);
  }

  /** The chunks before a cut chunk are read whole; the cut one up to its last whole event. */
  @Test
  void cutStreamingChunkAfterAFinishedChunk() throws Exception {
    byte[] fin = Files.readAllBytes(fixture("fin.virl"));
    byte[] stream = Files.readAllBytes(fixture("stream.virl"));
    Recorder r = parseEveryWay("cut.virl", concat(fin, Arrays.copyOf(stream, stream.length / 2)));
    assertEquals(2, r.headers.size(), r.summary());
    assertFalse(r.headers.get(1).truncated);
    ChunkHeader cut = r.headers.get(2);
    assertTrue(cut.streaming && !cut.streamingComplete && cut.truncated, cut.toString());
    assertTrue(eventCount(r.events.get(2)) > 0, r.summary());
    assertTrue(r.unfinished.isEmpty());
  }

  /**
   * A VIRL chunk of a native major this parser does not implement, or without the native signature,
   * is foreign (VIREL spec §3.9.5): it is not read, and the parse bridges over it to the next
   * implemented chunk.
   */
  @ParameterizedTest
  @ValueSource(strings = {"major1", "nosig"})
  void foreignChunkIsBridged(String kind) throws Exception {
    byte[] fin = Files.readAllBytes(fixture("fin.virl"));
    byte[] stream = Files.readAllBytes(fixture("stream.virl"));
    byte[] foreign = fin.clone();
    if (kind.equals("major1")) {
      foreign[5] = 1;
    } else {
      foreign[66] &= 0x7F;
    }
    Recorder r = parseEveryWay(kind + ".virl", concat(fin, foreign, stream));
    assertEquals(2, r.headers.size(), r.summary());
    assertEquals(fin.length, r.headers.get(1).size);
    assertEquals(fin.length * 2L, r.headers.get(2).offset);
    assertTrue(r.headers.get(2).streaming);
  }

  /** A recording that is one foreign chunk has no chunk to read, and is not an error. */
  @Test
  void foreignChunkAloneIsNotRead() throws Exception {
    byte[] data = Files.readAllBytes(fixture("fin.virl"));
    data[5] = 1; // native major 1
    Recorder r = parseEveryWay("major1.virl", data);
    assertTrue(r.headers.isEmpty(), r.summary());
  }

  /** A JFR chunk of a major other than 1 or 2 is foreign too (VIREL spec §3.9.5). */
  @Test
  void unknownJfrMajorIsBridged() throws Exception {
    byte[] fin = Files.readAllBytes(fixture("fin.virl"));
    byte[] jfr = Files.readAllBytes(fixture("ap-cpu.jfr"));
    byte[] foreign = jfr.clone();
    foreign[4] = 0;
    foreign[5] = 3; // JFR major 3
    Recorder r = parseEveryWay("jfr3.virl", concat(foreign, fin));
    assertEquals(1, r.headers.size(), r.summary());
    assertTrue(r.headers.get(1).isNative);
  }

  /**
   * An event no larger than its own size field is not an event: the walk stops there as the
   * InputStream reader does, so every entry point finds the same chunk extent. Stepping over it
   * would read its type from the next event's bytes.
   */
  @Test
  void eventNoLargerThanItsSizeFieldEndsTheWalk() throws Exception {
    byte[] stream = Files.readAllBytes(fixture("stream.virl"));
    byte[] bad = new byte[stream.length + 1];
    System.arraycopy(stream, 0, bad, 0, ChunkHeader.NATIVE_SIZE);
    bad[ChunkHeader.NATIVE_SIZE] = 1; // an "event" of size 1: its size byte and nothing else
    System.arraycopy(
        stream,
        ChunkHeader.NATIVE_SIZE,
        bad,
        ChunkHeader.NATIVE_SIZE + 1,
        stream.length - ChunkHeader.NATIVE_SIZE);
    Recorder r = parseEveryWay("tiny-event.virl", bad);
    ChunkHeader h = r.headers.get(1);
    assertTrue(h.truncated, r.summary());
    assertEquals(ChunkHeader.NATIVE_SIZE, h.size, r.summary());
  }

  /** Each foreign chunk wrapped the input stream once more: thousands overflowed the stack. */
  @Test
  void manyForeignChunksAreBridged() throws Exception {
    byte[] fin = Files.readAllBytes(fixture("fin.virl"));
    byte[] foreign = Arrays.copyOf(fin, ChunkHeader.NATIVE_SIZE);
    foreign[5] = 1; // native major 1, a header without events
    java.nio.ByteBuffer.wrap(foreign).putLong(8, foreign.length);
    int count = 4000;
    byte[] pair = concat(foreign, fin); // neighbouring foreign chunks are bridged in one step
    byte[] data = new byte[count * pair.length];
    for (int i = 0; i < count; i++) {
      System.arraycopy(pair, 0, data, i * pair.length, pair.length);
    }
    // a small stack: the nested reads overflow it long before the data gets large
    Recorder[] result = new Recorder[1];
    Throwable[] failure = new Throwable[1];
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                result[0] = parseStream(data);
              } catch (Throwable e) {
                failure[0] = e;
              }
            },
            "small-stack",
            256 * 1024);
    t.start();
    t.join();
    assertEquals(null, failure[0]);
    Recorder r = result[0];
    assertEquals(count, r.headers.size());
    assertEquals(parseBuffer(fin).events.get(1), r.events.get(count));
  }
}
