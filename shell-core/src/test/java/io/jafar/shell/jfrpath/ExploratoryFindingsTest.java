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
    return bothRoutes("events/test.Event", pipeline);
  }

  /** {@code <base><pipeline>} streamed and on rows; asserts they agree. */
  private static List<Map<String, Object>> bothRoutes(String base, String pipeline)
      throws Exception {
    List<Map<String, Object>> streamed = run(base + pipeline);
    List<Map<String, Object>> rows = run(base + " | head(1000000000)" + pipeline);
    assertEquals(streamed, rows, base + pipeline + ": streamed vs. on rows");
    // Map.equals ignores the order of the columns, which the shells print
    assertEquals(columns(streamed), columns(rows), base + pipeline + ": column order");
    return streamed;
  }

  private static List<List<String>> columns(List<Map<String, Object>> rows) {
    return rows.stream().map(r -> List.copyOf(r.keySet())).toList();
  }

  // --- a result row's columns come in the documented order on both routes ---

  @Test
  void groupByAndQuantilesPrintTheirColumnsInTheDocumentedOrder() throws Exception {
    // the streamed route built both rows in a HashMap: count before key, p90 before count
    assertEquals(
        List.of(List.of("key", "count")),
        columns(bothRoutes(" | groupBy(t/javaName)")).subList(0, 1));
    assertEquals(
        List.of(List.of("key", "sum")),
        columns(bothRoutes(" | groupBy(name, agg=sum, value=n)")).subList(0, 1));
    assertEquals(
        List.of(List.of("count", "p50", "p90", "p99")),
        columns(bothRoutes(" | quantiles(0.5, 0.9, 0.99, path=n)")));
  }

  @Test
  void statsAndSumPrintTheirColumnsInTheDocumentedOrder() throws Exception {
    // both built their rows in a HashMap: min, avg, max, count, stddev and count, sum
    assertEquals(
        List.of(List.of("min", "max", "avg", "stddev", "count")),
        columns(bothRoutes(" | stats(n)")));
    assertEquals(List.of(List.of("sum", "count")), columns(bothRoutes(" | sum(n)")));
  }

  @Test
  void sketchPrintsItsColumnsInTheDocumentedOrder() throws Exception {
    // both routes merged stats and quantiles into a HashMap: p99, min, avg, max, p90, count, ...
    List<Map<String, Object>> out = bothRoutes(" | sketch(n)");
    assertEquals(
        List.of(List.of("min", "max", "avg", "stddev", "p50", "p90", "p99", "count")),
        columns(out));
    assertEquals(4L, out.get(0).get("count"));
    assertEquals(-3.0, out.get(0).get("min"));
  }

  // --- a projected path's first operator works on its 'value' rows, as on rows ---

  @Test
  void groupByOnAProjectedPathGroupsItsValues() throws Exception {
    // It grouped whole events: "key 'value' matched nothing"
    List<Map<String, Object>> out = bothRoutes("events/test.Event/n", " | groupBy(value)");
    assertEquals(3, out.size(), out.toString()); // -1 (twice), -2, -3
    // t is a one-field map, which the projection collapses to its value, as for string constants
    out = bothRoutes("events/test.Event/t", " | groupBy(value)");
    assertEquals(2, out.size(), out.toString());
  }

  @Test
  void sortByTopAndSelectOnAProjectedPathSeeItsValues() throws Exception {
    // sortBy: "field 'value' not found"; top: "Use evaluate(...) for aggregation pipelines";
    // select(value): null
    assertEquals(
        List.of(-1L, -1L),
        bothRoutes("events/test.Event/n", " | sortBy(value) | head(2)").stream()
            .map(r -> r.get("value"))
            .toList());
    assertEquals(
        List.of(-3L),
        bothRoutes("events/test.Event/n", " | top(1, by=value, asc=true)").stream()
            .map(r -> r.get("value"))
            .toList());
    assertEquals(
        List.of(-1L, -2L, -3L, -1L),
        bothRoutes("events/test.Event/n", " | select(value)").stream()
            .map(r -> r.get("value"))
            .toList());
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

  // --- release review of 0.32.0: string constants, and aggregates behind a value transform ---

  /** Three events: state = {name: ...} (a string constant), text, duration, and a dotted field. */
  private static List<Map<String, Object>> constants(String pipeline) throws Exception {
    List<List<Map<String, Object>>> routes = new java.util.ArrayList<>();
    for (String head : List.of("", " | head(1000000000)")) {
      JFRSession session = Mockito.mock(JFRSession.class);
      when(session.getRecordingPath()).thenReturn(Path.of("/tmp/x.jfr"));
      JfrPathEvaluator.EventSource src =
          (rec, consumer) -> {
            String[] states = {"RUNNABLE", "SLEEPING", "RUNNABLE"};
            for (int i = 0; i < states.length; i++) {
              Map<String, Object> event = new LinkedHashMap<>();
              event.put("duration", 1000L * (i + 1));
              event.put("state", Map.of("name", states[i]));
              event.put("text", "ab".repeat(i + 1));
              event.put("n", -1L - i);
              event.put("dd.op", "op" + i);
              consumer.accept(new JfrPathEvaluator.Event("test.Event", event));
            }
          };
      String query =
          pipeline.startsWith("[") || pipeline.startsWith("/")
              ? "events/test.Event" + pipeline + head
              : "events/test.Event" + head + pipeline;
      routes.add(new JfrPathEvaluator(src).evaluate(session, JfrPathParser.parse(query)));
    }
    assertEquals(routes.get(0), routes.get(1), pipeline + ": streamed vs. on rows");
    return routes.get(0);
  }

  @Test
  void textFunctionsReadAStringConstantAsItsString() throws Exception {
    // they read the map's text, {name=RUNNABLE}: matches() matched nothing, startsWith() neither
    assertEquals(2, constants("[matches(state, \"R.*\")]").size());
    assertEquals(2, constants("[startsWith(state, \"RUN\")]").size());
    assertEquals(1, constants("[endsWith(state, \"PING\")]").size());
    assertEquals(0, constants("[contains(state, \"name\")]").size());
    assertEquals(3, constants("[len(state) = 8]").size());
    assertEquals(
        8, constants(" | select(length(state) as l) | head(1)").get(0).get("l"), "length()");
    assertEquals(8, constants(" | len(state) | head(1)").get(0).get("len"), "| len()");
  }

  @Test
  void anAggregateBehindAValueTransformReadsItsColumn() throws Exception {
    // the transform keeps the event's fields, and sum() took the first number: 6000, of duration
    assertEquals(List.of(Map.of("sum", 12.0, "count", 3L)), constants(" | len(text) | sum()"));
    assertEquals(List.of(Map.of("sum", 6.0, "count", 3L)), constants(" | abs(n) | sum()"));
    assertEquals(6.0, constants(" | len(text) | stats()").get(0).get("max"));
    assertEquals(6.0, constants(" | len(text) | quantiles(1.0)").get(0).get("p100"));
    assertEquals(
        List.of(Map.of("sum", 6.0, "count", 1L)),
        constants(" | len(text) | filter(len > 4) | sum()"));
    // named, any column stays reachable
    assertEquals(
        List.of(Map.of("sum", 6000.0, "count", 3L)), constants(" | len(text) | sum(duration)"));
  }

  @Test
  void valueNamesTheTransformedColumn() throws Exception {
    // it named no column: distinct(value) kept one row of all
    assertEquals(2, constants(" | lowercase(state) | distinct(value)").size());
    assertEquals(2, constants(" | lowercase(state) | groupBy(value)").size());
    assertEquals(
        6, constants(" | len(text) | top(1, by=value)").get(0).get("len"), "the longest text");
  }

  @Test
  void aTransformOfAMissingFieldGivesNoLength() throws Exception {
    // on rows it was 0
    assertEquals(null, constants(" | len(nosuch) | select(len) | head(1)").get(0).get("len"));
  }

  @Test
  void backticksNameAProjectedField() throws Exception {
    // the backticks were part of the name, and nothing was found
    assertEquals(
        List.of("op0", "op1", "op2"),
        constants("/`dd.op` | select(value)").stream().map(r -> r.get("value")).toList());
  }

  @Test
  void distinctOfANestedPathReadsThroughAnArray() throws Exception {
    // events/x | distinct(stackTrace/frames[0]/lineNumber) kept one row; groupBy found every value
    List<Map<String, Object>> rows = new java.util.ArrayList<>();
    for (int line : new int[] {7, 9, 7}) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("st", Map.of("frames", new Object[] {Map.of("line", line, "x", 1)}));
      rows.add(row);
    }
    var ops = JfrPathParser.parse("events/x | distinct(st/frames[0]/line)").pipeline;
    assertEquals(2, new JfrPathEvaluator().applyToRows(rows, ops).size());
  }
}
