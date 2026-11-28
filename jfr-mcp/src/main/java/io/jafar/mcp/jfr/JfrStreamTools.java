package io.jafar.mcp.jfr;

import io.jafar.mcp.config.McpServerConfig;
import io.jafar.mcp.result.McpResultFactory;
import io.jafar.mcp.result.ResultLimiter;
import io.jafar.mcp.session.LiveStreamRegistry;
import io.jafar.shell.jfrpath.JfrPath;
import io.jafar.shell.live.JmxTarget;
import io.jafar.shell.live.LiveQuery;
import io.jafar.shell.live.LiveStreamView;
import io.jafar.shell.live.LiveStreams;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import jdk.jfr.consumer.RecordedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Buffered pull access to a running JVM's JFR events (#186): {@code jfr_stream_open}, {@code
 * jfr_stream_next}, {@code jfr_stream_close}. MCP has no server push for tool results, so a client
 * reads a live stream by calling {@code jfr_stream_next} repeatedly; between calls the session
 * keeps the newest 1024 events and counts the rest as dropped. The filter is a tail filter, with
 * jfr-shell's {@code tail} semantics: per-event operators return events, a row-set operator
 * aggregates every matching event since the open.
 */
public final class JfrStreamTools {

  private static final Logger LOG = LoggerFactory.getLogger(JfrStreamTools.class);

  /** The environment variable the JMX password is read from (as jfr-shell's). */
  public static final String JMX_PASSWORD_ENV = "JFRSHELL_JMX_PASSWORD";

  static final int DEFAULT_MAX_EVENTS = 100;
  static final int MAX_EVENTS = 1000;
  static final int DEFAULT_WAIT_MS = 1000;
  static final int MAX_WAIT_MS = 30_000;

  /** Result rows {@code jfr_stream_next} and {@code jfr_stream_close} return by default. */
  static final int DEFAULT_RESULT_ROWS = 100;

  /** The live session's queue: what a call takes in at most once its wait is over. */
  static final int QUEUE_CAPACITY = 1024;

  /** Events an aggregating stream takes in between heap checks, as jfr-shell's {@code tail}. */
  static final int HEAP_CHECK_EVERY = 64;

  /** Rows an aggregating stream keeps at most, as jfr-shell's {@code tail --max-rows} default. */
  static final int MAX_ROWS = Integer.getInteger("mcp.jfr.stream.max-rows", 100_000);

  private final LiveStreamRegistry registry;
  private final McpResultFactory resultFactory;
  private final LiveStreams liveStreams;
  private final Function<String, String> env;
  private final java.util.function.BooleanSupplier heapNearlyFull;

  public JfrStreamTools(
      LiveStreamRegistry registry,
      McpResultFactory resultFactory,
      LiveStreams liveStreams,
      Function<String, String> env) {
    this(registry, resultFactory, liveStreams, env, LiveQuery::heapNearlyFull);
  }

  /** As the other constructor, with the heap check an aggregating stream ends on (for tests). */
  public JfrStreamTools(
      LiveStreamRegistry registry,
      McpResultFactory resultFactory,
      LiveStreams liveStreams,
      Function<String, String> env,
      java.util.function.BooleanSupplier heapNearlyFull) {
    this.registry = registry;
    this.resultFactory = resultFactory;
    this.liveStreams = liveStreams;
    this.env = env;
    this.heapNearlyFull = heapNearlyFull;
  }

