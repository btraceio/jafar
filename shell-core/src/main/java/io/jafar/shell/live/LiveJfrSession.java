package io.jafar.shell.live;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.consumer.EventStream;
import jdk.jfr.consumer.RecordedEvent;

/**
 * A shell session bound to a RUNNING target JVM's JFR events (live tail, issue #92): read from its
 * event repository on this machine, or over JMX from a remote one (issue #186, {@link #remote}).
 *
 * <p>Lifecycle contract (deliberate, do not "simplify"):
 *
 * <ul>
 *   <li>The stream is consumed on the JDK's stream dispatch thread into a bounded queue of RAW
 *       {@link RecordedEvent}s (conversion is deferred to the consumer — converted maps of
 *       stack-trace events are orders of magnitude larger than the raw event). The stream is opened
 *       with {@code setReuse(false)}: with reuse enabled the JDK rotates a per-type 2-slot {@code
 *       RecordedEvent} cache in place and the javadoc forbids keeping a reference past the {@code
 *       onEvent} callback — queued events would corrupt.
 *   <li>Slow-consumer policy is drop-oldest, keep-newest (tail semantics favor the newest events;
 *       the target cannot be back-pressured through an on-disk repository anyway). Drops are
 *       counted and reported via {@link #getStatistics()} / the tail status line. The end-of-stream
 *       marker can never be evicted by {@code enqueue} (it re-checks {@code closed} before every
 *       poll), and {@code close()} force-inserts it when the queue is full, evicting and counting
 *       oldest backlog events.
 *   <li>{@link #close()} is idempotent and does NOT unregister from the session manager —
 *       unregistration is manager-owned ({@code closeById} removes the entry before calling close,
 *       so a reverse call would re-enter the manager monitor). Closing enqueues an end-marker so an
 *       in-flight {@code tail} observes closure promptly.
 * </ul>
 */
public final class LiveJfrSession implements LiveStreamView {

  /** End-of-stream sentinel; {@code null} cannot enter a {@link BlockingQueue}. */
  private static final Object END_MARKER = new Object();

  private final int pid;
  private final Path repository;
  private final JmxTarget jmx;
  private final AutoCloseable connection;
  private final String type;

  private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>(1024);
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong received = new AtomicLong();
  private final AtomicReference<String> streamState = new AtomicReference<>("starting");
  private final long attachTimeMillis = System.currentTimeMillis();
  private volatile boolean closed;
  private final java.util.concurrent.atomic.AtomicBoolean closing =
      new java.util.concurrent.atomic.AtomicBoolean();
  private volatile boolean ended;
  private final EventStream stream;
  private final Set<String> availableTypes = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * @param pid target process id (reported, not polled)
   * @param repository the target's JFR event repository directory
   * @param type session type id, always {@code "jfr-live"} for real sessions (injectable for tests)
   * @param streamFactory opens the {@link EventStream} — production passes {@code
   *     EventStream::openRepository}; tests inject scripted fakes
   */
  public LiveJfrSession(int pid, Path repository, String type, EventStreamFactory streamFactory)
      throws IOException {
    this(pid, repository, null, null, type, streamFactory.open(repository));
  }

  /**
   * A session over a remote JVM's stream (issue #186).
   *
   * @param pid the target's PID as its runtime MXBean reports it, or -1 when unknown
   * @param target the JMX address the session was opened with
   * @param connection closed after the stream when the session closes (the JMX connector)
   * @param stream the not yet started stream ({@code jdk.management.jfr.RemoteRecordingStream})
   */
  public static LiveJfrSession remote(
      int pid, JmxTarget target, AutoCloseable connection, EventStream stream) {
    return new LiveJfrSession(pid, null, target, connection, "jfr-live", stream);
  }

