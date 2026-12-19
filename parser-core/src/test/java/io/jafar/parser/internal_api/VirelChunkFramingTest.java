package io.jafar.parser.internal_api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParserContext;
import io.jafar.parser.impl.UntypedParserContextFactory;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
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

  /**
   * A streaming chunk cut before its END_OF_PARTITION is still being written (or was cut off): the
   * chunks before it are read, it is reported unfinished and not read.
   */
  @Test
  void unterminatedStreamingChunkIsAnUnfinishedTail() throws Exception {
    byte[] fin = Files.readAllBytes(fixture("fin.virl"));
    byte[] stream = Files.readAllBytes(fixture("stream.virl"));
    byte[] cut = Arrays.copyOf(fin, fin.length + stream.length / 2);
    System.arraycopy(stream, 0, cut, fin.length, stream.length / 2);
    Path p = tmp.resolve("cut.virl");
    Files.write(p, cut);
    for (Recorder r : new Recorder[] {parseFile(p), parseStream(cut)}) {
      assertEquals(1, r.headers.size(), r.summary());
      assertEquals(1, r.unfinished.size());
      assertTrue(r.unfinished.get(0).streaming);
      assertFalse(r.unfinished.get(0).streamingComplete);
    }
  }

  /** A VIRL chunk of a native major this parser does not implement is refused, by name. */
  @Test
  void unknownNativeMajorIsRefused() throws Exception {
    byte[] data = Files.readAllBytes(fixture("fin.virl"));
    data[5] = 1; // native major 1
    Path p = tmp.resolve("major1.virl");
    Files.write(p, data);
    IOException e = assertThrows(IOException.class, () -> parseFile(p));
    assertTrue(e.getMessage().contains("native major 1"), e.getMessage());
  }

  /** The signature bit is what makes a VIRL header native (VIREL spec §3.9.2). */
  @Test
  void virlWithoutSignatureIsRefused() throws Exception {
    byte[] data = Files.readAllBytes(fixture("fin.virl"));
    data[66] &= 0x7F;
    Path p = tmp.resolve("nosig.virl");
    Files.write(p, data);
    IOException e = assertThrows(IOException.class, () -> parseFile(p));
    assertTrue(e.getMessage().contains("without the native signature"), e.getMessage());
  }
}
