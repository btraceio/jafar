package io.jafar.shell.work;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.shell.JFRSession;
import io.jafar.shell.index.IndexedCounts;
import io.jafar.shell.index.RecordingIndexStore;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import io.jafar.shell.jfrpath.JfrPathParser;
import io.jafar.testsupport.work.WorkBudgets;
import io.jafar.testsupport.work.WorkProbes;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Work budgets of JfrPath queries over a recording with a valid index: test 5 of {@code
 * doc/plans/jfr-sidecar-index.md} section 9. Counted by the work-budget agent ({@code workTest}
 * only), checked exactly against {@code gradle/work-budgets.properties}. The session is opened and
 * the index built before the measured runs, so the counts are the query's own.
 */
class IndexedQueryWorkBudgetTest {
  private static final Path TCK =
      Path.of("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr")
          .toAbsolutePath()
          .normalize();

  @TempDir Path cache;
  private String dirBefore;

  @BeforeEach
  void useATemporaryStore() throws Exception {
    dirBefore = System.getProperty(RecordingIndexStore.DIR_PROPERTY);
    System.setProperty(RecordingIndexStore.DIR_PROPERTY, cache.toString());
    IndexedCounts.count(TCK, null, ParsingContext.create()); // builds and stores the index
    assertEquals(
        RecordingIndexStore.Status.VALID,
        RecordingIndexStore.defaultStore().lookup(TCK).status(),
        "the index must be stored before the measured runs");
    assertTrue(Files.isDirectory(cache));
  }

  @AfterEach
  void restore() {
    if (dirBefore == null) {
      System.clearProperty(RecordingIndexStore.DIR_PROPERTY);
    } else {
      System.setProperty(RecordingIndexStore.DIR_PROPERTY, dirBefore);
    }
  }

  private static long count(JFRSession session, String query) throws Exception {
    Object n =
        new JfrPathEvaluator().evaluate(session, JfrPathParser.parse(query)).get(0).get("count");
    return ((Number) n).longValue();
  }

  /** {@code count()} without a predicate is the sum of the index's counts: no chunk is started. */
  @Test
  void countAnsweredByTheIndexReadsNoChunk() throws Exception {
    try (JFRSession session = new JFRSession(TCK, ParsingContext.create())) {
      Map<String, Long> counted =
          WorkBudgets.measureAndCheck(
              "shell-core.count-indexed.tck-test.jfr",
              () -> assertEquals(1892, count(session, "events/jdk.GCHeapSummary | count()")));
      assertEquals(0L, counted.get(WorkProbes.CHUNKS_STARTED));
    }
  }

  /**
   * A filtered count must decode, but the index tells the parser that jdk.GCHeapSummary is only in
   * the first chunk: the second is skipped from its header.
   */
  @Test
  void aFilteredQuerySkipsTheChunksTheIndexRulesOut() throws Exception {
    try (JFRSession session = new JFRSession(TCK, ParsingContext.create())) {
      Map<String, Long> counted =
          WorkBudgets.measureAndCheck(
              "shell-core.filtered-indexed.tck-test.jfr",
              () ->
                  assertEquals(
                      1892, count(session, "events/jdk.GCHeapSummary[gcId >= 0] | count()")));
      assertEquals(
          1L, counted.get(WorkProbes.CHUNKS_STARTED) - counted.get(WorkProbes.CHUNKS_READ));
    }
  }

  /**
   * A count filtered on startTime alone: every jdk.GCHeapSummary event of the one chunk that holds
   * any starts inside the range, so the index counts that chunk and no chunk is started.
   */
  @Test
  void aRangedCountOfChunksWhollyInsideReadsNoChunk() throws Exception {
    try (JFRSession session = new JFRSession(TCK, ParsingContext.create())) {
      Map<String, Long> counted =
          WorkBudgets.measureAndCheck(
              "shell-core.ranged-indexed.tck-test.jfr",
              () ->
                  assertEquals(
                      1892, count(session, "events/jdk.GCHeapSummary[startTime > 0] | count()")));
      assertEquals(0L, counted.get(WorkProbes.CHUNKS_STARTED));
    }
  }
}
