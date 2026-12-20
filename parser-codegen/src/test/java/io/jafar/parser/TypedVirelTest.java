package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.jafar.parser.api.JfrType;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.TypedJafarParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The typed parser reads VIREL native chunks: every event of the parser-core fixtures decodes to
 * what the VIREL reference reader decodes ({@code parser-core/src/test/resources/virel/*.expected},
 * see {@code VirelNativeChunkTest}), including pooled strings - defined after the events that cite
 * them in {@code deferred} - and pooled stack traces.
 */
public class TypedVirelTest {
  private static final Path DIR =
      Paths.get("..", "parser-core", "src", "test", "resources", "virel");

  @JfrType("virel.bench.event")
  public interface BenchEvent {
    long startTime();

    long sequence();

    long producer();

    String label();
  }

  @JfrType("virel.bench.sample")
  public interface BenchSample {
    long startTime();

    long sequence();

    long producer();

    StackTrace stackTrace();
  }

  @JfrType("virel.bench.StackTrace")
  public interface StackTrace {
    Frame[] frames();
  }

  @JfrType("virel.bench.Frame")
  public interface Frame {
    Method method();

    long bci();
  }

  @JfrType("virel.bench.Method")
  public interface Method {
    String name();
  }

  @ParameterizedTest
  @ValueSource(strings = {"fin", "stream", "multi", "deferred", "samples"})
  void typedEventsMatchTheReferenceReader(String name) throws Exception {
    List<String> expected =
        new ArrayList<>(
            Files.readAllLines(DIR.resolve(name + ".expected"), StandardCharsets.UTF_8));
    List<String> actual = Collections.synchronizedList(new ArrayList<>());
    try (TypedJafarParser p = ParsingContext.create().newTypedParser(DIR.resolve(name + ".virl"))) {
      p.handle(
          BenchEvent.class,
          (e, ctl) ->
              actual.add(
                  "virel.bench.event\t"
                      + e.startTime()
                      + "\tsequence="
                      + e.sequence()
                      + " producer="
                      + e.producer()
                      + " label="
                      + e.label()));
      p.handle(
          BenchSample.class,
          (e, ctl) -> {
            StringBuilder sb = new StringBuilder("[");
            Frame[] frames = e.stackTrace().frames();
            for (int i = 0; i < frames.length; i++) {
              if (i > 0) {
                sb.append(',');
              }
              sb.append(frames[i].method().name()).append('@').append(frames[i].bci());
            }
            actual.add(
                "virel.bench.sample\t"
                    + e.startTime()
                    + "\tsequence="
                    + e.sequence()
                    + " producer="
                    + e.producer()
                    + " stackTrace="
                    + sb.append(']'));
          });
      p.run();
    }
    Collections.sort(expected);
    List<String> sorted = new ArrayList<>(actual);
    Collections.sort(sorted);
    assertEquals(expected, sorted);
  }

  @Test
  void anEmptyCompleteContainerIsAnEmptyRecording() throws Exception {
    // one virel stream ended (STREAM_END, MANIFEST, END) before its first chunk
    List<Object> events = Collections.synchronizedList(new ArrayList<>());
    try (TypedJafarParser p = ParsingContext.create().newTypedParser(DIR.resolve("empty.virc"))) {
      p.handle(BenchEvent.class, (e, ctl) -> events.add(e));
      p.run();
    }
    assertEquals(Collections.emptyList(), events);
  }
}
