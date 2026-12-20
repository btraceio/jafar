package io.jafar.parser.internal_api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParserContext;
import io.jafar.parser.impl.UntypedParserContextFactory;
import io.jafar.utils.CustomByteBuffer;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Review findings on VIREL reading that are neither crashes nor data loss: an overflow in a bounds
 * check, the InputStream format probe, and the wire-rule flag being settable from outside the
 * parser. The event-walk case is in {@code VirelChunkFramingTest}.
 */
class VirelMediumFindingsTest {

  /**
   * A type summary count of 2^62 doubled overflows to a negative number: the bounds check must
   * still refuse it rather than skip nothing and read the summary as pools (VIREL spec section
   * 4.4).
   */
  @Test
  void typeSummaryCountThatOverflowsWhenDoubledIsRefused() throws Exception {
    byte[] body = {
      1, // type id: state snapshot
      0,
      0,
      0, // start, duration, delta
      (byte) 0x81, // flags: FLUSH | TYPE_SUMMARY
      1, // summary version
      // count 2^62: eight continuation groups of zeros, then the raw ninth byte 0x40
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      0x40,
      0 // pool count
    };
    byte[] event = new byte[body.length + 1];
    event[0] = (byte) event.length; // the size counts its own byte
    System.arraycopy(body, 0, event, 1, body.length);
    ParserContext context = new UntypedParserContextFactory().newContext();
    ((MutableMetadataLookup) context.getMetadataLookup()).setNativeChunk(true);
    RecordingStream stream =
        new RecordingStream(
            new BufferedRecordingStreamReader(CustomByteBuffer.wrap(event)), context);
    IOException e = assertThrows(IOException.class, () -> new CheckpointEvent(stream));
    assertTrue(e.getMessage().contains("implausible type summary count"), e.getMessage());
  }

  /**
   * The InputStream entry point reads the format probe inside the recording callbacks: when the
   * first read fails, the listener still sees the recording start and end, as for any other failed
   * read.
   */
  @Test
  void failedProbeStillEndsTheRecording() throws Exception {
    List<String> calls = new ArrayList<>();
    ChunkParserListener listener =
        new ChunkParserListener() {
          @Override
          public void onRecordingStart(ParserContext context) {
            calls.add("start");
          }

          @Override
          public void onRecordingEnd(ParserContext context) {
            calls.add("end");
          }
        };
    InputStream failing =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("boom");
          }
        };
    try (StreamingChunkParser parser =
        new StreamingChunkParser(new UntypedParserContextFactory())) {
      IOException e = assertThrows(IOException.class, () -> parser.parse(failing, listener));
      assertEquals("boom", e.getMessage());
    }
    assertEquals(java.util.Arrays.asList("start", "end"), calls);
  }

  /**
   * Whether a chunk is native decides the wire rules; only the chunk parser sets it, so the gated
   * API ({@code io.jafar.parser.api}) has no setter for it: the flag lives in the internal metadata
   * lookup.
   */
  @Test
  void nativeChunkFlagHasNoPublicSetter() {
    for (Method m : ParserContext.class.getMethods()) {
      assertFalse(m.getName().toLowerCase(java.util.Locale.ROOT).contains("native"), m.toString());
    }
    ParserContext context = new UntypedParserContextFactory().newContext();
    assertFalse(MutableMetadataLookup.isNativeChunk(context));
    ((MutableMetadataLookup) context.getMetadataLookup()).setNativeChunk(true);
    assertTrue(MutableMetadataLookup.isNativeChunk(context));
  }

  /**
   * In a native chunk, a pool reference that does not resolve is reported once per pool and reads
   * as null without failing the parse (VIREL spec §3.9.4, §4.4); key 0 is null and is not reported.
   * A JFR chunk reports nothing. (A low finding of the same review.)
   */
  @Test
  void unresolvedNativeReferenceIsReported() {
    for (boolean nativeChunk : new boolean[] {true, false}) {
      for (boolean asMap : new boolean[] {true, false}) {
        ParserContext context = new UntypedParserContextFactory().newContext();
        ((MutableMetadataLookup) context.getMetadataLookup()).setNativeChunk(nativeChunk);
        RecordingStream stream =
            new RecordingStream(
                new BufferedRecordingStreamReader(CustomByteBuffer.wrap(new byte[16])), context);
        MutableConstantPool pool = new MutableConstantPool(stream, 42, 0);
        for (long id : new long[] {0, 7, 8}) {
          assertNull(asMap ? pool.getAsMap(id) : pool.get(id));
          assertEquals(nativeChunk && id != 0, pool.unresolvedReported(), "id " + id);
        }
      }
    }
  }
}
