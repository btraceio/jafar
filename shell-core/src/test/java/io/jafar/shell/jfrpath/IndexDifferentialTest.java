package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import io.jafar.shell.JFRSession;
import io.jafar.shell.index.IndexedCounts;
import io.jafar.shell.index.RecordingIndexStore;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Test 2 of {@code doc/plans/jfr-sidecar-index.md} section 9, end to end through JfrPath: any
 * answer or skip from the index equals what the same query returns with the index off ({@code
 * -Djafar.index=false}), on every JFR fixture in the repository that indexes, on both untyped
 * readers (generated, and generic with {@code -Djafar.untyped.generated=false}).
 *
 * <p>Per event type, including the types the metadata declares but no event has: {@code count()}
 * (answered by the index without a parse), presence ({@code events/T} with a limit of 1), and
 * {@code count()} under {@code [startTime >= t]}, {@code [startTime <= t]} and a two-sided window,
 * with {@code t} from every chunk boundary and the type's per-chunk min and max start time, plus
 * and minus 1 ns. With the index on, every one of those runs the real query, which skips chunks by
 * the index. With it off, {@code count()} and presence run the real query too; for the time filters
 * the reference applies the same predicates ({@link MatchEngine}) to the start times one decoding
 * pass with the index off delivered, which is what the query does per event, without a parse per
 * filter. The real query with the index off is compared as well on every type at the chunk
 * boundaries, and on all of datadog.HeapLiveObject's instants.
 */
class IndexDifferentialTest {
  private static final String GENERATED = UntypedJafarParserImpl.GENERATED_PROPERTY;

  @TempDir Path cache;
  private final Map<String, String> saved = new HashMap<>();

  @BeforeEach
  void useATemporaryStore() {
    remember(RecordingIndexStore.DIR_PROPERTY);
    remember(RecordingIndexStore.ENABLED_PROPERTY);
    remember(GENERATED);
    remember(JfrPathEvaluator.PUSHDOWN_PROPERTY);
    System.setProperty(RecordingIndexStore.DIR_PROPERTY, cache.toString());
  }

  @AfterEach
  void restoreProperties() {
    saved.forEach(
        (k, v) -> {
          if (v == null) {
            System.clearProperty(k);
          } else {
            System.setProperty(k, v);
          }
        });
  }

  private void remember(String key) {
    saved.put(key, System.getProperty(key));
  }

