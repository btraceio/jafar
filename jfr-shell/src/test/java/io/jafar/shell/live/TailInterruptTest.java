package io.jafar.shell.live;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Ctrl-C ends a tail by interrupting the thread that runs it. The tail reports that as {@code
 * interrupted} and must not leave the interrupt set behind: the same thread runs the next command,
 * and a set flag fails its first blocking I/O (an {@code open} that follows the tail in a script
 * failed with {@code ClosedByInterruptException}).
 */
@Timeout(60)
class TailInterruptTest {

  /** Never delivers an event: every poll blocks until interrupted, as on a quiet target. */
  static final class Quiet implements LiveStreamView {
    final CountDownLatch polling = new CountDownLatch(1);

    @Override
    public RecordedEvent pollEvent(long timeoutMillis) throws InterruptedException {
      polling.countDown();
      Thread.sleep(60_000);
      return null;
    }

    @Override
    public String getStreamState() {
      return "running";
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
      return Path.of("quiet");
    }

    @Override
    public boolean isClosed() {
      return false;
    }

    @Override
    public Set<String> getAvailableTypes() {
      return Set.of();
    }

    @Override
    public Map<String, Object> getStatistics() {
      return Map.of();
    }

    @Override
    public void close() {}
  }

  @Test
  void anInterruptedTailLeavesTheThreadUninterrupted() throws Exception {
    Quiet view = new Quiet();
    AtomicReference<String> end = new AtomicReference<>();
    AtomicBoolean stillInterrupted = new AtomicBoolean(true);
    TailAggregationTest.Lines sink = new TailAggregationTest.Lines();
    Thread tail =
        new Thread(
            () -> {
              end.set(TailRunner.run(view, null, TailRunner.Format.TABLE, -1, sink));
              stillInterrupted.set(Thread.currentThread().isInterrupted());
            },
            "tail");
    tail.start();
    assertTrue(view.polling.await(30, TimeUnit.SECONDS), "the tail never polled");
    tail.interrupt(); // what TailRunner's SIGINT handler does on Ctrl-C
    tail.join(30_000);

    assertFalse(tail.isAlive(), "the tail did not end on interrupt");
    assertNotNull(end.get());
    assertTrue(end.get().contains("interrupted"), end.get());
    assertFalse(stillInterrupted.get(), "the tail left its thread interrupted");
  }
}
