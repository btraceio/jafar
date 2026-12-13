package io.jafar.parser.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.HandlerRegistration;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.TypedJafarParser;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.UntypedStrategy;
import io.jafar.parser.types.JFRGCHeapSummary;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A recording handed over as a {@link ByteBuffer} parses to what the same bytes parse to as a file.
 *
 * <p>Every event of the recording is compared, with constant pool references followed: the buffer
 * path differs from the file path only in where the bytes come from, so any difference in what is
 * delivered is a defect.
 */
class InMemoryRecordingTest {
  /** 1,892 {@code jdk.GCHeapSummary} events among others, in several chunks. */
  private static final Path RECORDING =
      Paths.get("../jfr-shell-tck/src/main/resources/tck-test.jfr");

  private static byte[] bytes;
  private static List<String> untypedFromFile;
  private static List<String> typedFromFile;

  @BeforeAll
  static void parseTheFile() throws Exception {
    bytes = Files.readAllBytes(RECORDING);
    ParsingContext context = ParsingContext.create();
    try (UntypedJafarParser parser = context.newUntypedParser(RECORDING)) {
      untypedFromFile = untyped(parser);
    }
    try (TypedJafarParser parser = context.newTypedParser(RECORDING)) {
      typedFromFile = typed(parser);
    }
    assertTrue(untypedFromFile.size() > 1_892, "the fixture has events");
    assertEquals(1_892, typedFromFile.size());
  }

  /**
   * An event as its type and the length and hash of its rendering with references followed. The
   * rendering itself is megabytes over the recording; a digest keeps a failure readable.
   */
  private static String digest(String type, Map<String, Object> value) {
    String rendered = GeneratedUntypedParityTest.render(value, 0);
    return type + " length=" + rendered.length() + " hash=" + rendered.hashCode();
  }

  /** Reports the count and the first event that differs, never the whole lists. */
  private static void assertSameEvents(List<String> expected, List<String> actual, String what) {
    assertEquals(expected.size(), actual.size(), what + ": number of events");
    for (int i = 0; i < expected.size(); i++) {
      if (!expected.get(i).equals(actual.get(i))) {
        assertEquals(
            expected.get(i), actual.get(i), what + ": event " + i + " of the sorted events");
      }
    }
  }

  /** Every event rendered with its references followed, sorted: chunks are parsed in parallel. */
  private static List<String> untyped(UntypedJafarParser parser) throws Exception {
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    parser.handle((type, value, ctl) -> seen.add(digest(type.getName(), value)));
    parser.run();
    List<String> sorted = new ArrayList<>(seen);
    Collections.sort(sorted);
    return sorted;
  }

  private static List<String> typed(TypedJafarParser parser) throws Exception {
    List<String> seen = Collections.synchronizedList(new ArrayList<>());
    HandlerRegistration<JFRGCHeapSummary> registration =
        parser.handle(
            JFRGCHeapSummary.class,
            (event, ctl) ->
                seen.add(
                    event.startTime()
                        + " gcId="
                        + event.gcId()
                        + " when="
                        + event.when()
                        + " heapUsed="
                        + event.heapUsed()));
    parser.run();
    registration.close();
    List<String> sorted = new ArrayList<>(seen);
    Collections.sort(sorted);
    return sorted;
  }