  private static void indexOn(boolean on) {
    System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, String.valueOf(on));
  }

  /** Every JFR fixture in the repository (the same list as parser-core's index tests). */
  static List<Path> recordings() throws IOException {
    Path repo = Path.of(System.getProperty("jafar.repo.root"));
    List<Path> out = new ArrayList<>();
    out.add(repo.resolve("jfr-shell-tck/src/main/resources/tck-test.jfr"));
    out.add(repo.resolve("parser-core/src/test/resources/test-ap.jfr"));
    out.add(repo.resolve("parser-core/src/test/resources/test-jfr.jfr"));
    addAll(out, repo.resolve("parser-core/src/test/resources/dd-trace-java-stripped"), "*.jfr");
    addAll(out, repo.resolve("go-parser/jfr/testdata"), "*.jfr");
    addAll(
        out,
        repo.resolve(
            "parser-core/src/test/resources/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/parseUntyped"),
        "adv-*");
    out.add(repo.resolve("pprof-shell/src/test/resources/real/ap-cpu.jfr"));
    out.add(repo.resolve("pprof-shell/src/test/resources/real/ap-wall.jfr"));
    out.add(repo.resolve("otlp-shell/src/test/resources/real/ap-cpu.jfr"));
    for (Path p : out) {
      assertTrue(Files.isRegularFile(p), "fixture missing: " + p);
    }
    return out;
  }

  private static void addAll(List<Path> out, Path dir, String glob) throws IOException {
    List<Path> found = new ArrayList<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, glob)) {
      files.forEach(found::add);
    }
    assertTrue(!found.isEmpty(), "no " + glob + " in " + dir);
    Collections.sort(found);
    out.addAll(found);
  }

  /** Builds and stores the index the way a counting pass does; null when the recording has none. */
  private static RecordingIndex storeIndex(Path recording) {
    indexOn(true);
    try {
      IndexedCounts.count(recording, null, ParsingContext.create());
    } catch (Exception unreadable) {
      return null;
    }
    RecordingIndexStore.Lookup lookup = RecordingIndexStore.defaultStore().lookup(recording);
    return lookup.valid().orElse(null);
  }

  @Test
  void queriesWithTheIndexEqualQueriesWithout() throws Exception {
    int recordings = 0;
    long compared = 0;
    List<String> skipped = new ArrayList<>();
    for (Path recording : recordings()) {
      RecordingIndex index = storeIndex(recording);
      JFRSession session = null;
      try {
        if (index != null) {
          session = new JFRSession(recording, ParsingContext.create());
        }
      } catch (Exception unopenable) {
        session = null;
      }
      if (index == null || session == null) {
        skipped.add(recording.getFileName().toString());
        continue;
      }
      try (JFRSession s = session) {
        for (boolean generated : new boolean[] {true, false}) {
          System.setProperty(GENERATED, String.valueOf(generated));
          compared += compare(s, recording, index, generated);
        }
      }
      recordings++;
    }
    // 10 recordings index (as in parser-core); every one opens as a session
    assertTrue(recordings >= 10, "recordings compared: " + recordings + ", skipped " + skipped);
    assertTrue(compared > 5000, "queries compared: " + compared);
    // ranged counts: chunks wholly inside the range counted from the index, with and without
    // straddling chunks read beside them
    assertTrue(answeredByIndex > 1000, "ranged counts answered by the index: " + answeredByIndex);
    assertTrue(answeredInPart > 100, "ranged counts answered in part: " + answeredInPart);
    System.out.println(
        "index differential: recordings="
            + recordings
            + " queries="
            + compared
            + " ranged counts with chunks counted by the index="
            + countedByIndex
            + " (wholly "
            + answeredByIndex
            + ", in part "
            + answeredInPart
            + ") "
            + skipped);
  }

  private long compare(JFRSession session, Path recording, RecordingIndex index, boolean generated)
      throws Exception {
    JfrPathEvaluator evaluator = new JfrPathEvaluator();
    String where = recording.getFileName() + (generated ? " (generated)" : " (generic)");
    Set<String> types = new TreeSet<>(session.getAvailableTypes());
    types.addAll(index.counts().keySet());
    long compared = 0;

    // reference, index off: the decoded start times of every type, one pass each
    indexOn(false);
    Map<String, List<Map<String, Object>>> decoded = new TreeMap<>();
    Map<String, Object> referenceCounts = new HashMap<>();
    Map<String, Object> referencePresence = new HashMap<>();
    for (String type : types) {
      referenceCounts.put(type, countOutcome(evaluator, session, "events/" + type + " | count()"));
      referencePresence.put(type, present(evaluator, session, type));
      List<Map<String, Object>> times = Collections.synchronizedList(new ArrayList<>());
      try {
        evaluator.forEachMatching(
            recording,
            List.of(type),
            List.of(),
            map -> {
              Map<String, Object> only = new LinkedHashMap<>();
              only.put("startTime", map.get("startTime"));
              times.add(only);
            });
        decoded.put(type, times);
      } catch (Exception undecodable) {
        decoded.put(type, null); // the type's events cannot be decoded: compared as outcomes
      }
    }
    Map<String, Object> boundaryReference = new HashMap<>();
    List<Long> boundaries = boundaries(index);
    for (String type : types) {
      for (long t : boundaries) {
        for (String f : new String[] {"startTime>=" + t, "startTime<=" + t}) {
          String q = "events/" + type + "[" + f + "] | count()";
          boundaryReference.put(q, countOutcome(evaluator, session, q));
        }
      }
    }

    // with the index
    indexOn(true);
    assertEquals(
        RecordingIndexStore.Status.VALID,
        RecordingIndexStore.defaultStore().lookup(recording).status(),
        where);
    for (String type : types) {
      String countQuery = "events/" + type + " | count()";
      assertEquals(
          referenceCounts.get(type),
          countOutcome(evaluator, session, countQuery),
          where + " " + countQuery);
      assertEquals(referencePresence.get(type), present(evaluator, session, type), where + type);
      compared += 2;
      List<Long> instants = instants(index, type);
      for (int i = 0; i < instants.size(); i++) {
        long t = instants.get(i);
        long next = i + 1 < instants.size() ? instants.get(i + 1) : t;
        for (String f :
            new String[] {
              "startTime>=" + t,
              "startTime<=" + t,
              "startTime>" + t,
              "startTime<" + t,
              "startTime>=" + t + " and startTime<=" + next,
              "between(startTime, " + t + ", " + next + ")"
            }) {
          String q = "events/" + type + "[" + f + "] | count()";
          notePlan(index, type, q);
          Object real = boundaryReference.get(q);
          Object expected;
          if (decoded.get(type) == null) {
            // undecodable: only the real query can say how it fails; compare at the boundaries
            if (real == null) {
              continue;
            }
            expected = real;
          } else {
            expected = matching(decoded.get(type), q, evaluator);
            if (real != null) {
              assertEquals(kind(real), expected, where + " reference " + q);
              expected = real; // the real outcome, message included
            }
          }
          Object actual = countOutcome(evaluator, session, q);
          assertEquals(expected, expected == FAILS ? kind(actual) : actual, where + " " + q);
          compared++;
        }
      }
    }
    return compared;
  }

  /** Ranged counts the index answered at least one chunk of without reading it. */
  private long countedByIndex;

  /** Ranged counts the index answered without reading any chunk. */
  private long answeredByIndex;

  /** Ranged counts the index answered in part, reading the straddling chunks. */
  private long answeredInPart;

  /**
   * What the index does for {@code query}, as {@link JfrPathEvaluator#countByIndex} plans it: so
   * that the comparison is known to cover ranged counts the index answers, not only scans.
   */
  private void notePlan(RecordingIndex index, String type, String query) {
    List<JfrPath.Predicate> predicates = JfrPathParser.parse(query).predicates;
    io.jafar.parser.TimeRange inner = StartTimeBounds.inner(predicates);
    assertTrue(inner != null, "a pure start-time filter: " + query);
    IndexedRangeCount.Plan plan =
        IndexedRangeCount.plan(index, List.of(type), inner, StartTimeBounds.of(predicates));
    if (plan.chunksCounted() > 0) {
      countedByIndex++;
      if (plan.chunksRead() == 0) {
        answeredByIndex++;
      } else {
        answeredInPart++;
      }
    }
  }

  /** The outcome of a query whose predicate throws on an event's value, as an array does. */
  private static final String FAILS = "failed";

  /**
   * What the query's predicates accept among {@code events}, as forEachMatching applies them, or
   * {@link #FAILS} when a predicate throws on one of them (a {@code long[] startTime}).
   */
  private static Object matching(
      List<Map<String, Object>> events, String query, JfrPathEvaluator evaluator) {
    List<JfrPath.Predicate> predicates = JfrPathParser.parse(query).predicates;
    long n = 0;
    try {
      for (Map<String, Object> event : events) {
        if (MatchEngine.matchesAll(event, predicates, evaluator.defaultListMatchMode)) {
          n++;
        }
      }
    } catch (RuntimeException e) {
      return FAILS;
    }
    return n;
  }

  /** {@code outcome} with a failure's message dropped, to compare with {@link #matching}. */
  private static Object kind(Object outcome) {
    return outcome instanceof String text && text.startsWith(FAILS) ? FAILS : outcome;
  }

  private static long count(JfrPathEvaluator evaluator, JFRSession session, String query)
      throws Exception {
    Object n = evaluator.evaluate(session, JfrPathParser.parse(query)).get(0).get("count");
    return ((Number) n).longValue();
  }

  /**
   * A query's count, or its failure: on a recording with an undecodable constant-pool entry a query
   * that decodes fails, and must fail the same way with the index as without it.
   */
  private static Object countOutcome(JfrPathEvaluator evaluator, JFRSession session, String query) {
    try {
      return count(evaluator, session, query);
    } catch (Exception e) {
      return failure(e);
    }
  }

  private static Object present(JfrPathEvaluator evaluator, JFRSession session, String type) {
    try {
      return !evaluator
          .evaluateWithLimit(session, JfrPathParser.parse("events/" + type), 1)
          .isEmpty();
    } catch (Exception e) {
      return failure(e);
    }
  }

  /** A failure's message without identity hashes ({@code [J@4c3035a2}), which differ per run. */
  private static String failure(Exception e) {
    return "failed: "
        + String.valueOf(e.getMessage())
            .replaceAll("@[0-9a-f]+", "@")
            // A NullPointerException's helpful message is gone once the JIT throws it from
            // compiled code (OmitStackTraceInFastThrow): which run gets which depends on how hot
            // the parse code is, not on the index (go-parser's start-time-shapes.jfr)
            .replaceAll(
                "(java\\.lang\\.NullPointerException: )?Cannot invoke .* because .* is null",
                "java.lang.NullPointerException");
  }

  private static List<Long> boundaries(RecordingIndex index) {
    Set<Long> out = new TreeSet<>();
    for (ChunkStats chunk : index.chunks()) {
      out.add(chunk.startNanos());
      out.add(chunk.startNanos() + chunk.durationNanos());
    }
    return new ArrayList<>(out);
  }

  /** Chunk boundaries, and {@code type}'s per-chunk min and max start time, plus and minus 1. */
  static List<Long> instants(RecordingIndex index, String type) {
    Set<Long> out = new TreeSet<>(boundaries(index));
    for (ChunkStats chunk : index.chunks()) {
      int i = chunk.indexOf(type);
      if (i >= 0 && chunk.minStartTime(i) != ChunkStats.NO_START_TIME) {
        for (long d = -1; d <= 1; d++) {
          out.add(chunk.minStartTime(i) + d);
          out.add(chunk.maxStartTime(i) + d);
        }
      }
    }
    return new ArrayList<>(out);
  }

  /**
   * Test 3, kept as a test: an index that claims each chunk's header bounds as its types' start
   * times, as a builder storing chunk bounds would, gives a different answer for
   * datadog.HeapLiveObject under an upper bound, which the differential above would report.
   */
  @Test
  void anIndexOfChunkBoundsWouldBeCaught() throws Exception {
    Path tck = recordings().get(0);
    RecordingIndex real = storeIndex(tck);
    try (JFRSession session = new JFRSession(tck, ParsingContext.create())) {
      JfrPathEvaluator evaluator = new JfrPathEvaluator();
      ChunkStats second = real.chunks().get(1);
      // a second before the chunk starts: every HeapLiveObject event is earlier still
      long t = second.startNanos() - 1_000_000_000L;
      String q = "events/datadog.HeapLiveObject[startTime<=" + t + "]";
      String query = q + " | count()";
      indexOn(false);
      long reference = count(evaluator, session, query);
      assertEquals(14, reference, "all 14 start before their chunk");
      indexOn(true);
      assertEquals(reference, count(evaluator, session, query), "the real index");
      // overwrite the stored index with the chunk-bounds one (same identity: it is believed)
      RecordingIndex bounds = chunkBounds(real);
      Path file = RecordingIndexStore.defaultStore().indexFile(tck);
      try (var out = Files.newOutputStream(file)) {
        bounds.write(out);
      }
      assertEquals(
          RecordingIndexStore.Status.VALID,
          RecordingIndexStore.defaultStore().lookup(tck).status());
      assertNotEquals(reference, count(evaluator, session, query), "a chunk-bounds index");
    }
  }

  /**
   * A ranged {@code count()} counts a chunk from the index only when the counted type's own start
   * times in it lie inside the range, never its header bounds: tck-test.jfr's
   * datadog.HeapLiveObject events start up to 36 minutes before their chunk, so a range equal to
   * the second chunk's header bounds holds none of them. Counting by the chunk's bounds would add
   * them (R5: fails with IndexedRangeCount deciding on {@code chunk.startNanos()} and its end).
   */
  @Test
  void aRangedCountDecidesOnTheTypesOwnStartTimes() throws Exception {
    Path tck = recordings().get(0);
    RecordingIndex index = storeIndex(tck);
    ChunkStats second = index.chunks().get(1);
    long from = second.startNanos();
    long to = second.startNanos() + second.durationNanos();
    int i = second.indexOf("datadog.HeapLiveObject");
    assertTrue(i >= 0 && second.maxStartTime(i) < from, "the events start before their chunk");
    try (JFRSession session = new JFRSession(tck, ParsingContext.create())) {
      JfrPathEvaluator evaluator = new JfrPathEvaluator();
      for (String f :
          new String[] {
            "startTime>=" + from + " and startTime<=" + to,
            "between(startTime, " + from + ", " + to + ")",
            "startTime>=" + from
          }) {
        String query = "events/datadog.HeapLiveObject[" + f + "] | count()";
        indexOn(false);
        long reference = count(evaluator, session, query);
        indexOn(true);
        assertEquals(reference, count(evaluator, session, query), query);
        // and the index did answer: no chunk read
        List<JfrPath.Predicate> predicates = JfrPathParser.parse(query).predicates;
        IndexedRangeCount.Plan plan =
            IndexedRangeCount.plan(
                index,
                List.of("datadog.HeapLiveObject"),
                StartTimeBounds.inner(predicates),
                StartTimeBounds.of(predicates));
        assertEquals(0, plan.chunksRead(), query + ": " + plan);
      }
    }
  }

  /**
   * The filter compares start times as doubles, 256 ns apart at today's epoch nanoseconds, so
   * {@code startTime > min - 1} rejects the events at {@code min}: the chunk is not wholly inside,
   * and must be read rather than counted (R5: fails when {@link StartTimeBounds#inner} takes the
   * literal exactly, without the double step).
   */
  @Test
  void aStrictBoundBesideTheTypesMinimumIsNotCountedWhole() throws Exception {
    Path tck = recordings().get(0);
    RecordingIndex index = storeIndex(tck);
    int cases = 0;
    try (JFRSession session = new JFRSession(tck, ParsingContext.create())) {
      JfrPathEvaluator evaluator = new JfrPathEvaluator();
      for (ChunkStats chunk : index.chunks()) {
        for (int i = 0; i < chunk.typeCount() && cases < 20; i++) {
          long min = chunk.minStartTime(i);
          long max = chunk.maxStartTime(i);
          if (min == ChunkStats.NO_START_TIME || (double) (min - 1) != (double) min) {
            continue;
          }
          String type = chunk.typeName(i);
          for (String f : new String[] {"startTime>" + (min - 1), "startTime<" + (max + 1)}) {
            String query = "events/" + type + "[" + f + "] | count()";
            indexOn(false);
            Object reference = countOutcome(evaluator, session, query);
            indexOn(true);
            assertEquals(reference, countOutcome(evaluator, session, query), query);
          }
          cases++;
        }
      }
    }
    assertTrue(cases >= 10, "cases where min - 1 and min are the same double: " + cases);
  }

  static RecordingIndex chunkBounds(RecordingIndex index) {
    List<ChunkStats> chunks = new ArrayList<>();
    for (ChunkStats c : index.chunks()) {
      int n = c.typeCount();
      String[] names = new String[n];
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      for (int i = 0; i < n; i++) {
        names[i] = c.typeName(i);
        counts[i] = c.count(i);
        bytes[i] = c.bytes(i);
        boolean unknown = c.minStartTime(i) == ChunkStats.NO_START_TIME;
        mins[i] = unknown ? ChunkStats.NO_START_TIME : c.startNanos();
        maxs[i] = unknown ? ChunkStats.NO_START_TIME : c.startNanos() + c.durationNanos();
      }
      chunks.add(
          new ChunkStats(
              c.order(),
              c.offset(),
              c.size(),
              c.startNanos(),
              c.durationNanos(),
              c.startTicks(),
              c.frequency(),
              names,
              counts,
              mins,
              maxs,
              bytes));
    }
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks);
  }
}
