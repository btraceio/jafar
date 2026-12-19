package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * JfrPath findings of an exploratory session against the built shell, each one a wrong answer that
 * no test caught: {@code matches()} matched anywhere, {@code groupBy(agg=median)} counted,
 * arithmetic on timestamps rounded, and a predicate over an array ignored the list mode.
 */
class QeFindingsTest {

  private static boolean bracket(String filter, Map<String, Object> event, JfrPath.MatchMode mode) {
    var q = JfrPathParser.parse("events/x[" + filter + "]");
    return MatchEngine.matchesEvent(q, "x", event, mode);
  }

  private static Object select(String expr, Map<String, Object> row) {
    var q = JfrPathParser.parse("events/x | select(" + expr + " as v)");
    var op = (JfrPath.SelectOp) q.pipeline.get(0);
    return RowOps.applySelect(List.of(row), op).get(0).get("v");
  }

  // --- matches() is a whole-value match; ~ matches anywhere ---

  @Test
  void matchesFunctionNeedsTheWholeValue() {
    Map<String, Object> ev = Map.of("name", "worker-33");
    assertFalse(bracket("matches(name, \"ork\")", ev, JfrPath.MatchMode.ANY));
    assertTrue(bracket("matches(name, \"worker-\\\\d+\")", ev, JfrPath.MatchMode.ANY));
    assertTrue(bracket("matches(name, \"WORKER-33\", \"i\")", ev, JfrPath.MatchMode.ANY));
    // the operator is still a search
    assertTrue(bracket("name ~ \"ork\"", ev, JfrPath.MatchMode.ANY));
  }

  // --- groupBy(agg=...) accepts only the aggregates it computes ---

  @Test
  void unknownGroupByAggregateIsRejected() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> JfrPathParser.parse("events/x | groupBy(path, agg=median, value=bytesRead)"));
    assertTrue(e.getMessage().contains("median"), e.getMessage());
    for (String agg : JfrPathParser.GROUP_AGGREGATES) {
      JfrPathParser.parse("events/x | groupBy(path, agg=" + agg + ", value=bytesRead)");
    }
  }

  @Test
  void accumulatorDoesNotCountForAnUnknownAggregate() {
    var acc = new Aggregations.GroupAccumulator("median");
    acc.add(5);
    assertThrows(IllegalArgumentException.class, acc::getResult);
  }

  // --- whole-number arithmetic stays exact ---

  @Test
  void wholeNumberArithmeticIsExact() {
    long t = 1797690246631408510L; // an epoch-nanosecond timestamp; not exact as a double
    Map<String, Object> row = Map.of("startTime", t, "duration", 1242412L, "bytes", 589824L);
    assertEquals(t, select("startTime + 0", row));
    assertEquals(t + 1242412L, select("startTime + duration", row));
    assertEquals(t - 1242412L, select("startTime - duration", row));
    assertEquals(589824L * 3, select("bytes * 3", row));
    assertEquals(576L, select("bytes / 1024", row));
    // inexact division and anything non-whole are doubles, as before
    assertInstanceOf(Double.class, select("bytes / 7", row));
    assertEquals(589824 / 7.0, (Double) select("bytes / 7", row), 1e-9);
    assertEquals(294912.5, select("bytes / 2.0 + 0.5", row));
    assertTrue(Double.isNaN((Double) select("bytes / 0", row)));
  }

  @Test
  void overflowFallsBackToDouble() {
    Map<String, Object> row = Map.of("big", Long.MAX_VALUE);
    assertEquals((double) Long.MAX_VALUE + 1, select("big + 1", row));
    assertEquals((double) Long.MAX_VALUE * 2, select("big * 2", row));
  }

  // --- a comparison over an array uses the list mode ---

  private static final Map<String, Object> SAMPLE =
      Map.of(
          "stackTrace",
          Map.of(
              "frames",
              List.of(
                  Map.of("lineNumber", 10L), Map.of("lineNumber", 0L), Map.of("lineNumber", 7L))));

  @Test
  void comparisonAcrossAnArrayDefaultsToAny() {
    assertTrue(bracket("stackTrace/frames/lineNumber > 5", SAMPLE, JfrPath.MatchMode.ANY));
    assertFalse(bracket("stackTrace/frames/lineNumber > 50", SAMPLE, JfrPath.MatchMode.ANY));
  }

  @Test
  void listMatchModeAppliesToUnprefixedComparisons() {
    String f = "stackTrace/frames/lineNumber > 5";
    assertFalse(bracket(f, SAMPLE, JfrPath.MatchMode.ALL));
    assertTrue(bracket("stackTrace/frames/lineNumber >= 0", SAMPLE, JfrPath.MatchMode.ALL));
    assertFalse(bracket(f, SAMPLE, JfrPath.MatchMode.NONE));
    assertTrue(bracket("stackTrace/frames/lineNumber > 50", SAMPLE, JfrPath.MatchMode.NONE));
    // inside a boolean expression too
    assertTrue(
        bracket(
            "not stackTrace/frames/lineNumber > 50 and exists(stackTrace)",
            SAMPLE,
            JfrPath.MatchMode.ANY));
  }

  @Test
  void unprefixedComparisonAgreesWithThePrefixedForm() {
    for (String op : List.of("> 5", ">= 7", "= 0", "!= 10", "< 1")) {
      for (JfrPath.MatchMode mode : JfrPath.MatchMode.values()) {
        String prefix = mode.name().toLowerCase(java.util.Locale.ROOT) + ":";
        assertEquals(
            bracket(prefix + "stackTrace/frames/lineNumber " + op, SAMPLE, JfrPath.MatchMode.ANY),
            bracket("stackTrace/frames/lineNumber " + op, SAMPLE, mode),
            mode + " " + op);
      }
    }
  }

  @Test
  void nullLiteralIsStillAPresenceCheckOfThePath() {
    // a path crossing an array without an index does not resolve: it is missing
    assertTrue(bracket("stackTrace/frames/lineNumber = null", SAMPLE, JfrPath.MatchMode.ANY));
    assertFalse(bracket("stackTrace/frames/0/lineNumber = null", SAMPLE, JfrPath.MatchMode.ANY));
  }

  @Test
  void aPlainMissingFieldStillMatchesNothing() {
    for (JfrPath.MatchMode mode : JfrPath.MatchMode.values()) {
      assertFalse(bracket("nosuch > 5", SAMPLE, mode), mode.name());
    }
  }

  // --- the root word ends at a pipe ---

  @Test
  void rootWordEndsAtAPipe() {
    var q = JfrPathParser.parse("chunks|count()");
    assertEquals(JfrPath.Root.CHUNKS, q.root);
    assertEquals(1, q.pipeline.size());
  }
}