  private static Tool buildTool(String name, String description, String schema) {
    return Tool.builder()
        .name(name)
        .description(description)
        .inputSchema(McpJsonDefaults.getMapper(), schema)
        .build();
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // jfr_stream_open
  // ─────────────────────────────────────────────────────────────────────────────

  public McpServerFeatures.SyncToolSpecification createJfrStreamOpenTool() {
    String schema =
        """
        {
          "type": "object",
          "properties": {
            "pid": {
              "type": "integer",
              "description": "PID of a JVM on the server's machine; it needs a disk-backed recording (-XX:StartFlightRecording=disk=true)"
            },
            "repository": {
              "type": "string",
              "description": "With pid: the target's JFR repository directory, when discovery cannot find it"
            },
            "jmx": {
              "type": "string",
              "description": "host:port of a JVM's JMX agent (its -Dcom.sun.management.jmxremote.port), instead of pid"
            },
            "user": {
              "type": "string",
              "description": "With jmx: the JMX user; the password is read from the server's JFRSHELL_JMX_PASSWORD"
            },
            "filter": {
              "type": "string",
              "description": "Tail filter, e.g. 'events/jdk.ExecutionSample' or 'events/jdk.FileRead | filter(bytesRead > 0)'. With a row-set operator (count(), groupBy(...), top(...), stats(...)) the stream aggregates every matching event instead. Omit for every event."
            }
          }
        }
        """;
    return new McpServerFeatures.SyncToolSpecification(
        buildTool(
            "jfr_stream_open",
            "Opens a live stream of a RUNNING JVM's JFR events: by pid on this machine, or over"
                + " JMX (jmx: host:port). Returns a streamId; read with jfr_stream_next, end with"
                + " jfr_stream_close. Events are buffered between reads (newest 1024 kept), not"
                + " pushed. For a .jfr file use jfr_open.",
            schema),
        (exchange, args) -> handleOpen(args.arguments()));
  }

  public CallToolResult handleOpen(Map<String, Object> args) {
    Integer pid = args.get("pid") instanceof Number n ? n.intValue() : null;
    String jmx = args.get("jmx") instanceof String j && !j.isBlank() ? j.trim() : null;
    String user = (String) args.get("user");
    String repository = (String) args.get("repository");
    String filterText = (String) args.get("filter");
    if ((pid == null) == (jmx == null)) {
      return resultFactory.error("Give exactly one of pid and jmx");
    }
    if (jmx != null && repository != null) {
      return resultFactory.error("repository is for a JVM on this machine (pid), not jmx");
    }
    if (pid != null && user != null) {
      return resultFactory.error("user applies to jmx");
    }
    if (pid != null && pid <= 0) {
      return resultFactory.error("pid must be positive");
    }
    JfrPath.Query filter = null;
    JmxTarget target = null;
    try {
      if (filterText != null && !filterText.isBlank()) {
        filter = LiveQuery.parseFilter(filterText.trim());
      } else {
        filterText = null;
      }
      if (jmx != null) {
        target = JmxTarget.parse(jmx);
      }
    } catch (IllegalArgumentException e) {
      // JmxTarget names jfr-shell's flag; here it is the jmx parameter
      return resultFactory.error(e.getMessage().replace("--jmx takes", "jmx takes"));
    }
    char[] password = null;
    if (user != null) {
      String fromEnv = env.apply(JMX_PASSWORD_ENV);
      if (fromEnv == null) {
        return resultFactory.error(
            "No password for JMX user '"
                + user
                + "': start the MCP server with "
                + JMX_PASSWORD_ENV
                + " set");
      }
      password = fromEnv.toCharArray();
    }
    try {
      registry.checkCapacity(); // before attaching: over JMX that starts a recording on the target
    } catch (IllegalStateException e) {
      return resultFactory.error(e.getMessage());
    }
    LiveStreamView session;
    String description;
    try {
      if (target != null) {
        session = liveStreams.attachJmx(target, user, password);
        description = "jmx " + target;
      } else {
        Path repo;
        if (repository != null) {
          repo = Path.of(repository);
          if (!Files.isDirectory(repo)) {
            return resultFactory.error("repository directory not found: " + repo);
          }
        } else {
          repo = liveStreams.findRepository(pid);
        }
        session = liveStreams.attach(pid, repo);
        description = "pid " + pid;
      }
    } catch (Exception e) {
      return resultFactory.error("Cannot open a live stream: " + e.getMessage());
    } catch (LinkageError e) {
      return resultFactory.error(
          "Cannot open a live stream: this Java runtime lacks a module it needs: " + e);
    } finally {
      if (password != null) {
        java.util.Arrays.fill(password, '\0');
      }
    }
    LiveQuery query = new LiveQuery(filter);
    LiveStreamRegistry.Stream stream;
    try {
      stream = registry.add(description, filterText, session, query);
    } catch (IllegalStateException e) {
      closeQuietly(session);
      return resultFactory.error(e.getMessage());
    }
    LOG.info("Opened live stream {} on {}", stream.id(), description);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("streamId", stream.id());
    result.put("target", description);
    result.put("pid", session.getStatistics().get("pid"));
    if (filterText != null) {
      result.put("filter", filterText);
    }
    result.put("aggregates", query.aggregating());
    result.put(
        "message",
        query.aggregating()
            ? "Stream open; each jfr_stream_next returns the aggregate over every matching event"
                + " since now"
            : "Stream open; jfr_stream_next returns the events that arrived since the last call");
    return resultFactory.success(result);
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // jfr_stream_next
  // ─────────────────────────────────────────────────────────────────────────────

  public McpServerFeatures.SyncToolSpecification createJfrStreamNextTool() {
    String schema =
        """
        {
          "type": "object",
          "properties": {
            "streamId": {
              "type": "integer",
              "description": "The streamId jfr_stream_open returned"
            },
            "maxEvents": {
              "type": "integer",
              "description": "At most this many events (default 100, at most 1000); not used by an aggregating stream"
            },
            "waitMs": {
              "type": "integer",
              "description": "How long to wait, in ms (default 1000, at most 30000). A per-event stream returns once it has events and nothing more is queued, or maxEvents, or after waitMs; an aggregating stream takes in events for this long (0: what is queued)"
            },
            "limit": {
              "type": "integer",
              "description": "An aggregating stream: at most this many result rows (default 100)"
            }
          },
          "required": ["streamId"]
        }
        """;
    return new McpServerFeatures.SyncToolSpecification(
        buildTool(
            "jfr_stream_next",
            "Reads a live stream opened by jfr_stream_open: the events that arrived since the"
                + " last call (up to maxEvents, waiting up to waitMs for the first), or, for an"
                + " aggregating filter, the aggregate over every matching event so far. Reports"
                + " dropped events and whether the stream ended (target exited or connection"
                + " lost).",
            schema),
        (exchange, args) -> handleNext(args.arguments()));
  }

  public CallToolResult handleNext(Map<String, Object> args) {
    if (!(args.get("streamId") instanceof Number id)) {
      return resultFactory.error("streamId is required");
    }
    int maxEvents = args.get("maxEvents") instanceof Number n ? n.intValue() : DEFAULT_MAX_EVENTS;
    int waitMs = args.get("waitMs") instanceof Number n ? n.intValue() : DEFAULT_WAIT_MS;
    int limit = args.get("limit") instanceof Number n ? n.intValue() : DEFAULT_RESULT_ROWS;
    if (limit <= 0) {
      return resultFactory.error("limit must be positive");
    }
    if (maxEvents <= 0 || maxEvents > MAX_EVENTS) {
      return resultFactory.error("maxEvents must be 1 to " + MAX_EVENTS);
    }
    if (waitMs < 0 || waitMs > MAX_WAIT_MS) {
      return resultFactory.error("waitMs must be 0 to " + MAX_WAIT_MS);
    }
    LiveStreamRegistry.Stream stream;
    try {
      stream = registry.get(id.intValue());
    } catch (IllegalArgumentException e) {
      return resultFactory.error(e.getMessage());
    }
    synchronized (stream) {
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("streamId", stream.id());
      try {
        if (stream.query().aggregating()) {
          takeIn(stream, waitMs);
          putAggregate(stream, result, limit);
        } else {
          List<Map<String, Object>> events = read(stream, maxEvents, waitMs);
          result.put("eventCount", events.size());
          result.put("events", events);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return resultFactory.error("Interrupted while reading the stream");
      }
      putCounters(stream, result);
      return resultFactory.success(result);
    }
  }

  /**
   * Per-event: up to {@code max} events. Returns once it has some and nothing more is queued, and
   * at the latest after {@code waitMs}: events the filter drops keep the queue busy, so the
   * deadline is checked after every poll.
   */
  private static List<Map<String, Object>> read(
      LiveStreamRegistry.Stream stream, int max, int waitMs) throws InterruptedException {
    List<Map<String, Object>> events = new ArrayList<>();
    long deadline = System.currentTimeMillis() + waitMs;
    int pastDeadline = 0;
    while (events.size() < max && stream.endReason() == null) {
      long left = deadline - System.currentTimeMillis();
      // Past the deadline only what is queued (events arrive in batches at each flush), and at
      // most the queue's worth: a busy target cannot hold the call
      if (left <= 0 && ++pastDeadline > QUEUE_CAPACITY) {
        break;
      }
      RecordedEvent raw = stream.session().pollEvent(events.isEmpty() ? Math.max(left, 0) : 0);
      if (raw == null) {
        noteEnd(stream);
        if (!events.isEmpty() || System.currentTimeMillis() >= deadline) {
          break;
        }
        continue;
      }
      LiveQuery.Taken taken = stream.query().offer(raw);
      if (taken != null) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", taken.typeName());
        event.putAll(taken.row());
        events.add(event);
      }
      if (events.isEmpty() && System.currentTimeMillis() >= deadline) {
        break; // only events the filter drops arrived
      }
    }
    return events;
  }

  /**
   * Aggregating: takes in the events that arrive within {@code waitMs}; past it, at most what was
   * queued (the session keeps 1024), so a busy target cannot hold the call.
   */
  private void takeIn(LiveStreamRegistry.Stream stream, int waitMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + waitMs;
    int pastDeadline = 0;
    while (stream.endReason() == null) {
      long left = deadline - System.currentTimeMillis();
      if (left <= 0 && ++pastDeadline > QUEUE_CAPACITY) {
        break;
      }
      RecordedEvent raw = stream.session().pollEvent(Math.max(left, 0));
      if (raw == null) {
        noteEnd(stream);
        if (System.currentTimeMillis() >= deadline) {
          break;
        }
        continue;
      }
      LiveQuery query = stream.query();
      if (query.offer(raw) == null) {
        continue;
      }
      if (query.rowCount() >= MAX_ROWS) {
        endStream(
            stream,
            "row cap reached: " + query.rowCount() + " rows kept (mcp.jfr.stream.max-rows)");
      } else if (query.taken() % HEAP_CHECK_EVERY == 0 && heapNearlyFull.getAsBoolean()) {
        endStream(
            stream,
            "heap nearly full: "
                + query.rowCount()
                + " rows kept; aggregate select(...)ed fields, or narrow the filter");
      }
    }
  }

  private static void endStream(LiveStreamRegistry.Stream stream, String reason) {
    stream.endReason(reason);
    closeQuietly(stream.session());
  }

  private static void closeQuietly(LiveStreamView session) {
    try {
      session.close();
    } catch (Exception e) {
      LOG.debug("Closing a live stream: {}", e.getMessage());
    }
  }

  private static void noteEnd(LiveStreamRegistry.Stream stream) {
    if (stream.closedBecause() != null) {
      stream.endReason(stream.closedBecause()); // a close ended it, not the target
      return;
    }
    LiveStreamView session = stream.session();
    String state = session.getStreamState();
    if (session.isClosed() || state.equals("closed") || state.startsWith("error")) {
      stream.endReason(state.startsWith("error") ? state : "target stream closed");
    }
  }

  private static void putAggregate(
      LiveStreamRegistry.Stream stream, Map<String, Object> result, int limit) {
    List<Map<String, Object>> rows;
    try {
      rows = new ArrayList<>(stream.query().aggregate());
    } catch (RuntimeException e) {
      result.put("aggregateError", String.valueOf(e.getMessage()));
      return;
    }
    int total = rows.size();
    ResultLimiter.truncate(rows, Math.min(limit, McpServerConfig.MAX_QUERY_ROWS));
    result.put("resultCount", total);
    if (rows.size() < total) {
      result.put("truncated", true);
      result.put(
          "message", "Result truncated to " + rows.size() + " of " + total + " rows; see limit");
    }
    result.put("result", rows);
  }

  private static void putCounters(LiveStreamRegistry.Stream stream, Map<String, Object> result) {
    LiveQuery query = stream.query();
    result.put(query.aggregating() ? "eventsAggregated" : "eventsShown", query.taken());
    if (query.aggregating()) {
      result.put("rowsKept", query.rowCount());
    }
    result.put("filtered", query.filtered());
    result.put("dropped", stream.session().getDroppedCount());
    result.put("ended", stream.endReason() != null);
    if (stream.endReason() != null) {
      result.put("endReason", stream.endReason());
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // jfr_stream_close
  // ─────────────────────────────────────────────────────────────────────────────

  public McpServerFeatures.SyncToolSpecification createJfrStreamCloseTool() {
    String schema =
        """
        {
          "type": "object",
          "properties": {
            "streamId": {
              "type": "integer",
              "description": "The streamId jfr_stream_open returned"
            },
            "limit": {
              "type": "integer",
              "description": "An aggregating stream: at most this many rows of the final result (default 100)"
            }
          },
          "required": ["streamId"]
        }
        """;
    return new McpServerFeatures.SyncToolSpecification(
        buildTool(
            "jfr_stream_close",
            "Closes a live stream opened by jfr_stream_open and detaches from the target. Returns"
                + " the final counts and, for an aggregating filter, the final aggregate.",
            schema),
        (exchange, args) -> handleClose(args.arguments()));
  }

  public CallToolResult handleClose(Map<String, Object> args) {
    if (!(args.get("streamId") instanceof Number id)) {
      return resultFactory.error("streamId is required");
    }
    int limit = args.get("limit") instanceof Number n ? n.intValue() : DEFAULT_RESULT_ROWS;
    if (limit <= 0) {
      return resultFactory.error("limit must be positive");
    }
    LiveStreamRegistry.Stream stream;
    try {
      stream = registry.close(id.intValue());
    } catch (IllegalArgumentException e) {
      return resultFactory.error(e.getMessage());
    }
    synchronized (stream) {
      stream.endReason("closed");
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("streamId", stream.id());
      result.put("closed", true);
      if (stream.query().aggregating()) {
        putAggregate(stream, result, limit);
      }
      putCounters(stream, result);
      return resultFactory.success(result);
    }
  }
}