  private LiveJfrSession(
      int pid,
      Path repository,
      JmxTarget jmx,
      AutoCloseable connection,
      String type,
      EventStream stream) {
    this.pid = pid;
    this.repository = repository;
    this.jmx = jmx;
    this.connection = connection;
    this.type = type;
    this.stream = stream;
    // MUST stay false: reuse rotates per-type RecordedEvent instances in place, and this
    // session queues raw events for deferred conversion (see class javadoc).
    this.stream.setReuse(false);
    this.stream.setOrdered(true);
    this.stream.onMetadata(
        e -> {
          for (jdk.jfr.EventType t : e.getAddedEventTypes()) {
            availableTypes.add(t.getName());
          }
        });
    this.stream.onEvent(this::enqueue);
    this.stream.onClose(
        () -> {
          streamState.compareAndSet("starting", "closed");
          streamState.compareAndSet("running", "closed");
        });
    this.stream.onError(
        e -> {
          streamState.compareAndSet("starting", "error: " + e.getMessage());
          streamState.compareAndSet("running", "error: " + e.getMessage());
        });
  }

  /** Starts the stream ({@code startAsync}). Call once, after construction. */
  public void start() {
    stream.startAsync();
    // startAsync's dispatch may deliver ALL events and close (openFile reaches EOF) before
    // this line runs — the close/error transitions below are CAS-based so that overwriting
    // "closed"/"error" back to "running" here is impossible.
    streamState.compareAndSet("starting", "running");
  }

  /** Factory for the underlying {@link EventStream} (injection seam for tests). */
  public interface EventStreamFactory {
    EventStream open(Path repository) throws IOException;
  }

  private void enqueue(RecordedEvent event) {
    if (closed) {
      return; // in-flight deliveries after close are dropped — the end-marker already sits in
    }
    received.incrementAndGet();
    while (!queue.offer(event)) {
      // drop-oldest, keep-newest. The end-marker can never be evicted here: close() sets
      // `closed` (volatile) BEFORE inserting the marker, so this re-check bails out without
      // polling once the marker is in (do not "simplify" the ordering away).
      if (closed) {
        return; // close() won the race — never poll: the end-marker must survive
      }
      Object evicted = queue.poll();
      if (evicted == END_MARKER) {
        // Put the marker back into the freed slot and drop/count the arriving event instead.
        dropped.incrementAndGet();
        while (!queue.offer(END_MARKER)) {
          Object older = queue.poll();
          if (older != null && older != END_MARKER) dropped.incrementAndGet();
        }
        return;
      }
      if (evicted != null) dropped.incrementAndGet();
    }
  }

  /**
   * Polls the next raw event, waiting up to {@code timeoutMillis}.
   *
   * @return the event, {@code null} when the stream ended (session closed or target stream closed),
   *     or {@code null} on timeout with the session still live — callers distinguish via {@link
   *     #isClosed()} / {@link #getStreamState()}
   * @throws InterruptedException when the polling thread is interrupted (the tail-cancel path)
   */
  @Override
  public RecordedEvent pollEvent(long timeoutMillis) throws InterruptedException {
    if (ended) {
      return null;
    }
    Object item = queue.poll(timeoutMillis, TimeUnit.MILLISECONDS);
    if (item == null) {
      // poll again briefly so a close racing with the timeout still drains cleanly
      item = queue.poll(50, TimeUnit.MILLISECONDS);
    }
    if (item == END_MARKER) {
      ended = true; // everything after the marker is post-close noise; stop reading
      return null;
    }
    return item == null ? null : (RecordedEvent) item;
  }

  public int getPid() {
    return pid;
  }

  @Override
  public long getDroppedCount() {
    return dropped.get();
  }

  public long getReceivedCount() {
    return received.get();
  }

  @Override
  public String getStreamState() {
    return streamState.get();
  }

  // --- Session ---

  @Override
  public String getType() {
    return type;
  }

