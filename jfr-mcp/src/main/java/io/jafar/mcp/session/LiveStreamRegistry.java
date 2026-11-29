package io.jafar.mcp.session;

import io.jafar.shell.core.RequestScope;
import io.jafar.shell.core.SessionOwnership;
import io.jafar.shell.live.LiveQuery;
import io.jafar.shell.live.LiveStreamView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The live streams the {@code jfr_stream_*} tools opened (#186): a live session with its filter, by
 * id. Each stream belongs to the client that opened it, as {@link SessionRegistry}'s sessions do:
 * another client of a shared daemon cannot read or close it, and a client's streams close when it
 * goes away.
 */
public final class LiveStreamRegistry {

  private static final Logger LOG = LoggerFactory.getLogger(LiveStreamRegistry.class);

  /**
   * How many streams one client may have open: each holds a target's stream, up to 1024 queued
   * events and, aggregating, the rows it keeps.
   */
  public static final int MAX_OPEN_PER_CLIENT =
      Integer.getInteger("mcp.jfr.stream.max-open-per-client", 8);

  /** How many streams the server holds for all its clients together. */
  public static final int MAX_OPEN = Integer.getInteger("mcp.jfr.stream.max-open", 32);

  /** A stream: reads on it are serialized by locking the entry. */
  public static final class Stream {
    private final int id;
    private final String owner;
    private final String target;
    private final String filterText;
    private final LiveStreamView session;
    private final LiveQuery query;
    private String endReason;
    // Set by a close before it closes the session, so a read it interrupts names it
    private volatile String closedBecause;

    Stream(
        int id,
        String owner,
        String target,
        String filterText,
        LiveStreamView session,
        LiveQuery query) {
      this.id = id;
      this.owner = owner;
      this.target = target;
      this.filterText = filterText;
      this.session = session;
      this.query = query;
    }

    public int id() {
      return id;
    }

    public String target() {
      return target;
    }

    /** The filter as given, or null for every event. */
    public String filterText() {
      return filterText;
    }

    public LiveStreamView session() {
      return session;
    }

    public LiveQuery query() {
      return query;
    }

    /** Why the stream ended, or null while it runs. */
    public String endReason() {
      return endReason;
    }

    public void endReason(String reason) {
      if (endReason == null) {
        endReason = reason;
      }
    }

    /** Why a close (by the client, or for a departed client) ended the stream, or null. */
    public String closedBecause() {
      return closedBecause;
    }
  }

  private final Map<Integer, Stream> streams = new LinkedHashMap<>();
  private final SessionOwnership ownership = new SessionOwnership();
  private int nextId = 1;

  /**
   * Registers an attached session for the calling client.
   *
   * @throws IllegalStateException when {@link #MAX_OPEN} streams are open; the caller closes the
   *     session
   */
  public synchronized Stream add(
      String target, String filterText, LiveStreamView session, LiveQuery query) {
    checkCapacity();
    int id = nextId++;
    Stream stream = new Stream(id, RequestScope.current(), target, filterText, session, query);
    streams.put(id, stream);
    ownership.add(id, null);
    return stream;
  }

  /**
   * Fails when the calling client, or the server, has no room for another stream: called before
   * attaching (over JMX an attach starts a recording on the target), and again by {@link #add}.
   *
   * @throws IllegalStateException with the message for the client
   */
  public synchronized void checkCapacity() {
    String caller = RequestScope.current();
    long own = streams.values().stream().filter(s -> Objects.equals(s.owner, caller)).count();
    if (own >= MAX_OPEN_PER_CLIENT) {
      throw new IllegalStateException(
          own
              + " live streams are open (the most for one client); close one with"
              + " jfr_stream_close first, an ended one included");
    }
    if (streams.size() >= MAX_OPEN) {
      throw new IllegalStateException(
          "The server holds "
              + MAX_OPEN
              + " live streams for its clients, its most; try again after one closes");
    }
  }

  /**
   * The calling client's stream {@code id}.
   *
   * @throws IllegalArgumentException when there is none (or it is another client's)
   */
  public synchronized Stream get(int id) {
    Stream stream = streams.get(id);
    if (stream == null || !ownership.isVisible(id)) {
      throw new IllegalArgumentException(
          "No live stream " + id + "; jfr_stream_open returns the streamId");
    }
    return stream;
  }

  /** Removes the calling client's stream {@code id} and closes its session. */
  public Stream close(int id) {
    Stream stream;
    synchronized (this) {
      stream = get(id);
      streams.remove(id);
      ownership.remove(id);
    }
    stream.closedBecause = "closed";
    closeQuietly(stream);
    return stream;
  }

  /** Closes the streams of clients whose scope is not in {@code liveScopes}. */
  public void retainScopes(Set<String> liveScopes) {
    List<Stream> released = new ArrayList<>();
    synchronized (this) {
      for (int id : ownership.ownedByScopesOutside(liveScopes)) {
        Stream stream = streams.remove(id);
        ownership.remove(id);
        if (stream != null) {
          stream.closedBecause = "closed: the client disconnected";
          released.add(stream);
        }
      }
    }
    released.forEach(LiveStreamRegistry::closeQuietly);
    if (!released.isEmpty()) {
      LOG.info("Closed {} live stream(s) of departed clients", released.size());
    }
  }

  /** Closes every stream (server shutdown). */
  public void shutdown() {
    List<Stream> all;
    synchronized (this) {
      all = new ArrayList<>(streams.values());
      streams.clear();
      for (Stream s : all) {
        ownership.remove(s.id());
      }
    }
    // In parallel: a remote close waits up to 5 s for a target that does not answer
    List<Thread> closers = new ArrayList<>();
    for (Stream s : all) {
      s.closedBecause = "closed: the server is shutting down";
      Thread t = new Thread(() -> closeQuietly(s), "jfr-live-close");
      t.setDaemon(true);
      t.start();
      closers.add(t);
    }
    long deadline = System.currentTimeMillis() + 6_000;
    for (Thread t : closers) {
      try {
        t.join(Math.max(1, deadline - System.currentTimeMillis()));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  public synchronized int size() {
    return streams.size();
  }

  private static void closeQuietly(Stream stream) {
    try {
      stream.session().close();
    } catch (Exception e) {
      LOG.debug("Closing live stream {}: {}", stream.id(), e.getMessage());
    }
  }
}
