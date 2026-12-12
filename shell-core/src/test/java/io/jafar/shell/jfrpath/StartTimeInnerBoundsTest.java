package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.TimeRange;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link StartTimeBounds#inner}: the start times at which a filter certainly holds, for a ranged
 * {@code count()} to count whole chunks from the index. The rule under test is "never wider than
 * the filter": every start time in the range must pass the filter as {@link MatchEngine} evaluates
 * it, and every shape that is not understood must give {@code null}.
 */
class StartTimeInnerBoundsTest {
  /** Today's epoch nanoseconds: doubles are 256 apart here, so neighbouring longs compare equal. */
  private static final long NOW = 1765998909896267350L;

  private static List<JfrPath.Predicate> predicates(String filter) {
    return JfrPathParser.parse("events/jdk.Any[" + filter + "]").predicates;
  }

  private static TimeRange inner(String filter) {
    return StartTimeBounds.inner(predicates(filter));
  }

  private static boolean matches(String filter, long startTime) {
    return MatchEngine.matchesAll(
        Map.of("startTime", startTime), predicates(filter), JfrPath.MatchMode.ANY);
  }

  private static boolean contains(TimeRange r, long t) {
    return r.fromEpochNanos() <= t && t <= r.toEpochNanos();
  }

  /**
   * Every start time within 2,000 ns of each bound that the range holds passes the filter; and the
   * range is not empty for a filter that holds somewhere, or the index would never count a chunk.
   */
  private static void assertInsideTheFilter(String filter, long... around) {
    TimeRange r = inner(filter);
    assertNotNull(r, filter);
    int held = 0;
    for (long centre : around) {
      for (long t = centre - 2000; t <= centre + 2000; t++) {
        if (contains(r, t)) {
          held++;
          assertTrue(matches(filter, t), filter + " holds " + t + " which the filter rejects");
        }
      }
    }
    assertTrue(held > 0, filter + ": the range " + r + " holds none of the start times tried");
  }

  @Test
  void comparisonsBeyondTwoToThe53AreNarrowedByADoubleStep() {
    for (String op : new String[] {">=", ">", "<=", "<"}) {
      assertInsideTheFilter("startTime" + op + NOW, NOW);
      assertInsideTheFilter("startTime" + op + (NOW + 1), NOW);
    }
    assertInsideTheFilter("startTime>=" + NOW + " and startTime<=" + (NOW + 1000), NOW, NOW + 1000);
    assertInsideTheFilter("between(startTime, " + NOW + ", " + (NOW + 1000) + ")", NOW, NOW + 1000);
    // the filter accepts NOW - 1 for >= NOW (equal doubles); the range does not claim it
    assertTrue(matches("startTime>=" + NOW, NOW - 1));
    assertFalse(contains(inner("startTime>=" + NOW), NOW - 1));
    // and rejects NOW for > NOW - 1 (equal doubles): the range must not claim it either
    assertFalse(matches("startTime>" + (NOW - 1), NOW));
    assertFalse(contains(inner("startTime>" + (NOW - 1)), NOW));
  }

  @Test
  void smallNumbersAreExact() {
    assertEquals(TimeRange.since(100), inner("startTime>=100"));
    assertEquals(TimeRange.since(101), inner("startTime>100"));
    assertEquals(TimeRange.until(200), inner("startTime<=200"));
    assertEquals(TimeRange.until(199), inner("startTime<200"));
    assertEquals(TimeRange.since(101), inner("startTime>=100.5"), "rounded inwards");
    assertEquals(TimeRange.until(200), inner("startTime<=200.5"));
    assertEquals(TimeRange.between(100, 200), inner("startTime>=100 and startTime<=200"));
  }

  @Test
  void timeFunctions() {
    assertEquals(TimeRange.since(101), inner("after(startTime, 100)"));
    assertEquals(TimeRange.until(199), inner("before(startTime, 200)"));
    assertEquals(TimeRange.between(100, 200), inner("between(startTime, 100, 200)"));
    long t = TimeFormats.parseEpochNanos("2024-08-13T16:24:00Z");
    assertEquals(TimeRange.since(t + 1), inner("after(startTime, \"2024-08-13T16:24:00Z\")"));
    assertEquals(
        TimeRange.between(t, t + 5),
        inner("between(startTime, \"2024-08-13T16:24:00Z\", \"2024-08-13T16:24:00.000000005Z\")"));
    long[] day = TimeFormats.dayBounds("2024-08-13");
    assertEquals(TimeRange.between(day[0], day[1] - 1), inner("on(startTime, \"2024-08-13\")"));
    assertInsideTheFilter("after(startTime, " + NOW + ")", NOW);
    assertInsideTheFilter("before(startTime, " + NOW + ")", NOW);
  }

  @Test
  void anythingElseIsNotARange() {
    assertNull(inner("startTime=" + NOW), "equality");
    assertNull(inner("startTime!=" + NOW));
    assertNull(inner("startTime>=100 or startTime<=50"), "or");
    assertNull(inner("not (startTime>=100)"));
    assertNull(inner("duration>100"), "another field");
    assertNull(inner("startTime>=100 and duration>100"), "another field beside it");
    assertNull(inner("startTime>\"2024-08-13T16:24:00Z\""), "a string compared with >");
    assertNull(inner("between(startTime, 1, \"2024-08-13T16:24:00Z\")"), "mixed literals");
    assertNull(inner("after(startTime, \"not a time\")"), "an unreadable time");
    assertNull(inner("after(startTime, " + Long.MAX_VALUE + ")"), "past the end of time");
    assertNull(inner("startTime>=" + "9".repeat(30) + ".5"), "beyond the long range");
    assertNull(StartTimeBounds.inner(List.of()), "no filter: count() has its own path");
  }
}
