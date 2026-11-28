package io.jafar.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.mcp.jfr.JfrStreamTools;
import io.jafar.mcp.result.McpResultFactory;
import io.jafar.mcp.session.LiveStreamRegistry;
import io.jafar.shell.core.RequestScope;
import io.jafar.shell.live.DefaultLiveStreams;
import io.jafar.shell.live.JmxTarget;
import io.jafar.shell.live.JvmProcess;
import io.jafar.shell.live.LiveJfrSession;
import io.jafar.shell.live.LiveStreamView;
import io.jafar.shell.live.LiveStreams;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import jdk.jfr.consumer.EventStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code jfr_stream_open} / {@code jfr_stream_next} / {@code jfr_stream_close} (#186). A fake
 * {@link LiveStreams} replays a recording of 300 {@code test.StreamProbe} events (group g0, g1, g2
 * in turn) as a live session that ends at its last event, as a target that exits.
 */
class JfrStreamToolsTest {

  @jdk.jfr.Name("test.StreamProbe")
  static class StreamProbe extends jdk.jfr.Event {
    int seq;
    String group;
  }

  static Path recording;

  @BeforeAll
  static void record() throws Exception {
    recording = Files.createTempFile("stream-tools", ".jfr");
    try (jdk.jfr.Recording r = new jdk.jfr.Recording()) {
      r.setToDisk(true);
      r.setDestination(recording);
      r.start();
      for (int i = 0; i < 300; i++) {
        StreamProbe e = new StreamProbe();
        e.seq = i;
        e.group = "g" + (i % 3);
        e.commit();
      }
      r.stop();
    }
    recording.toFile().deleteOnExit();
  }

  private final List<LiveStreamView> opened = new ArrayList<>();
  private final AtomicReference<String> jmxSeen = new AtomicReference<>();
  private final Map<String, String> env = new HashMap<>();
  private LiveStreamRegistry registry;
  private JfrStreamTools tools;

  @BeforeEach
  void setUp() {
    RequestScope.clear();
    registry = new LiveStreamRegistry();
    LiveStreams fake =
        new LiveStreams() {
          @Override
          public List<JvmProcess> listLocalJvm() {
            return List.of();
          }

          @Override
          public Path findRepository(int pid) throws IOException {
            if (pid == 4242) {
              return recording;
            }
            throw new IOException("No JFR event repository found for PID " + pid);
          }

          @Override
          public LiveStreamView attach(int pid, Path repository) throws IOException {
            return replay(pid);
          }

          @Override
          public LiveStreamView attachJmx(JmxTarget target, String user, char[] password)
              throws IOException {
            jmxSeen.set(
                target + " " + user + " " + (password == null ? null : new String(password)));
            return replay(77);
          }

          @Override
          public Path searchedBase() {
            return Path.of("/fake");
          }
        };
    tools = new JfrStreamTools(registry, new McpResultFactory(), fake, env::get);
  }

  private LiveStreamView replay(int pid) throws IOException {
    LiveJfrSession session = new LiveJfrSession(pid, recording, "jfr-live", EventStream::openFile);
    session.start();
    opened.add(session);
    return session;
  }

  @AfterEach
  void tearDown() throws Exception {
    RequestScope.clear();
    registry.shutdown();
    for (LiveStreamView s : opened) {
      s.close();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> data(CallToolResult result) {
    return (Map<String, Object>) assertInstanceOf(Map.class, result.structuredContent());
  }

  private static String error(CallToolResult result) {
    assertTrue(result.isError(), () -> "expected an error: " + result.structuredContent());
    return (String) data(result).get("error");
  }

  private int open(Map<String, Object> args) {
    CallToolResult result = tools.handleOpen(args);
    assertFalse(result.isError(), () -> String.valueOf(result.structuredContent()));
    return ((Number) data(result).get("streamId")).intValue();
  }

  @Test
  void openRefusesBadArguments() {
    assertEquals("Give exactly one of pid and jmx", error(tools.handleOpen(Map.of())));
    assertEquals(
        "Give exactly one of pid and jmx", error(tools.handleOpen(Map.of("pid", 1, "jmx", "h:1"))));
    assertEquals(
        "repository is for a JVM on this machine (pid), not jmx",
        error(tools.handleOpen(Map.of("jmx", "h:1", "repository", "/tmp"))));
    assertEquals("user applies to jmx", error(tools.handleOpen(Map.of("pid", 1, "user", "ops"))));
    assertTrue(error(tools.handleOpen(Map.of("jmx", "nohost"))).startsWith("jmx takes host:port"));
    // a blank jmx is no jmx
    assertEquals(
        "Cannot open a live stream: No JFR event repository found for PID 5",
        error(tools.handleOpen(Map.of("pid", 5, "jmx", " "))));
    assertEquals(
        "tail filters must use the events root (e.g. 'events/jdk.ExecutionSample')",
        error(tools.handleOpen(Map.of("pid", 4242, "filter", "metadata/jdk.X"))));
    assertEquals(
        "No password for JMX user 'ops': start the MCP server with JFRSHELL_JMX_PASSWORD set",
        error(tools.handleOpen(Map.of("jmx", "h:1", "user", "ops"))));
    assertEquals(
        "Cannot open a live stream: No JFR event repository found for PID 5",
        error(tools.handleOpen(Map.of("pid", 5))));
    assertEquals(0, registry.size());
  }

  @Test
  void perEventStreamReadsInPagesUntilTheTargetEnds() {
    Map<String, Object> opened =
        data(tools.handleOpen(Map.of("pid", 4242, "filter", "events/test.StreamProbe")));
    assertEquals("pid 4242", opened.get("target"));
    assertEquals(false, opened.get("aggregates"));
    int id = ((Number) opened.get("streamId")).intValue();

    Map<String, Object> first = data(tools.handleNext(Map.of("streamId", id, "maxEvents", 50)));
    assertEquals(50, first.get("eventCount"));
    List<?> events = (List<?>) first.get("events");
    Map<?, ?> e0 = (Map<?, ?>) events.get(0);
    assertEquals("test.StreamProbe", e0.get("type"));
    assertEquals(0, ((Number) e0.get("seq")).intValue());
    assertEquals("g0", e0.get("group"));
    assertEquals(50L, ((Number) first.get("eventsShown")).longValue());

    int seen = 50;
    Map<String, Object> page = first;
    while (!(Boolean) page.get("ended")) {
      page = data(tools.handleNext(Map.of("streamId", id, "maxEvents", 1000, "waitMs", 2000)));
      List<?> more = (List<?>) page.get("events");
      if (!more.isEmpty()) {
        assertEquals(seen, ((Number) ((Map<?, ?>) more.get(0)).get("seq")).intValue());
      }
      seen += more.size();
    }
    assertEquals(300, seen);
    assertEquals("target stream closed", page.get("endReason"));
    assertEquals(0L, ((Number) page.get("dropped")).longValue());

    Map<String, Object> closed = data(tools.handleClose(Map.of("streamId", id)));
    assertEquals(true, closed.get("closed"));
    assertEquals(300L, ((Number) closed.get("eventsShown")).longValue());
    assertEquals(0, registry.size());
    assertTrue(error(tools.handleNext(Map.of("streamId", id))).startsWith("No live stream " + id));
  }

  @Test
  void aggregatingStreamReturnsTheAggregateSoFarAndAtClose() {
    int id = open(Map.of("pid", 4242, "filter", "events/test.StreamProbe | groupBy(group)"));
    Map<String, Object> page;
    do {
      page = data(tools.handleNext(Map.of("streamId", id, "waitMs", 1000)));
    } while (!(Boolean) page.get("ended"));
    assertEquals(300L, ((Number) page.get("eventsAggregated")).longValue());
    assertEquals(300, ((Number) page.get("rowsKept")).intValue());
    List<?> result = (List<?>) page.get("result");
    assertEquals(3, result.size());
    for (Object row : result) {
      assertEquals(100, ((Number) ((Map<?, ?>) row).get("count")).intValue(), row.toString());
    }
    Map<String, Object> closed = data(tools.handleClose(Map.of("streamId", id)));
    assertEquals(3, ((List<?>) closed.get("result")).size());
    assertEquals(300L, ((Number) closed.get("eventsAggregated")).longValue());
  }

  @Test
  void filterAndProjectionWorkAsInTail() {
    int id =
        open(
            Map.of(
                "pid",
                4242,
                "filter",
                "events/test.StreamProbe[group = 'g1'] | select(seq) | stats(seq)"));
    Map<String, Object> page;
    do {
      page = data(tools.handleNext(Map.of("streamId", id, "waitMs", 1000)));
    } while (!(Boolean) page.get("ended"));
    assertEquals(100L, ((Number) page.get("eventsAggregated")).longValue());
    assertEquals(200L, ((Number) page.get("filtered")).longValue());
    Map<?, ?> stats = (Map<?, ?>) ((List<?>) page.get("result")).get(0);
    assertEquals(100, ((Number) stats.get("count")).intValue(), stats.toString());
  }

  @Test
  void jmxPasswordComesFromTheServersEnvironment() {
    env.put("JFRSHELL_JMX_PASSWORD", "s3cret");
    int id = open(Map.of("jmx", "prod.example:9091", "user", "ops"));
    assertEquals("prod.example:9091 ops s3cret", jmxSeen.get());
    Map<String, Object> page = data(tools.handleNext(Map.of("streamId", id, "maxEvents", 1)));
    assertEquals(1, page.get("eventCount"));
  }

  @Test
  void anotherClientCannotReadOrCloseAStreamAndADepartedClientsStreamsClose() {
    RequestScope.set("A");
    int id = open(Map.of("pid", 4242));
    RequestScope.set("B");
    assertTrue(error(tools.handleNext(Map.of("streamId", id))).startsWith("No live stream " + id));
    assertTrue(error(tools.handleClose(Map.of("streamId", id))).startsWith("No live stream " + id));
    RequestScope.set("A");
    assertEquals(
        1, data(tools.handleNext(Map.of("streamId", id, "maxEvents", 1))).get("eventCount"));
    LiveStreamView session = opened.get(0);
    registry.retainScopes(Set.of("B"));
    assertEquals(0, registry.size());
    assertTrue(session.isClosed(), "a departed client's stream is closed");
  }

  @Test
  void eachClientHasItsOwnCapCheckedBeforeAttaching() {
    RequestScope.set("A");
    for (int i = 0; i < LiveStreamRegistry.MAX_OPEN_PER_CLIENT; i++) {
      open(Map.of("pid", 4242));
    }
    int attached = opened.size();
    assertEquals(
        LiveStreamRegistry.MAX_OPEN_PER_CLIENT
            + " live streams are open (the most for one client); close one with jfr_stream_close"
            + " first, an ended one included",
        error(tools.handleOpen(Map.of("pid", 4242))));
    assertEquals(attached, opened.size(), "refused before attaching to the target");
    RequestScope.set("B");
    open(Map.of("pid", 4242)); // another client is not blocked by A's streams
  }

  /** A live session that never ends, over this JVM's own events (as a busy target). */
  private LiveStreamView ownJvm() {
    jdk.jfr.consumer.RecordingStream rs = new jdk.jfr.consumer.RecordingStream();
    rs.enable(StreamProbe.class);
    LiveJfrSession session = LiveJfrSession.remote(1, new JmxTarget("self", 1), () -> {}, rs);
    session.start();
    opened.add(session);
    return session;
  }

  private JfrStreamTools toolsOver(
      LiveStreamView session, java.util.function.BooleanSupplier heap) {
    LiveStreams one =
        new LiveStreams() {
          @Override
          public List<JvmProcess> listLocalJvm() {
            return List.of();
          }

          @Override
          public Path findRepository(int pid) {
            return recording;
          }

          @Override
          public LiveStreamView attach(int pid, Path repository) {
            return session;
          }

          @Override
          public LiveStreamView attachJmx(JmxTarget target, String user, char[] password) {
            return session;
          }

          @Override
          public Path searchedBase() {
            return Path.of("/fake");
          }
        };
    return new JfrStreamTools(registry, new McpResultFactory(), one, env::get, heap);
  }

  private static Thread committer(String group, java.util.concurrent.atomic.AtomicBoolean stop) {
    Thread t =
        new Thread(
            () -> {
              while (!stop.get()) {
                StreamProbe e = new StreamProbe();
                e.group = group;
                e.commit();
                try {
                  Thread.sleep(1);
                } catch (InterruptedException ex) {
                  return;
                }
              }
            });
    t.setDaemon(true);
    t.start();
    return t;
  }

  /** A session whose queue never empties: every poll returns {@code event} at once. */
  private static LiveStreamView neverEmpty(jdk.jfr.consumer.RecordedEvent event) {
    return new LiveStreamView() {
      private volatile boolean closed;

      @Override
      public jdk.jfr.consumer.RecordedEvent pollEvent(long timeoutMillis) {
        return closed ? null : event;
      }

      @Override
      public String getStreamState() {
        return closed ? "closed" : "running";
      }

      @Override
      public long getDroppedCount() {
        return 0;
      }

      @Override
      public String getType() {
        return "jfr-live";
      }

      @Override
      public Path getFilePath() {
        return Path.of("live-busy");
      }

      @Override
      public boolean isClosed() {
        return closed;
      }

      @Override
      public Set<String> getAvailableTypes() {
        return Set.of();
      }

      @Override
      public Map<String, Object> getStatistics() {
        return Map.of("pid", 1);
      }

      @Override
      public void close() {
        closed = true;
      }
    };
  }

  @Test
  @org.junit.jupiter.api.Timeout(30)
  void nextReturnsByWaitMsWhileOnlyNonMatchingEventsArrive() throws Exception {
    jdk.jfr.consumer.RecordedEvent g0;
    try (jdk.jfr.consumer.RecordingFile f = new jdk.jfr.consumer.RecordingFile(recording)) {
      jdk.jfr.consumer.RecordedEvent e;
      do {
        e = f.readEvent();
      } while (!e.getEventType().getName().equals("test.StreamProbe"));
      g0 = e;
    }
    JfrStreamTools busy = toolsOver(neverEmpty(g0), () -> false);
    int none =
        ((Number)
                data(busy.handleOpen(
                        Map.of("pid", 1, "filter", "events/test.StreamProbe[group = 'never']")))
                    .get("streamId"))
            .intValue();
    long t0 = System.currentTimeMillis();
    Map<String, Object> page = data(busy.handleNext(Map.of("streamId", none, "waitMs", 500)));
    long took = System.currentTimeMillis() - t0;
    assertEquals(0, page.get("eventCount"));
    assertTrue(((Number) page.get("filtered")).longValue() > 0, page.toString());
    assertTrue(took < 2_000, "returned by waitMs while events kept arriving: " + took + " ms");

    // matching events that keep coming: maxEvents or waitMs, whichever is first
    int all =
        ((Number)
                data(busy.handleOpen(Map.of("pid", 1, "filter", "events/test.StreamProbe")))
                    .get("streamId"))
            .intValue();
    page = data(busy.handleNext(Map.of("streamId", all, "maxEvents", 1000, "waitMs", 300)));
    assertTrue(((Number) page.get("eventCount")).intValue() > 0, page.toString());
  }

  @Test
  void pastTheWaitAPerEventNextStillTakesWhatIsQueued() throws Exception {
    int id = open(Map.of("pid", 4242, "filter", "events/test.StreamProbe"));
    Thread.sleep(1_000); // the replay has queued its events, as a target's flush does
    Map<String, Object> page =
        data(tools.handleNext(Map.of("streamId", id, "maxEvents", 50, "waitMs", 0)));
    assertEquals(50, page.get("eventCount"), page.toString());
  }

  @Test
  void aggregatingNextWithNoWaitTakesInWhatIsQueued() throws Exception {
    int id = open(Map.of("pid", 4242, "filter", "events/test.StreamProbe | count()"));
    Thread.sleep(1_000); // the replay has queued its 300 events
    Map<String, Object> page = data(tools.handleNext(Map.of("streamId", id, "waitMs", 0)));
    assertEquals(300L, ((Number) page.get("eventsAggregated")).longValue(), page.toString());
  }

  @Test
  void theAggregateIsCutToLimitRows() {
    int id = open(Map.of("pid", 4242, "filter", "events/test.StreamProbe | groupBy(seq)"));
    Map<String, Object> page;
    do {
      page = data(tools.handleNext(Map.of("streamId", id, "waitMs", 1000)));
    } while (!(Boolean) page.get("ended"));
    assertEquals(100, ((List<?>) page.get("result")).size());
    assertEquals(300, page.get("resultCount"));
    assertEquals(true, page.get("truncated"));
    Map<String, Object> closed = data(tools.handleClose(Map.of("streamId", id, "limit", 7)));
    assertEquals(7, ((List<?>) closed.get("result")).size());
  }

  @Test
  void aNearlyFullHeapEndsAnAggregatingStream() {
    JfrStreamTools full =
        new JfrStreamTools(
            registry,
            new McpResultFactory(),
            new LiveStreams() {
              @Override
              public List<JvmProcess> listLocalJvm() {
                return List.of();
              }

              @Override
              public Path findRepository(int pid) {
                return recording;
              }

              @Override
              public LiveStreamView attach(int pid, Path repository) throws IOException {
                return replay(pid);
              }

              @Override
              public LiveStreamView attachJmx(JmxTarget t, String u, char[] p) {
                throw new UnsupportedOperationException();
              }

              @Override
              public Path searchedBase() {
                return Path.of("/fake");
              }
            },
            env::get,
            () -> true);
    CallToolResult o =
        full.handleOpen(Map.of("pid", 4242, "filter", "events/test.StreamProbe | count()"));
    int id = ((Number) data(o).get("streamId")).intValue();
    Map<String, Object> page = data(full.handleNext(Map.of("streamId", id, "waitMs", 2000)));
    assertEquals(true, page.get("ended"));
    assertEquals(
        "heap nearly full: 64 rows kept; aggregate select(...)ed fields, or narrow the filter",
        page.get("endReason"));
    assertEquals(64L, ((Number) page.get("eventsAggregated")).longValue());
  }

  @Test
  @org.junit.jupiter.api.Timeout(30)
  void aCloseDuringANextIsReportedAsTheClose() throws Exception {
    JfrStreamTools quiet = toolsOver(ownJvm(), () -> false);
    int id =
        ((Number)
                data(quiet.handleOpen(Map.of("pid", 1, "filter", "events/test.StreamProbe")))
                    .get("streamId"))
            .intValue();
    AtomicReference<Map<String, Object>> during = new AtomicReference<>();
    Thread reader =
        new Thread(
            () -> during.set(data(quiet.handleNext(Map.of("streamId", id, "waitMs", 10_000)))));
    reader.start();
    Thread.sleep(300);
    Map<String, Object> closed = data(quiet.handleClose(Map.of("streamId", id)));
    reader.join(10_000);
    assertEquals("closed", closed.get("endReason"));
    assertEquals("closed", during.get().get("endReason"), during.get().toString());
  }

  @Test
  void nextValidatesItsLimits() {
    int id = open(Map.of("pid", 4242));
    assertEquals("streamId is required", error(tools.handleNext(Map.of())));
    assertEquals(
        "maxEvents must be 1 to 1000",
        error(tools.handleNext(Map.of("streamId", id, "maxEvents", 0))));
    assertEquals(
        "waitMs must be 0 to 30000", error(tools.handleNext(Map.of("streamId", id, "waitMs", -1))));
  }

  /** The production path, over a JMX RMI connector this JVM serves. */
  @Test
  void streamsOverARealJmxAgent() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0)) {
      port = s.getLocalPort();
    }
    Registry rmi = LocateRegistry.createRegistry(port);
    JmxTarget target = new JmxTarget("127.0.0.1", port);
    JMXConnectorServer server =
        JMXConnectorServerFactory.newJMXConnectorServer(
            new JMXServiceURL(target.serviceUrl()),
            null,
            ManagementFactory.getPlatformMBeanServer());
    server.start();
    JfrStreamTools real =
        new JfrStreamTools(registry, new McpResultFactory(), DefaultLiveStreams.INSTANCE, env::get);
    try {
      CallToolResult openResult =
          real.handleOpen(Map.of("jmx", target.toString(), "filter", "events/test.StreamProbe"));
      assertFalse(openResult.isError(), () -> String.valueOf(openResult.structuredContent()));
      Map<String, Object> o = data(openResult);
      int id = ((Number) o.get("streamId")).intValue();
      assertEquals((int) ProcessHandle.current().pid(), ((Number) o.get("pid")).intValue());
      int seen = 0;
      long deadline = System.currentTimeMillis() + 30_000;
      while (seen < 5 && System.currentTimeMillis() < deadline) {
        StreamProbe e = new StreamProbe();
        e.seq = 1000 + seen;
        e.group = "live";
        e.commit();
        seen +=
            (Integer)
                data(real.handleNext(Map.of("streamId", id, "waitMs", 500))).get("eventCount");
      }
      assertTrue(seen >= 5, "events streamed over JMX: " + seen);
      Map<String, Object> closed = data(real.handleClose(Map.of("streamId", id)));
      assertEquals(true, closed.get("closed"));
      assertNull(closed.get("result"));
    } finally {
      server.stop();
      UnicastRemoteObject.unexportObject(rmi, true);
    }
  }
}
