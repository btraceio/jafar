package io.jafar.parser.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.UntypedJafarParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A chunk whose event framing is broken fails the parse.
 *
 * <p>{@code StreamingChunkParser} used to end such a chunk where the framing broke, with a warning
 * in the log, and the parse returned normally with the events read up to there: a part of the
 * recording delivered as all of it.
 *
 * <p>Each case appends bytes to a one-chunk recording and adds their count to the chunk's size
 * field (header bytes 8 to 15), so the appended bytes are the last "event" of the chunk and
 * everything before them is intact.
 */
class BrokenEventFramingTest {
  @TempDir Path dir;

  @Test
  void eventRunningPastTheChunkFails() throws Exception {
    // size 5, one byte left in the chunk
    IOException e = assertThrows(IOException.class, () -> parse(withTail((byte) 5)));
    long at = Files.size(clean());
    assertEquals(
        "Chunk 1: the event at position "
            + at
            + " has size 5 and runs past the end of the chunk ("
            + (at + 1)
            + " bytes)",
        root(e).getMessage());
  }

  @Test
  void eventSizeCutShortFails() throws Exception {
    // a varint whose continuation bit promises a byte the chunk does not have
    IOException e = assertThrows(IOException.class, () -> parse(withTail((byte) 0x80)));
    assertTrue(
        EventDecodeFailureTest.chain(e)
            .contains(
                "Chunk 1: the size of the event at position "
                    + Files.size(clean())
                    + " cannot be read; the chunk is damaged or cut short"),
        EventDecodeFailureTest.chain(e));
    assertTrue(root(e) instanceof IOException, EventDecodeFailureTest.chain(e));
  }

  @Test
  void eventTypeCutShortFails() throws Exception {
    // size 2, then a type varint that runs off the chunk
    IOException e = assertThrows(IOException.class, () -> parse(withTail((byte) 2, (byte) 0x80)));
    assertTrue(
        EventDecodeFailureTest.chain(e)
            .contains(
                "Chunk 1: the type of the event at position "
                    + Files.size(clean())
                    + " cannot be read; the chunk is damaged or cut short"),
        EventDecodeFailureTest.chain(e));
    assertTrue(root(e) instanceof IOException, EventDecodeFailureTest.chain(e));
  }

  /** Not every odd tail is damage: a zero size is padding, as before and as in the Go parser. */
  @Test
  void zeroPaddingIsStillReadOver() throws Exception {
    assertEquals(EventDecodeFailureTest.EVENTS, parse(withTail((byte) 0, (byte) 0)));
    assertEquals(EventDecodeFailureTest.EVENTS, parse(clean()));
  }

  private Path clean() throws Exception {
    Path clean = dir.resolve("clean-" + EventDecodeFailureTest.Corruption.EVENT_PAYLOAD + ".jfr");
    if (!Files.exists(clean)) {
      EventDecodeFailureTest.corrupted(dir, EventDecodeFailureTest.Corruption.EVENT_PAYLOAD);
    }
    return clean;
  }

  private Path withTail(byte... tail) throws Exception {
    byte[] bytes = Files.readAllBytes(clean());
    ByteBuffer header = ByteBuffer.wrap(bytes);
    assertEquals(bytes.length, header.getLong(8), "the fixture must be one chunk");
    byte[] out = Arrays.copyOf(bytes, bytes.length + tail.length);
    System.arraycopy(tail, 0, out, bytes.length, tail.length);
    ByteBuffer.wrap(out).putLong(8, out.length);
    Path jfr = Files.createTempFile(dir, "tail", ".jfr");
    Files.write(jfr, out);
    return jfr;
  }

  private static int parse(Path jfr) throws Exception {
    AtomicInteger events = new AtomicInteger();
    try (UntypedJafarParser parser = UntypedJafarParser.open(jfr)) {
      parser.handle(
          (type, value, ctl) -> {
            if (EventDecodeFailureTest.TYPE.equals(type.getName())) {
              events.incrementAndGet();
            }
          });
      parser.run();
    }
    return events.get();
  }

  private static Throwable root(Throwable t) {
    while (t.getCause() != null) {
      t = t.getCause();
    }
    return t;
  }
}
