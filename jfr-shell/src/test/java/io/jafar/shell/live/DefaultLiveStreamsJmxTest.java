package io.jafar.shell.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.HashMap;
import java.util.Map;
import javax.management.remote.JMXAuthenticator;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXPrincipal;
import javax.management.remote.JMXServiceURL;
import javax.security.auth.Subject;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link DefaultLiveStreams#attachJmx} against a real JMX RMI connector (#186), served by this JVM:
 * the events this JVM commits come back through {@code RemoteRecordingStream}.
 */
class DefaultLiveStreamsJmxTest {

  @jdk.jfr.Name("test.JmxProbe")
  static class JmxProbe extends jdk.jfr.Event {
    int seq;
  }

  private Registry registry;
  private JMXConnectorServer server;

  private JmxTarget serve(JMXAuthenticator authenticator) throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0)) {
      port = s.getLocalPort();
    }
    registry = LocateRegistry.createRegistry(port);
    Map<String, Object> env = new HashMap<>();
    if (authenticator != null) {
      env.put(JMXConnectorServer.AUTHENTICATOR, authenticator);
    }
    JmxTarget target = new JmxTarget("127.0.0.1", port);
    server =
        JMXConnectorServerFactory.newJMXConnectorServer(
            new JMXServiceURL(target.serviceUrl()),
            env,
            ManagementFactory.getPlatformMBeanServer());
    server.start();
    return target;
  }

  @AfterEach
  void stop() throws Exception {
    if (server != null) {
      server.stop();
    }
    if (registry != null) {
      UnicastRemoteObject.unexportObject(registry, true);
    }
  }

  private static void streamsTheCommittedEvents(LiveStreamView session) throws Exception {
    assertEquals("running", session.getStreamState());
    long pid = ProcessHandle.current().pid();
    assertEquals((int) pid, session.getStatistics().get("pid"));
    int seen = 0;
    long deadline = System.currentTimeMillis() + 30_000;
    while (seen < 5 && System.currentTimeMillis() < deadline) {
      JmxProbe e = new JmxProbe();
      e.seq = seen;
      e.commit();
      RecordedEvent raw = session.pollEvent(200);
      if (raw != null && raw.getEventType().getName().equals("test.JmxProbe")) {
        seen++;
      }
    }
    assertEquals(5, seen, "test.JmxProbe events streamed over JMX");
  }

  @Test
  void streamsOverJmxWithoutCredentials() throws Exception {
    JmxTarget target = serve(null);
    try (LiveStreamView session = DefaultLiveStreams.INSTANCE.attachJmx(target, null, null)) {
      streamsTheCommittedEvents(session);
    }
  }

  @Test
  void streamsOverJmxWithCredentialsAndRefusesWrongOnes() throws Exception {
    JmxTarget target =
        serve(
            credentials -> {
              String[] pair = (String[]) credentials;
              if (pair == null || !"ops".equals(pair[0]) || !"s3cret".equals(pair[1])) {
                throw new SecurityException("Authentication failed");
              }
              Subject subject = new Subject();
              subject.getPrincipals().add(new JMXPrincipal(pair[0]));
              return subject;
            });
    try (LiveStreamView session =
        DefaultLiveStreams.INSTANCE.attachJmx(target, "ops", "s3cret".toCharArray())) {
      streamsTheCommittedEvents(session);
    }
    IOException refused =
        assertThrows(
            IOException.class,
            () -> DefaultLiveStreams.INSTANCE.attachJmx(target, "ops", "wrong".toCharArray()));
    assertEquals("JMX agent at " + target + " refused the credentials", refused.getMessage());
    IOException none =
        assertThrows(
            IOException.class, () -> DefaultLiveStreams.INSTANCE.attachJmx(target, null, null));
    assertEquals(
        "JMX agent at " + target + " requires credentials: give --user NAME", none.getMessage());
  }

  @Test
  void aStoppedAgentEndsTheSessionWithAnError() throws Exception {
    JmxTarget target = serve(null);
    try (LiveStreamView session = DefaultLiveStreams.INSTANCE.attachJmx(target, null, null)) {
      streamsTheCommittedEvents(session);
      server.stop();
      server = null;
      UnicastRemoteObject.unexportObject(registry, true);
      registry = null;
      long stopped = System.currentTimeMillis();
      long deadline = stopped + 30_000;
      while (!session.isClosed() && System.currentTimeMillis() < deadline) {
        Thread.sleep(100);
      }
      assertTrue(session.isClosed(), "a lost connection closes the session");
      long took = System.currentTimeMillis() - stopped;
      // the next ping, every DefaultLiveStreams.PING_PERIOD, fails
      assertTrue(took < 8_000, "noticed within a few seconds, took " + took + " ms");
      assertEquals("error: connection to " + target + " lost", session.getStreamState());
    }
  }

  @Test
  void anUnreachableAgentIsReported() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0)) {
      port = s.getLocalPort();
    }
    JmxTarget target = new JmxTarget("127.0.0.1", port);
    IOException e =
        assertThrows(
            IOException.class, () -> DefaultLiveStreams.INSTANCE.attachJmx(target, null, null));
    assertNotNull(e.getMessage());
    assertTrue(
        e.getMessage().startsWith("cannot reach a JMX agent at " + target + ": "), e.getMessage());
  }
}
