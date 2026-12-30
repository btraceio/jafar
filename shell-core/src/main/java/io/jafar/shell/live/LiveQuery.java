package io.jafar.shell.live;

import io.jafar.shell.jfrpath.JfrPath;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import io.jafar.shell.jfrpath.JfrPathParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;

/**
 * A tail filter applied to live events one at a time: the engine of jfr-shell's {@code tail} and of
 * jfr-mcp's {@code jfr_stream_*} tools (#185, #186). Not thread-safe: one consumer offers events.
 *
 * <p>Without a row-set operator each matching event becomes a row, returned by {@link #offer}. With
 * one ({@code count()}, {@code groupBy()}, {@code top()}, ...) the operators before it run on each
 * event and the rows are kept; {@link #aggregate} runs the rest over every row kept so far.
 */
public final class LiveQuery {

  /** An event {@link #offer} took: its type, start time and, when not aggregating, its row. */
  public record Taken(String typeName, long startNanos, Map<String, Object> row) {}

  private final JfrPath.Query filter;
  private final JfrPathEvaluator evaluator = new JfrPathEvaluator();
  private final List<JfrPath.PipelineOp> perEvent;
  private final List<JfrPath.PipelineOp> overRows;
  private final List<Map<String, Object>> rows = new ArrayList<>();
  private long taken;
  private long filtered;

  /**
   * Parses and checks a tail filter: parse errors, a root other than {@code events} and operators
   * that cannot run live (see {@link JfrPathEvaluator#requireLiveOps}) throw {@link
   * IllegalArgumentException} with the message to show, before any event is read.
   */
  public static JfrPath.Query parseFilter(String expr) {
    JfrPath.Query filter;
    try {
      filter = JfrPathParser.parse(expr);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("invalid tail filter: " + e.getMessage(), e);
    }
    if (filter.root != JfrPath.Root.EVENTS) {
      throw new IllegalArgumentException(
          "tail filters must use the events root (e.g. 'events/jdk.ExecutionSample')");
    }
    JfrPathEvaluator.requireLiveOps(filter);
    return filter;
  }

  /** Whether {@code filter} aggregates: it has an operator that needs rows, not one event. */
  public static boolean aggregates(JfrPath.Query filter) {
    return filter != null
        && filter.pipeline != null
        && JfrPathEvaluator.firstRowSetOp(filter.pipeline) < filter.pipeline.size();
  }

  /**
   * Share of the maximum heap above which an aggregating stream stops taking events in: the kept
   * events are fully decoded, tens of KB each with a stack trace, so a row cap alone can allow more
   * than the heap holds.
   */
  public static final double HEAP_LIMIT = 0.8;

  private static volatile long lastHeapGc;

  /**
   * Whether more than {@link #HEAP_LIMIT} of the maximum heap is live. Used memory counts garbage
   * not yet collected, so it can be over the limit with half the heap live: only then is a
   * collection asked for (at most every two seconds; a no-op under {@code -XX:+DisableExplicitGC},
   * and the check is then over used memory), and the heap measured again.
   */
  public static boolean heapNearlyFull() {
    Runtime rt = Runtime.getRuntime();
    double limit = HEAP_LIMIT * rt.maxMemory();
    if (rt.totalMemory() - rt.freeMemory() <= limit) {
      return false;
    }
    long now = System.currentTimeMillis();
    if (now - lastHeapGc < 2_000) {
      return false; // measured after a collection moments ago: check again later
    }
    lastHeapGc = now;
    System.gc();
    return rt.totalMemory() - rt.freeMemory() > limit;
  }

  /**
   * @param filter a {@link #parseFilter parsed} filter, or null for every event
   */
  public LiveQuery(JfrPath.Query filter) {
    this.filter = filter;
    List<JfrPath.PipelineOp> pipeline =
        filter == null || filter.pipeline == null ? List.of() : filter.pipeline;
    if (aggregates(filter)) {
      int split = JfrPathEvaluator.firstRowSetOp(pipeline);
      perEvent = pipeline.subList(0, split);
      overRows = pipeline.subList(split, pipeline.size());
    } else {
      perEvent = pipeline;
      overRows = List.of();
    }
  }

  public boolean aggregating() {
    return !overRows.isEmpty();
  }

  /**
   * Applies the filter to one event.
   *
   * @return null when the event does not match (counted in {@link #filtered()}); else the event,
   *     with its row when not aggregating (an aggregating query keeps the rows instead)
   * @throws io.jafar.shell.jfrpath.UnsupportedPipelineOperationException when a per-event operator
   *     cannot run on an event (not reachable for a {@link #parseFilter parsed} filter)
   */
  public Taken offer(RecordedEvent raw) {
    String typeName = raw.getEventType().getName();
    // Type membership before decoding: an event whose type cannot match costs no decode
    if (filter != null && !JfrPathEvaluator.matchesType(filter, typeName)) {
      filtered++;
      return null;
    }
    Map<String, Object> map = LiveEventDecoder.decode(raw);
    // The start time is read BEFORE the pipeline runs: a transform may drop or rewrite the
    // startTime key, but the event's own time is what a table line shows
    long startNanos =
        map.get(LiveEventDecoder.START_TIME_KEY) instanceof Long l
            ? l
            : raw.getStartTime().getEpochSecond() * 1_000_000_000L + raw.getStartTime().getNano();
    if (filter != null && !evaluator.matchesEvent(filter, typeName, map)) {
      filtered++;
      return null;
    }
    if (aggregating()) {
      // A projection (events/T/field) makes rows of the values, as a file query does; the
      // per-event operators then run on each row
      int kept = 0;
      for (Map<String, Object> row : JfrPathEvaluator.projectEvent(filter, map)) {
        Map<String, Object> transformed = evaluator.applyEventOps(perEvent, row);
        if (transformed != null) {
          rows.add(transformed);
          kept++;
        }
      }
      if (kept == 0) {
        filtered++;
        return null;
      }
      taken++;
      return new Taken(typeName, startNanos, null);
    }
    if (filter != null) {
      Map<String, Object> transformed = evaluator.applyEventOps(perEvent, map);
      if (transformed == null) {
        filtered++;
        return null;
      }
      map = transformed;
    }
    taken++;
    return new Taken(typeName, startNanos, map);
  }

  /** Events taken: shown, or taken into the aggregation. */
  public long taken() {
    return taken;
  }

  /** Events that did not match. */
  public long filtered() {
    return filtered;
  }

  /** Rows kept for the aggregation. */
  public int rowCount() {
    return rows.size();
  }

  /**
   * The row-set operators over every row kept so far.
   *
   * @throws RuntimeException when an operator fails on these rows (a field it names is missing,
   *     ...)
   */
  public List<Map<String, Object>> aggregate() {
    return evaluator.applyToRows(rows, overRows, perEvent);
  }
}