  /**
   * Synthetic path: the {@code Session} interface mandates one and session-list renderers show it.
   * It is never opened as a file — file-bound commands are guarded against live sessions before any
   * file I/O.
   */
  @Override
  public Path getFilePath() {
    return Path.of(jmx != null ? "live-jmx-" + jmx.label() : "live-pid-" + pid);
  }

  /** The JMX address of a remote session, or null for one on this machine. */
  public JmxTarget getJmxTarget() {
    return jmx;
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public Set<String> getAvailableTypes() {
    return Set.copyOf(availableTypes);
  }

  @Override
  public Map<String, Object> getStatistics() {
    Map<String, Object> stats = new java.util.LinkedHashMap<>();
    if (jmx != null) {
      stats.put("jmx", jmx.toString());
      stats.put("pid", pid > 0 ? pid : "unknown");
    } else {
      stats.put("pid", pid);
      stats.put("repository", repository.toString());
    }
    stats.put("eventsSeen", received.get());
    stats.put("dropped", dropped.get());
    stats.put("state", streamState.get());
    stats.put("attachedAt", java.time.Instant.ofEpochMilli(attachTimeMillis).toString());
    return stats;
  }

  /**
   * Idempotent close; the end-marker wakes pollers and is force-inserted when the queue is full.
   * Does NOT unregister from the manager.
   */
  @Override
  public void close() {
    // once: a user's close and connectionLost's closer thread can race
    if (!closing.compareAndSet(false, true)) return;
    closed = true;
    if (connection == null) {
      closeStreamAndConnection();
    } else {
      // Remote: closing calls the target (it closes the recording there), and a call to a host
      // that stopped answering blocks until TCP gives up, minutes later. Wait a bounded time;
      // the daemon thread finishes or is dropped at exit.
      try {
        JmxWatchdog.call(
            () -> {
              closeStreamAndConnection();
              return null;
            },
            REMOTE_CLOSE_WAIT);
      } catch (java.util.concurrent.TimeoutException e) {
        streamState.updateAndGet(
            state ->
                state.startsWith("error")
                    ? state
                    : "error: the target did not answer the close within "
                        + REMOTE_CLOSE_WAIT.toSeconds()
                        + "s");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (java.util.concurrent.ExecutionException ignored) {
        // closeStreamAndConnection swallows its own failures
      }
    }
    // An error that ended the stream stays its state: tail names it as the reason it ended
    streamState.updateAndGet(state -> state.startsWith("error") ? state : "closed");
    // Force the end-marker in even when the queue is full: evict oldest backlog events
    // (each eviction counted, consistent with the drop-oldest policy) until the marker fits.
    while (!queue.offer(END_MARKER)) {
      Object evicted = queue.poll();
      if (evicted != null && evicted != END_MARKER) dropped.incrementAndGet();
    }
  }

  /** How long closing a remote session waits for the target. */
  static final java.time.Duration REMOTE_CLOSE_WAIT = java.time.Duration.ofSeconds(5);

  private void closeStreamAndConnection() {
    try {
      stream.close();
    } catch (Throwable ignored) {
      // closing a stream whose target died can throw; the session is closed either way
    }
    if (connection != null) {
      try {
        connection.close();
      } catch (Throwable ignored) {
        // a lost connection's close throws (ConnectException); it is closed either way
      }
    }
  }

  /**
   * Ends a remote session whose connection failed: the state becomes {@code error: <reason>} and
   * the session closes (on another thread: closing calls the target, which may block until it times
   * out). A {@code RemoteRecordingStream} whose target died neither closes nor reports an error.
   */
  public void connectionLost(String reason) {
    if (closed) {
      return;
    }
    streamState.updateAndGet(state -> state.startsWith("error") ? state : "error: " + reason);
    Thread closer = new Thread(this::close, "jfr-live-close");
    closer.setDaemon(true);
    closer.start();
  }

  /** Sorted type-name snapshot for display. */
  public List<String> typeList() {
    return availableTypes.stream().sorted().toList();
  }
}
