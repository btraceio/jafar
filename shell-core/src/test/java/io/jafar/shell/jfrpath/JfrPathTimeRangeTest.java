package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import io.jafar.shell.JFRSession;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class JfrPathTimeRangeTest {

  @Test
  void timerangeReturnsExpectedFields() throws Exception {
    JFRSession session = Mockito.mock(JFRSession.class);
    Path jfr = Path.of("..", "parser-core", "src", "test", "resources", "test-jfr.jfr");
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getAvailableTypes()).thenReturn(java.util.Set.of("jdk.ExecutionSample"));

    var eval = new JfrPathEvaluator();
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | timerange()");
    List<Map<String, Object>> rows = eval.evaluate(session, q);

    assertEquals(1, rows.size());
    Map<String, Object> result = rows.get(0);

    // Verify expected fields are present
    assertTrue(result.containsKey("count"));
    assertTrue(result.containsKey("field"));
    assertTrue(result.containsKey("minEpochNanos"));
    assertTrue(result.containsKey("maxEpochNanos"));
    assertTrue(result.containsKey("minTime"));
    assertTrue(result.containsKey("maxTime"));
    assertTrue(result.containsKey("durationNanos"));
    assertTrue(result.containsKey("durationMs"));

    // Field should be startTime (default)
    assertEquals("startTime", result.get("field"));

    // Count should be positive
    long count = (Long) result.get("count");
    assertTrue(count > 0, "Expected events to be found");

    // Min/max epoch nanos should be valid
    long minEpochNanos = (Long) result.get("minEpochNanos");
    long maxEpochNanos = (Long) result.get("maxEpochNanos");
    assertTrue(minEpochNanos <= maxEpochNanos, "minEpochNanos should be <= maxEpochNanos");

    // Time strings should not be null
    assertNotNull(result.get("minTime"));
    assertNotNull(result.get("maxTime"));

    // Duration should be non-negative
    long durationNanos = (Long) result.get("durationNanos");
    assertTrue(durationNanos >= 0, "Duration should be non-negative");
  }

  @Test
  void timerangeWithCustomPath() throws Exception {
    JFRSession session = Mockito.mock(JFRSession.class);
    Path jfr = Path.of("..", "parser-core", "src", "test", "resources", "test-jfr.jfr");
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getAvailableTypes()).thenReturn(java.util.Set.of("jdk.ExecutionSample"));

    var eval = new JfrPathEvaluator();
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | timerange(startTime)");
    List<Map<String, Object>> rows = eval.evaluate(session, q);

    assertEquals(1, rows.size());
    assertEquals("startTime", rows.get(0).get("field"));
  }

  @Test
  void timerangeApplyToRows() throws Exception {
    // Test the applyTimeRange method for cached rows
    var eval = new JfrPathEvaluator();

    List<Map<String, Object>> rows =
        List.of(
            Map.of("startTime", 1000L, "name", "a"),
            Map.of("startTime", 2000L, "name", "b"),
            Map.of("startTime", 1500L, "name", "c"));

    List<JfrPath.PipelineOp> pipeline =
        List.of(new JfrPath.TimeRangeOp(List.of("startTime"), List.of(), null));
    List<Map<String, Object>> result = eval.applyToRows(rows, pipeline);

    assertEquals(1, result.size());
    Map<String, Object> r = result.get(0);
    assertEquals(3L, r.get("count"));
    // Rows hold epoch nanos, as events do: the same answer as the streamed timerange()
    assertEquals(1000L, r.get("minEpochNanos"));
    assertEquals(2000L, r.get("maxEpochNanos"));
    assertEquals(1000L, r.get("durationNanos"));
    assertNotNull(r.get("minTime"));
    assertFalse(r.containsKey("note"));
  }

  @Test
  void timerangeEmptyResult() throws Exception {
    JFRSession session = Mockito.mock(JFRSession.class);
    Path jfr = Path.of("..", "parser-core", "src", "test", "resources", "test-jfr.jfr");
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getRecordingPath()).thenReturn(jfr);
    when(session.getAvailableTypes()).thenReturn(java.util.Set.of("jdk.NonExistentEvent"));

    var eval = new JfrPathEvaluator();
    // Use a filter that matches no events
    var q = JfrPathParser.parse("events/jdk.NonExistentEvent | timerange()");
    List<Map<String, Object>> rows = eval.evaluate(session, q);

    assertEquals(1, rows.size());
    Map<String, Object> result = rows.get(0);
    assertEquals(0L, result.get("count"));
    assertNull(result.get("minEpochNanos"));
    assertNull(result.get("maxEpochNanos"));
    assertNull(result.get("durationNanos"));
    assertNull(result.get("durationMs"));
    assertNull(result.get("duration"));
  }
}
