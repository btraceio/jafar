package io.jafar.shell.live;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Notices a remote session's lost connection (#186). A {@code RemoteRecordingStream} whose target
 * died neither closes nor reports an error, and an RMI call to a host that stopped answering
 * (powered off, partitioned, packets dropped) blocks until TCP gives up, minutes later: RMI sockets
 * have no read timeout. So the watchdog calls {@code ping} every {@code period} on a thread of its
 * own and reports the connection lost when a call fails or does not return within {@code timeout}.
 */
final class JmxWatchdog implements AutoCloseable {

  private static final ThreadFactory DAEMONS =
      r -> {
        Thread t = new Thread(r, "jfr-live-jmx");
        t.setDaemon(true);
        return t;
      };

  private final Callable<?> ping;
  private final Duration timeout;
  private final Consumer<String> onLost;
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(DAEMONS);
  private final AtomicBoolean done = new AtomicBoolean();

  /**
   * @param ping a cheap call to the target; it fails or blocks when the connection is gone
   * @param onLost told once, with the reason, when a ping fails or times out
   */
  JmxWatchdog(Callable<?> ping, Duration period, Duration timeout, Consumer<String> onLost) {
    this.ping = ping;
    this.timeout = timeout;
    this.onLost = onLost;
    scheduler.scheduleWithFixedDelay(
        this::check, period.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void check() {
    if (done.get()) {
      return;
    }
    String failure = null;
    try {
      call(ping, timeout);
    } catch (TimeoutException e) {
      failure = "no answer within " + timeout.toSeconds() + "s";
    } catch (Exception e) {
      Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
      failure = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
    }
    if (failure != null && done.compareAndSet(false, true)) {
      scheduler.shutdown();
      onLost.accept(failure);
    }
  }

  /**
   * Runs {@code call} on a daemon thread and waits at most {@code timeout} (a blocked RMI call
   * cannot be interrupted; its thread is left to finish on its own).
   */
  static <T> T call(Callable<T> call, Duration timeout)
      throws TimeoutException, ExecutionException, InterruptedException {
    return start(call).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
  }

  /**
   * {@link #call} for a resource: when the wait times out, the resource the call opens later is
   * closed, not leaked.
   */
  static <T extends AutoCloseable> T open(Callable<T> call, Duration timeout)
      throws IOException, TimeoutException, InterruptedException {
    CompletableFuture<T> future = start(call);
    try {
      return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.thenAccept(
          late -> {
            try {
              late.close();
            } catch (Exception ignored) {
              // opened after we gave up on it; nothing uses it
            }
          });
      throw e;
    } catch (ExecutionException e) {
      if (e.getCause() instanceof IOException io) {
        throw io;
      }
      if (e.getCause() instanceof RuntimeException re) {
        throw re;
      }
      throw new IOException(String.valueOf(e.getCause()), e.getCause());
    }
  }

  private static <T> CompletableFuture<T> start(Callable<T> call) {
    CompletableFuture<T> future = new CompletableFuture<>();
    DAEMONS
        .newThread(
            () -> {
              try {
                future.complete(call.call());
              } catch (Throwable t) {
                future.completeExceptionally(t);
              }
            })
        .start();
    return future;
  }

  /** Stops watching; {@code onLost} is not told after this. */
  @Override
  public void close() {
    done.set(true);
    scheduler.shutdownNow();
  }
}