  private static ByteBuffer direct() {
    ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length);
    buffer.put(bytes);
    buffer.flip();
    return buffer;
  }

  /** The recording between a prefix and a suffix that are not a recording. */
  private static ByteBuffer embedded(int prefix, int suffix) {
    byte[] padded = new byte[prefix + bytes.length + suffix];
    java.util.Arrays.fill(padded, (byte) 0x5A);
    System.arraycopy(bytes, 0, padded, prefix, bytes.length);
    ByteBuffer buffer = ByteBuffer.wrap(padded);
    buffer.position(prefix).limit(prefix + bytes.length);
    return buffer;
  }

  @Test
  void anUntypedParseOfABufferDeliversWhatTheFileDoes() throws Exception {
    for (UntypedStrategy strategy : UntypedStrategy.values()) {
      try (UntypedJafarParser parser =
          ParsingContext.create().newUntypedParser(ByteBuffer.wrap(bytes), strategy)) {
        assertSameEvents(untypedFromFile, untyped(parser), strategy.toString());
      }
    }
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(direct())) {
      assertSameEvents(untypedFromFile, untyped(parser), "direct buffer");
    }
  }

  @Test
  void aTypedParseOfABufferDeliversWhatTheFileDoes() throws Exception {
    try (TypedJafarParser parser = ParsingContext.create().newTypedParser(ByteBuffer.wrap(bytes))) {
      assertSameEvents(typedFromFile, typed(parser), "heap buffer");
    }
    try (TypedJafarParser parser =
        ParsingContext.create().newTypedParser(direct().asReadOnlyBuffer())) {
      assertSameEvents(typedFromFile, typed(parser), "read-only direct buffer");
    }
  }

  /**
   * The recording is what lies between position and limit, whatever surrounds it, and whatever the
   * caller does to the buffer's position, limit and byte order afterwards: the caller's buffer is
   * left as it was given.
   */
  @Test
  void onlyTheBytesBetweenPositionAndLimitAreTheRecording() throws Exception {
    ByteBuffer buffer = embedded(13, 29);
    buffer.order(ByteOrder.LITTLE_ENDIAN);
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(buffer)) {
      assertSameEvents(untypedFromFile, untyped(parser), "untyped");
    }
    assertEquals(13, buffer.position());
    assertEquals(13 + bytes.length, buffer.limit());
    assertEquals(ByteOrder.LITTLE_ENDIAN, buffer.order());

    ByteBuffer typedBuffer = embedded(7, 3);
    try (TypedJafarParser parser = ParsingContext.create().newTypedParser(typedBuffer)) {
      // moved after the parser was created: the parser took its own view
      typedBuffer.position(0).limit(5);
      assertSameEvents(typedFromFile, typed(parser), "typed");
    }
    assertEquals(0, typedBuffer.position());
    assertEquals(5, typedBuffer.limit());
  }

  /** A parser can be run again, and each run reads the buffer from its start. */
  @Test
  void aBufferCanBeParsedTwice() throws Exception {
    try (TypedJafarParser parser = ParsingContext.create().newTypedParser(ByteBuffer.wrap(bytes))) {
      assertSameEvents(typedFromFile, typed(parser), "typed");
      assertSameEvents(typedFromFile, typed(parser), "typed");
    }
  }

  /** Values that refer to a constant pool are resolved on first use, which may be after close. */
  @Test
  void valuesKeptFromABufferResolveAfterTheParserIsClosed() throws Exception {
    List<Object[]> kept = Collections.synchronizedList(new ArrayList<>());
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(ByteBuffer.wrap(bytes))) {
      parser.handle((type, value, ctl) -> kept.add(new Object[] {type.getName(), value}));
      parser.run();
    }
    List<String> rendered = new ArrayList<>();
    for (Object[] event : kept) {
      @SuppressWarnings("unchecked")
      Map<String, Object> value = (Map<String, Object>) event[1];
      rendered.add(digest((String) event[0], value));
    }
    Collections.sort(rendered);
    assertSameEvents(untypedFromFile, rendered, "kept values");
  }

  @Test
  void aCompressedRecordingIsRejectedWithItsFormatNamed() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(bytes, 0, 4096);
    }
    ByteBuffer gzipped = ByteBuffer.wrap(out.toByteArray());
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(gzipped)) {
      IOException e = assertThrows(IOException.class, parser::run);
      assertTrue(e.getMessage().contains("gzip-compressed"), e.getMessage());
    }
    try (TypedJafarParser parser = ParsingContext.create().newTypedParser(gzipped)) {
      IOException e = assertThrows(IOException.class, parser::run);
      assertTrue(e.getMessage().contains("gzip-compressed"), e.getMessage());
    }
  }

  @Test
  void bytesThatAreNotARecordingAreRejected() throws Exception {
    byte[] junk = new byte[4096];
    java.util.Arrays.fill(junk, (byte) 0x5A);
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(ByteBuffer.wrap(junk))) {
      assertThrows(IOException.class, parser::run);
    }
    // an empty buffer has no chunk: nothing is delivered and nothing fails, as for an empty file
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(ByteBuffer.allocate(0))) {
      assertEquals(Collections.emptyList(), untyped(parser));
    }
  }

  /** An index is of a file: it is stored beside it and checked against its size and time. */
  @Test
  void aBufferHasNoIndex() throws Exception {
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(ByteBuffer.wrap(bytes))) {
      UnsupportedOperationException e =
          assertThrows(UnsupportedOperationException.class, parser::buildIndex);
      assertTrue(e.getMessage().contains("held in memory"), e.getMessage());
    }
  }

  @Test
  void aNullBufferIsRefusedWhenTheParserIsCreated() {
    ParsingContext context = ParsingContext.create();
    assertThrows(NullPointerException.class, () -> context.newTypedParser((ByteBuffer) null));
    assertThrows(NullPointerException.class, () -> context.newUntypedParser((ByteBuffer) null));
  }

  /**
   * The buffer methods are default methods, so that an implementation of {@link ParsingContext}
   * written before they existed still compiles and links; it refuses them rather than misbehave.
   */
  @Test
  void anImplementationThatPredatesBuffersRefusesThem() {
    ParsingContext old =
        new ParsingContext() {
          @Override
          public TypedJafarParser newTypedParser(Path path) {
            return null;
          }

          @Override
          public UntypedJafarParser newUntypedParser(Path path) {
            return null;
          }

          @Override
          public UntypedJafarParser newUntypedParser(Path path, UntypedStrategy strategy) {
            return null;
          }

          @Override
          public long uptime() {
            return 0;
          }
        };
    ByteBuffer buffer = ByteBuffer.wrap(bytes);
    assertThrows(UnsupportedOperationException.class, () -> old.newTypedParser(buffer));
    assertThrows(UnsupportedOperationException.class, () -> old.newUntypedParser(buffer));
    assertThrows(
        UnsupportedOperationException.class,
        () -> old.newUntypedParser(buffer, UntypedStrategy.AUTO));
    assertFalse(buffer.position() != 0, "the buffer is untouched");
  }
}
