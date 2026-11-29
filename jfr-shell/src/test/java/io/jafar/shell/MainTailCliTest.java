package io.jafar.shell;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * One-shot CLI surface ({@code ps} / {@code tail <pid>}) — argument handling, exit codes, and error
 * paths that do not need a live target JVM (that is the {@code LiveTailIT} integration test's job).
 */
class MainTailCliTest {

  @TempDir Path tmp;

  private static class Captured {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final ByteArrayOutputStream err = new ByteArrayOutputStream();
    final PrintStream origOut = System.out;
    final PrintStream origErr = System.err;

    PrintStream outStream() {
      return new PrintStream(out);
    }

    PrintStream errStream() {
      return new PrintStream(err);
    }

    String outText() {
      return out.toString();
    }

    String errText() {
      return err.toString();
    }
  }

  @Test
  void psListsLocalJvmRows() {
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc = new CommandLine(new Main()).execute("ps");
      assertEquals(0, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.outText().contains("Local JVMs"), c.outText());
  }

  @Test
  void tailWithUnattachablePidFailsWithDiscoveryMessage() {
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      // 2^28 is beyond any pid_max: no process, no repository
      Integer rc = new CommandLine(new Main()).execute("tail", "99999999");
      assertEquals(1, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.errText().contains("Error:"), c.errText());
    assertTrue(
        c.errText().contains("--repository") || c.errText().contains("repository"), c.errText());
  }

  @Test
  void tailWithMissingRepositoryDirFails() {
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc =
          new CommandLine(new Main())
              .execute("tail", "1", "--repository", tmp.resolve("nope").toString());
      assertEquals(1, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.errText().contains("repository directory not found"), c.errText());
  }

  @Test
  void tailRejectsNonEventsFilterBeforeOpeningTheStream() throws Exception {
    Path emptyRepo = Files.createDirectories(tmp.resolve("empty-repo"));
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc =
          new CommandLine(new Main())
              .execute("tail", "1", "--repository", emptyRepo.toString(), "metadata");
      assertEquals(1, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.errText().contains("events root"), c.errText());
  }

  @Test
  void tailRejectsUnknownFormat() throws Exception {
    Path emptyRepo = Files.createDirectories(tmp.resolve("empty-repo2"));
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc =
          new CommandLine(new Main())
              .execute("tail", "1", "--repository", emptyRepo.toString(), "--format", "xml");
      assertEquals(1, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.errText().contains("unknown format"), c.errText());
  }

  @Test
  void tailHelpMentionsRepositoryAndLimit() {
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc = new CommandLine(new Main()).execute("tail", "--help");
      assertEquals(0, rc);
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
    assertTrue(c.outText().contains("--repository"), c.outText());
    assertTrue(c.outText().contains("--limit"), c.outText());
  }

  private Object[] run(String... args) {
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    try {
      Integer rc = new CommandLine(new Main()).execute(args);
      return new Object[] {rc, c.errText()};
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
    }
  }

  // ---- tail --jmx (#186): argument checks, before any connection ----

  @Test
  void tailJmxTakesAFilterButNoPid() {
    Object[] r = run("tail", "--jmx", "localhost:1", "1234");
    assertEquals(2, r[0]);
    assertTrue(
        ((String) r[1]).contains("with --jmx, give only the filter (no PID): 1234"), (String) r[1]);
    r = run("tail", "--jmx", "localhost:1", "1234", "events/jdk.X");
    assertEquals(2, r[0]);
    assertTrue(
        ((String) r[1]).contains("with --jmx, give only the filter (no PID)"), (String) r[1]);
  }

  @Test
  void tailJmxRefusesARepositoryAndABadAddress() {
    Object[] r = run("tail", "--jmx", "localhost:1", "--repository", tmp.toString());
    assertEquals(2, r[0]);
    assertTrue(
        ((String) r[1]).contains("--repository is for a JVM on this machine"), (String) r[1]);
    r = run("tail", "--jmx", "localhost");
    assertEquals(2, r[0]);
    assertTrue(((String) r[1]).contains("--jmx takes host:port"), (String) r[1]);
  }

  @Test
  void tailUserNeedsJmxAndAPidIsStillRequiredWithoutIt() {
    Object[] r = run("tail", "--user", "ops", "1");
    assertEquals(2, r[0]);
    assertTrue(((String) r[1]).contains("--user applies to --jmx"), (String) r[1]);
    r = run("tail");
    assertEquals(2, r[0]);
    assertTrue(
        ((String) r[1]).contains("give the target's PID, or --jmx host:port"), (String) r[1]);
    r = run("tail", "events/jdk.ExecutionSample");
    assertEquals(2, r[0]);
    assertTrue(
        ((String) r[1])
            .contains("the first argument is the target's PID, got: events/jdk.ExecutionSample"),
        (String) r[1]);
  }

  @Test
  void tailJmxBadFilterFailsBeforeConnecting() {
    // nothing listens on port 1: a connection attempt would say "cannot reach"
    Object[] r = run("tail", "--jmx", "localhost:1", "metadata/jdk.X");
    assertEquals(1, r[0]);
    assertFalse(((String) r[1]).contains("cannot reach"), (String) r[1]);
  }

  @Test
  void tailJmxReportsAnUnreachableAgent() {
    Object[] r = run("tail", "--jmx", "localhost:1", "--limit", "1");
    assertEquals(1, r[0]);
    assertTrue(
        ((String) r[1]).contains("Error: cannot reach a JMX agent at localhost:1:"), (String) r[1]);
  }

  @jdk.jfr.Name("test.CliProbe")
  static class CliProbe extends jdk.jfr.Event {
    int seq;
  }

  @Test
  void tailJmxExitsOneWhenTheConnectionIsLost() throws Exception {
    int port;
    try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    java.rmi.registry.Registry registry = java.rmi.registry.LocateRegistry.createRegistry(port);
    javax.management.remote.JMXConnectorServer server =
        javax.management.remote.JMXConnectorServerFactory.newJMXConnectorServer(
            new javax.management.remote.JMXServiceURL(
                "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi"),
            null,
            java.lang.management.ManagementFactory.getPlatformMBeanServer());
    server.start();
    java.util.concurrent.atomic.AtomicBoolean stop =
        new java.util.concurrent.atomic.AtomicBoolean();
    Thread events =
        new Thread(
            () -> {
              for (int i = 0; !stop.get(); i++) {
                CliProbe e = new CliProbe();
                e.seq = i;
                e.commit();
                try {
                  Thread.sleep(10);
                } catch (InterruptedException ex) {
                  return;
                }
              }
            });
    events.setDaemon(true);
    events.start();
    // the agent goes away mid-tail, as a target that exits or a network that drops
    Thread dropper =
        new Thread(
            () -> {
              try {
                Thread.sleep(4_000);
                server.stop();
                java.rmi.server.UnicastRemoteObject.unexportObject(registry, true);
              } catch (Exception ignored) {
                // the test fails on the exit code if the agent stays up
              }
            });
    dropper.setDaemon(true);
    dropper.start();
    Captured c = new Captured();
    System.setOut(c.outStream());
    System.setErr(c.errStream());
    Integer rc;
    try {
      rc =
          new CommandLine(new Main())
              .execute(
                  "tail",
                  "--jmx",
                  "127.0.0.1:" + port,
                  "events/test.CliProbe | count()",
                  "--every",
                  "1s");
    } finally {
      System.setOut(c.origOut);
      System.setErr(c.origErr);
      stop.set(true);
      dropper.join(10_000);
    }
    String out = c.outText();
    assertTrue(
        out.contains("tail finished (error: connection to 127.0.0.1:" + port + " lost"), out);
    assertTrue(out.contains("final result at"), "the final result is still printed: " + out);
    assertEquals(1, rc, out + c.errText());
  }
}
