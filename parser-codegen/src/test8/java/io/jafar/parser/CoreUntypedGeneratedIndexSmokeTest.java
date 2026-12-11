package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.Control;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * A recording index on JDK 8 with the generated untyped reader: built, written and read back, then
 * used to skip the chunk of {@code tck-test.jfr} that holds no {@code jdk.GCHeapSummary}, with the
 * same events delivered as without it. The full proof runs on the main JDK ({@code
 * GeneratedIndexSkippingTest}, {@code GeneratedIndexDifferentialTest}); this checks the path runs
 * here.
 */
public class CoreUntypedGeneratedIndexSmokeTest {
  private static final Path RECORDING =
      Paths.get("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr");
  private static final String TYPE = "jdk.GCHeapSummary";

  @Test
  void anIndexSkipsAChunkOnTheGeneratedReader() throws Exception {
    assertTrue(Files.isRegularFile(RECORDING), "missing " + RECORDING.toAbsolutePath());
    RecordingIndex built;
    UntypedJafarParser builder = ParsingContext.create().newUntypedParser(RECORDING);
    try {
      assertTrue(
          ((UntypedJafarParserImpl) builder).usesGeneratedReader(),
          "parse would use the generic reader");
      built = builder.buildIndex();
    } finally {
      builder.close();
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    built.write(bytes);
    RecordingIndex index = RecordingIndex.read(new ByteArrayInputStream(bytes.toByteArray()));
    assertEquals(built, index);
    assertEquals(1892L, index.count(TYPE));
    assertEquals(0L, index.chunk(2).count(TYPE), "the type is in chunk 2 now");

    Set<Integer> skippedWithout = new TreeSet<Integer>();
    long without = parse(null, skippedWithout);
    Set<Integer> skippedWith = new TreeSet<Integer>();
    long with = parse(index, skippedWith);
    assertEquals(1892L, without);
    assertEquals(without, with);
    assertEquals(Collections.<Integer>emptySet(), skippedWithout);
    assertEquals(Collections.singleton(2), skippedWith);
  }

  private static long parse(RecordingIndex index, final Set<Integer> skipped) throws Exception {
    final AtomicLong events = new AtomicLong();
    UntypedJafarParser parser =
        ParsingContext.create()
            .newUntypedParser(RECORDING)
            .withParserListener(
                new ChunkParserListener() {
                  @Override
                  public boolean onChunkEnd(ParserContext c, int chunkIndex, boolean wasSkipped) {
                    if (wasSkipped) {
                      synchronized (skipped) {
                        skipped.add(chunkIndex);
                      }
                    }
                    return true;
                  }
                });
    try {
      assertTrue(
          ((UntypedJafarParserImpl) parser).usesGeneratedReader(),
          "parse would use the generic reader");
      if (index != null) {
        parser.withIndex(index);
      }
      parser.handle(
          TypeFilter.named(TYPE),
          new UntypedJafarParser.EventHandler() {
            @Override
            public void handle(MetadataClass type, Map<String, Object> value, Control ctl) {
              events.incrementAndGet();
            }
          });
      parser.run();
    } finally {
      parser.close();
    }
    return events.get();
  }
}
