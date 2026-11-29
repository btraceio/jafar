package io.jafar.mcp.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Drives the bridge over real stdio-shaped pipes against a {@link FakeSseDaemon}. */
class StdioSseBridgeTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final long WAIT_MS = 10_000;

  /**
   * How long the bridge waits for the daemon during a (re)connect: for the stream to announce its
   * message endpoint, and for the replayed initialize to be answered. A request sent while the
   * bridge must (re)connect is delivered only if one of three attempts gets both within it; when
   * all three time out the bridge fails the request and the daemon never sees it (#257: 1.5 s, on a
   * loaded CI runner). Three timed-out waits fit in {@link #WAIT_MS}, so a failed reconnect usually
   * still shows the bridge's error. Production waits 10 seconds.
   */
  private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(3);

  /** For a test of a replay the daemon never answers: its three attempts must fit in WAIT_MS. */
  private static final Duration SHORT_HANDSHAKE_TIMEOUT = Duration.ofMillis(1500);

  private FakeSseDaemon daemon;
  private PipedOutputStream toBridge;
  private final BlockingQueue<String> stdoutLines = new LinkedBlockingQueue<>();
  private final ByteArrayOutputStream diag = new ByteArrayOutputStream();
  private final AtomicInteger exitCode = new AtomicInteger(-1);
  private Thread bridgeThread;

  /** While set, every stdout write blocks until it opens: a client that is not reading. */
  private volatile CountDownLatch stdoutGate;

  /** Opens once a stdout write has blocked on {@link #stdoutGate}. */
  private final CountDownLatch stdoutBlocked = new CountDownLatch(1);

  private void start(boolean requireAuth, String tokenToSend) throws Exception {
    start(requireAuth, tokenToSend, null);
  }

  private void start(boolean requireAuth, String tokenToSend, StdioSseBridge.Hooks hooks)
      throws Exception {
    start(requireAuth, tokenToSend, hooks, HANDSHAKE_TIMEOUT);
  }

  private void start(
      boolean requireAuth,
      String tokenToSend,
      StdioSseBridge.Hooks hooks,
      Duration handshakeTimeout)
      throws Exception {
    daemon = new FakeSseDaemon().start(requireAuth);
    toBridge = new PipedOutputStream();
    PipedInputStream bridgeIn = new PipedInputStream(toBridge, 1 << 16);
    LineSink bridgeOut = new LineSink();

    StdioSseBridge bridge =
        new StdioSseBridge(
            () -> new StdioSseBridge.DaemonEndpoint(daemon.baseUri(), tokenToSend),
            bridgeIn,
            bridgeOut,
            new PrintStream(diag, true, StandardCharsets.UTF_8),
            handshakeTimeout,
            hooks != null ? hooks : new StdioSseBridge.Hooks() {});
    bridgeThread = new Thread(() -> exitCode.set(bridge.run()), "bridge-under-test");
    bridgeThread.setDaemon(true);
    bridgeThread.start();
  }

  /**
   * Collects what the bridge writes to stdout, one line at a time. A pipe is the wrong tool here:
   * {@code PipedInputStream} fails with "Write end dead" once the thread that last wrote to it
   * exits, and the bridge writes from short-lived SSE reader threads.
   */
  private final class LineSink extends OutputStream {
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    @Override
    public synchronized void write(int b) {
      CountDownLatch gate = stdoutGate;
      if (gate != null) {
        stdoutBlocked.countDown();
        awaitQuietly(gate, new CountDownLatch(1));
      }
      if (b == '\n') {
        stdoutLines.add(buffer.toString(StandardCharsets.UTF_8));
        buffer.reset();
      } else {
        buffer.write(b);
      }
    }
  }

  @AfterEach
  void stop() throws Exception {
    CountDownLatch gate = stdoutGate;
    if (gate != null) {
      gate.countDown();
    }
    if (toBridge != null) {
      try {
        toBridge.close();
      } catch (IOException ignored) {
        // already closed by the test
      }
    }
    if (bridgeThread != null) {
      bridgeThread.join(5_000);
    }
    if (daemon != null) {
      daemon.close();
    }
  }

  private void send(String json) throws IOException {
    toBridge.write((json + "\n").getBytes(StandardCharsets.UTF_8));
    toBridge.flush();
  }

  private JsonNode next() throws Exception {
    String line = stdoutLines.poll(WAIT_MS, TimeUnit.MILLISECONDS);
    assertNotNull(
        line,
        "bridge wrote nothing to stdout within "
            + WAIT_MS
            + "ms; its diagnostics: "
            + diag.toString(StandardCharsets.UTF_8));
    return MAPPER.readTree(line);
  }

  private void handshake() throws Exception {
    send(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}");
    assertEquals(1, next().get("id").asInt());
    send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
  }

  private void awaitReceived(String method, int count) throws Exception {
    long deadline = System.currentTimeMillis() + WAIT_MS;
    while (System.currentTimeMillis() < deadline) {
      long n = daemon.received().stream().filter(r -> method.equals(r.method())).count();
      if (n >= count) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError(
        "daemon never received "
            + count
            + " x "
            + method
            + " within "
            + WAIT_MS
            + "ms; it received "
            + daemon.received().stream().map(FakeSseDaemon.Received::method).toList()
            + "; bridge diagnostics: "
            + diag.toString(StandardCharsets.UTF_8)
            + "; bridge threads:\n"
            + bridgeThreads());
  }

  /** The stacks of the bridge's and the fake daemon's threads, for a timeout's message. */
  private static String bridgeThreads() {
    StringBuilder out = new StringBuilder();
    Thread.getAllStackTraces()
        .forEach(
            (thread, stack) -> {
              String name = thread.getName();
              // The bridge's threads, and the fake daemon's (Jetty's pool)
              if (name.startsWith("jfr-mcp-bridge")
                  || name.equals("bridge-under-test")
                  || name.startsWith("qtp")) {
                out.append(name).append(" (").append(thread.getState()).append(")\n");
                for (StackTraceElement frame : stack) {
                  out.append("    at ").append(frame).append('\n');
                }
              }
            });
    return out.toString();
  }

  @Test
  void relaysARequestAndItsResponse() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();

    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");

    JsonNode response = next();
    assertEquals(2, response.get("id").asInt());
    assertEquals("tools/list", response.get("result").get("echo").asString());
  }

  @Test
  void sendsTheBearerTokenOnEveryRequest() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
    next();

    assertFalse(daemon.authHeaders().isEmpty());
    for (String header : daemon.authHeaders()) {
      assertEquals("Bearer " + FakeSseDaemon.TOKEN, header);
    }
  }

  @Test
  void sendsNoAuthorizationHeaderWhenThereIsNoToken() throws Exception {
    start(false, null);
    handshake();

    for (String header : daemon.authHeaders()) {
      assertEquals("null", header);
    }
  }

  @Test
  void aRejectedTokenBecomesAnErrorResponseNotAHang() throws Exception {
    start(true, "wrong-token");

    send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");

    JsonNode response = next();
    assertEquals(1, response.get("id").asInt());
    assertEquals(-32603, response.get("error").get("code").asInt());
    assertTrue(
        response.get("error").get("message").asString().contains("401"),
        "message should name the cause: " + response);
  }

  @Test
  void reconnectsAndReplaysTheHandshakeAfterTheDaemonDropsTheSession() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
    assertEquals("s1", next().get("result").get("session").asString());

    daemon.dropAllSessions();
    send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");

    JsonNode response = next();
    assertEquals(3, response.get("id").asInt(), "the replayed initialize must not be echoed");
    assertEquals("s2", response.get("result").get("session").asString());

    List<String> onNewSession = new ArrayList<>();
    for (FakeSseDaemon.Received r : daemon.received()) {
      if (r.sessionId().equals("s2")) {
        onNewSession.add(r.method());
      }
    }
    assertEquals(
        List.of("initialize", "notifications/initialized", "tools/list"),
        onNewSession,
        "new session must be initialized exactly as the client initialized the old one");
  }

  /**
   * The SSE reader notices the dropped stream after the next request is registered as in flight but
   * before its POST has met the 404. That request belongs to the delivery retry loop, which
   * reconnects and delivers it; the stream ending must not fail it to the client.
   */
  @Test
  void aRequestBeingDeliveredWhenTheStreamEndsIsRetriedNotFailed() throws Exception {
    // Forces: request 3 registered -> onStreamEnded runs to completion -> request 3 posted.
    CountDownLatch registered = new CountDownLatch(1);
    CountDownLatch streamEnded = new CountDownLatch(1);
    CountDownLatch readerHeld = new CountDownLatch(1);
    CountDownLatch held = new CountDownLatch(1);
    start(
        true,
        FakeSseDaemon.TOKEN,
        new StdioSseBridge.Hooks() {
          @Override
          public void beforeDelivery(String idKey) {
            if ("3".equals(idKey)) {
              registered.countDown();
              awaitQuietly(streamEnded, held);
            }
          }

          @Override
          public void streamEnding() {
            awaitQuietly(registered, readerHeld);
          }

          @Override
          public void streamEnded() {
            streamEnded.countDown();
          }
        });
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
    assertEquals("s1", next().get("result").get("session").asString());

    daemon.dropAllSessions();
    send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");

    JsonNode response = next();
    assertEquals(3, response.get("id").asInt(), "unexpected frame: " + response);
    assertNotNull(response.get("result"), "request 3 was failed instead of retried: " + response);
    assertEquals("s2", response.get("result").get("session").asString());
    assertEquals(0, readerHeld.getCount(), "the interleaving was not forced: never registered");
    assertEquals(0, held.getCount(), "the interleaving was not forced: stream end not seen");

    // Answered once: the next frame on stdout belongs to the next request.
    send("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}");
    assertEquals(4, next().get("id").asInt());
  }

  /**
   * The converse: the daemon accepts the request, then the stream that would carry its reply ends
   * while the request is still marked as being delivered. Its reply can never arrive, so it must
   * get an error, and exactly one.
   */
  @Test
  void aRequestAcceptedJustBeforeTheStreamEndsStillGetsAnErrorResponse() throws Exception {
    CountDownLatch streamEnded = new CountDownLatch(1);
    CountDownLatch held = new CountDownLatch(1);
    start(
        true,
        FakeSseDaemon.TOKEN,
        new StdioSseBridge.Hooks() {
          @Override
          public void acceptedBeforeSettling(String idKey) {
            if ("8".equals(idKey)) {
              daemon.dropAllSessions();
              awaitQuietly(streamEnded, held);
            }
          }

          @Override
          public void streamEnded() {
            streamEnded.countDown();
          }
        });
    handshake();

    send("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"hang\"}");

    JsonNode response = next();
    assertEquals(8, response.get("id").asInt(), "unexpected frame: " + response);
    assertEquals(-32603, response.get("error").get("code").asInt());
    assertEquals(0, held.getCount(), "the interleaving was not forced: stream end not seen");

    send("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\"}");
    JsonNode after = next();
    assertEquals(9, after.get("id").asInt(), "request 8 was answered twice: " + after);
    assertEquals("s2", after.get("result").get("session").asString());
  }

  /**
   * The daemon forgets the session while its stream is still open, and a reply to a request in
   * flight is already on that stream. The next POST meets the 404 and the bridge fails the request
   * to the client; the late reply that follows must then be dropped, not relayed as a second
   * answer.
   */
  @Test
  void aLateReplyToARequestAlreadyFailedIsNotRelayed() throws Exception {
    CountDownLatch arriving = new CountDownLatch(1);
    CountDownLatch errorSeen = new CountDownLatch(1);
    CountDownLatch replyHandled = new CountDownLatch(1);
    CountDownLatch held = new CountDownLatch(1);
    start(
        true,
        FakeSseDaemon.TOKEN,
        new StdioSseBridge.Hooks() {
          @Override
          public void responseArriving(String idKey) {
            if ("5".equals(idKey)) {
              arriving.countDown();
              awaitQuietly(errorSeen, held);
            }
          }

          @Override
          public void responseHandled(String idKey) {
            if ("5".equals(idKey)) {
              replyHandled.countDown();
            }
          }
        });
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"hang\"}");
    awaitReceived("hang", 1);

    // The reply reaches the bridge's reader, which holds it until request 5 has been failed.
    daemon.emitTo("s1", "{\"jsonrpc\":\"2.0\",\"id\":5,\"result\":{\"late\":true}}");
    assertTrue(
        arriving.await(WAIT_MS, TimeUnit.MILLISECONDS), "the reply never reached the bridge");
    daemon.forgetSessionsKeepingStreams();
    send("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\"}");

    JsonNode failed = next();
    assertEquals(5, failed.get("id").asInt(), "unexpected frame: " + failed);
    assertEquals(-32603, failed.get("error").get("code").asInt());
    errorSeen.countDown();

    assertTrue(
        replyHandled.await(WAIT_MS, TimeUnit.MILLISECONDS),
        "the late reply never reached the bridge");
    assertEquals(0, held.getCount(), "the interleaving was not forced");
    // Request 6 was retried on a new session; nothing else may be on stdout, above all not 5 again.
    JsonNode retried = next();
    assertEquals(6, retried.get("id").asInt(), "request 5 was answered twice: " + retried);
    assertEquals("s2", retried.get("result").get("session").asString());
    assertTrue(stdoutLines.isEmpty(), "unexpected frames: " + stdoutLines);
  }

  /**
   * Failing what was in flight writes to stdout, and a client that is not reading makes that write
   * block. The stdin thread must still be able to take the next request and deliver it: the bridge
   * must not hold the lock that request registration needs while it writes.
   */
  @Test
  void aBlockedStdoutWriteDoesNotStopTheNextRequestBeingDelivered() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"hang\"}");
    awaitReceived("hang", 1);

    CountDownLatch gate = new CountDownLatch(1);
    stdoutGate = gate;
    daemon.dropAllSessions(); // the reader fails request 7, and blocks writing its error
    assertTrue(
        stdoutBlocked.await(WAIT_MS, TimeUnit.MILLISECONDS), "the error write never started");

    send("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/list\"}");
    awaitReceived("tools/list", 1);

    stdoutGate = null;
    gate.countDown();
    JsonNode failed = next();
    assertEquals(7, failed.get("id").asInt(), "unexpected frame: " + failed);
    assertEquals(-32603, failed.get("error").get("code").asInt());
    JsonNode delivered = next();
    assertEquals(8, delivered.get("id").asInt(), "unexpected frame: " + delivered);
    assertEquals("s2", delivered.get("result").get("session").asString());
  }

  /**
   * #318: the bridge kept one swallow id and latch for all its connections, and cleared the id when
   * a replay timed out. A re-initialize reply that then came late, on the stream of the attempt
   * that had given up, was relayed to the client as a second response to its initialize (and one
   * read while a later attempt waited would have released that attempt early).
   */
  @Test
  void aLateReinitializeReplyOnAnAbandonedAttemptIsNotRelayed() throws Exception {
    runLateReinitializeReply(null);
  }

  /**
   * #327: the test above opened a fourth session when a wait it did not force ran out on a slow
   * runner (a late endpoint announcement here). It forces s2's timeout through a hook and gives
   * every real wait {@link #UNFORCED_TIMEOUT}, so a slow runner only makes it slower.
   */
  @Test
  void aLateReinitializeReplyIsNotRelayedOnASlowRunner() throws Exception {
    runLateReinitializeReply("s2");
  }

  /** Every wait the late-reply test does not force: long enough for any runner. */
  private static final Duration UNFORCED_TIMEOUT = Duration.ofSeconds(30);

  private void runLateReinitializeReply(String slowSession) throws Exception {
    CountDownLatch lateReplyHandled = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean firstReplay =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    java.util.concurrent.atomic.AtomicBoolean firstTimeout =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    StdioSseBridge.Hooks hooks =
        new StdioSseBridge.Hooks() {
          @Override
          public boolean awaitReplayAnswer(CountDownLatch answered, Duration timeout)
              throws InterruptedException {
            if (firstReplay.getAndSet(false)) {
              return false; // s2's replay times out: forced, not waited for
            }
            return StdioSseBridge.Hooks.super.awaitReplayAnswer(answered, timeout);
          }

          @Override
          public void replayTimedOut() {
            if (firstTimeout.getAndSet(false)) {
              // The reply arrives after the wait gave up, before the connection is closed
              daemon.answerInitialize(true); // the next attempt's replay is answered
              List<String> opened = daemon.sessionsOpened();
              daemon.emitTo(opened.get(opened.size() - 1), INITIALIZE_REPLY);
              try {
                // Relayed (the bug) or dropped as a reply; swallowed, it never comes
                lateReplyHandled.await(1, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          }

          @Override
          public void responseHandled(String idKey) {
            if ("1".equals(idKey)) {
              lateReplyHandled.countDown(); // relayed or dropped as a reply, not swallowed
            }
          }
        };
    start(true, FakeSseDaemon.TOKEN, hooks, UNFORCED_TIMEOUT);
    handshake();
    daemon.answerInitialize(false);
    daemon.dropAllSessions();
    if (slowSession != null) {
      daemon.delayEndpoint(slowSession, 3_500); // longer than the 3 s the test used to allow
    }

    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");

    JsonNode delivered = next();
    assertEquals(2, delivered.get("id").asInt(), "a second initialize response: " + delivered);
    // s2's replay timed out as forced, s3's was answered
    assertEquals(List.of("s1", "s2", "s3"), daemon.sessionsOpened(), "sessions");
    assertEquals("s3", delivered.get("result").get("session").asString());
    assertTrue(stdoutLines.isEmpty(), "unexpected frames: " + stdoutLines);
  }

  /**
   * #321: a stream that ended while its replayed initialize waited for an answer left the wait to
   * run out (10 s in production) before the request was retried on a new session.
   */
  @Test
  void aStreamThatEndsDuringTheReplayIsRetriedAtOnce() throws Exception {
    Duration timeout = Duration.ofSeconds(8); // next() waits 10 s: without the fix it still answers
    start(true, FakeSseDaemon.TOKEN, null, timeout);
    handshake();
    daemon.answerInitialize(false);
    daemon.dropAllSessions();

    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
    awaitReceived("initialize", 2); // s1's, and the replay on s2, now waiting
    daemon.answerInitialize(true);
    long dropped = System.nanoTime();
    daemon.dropAllSessions(); // s2's stream ends during its replay

    JsonNode delivered = next();
    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dropped);
    assertEquals(2, delivered.get("id").asInt(), "unexpected frame: " + delivered);
    assertEquals("s3", delivered.get("result").get("session").asString());
    assertTrue(
        millis < 4_000,
        "retried " + millis + " ms after the stream ended; the wait is " + timeout.toMillis());
  }

  /** What the fake daemon answers to {@code initialize}. */
  private static final String INITIALIZE_REPLY =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"serverInfo\":{\"name\":\"fake\",\"version\":\"0\"}}}";

  /** Blocks the calling bridge thread until {@code latch} opens; counts {@code done} if it did. */
  private static void awaitQuietly(CountDownLatch latch, CountDownLatch done) {
    try {
      if (latch.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
        done.countDown();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void aRequestInFlightWhenTheStreamDropsGetsAnErrorResponse() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"hang\"}");
    awaitReceived("hang", 1);

    daemon.dropAllSessions();

    JsonNode response = next();
    assertEquals(7, response.get("id").asInt());
    assertEquals(-32603, response.get("error").get("code").asInt());
  }

  @Test
  void aHandshakeReplayTheDaemonNeverAnswersFailsTheRequestInsteadOfHanging() throws Exception {
    start(true, FakeSseDaemon.TOKEN, null, SHORT_HANDSHAKE_TIMEOUT);
    handshake();
    daemon.answerInitialize(false);
    daemon.dropAllSessions();

    send("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}");

    JsonNode response = next();
    assertEquals(4, response.get("id").asInt());
    assertNotNull(response.get("error"), "expected an error, got " + response);
  }

  @Test
  void exitsZeroWhenStdinCloses() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();

    toBridge.close();
    bridgeThread.join(5_000);

    assertFalse(bridgeThread.isAlive(), "bridge must stop when stdin closes");
    assertEquals(0, exitCode.get());
  }

  @Test
  void stdoutCarriesOnlyJsonRpcFrames() throws Exception {
    start(true, FakeSseDaemon.TOKEN);
    handshake();
    send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
    next();
    daemon.dropAllSessions();
    send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
    next();

    for (String line : stdoutLines) {
      JsonNode frame = MAPPER.readTree(line);
      assertEquals("2.0", frame.get("jsonrpc").asString(), "not a JSON-RPC frame: " + line);
    }
  }
}
