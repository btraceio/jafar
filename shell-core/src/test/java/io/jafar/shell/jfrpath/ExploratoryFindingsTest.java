package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import io.jafar.parser.api.ComplexType;
import io.jafar.shell.JFRSession;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Defects the exploratory query suite (jfr-shell's {@code exploratoryTest}) found, pinned here
 * without a recording. Most are a difference between routes: the first operator of a pipeline runs
 * streamed over the events, and {@code | head(1000000000)} in front moves it onto rows, which
 * changes nothing else, so the two must answer the same.
 */
class ExploratoryFindingsTest {

  /**
   * Four events: {@code n} = -1, -2, -3, -1 (whole numbers), {@code name}, {@code frames} (an array
   * of 3 + i, unused here), {@code t} = {javaName: "a"|"b"}, and {@code ref}, a constant-pool
   * reference that resolves to nothing in the last event.
   */
  private static List<Map<String, Object>> run(String query) throws Exception {
    JFRSession session = Mockito.mock(JFRSession.class);
    when(session.getRecordingPath()).thenReturn(Path.of("/tmp/x.jfr"));
    JfrPathEvaluator.EventSource src =
        (rec, consumer) -> {
          long[] ns = {-1, -2, -3, -1};
          for (int i = 0; i < ns.length; i++) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("n", ns[i]);
            event.put("name", "worker-" + i);
            event.put("frames", new Object[3 + i]);
            event.put("t", Map.of("javaName", i % 2 == 0 ? "a" : "b"));
            Map<String, Object> target = Map.of("id", (long) (i % 2));
            ComplexType ref = i == 3 ? () -> null : () -> target;
            event.put("ref", ref);
            consumer.accept(new JfrPathEvaluator.Event("test.Event", event));
          }
        };
    return new JfrPathEvaluator(src).evaluate(session, JfrPathParser.parse(query));
  }

  /** {@code events/test.Event<pipeline>} streamed and on rows; asserts they agree. */
  private static List<Map<String, Object>> bothRoutes(String pipeline) throws Exception {
    List<Map<String, Object>> streamed = run("events/test.Event" + pipeline);
    List<Map<String, Object>> rows = run("events/test.Event | head(1000000000)" + pipeline);
    assertEquals(streamed, rows, pipeline + ": streamed vs. on rows");
    return streamed;
  }

  @Test
  void sumHasTheSameColumnsOnRows() throws Exception {
    // On rows it was one column, "sum(n)", with no count
    assertEquals(List.of(Map.of("sum", -7.0, "count", 4L)), bothRoutes(" | sum(n)"));
  }

  @Test
  void absKeepsWholeNumbersOnRows() throws Exception {
    // On rows it was 1.0, 2.0, ...: the row route mapped through double
    List<Map<String, Object>> out = bothRoutes(" | abs(n) | select(n)");
    assertEquals(List.of(1L, 2L, 3L, 1L), out.stream().map(r -> r.get("n")).toList());
  }

  @Test
  void lenKeepsTheEventsFieldsAsTheFirstOperator() throws Exception {
    // Streamed it answered {len} alone; JFRPath.md: "After len(path) -> all original fields + len"
    List<Map<String, Object>> out = bothRoutes(" | len(name) | select(name, len)");
    assertEquals(Map.of("name", "worker-0", "len", 8), out.get(0));
  }

  @Test
  void groupByLeavesOutAReferenceToNothing() throws Exception {
    // Streamed, the last event made a null group: the key path ends at the reference
    List<Map<String, Object>> out = bothRoutes(" | groupBy(ref)");
    assertEquals(2, out.size(), out.toString());
  }

  @Test
  void distinctTakesANestedPathOrNone() throws Exception {
    // distinct(t/javaName) failed with "Expected ')'", distinct() with "requires a field name"
    assertEquals(2, run("events/test.Event | distinct(t/javaName)").size());
    assertEquals(2, run("events/test.Event | select(t/javaName as j) | distinct()").size());
  }

  @Test
  void misspeltAscIsAnError() {
    // sortBy and top read anything but "true" as false
    for (String query :
        List.of(
            "events/x | sortBy(path, asc=truezz)",
            "events/x | top(10, by=n, asc=yes)",
            "events/x | groupBy(path, asc=1)")) {
      var e = assertThrows(IllegalArgumentException.class, () -> JfrPathParser.parse(query));
      assertTrue(e.getMessage().contains("asc="), query + ": " + e.getMessage());
    }
  }

  @Test
  void misspeltDirectionIsAnError() {
    // Anything but "top-down" meant bottom-up
    for (String query :
        List.of(
            "events/x | flamegraph(direction=top-downzz)",
            "events/x | stackprofile(direction=bottom-upzz, buckets=20)")) {
      var e = assertThrows(IllegalArgumentException.class, () -> JfrPathParser.parse(query));
      assertTrue(e.getMessage().contains("direction="), query + ": " + e.getMessage());
    }
  }
}
