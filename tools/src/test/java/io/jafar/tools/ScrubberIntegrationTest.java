package io.jafar.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jafar.parser.JfrTestHelper;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.UntypedJafarParser;
import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScrubberIntegrationTest {

  @Test
  void scrubFileProducesValidJfr(@TempDir Path tempDir) throws Exception {
    Path input = testResource("test-ap.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    Scrubber.scrubFile(
        input,
        output,
        typeName -> {
          if ("jdk.InitialSystemProperty".equals(typeName)) {
            return new Scrubber.ScrubField("key", "value", (key, value) -> "java.home".equals(key));
          }
          return null;
        });

    ParsingContext ctx = ParsingContext.create();
    try (UntypedJafarParser parser = ctx.newUntypedParser(output)) {
      AtomicInteger count = new AtomicInteger();
      parser.handle((type, event, ctl) -> count.incrementAndGet());
      parser.run();
      assertThat(count.get()).isGreaterThan(0);
    }
  }

  @Test
  void scrubbedFieldContainsXBytes(@TempDir Path tempDir) throws Exception {
    Path input = testResource("test-ap.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    Scrubber.scrubFile(
        input,
        output,
        typeName -> {
          if ("jdk.InitialSystemProperty".equals(typeName)) {
            return new Scrubber.ScrubField("key", "value", (key, value) -> "java.home".equals(key));
          }
          return null;
        });

    ParsingContext ctx = ParsingContext.create();
    try (UntypedJafarParser parser = ctx.newUntypedParser(output)) {
      List<String> scrubbedValues = new ArrayList<>();
      parser.handle(
          (type, event, ctl) -> {
            if ("jdk.InitialSystemProperty".equals(type.getName())) {
              String key = (String) event.get("key");
              if ("java.home".equals(key)) {
                scrubbedValues.add((String) event.get("value"));
              }
            }
          });
      parser.run();

      assertThat(scrubbedValues).isNotEmpty();
      assertThat(scrubbedValues).allMatch(v -> v.matches("x+"));
    }
  }

  @Test
  void guardPreventsScrubbing(@TempDir Path tempDir) throws Exception {
    Path input = testResource("test-ap.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    Scrubber.scrubFile(
        input,
        output,
        typeName -> {
          if ("jdk.InitialSystemProperty".equals(typeName)) {
            return new Scrubber.ScrubField("key", "value", (key, value) -> false);
          }
          return null;
        });

    assertThat(Files.readAllBytes(output)).isEqualTo(Files.readAllBytes(input));
  }

  @Test
  void noMatchingEventProducesIdenticalOutput(@TempDir Path tempDir) throws Exception {
    Path input = testResource("test-ap.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    Scrubber.scrubFile(input, output, typeName -> null);

    assertThat(Files.readAllBytes(output)).isEqualTo(Files.readAllBytes(input));
  }

  @Test
  void scrubWithoutGuard(@TempDir Path tempDir) throws Exception {
    Path input = testResource("test-ap.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    Scrubber.scrubFile(
        input,
        output,
        typeName -> {
          if ("jdk.InitialSystemProperty".equals(typeName)) {
            return new Scrubber.ScrubField(null, "value", null);
          }
          return null;
        });

    ParsingContext ctx = ParsingContext.create();
    try (UntypedJafarParser parser = ctx.newUntypedParser(output)) {
      List<String> values = new ArrayList<>();
      parser.handle(
          (type, event, ctl) -> {
            if ("jdk.InitialSystemProperty".equals(type.getName())) {
              String value = (String) event.get("value");
              if (value != null) {
                values.add(value);
              }
            }
          });
      parser.run();

      assertThat(values).isNotEmpty();
      assertThat(values).allMatch(v -> v.matches("x+"));
    }
  }

  @Test
  void scrubSyntheticJfr(@TempDir Path tempDir) throws Exception {
    Path input = tempDir.resolve("synthetic.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");

    JfrTestHelper.create(input)
        .eventType("test.ScrubEvent")
        .stringField("name")
        .stringField("secret")
        .stringField("description")
        .event("item1", "sensitive-data", "desc1")
        .event("item2", "more-secret", "desc2")
        .build();

    Scrubber.scrubFile(
        input,
        output,
        typeName -> {
          if ("test.ScrubEvent".equals(typeName)) {
            return new Scrubber.ScrubField(null, "secret", null);
          }
          return null;
        });

    // Scrubbed file must differ from input (the "secret" field bytes were replaced)
    assertThat(Files.readAllBytes(output)).isNotEqualTo(Files.readAllBytes(input));

    // Scrubbed file must still be valid JFR
    ParsingContext ctx = ParsingContext.create();
    try (UntypedJafarParser parser = ctx.newUntypedParser(output)) {
      AtomicInteger eventCount = new AtomicInteger();
      parser.handle(
          (type, event, ctl) -> {
            if ("test.ScrubEvent".equals(type.getName())) {
              eventCount.incrementAndGet();
              // The scrubbed "secret" field should be a valid string (not null)
              Object secret = event.get("secret");
              assertThat(secret).isInstanceOf(String.class);
            }
          });
      parser.run();
      assertThat(eventCount.get()).isEqualTo(2);
    }
  }

  private static Path testResource(String name) throws Exception {
    URI uri = ScrubberIntegrationTest.class.getClassLoader().getResource(name).toURI();
    return Paths.get(new File(uri).getAbsolutePath());
  }

  /** Its chunks lie inside checksummed records: the copy kept every value, without an error. */
  @Test
  void aVirelContainerIsRefusedAndNothingWritten(@TempDir Path tempDir) throws Exception {
    Path output = tempDir.resolve("scrubbed.virc");
    assertThatThrownBy(
            () -> Scrubber.scrubFile(testResource("virel/mixed.virc"), output, t -> null))
        .isInstanceOf(java.io.IOException.class)
        .hasMessageContaining("VIREL container");
    assertThat(output).doesNotExist();
  }

  /** The parser reads past such bytes, and the copy held them in clear. */
  @Test
  void bytesTheParserDoesNotReadAreRefused(@TempDir Path tempDir) throws Exception {
    byte[] chunk = Files.readAllBytes(testResource("test-ap.jfr"));
    byte[] foreign = chunk.clone();
    foreign[5] = 9; // another major version
    java.nio.ByteBuffer placeholder = java.nio.ByteBuffer.allocate(100);
    placeholder.put(new byte[] {'F', 'L', 'R', 0}).putShort((short) 2);
    placeholder.putLong(8, 1L << 30).putLong(56, 1_000_000_000L).putInt(64, 1);
    byte[] unfinished = placeholder.array();
    for (byte[] extra : new byte[][] {foreign, unfinished}) {
      Path input = tempDir.resolve("input.jfr");
      Path output = tempDir.resolve("scrubbed.jfr");
      Files.write(input, chunk);
      Files.write(input, extra, java.nio.file.StandardOpenOption.APPEND);
      assertThatThrownBy(() -> Scrubber.scrubFile(input, output, t -> null))
          .isInstanceOf(java.io.IOException.class)
          .hasMessageContaining("would be copied unscrubbed");
      assertThat(output).doesNotExist();
    }
  }

  /** A streaming chunk's header has no size: it ends after its END_OF_PARTITION event. */
  @Test
  void virelChunksAreScrubbedUnlessCutShort(@TempDir Path tempDir) throws Exception {
    byte[] stream = Files.readAllBytes(testResource("virel/stream.virl"));
    byte[] fin = Files.readAllBytes(testResource("virel/fin.virl"));
    java.nio.ByteBuffer both = java.nio.ByteBuffer.allocate(stream.length + fin.length);
    both.put(stream).put(fin);
    Path input = tempDir.resolve("in.virl");
    Path output = tempDir.resolve("out.virl");
    Files.write(input, both.array());
    Scrubber.scrubFile(input, output, t -> null);
    assertThat(Files.readAllBytes(output)).isEqualTo(both.array());
    for (byte[] whole : new byte[][] {stream, fin}) {
      Files.write(input, java.util.Arrays.copyOf(whole, whole.length - 10));
      Path refused = tempDir.resolve("refused.virl");
      assertThatThrownBy(() -> Scrubber.scrubFile(input, refused, t -> null))
          .hasMessageContaining("would be copied unscrubbed");
      assertThat(refused).doesNotExist();
    }
  }

  @Test
  void everyChunkOfARecordingIsScrubbed(@TempDir Path tempDir) throws Exception {
    byte[] chunk = Files.readAllBytes(testResource("test-ap.jfr"));
    Path input = tempDir.resolve("two.jfr");
    Path output = tempDir.resolve("scrubbed.jfr");
    Files.write(input, chunk);
    Files.write(input, chunk, java.nio.file.StandardOpenOption.APPEND);
    Scrubber.scrubFile(input, output, t -> null);
    assertThat(Files.readAllBytes(output)).isEqualTo(Files.readAllBytes(input));
  }
}
