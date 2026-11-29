package io.jafar.shell.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@link JmxWatchdog} (#186): a failing or a blocked ping ends a remote session. */
class JmxWatchdogTest {

  private static final Duration PERIOD = Duration.ofMillis(50);

  @Test
  void aFailingPingReportsItsMessageOnce() throws Exception {
    AtomicReference<String> reason = new AtomicReference<>();
    AtomicInteger told = new AtomicInteger();
    CountDownLatch lost = new CountDownLatch(1);
    try (JmxWatchdog dog =
        new JmxWatchdog(
            () -> {
              throw new java.rmi.ConnectException("Connection refused to host: 10.0.0.1");
            },
            PERIOD,
            Duration.ofSeconds(5),
            r -> {
              reason.set(r);
              told.incrementAndGet();
              lost.countDown();
            })) {
      assertTrue(lost.await(5, TimeUnit.SECONDS));
      Thread.sleep(300);
    }
    assertEquals("Connection refused to host: 10.0.0.1", reason.get());
    assertEquals(1, told.get(), "told once, then the watchdog stops");
  }

  @Test
  void aPingThatDoesNotReturnTimesOut() throws Exception {
    AtomicReference<String> reason = new AtomicReference<>();
    CountDownLatch lost = new CountDownLatch(1);
    CountDownLatch never = new CountDownLatch(1);
    try (JmxWatchdog dog =
        new JmxWatchdog(
            () -> {
              never.await(); // as an RMI call to a host that stopped answering
              return null;
            },
            PERIOD,
            Duration.ofSeconds(1),
            r -> {
              reason.set(r);
              lost.countDown();
            })) {
      assertTrue(lost.await(10, TimeUnit.SECONDS));
    } finally {
      never.countDown();
    }
    assertEquals("no answer within 1s", reason.get());
  }

  @Test
  void anAnsweringTargetIsNotReportedAndCloseStopsTheChecks() throws Exception {
    AtomicInteger pings = new AtomicInteger();
    AtomicReference<String> reason = new AtomicReference<>();
    JmxWatchdog dog =
        new JmxWatchdog(pings::incrementAndGet, PERIOD, Duration.ofSeconds(5), reason::set);
    Thread.sleep(400);
    dog.close();
    int afterClose = pings.get();
    Thread.sleep(300);
    assertTrue(afterClose > 2, "pinged every period: " + afterClose);
    assertTrue(pings.get() <= afterClose + 1, "no pings after close");
    assertNull(reason.get());
  }

  @Test
  void openClosesAResourceThatArrivesAfterTheTimeout() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean closed = new AtomicBoolean();
    CountDownLatch closedLatch = new CountDownLatch(1);
    AutoCloseable late =
        () -> {
          closed.set(true);
          closedLatch.countDown();
        };
    assertThrows(
        TimeoutException.class,
        () ->
            JmxWatchdog.open(
                () -> {
                  release.await();
                  return late;
                },
                Duration.ofMillis(200)));
    release.countDown();
    assertTrue(closedLatch.await(5, TimeUnit.SECONDS));
    assertTrue(closed.get(), "the connection that came too late is closed, not leaked");
  }

  @Test
  void openRethrowsTheCallsIoException() {
    java.io.IOException e =
        assertThrows(
            java.io.IOException.class,
            () ->
                JmxWatchdog.open(
                    () -> {
                      throw new java.io.IOException("Connection refused");
                    },
                    Duration.ofSeconds(5)));
    assertEquals("Connection refused", e.getMessage());
  }
}
