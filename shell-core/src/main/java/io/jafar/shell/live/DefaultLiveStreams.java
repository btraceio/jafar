package io.jafar.shell.live;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnectionNotification;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import jdk.jfr.consumer.EventStream;
import jdk.management.jfr.RemoteRecordingStream;

/**
 * Production {@link LiveStreams}: hsperfdata discovery + {@link EventStream#openRepository(Path)}
 * on this machine, {@link RemoteRecordingStream} over JMX for a remote JVM.
 */
public final class DefaultLiveStreams implements LiveStreams {

  public static final LiveStreams INSTANCE = new DefaultLiveStreams();

  private DefaultLiveStreams() {}

  @Override
  public List<JvmProcess> listLocalJvm() {
    return JvmProcesses.listLocalJvm();
  }

  @Override
  public Path findRepository(int pid) throws IOException {
    // JvmProcesses.findRepository throws the descriptive IOException (searched temp base +
    // --repository hint) and never returns empty — no wrapper message on top of it.
    return JvmProcesses.findRepository(pid);
  }

  @Override
  public LiveStreamView attach(int pid, Path repository) throws IOException {
    // Hardening at attach time (planted-directory defense + TOCTOU narrowing): applies to
    // discovery-found AND explicitly user-supplied --repository paths. The check is boolean —
    // the message enumerates the possible rejection reasons honestly.
    if (!JvmProcesses.isPlausibleRepository(repository, pid, System.getProperty("user.name"))) {
      throw new IOException(
          "Repository "
              + repository
              + " is not a plausible tail source for PID "
              + pid
              + "; it was rejected because it failed one or more of: symlinked path, not owned"
              + " by the current user, no regular file inside, target not alive, directory"
              + " predates the target start; pass the right directory with --repository");
    }
    LiveJfrSession session =
        new LiveJfrSession(pid, repository, "jfr-live", EventStream::openRepository);
    session.start();
    return session;
  }

  /** How often a remote session checks that its target answers, and how long it waits. */
  static final Duration PING_PERIOD = Duration.ofSeconds(2);

  static final Duration PING_TIMEOUT = Duration.ofSeconds(10);

  /** How long {@code connect --jmx} waits for the agent (a firewalled port never answers). */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

  @Override
  public LiveStreamView attachJmx(JmxTarget target, String user, char[] password)
      throws IOException {
    Map<String, Object> env = new HashMap<>();
    if (user != null) {
      // The JMX API takes the password as a String, and the connector keeps it for reconnects
      env.put(
          JMXConnector.CREDENTIALS,
          new String[] {user, password == null ? "" : new String(password)});
    }
    String unreachable = "cannot reach a JMX agent at " + target + ": ";
    JMXServiceURL url = new JMXServiceURL(target.serviceUrl());
    JMXConnector connector;
    try {
      connector =
          JmxWatchdog.open(() -> connect(url, env, JMXConnectorFactory::connect), CONNECT_TIMEOUT);
    } catch (java.util.concurrent.TimeoutException e) {
      throw new IOException(
          unreachable + "no answer within " + CONNECT_TIMEOUT.toSeconds() + "s", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(unreachable + "interrupted", e);
    } catch (SecurityException e) {
      throw new IOException(
          user == null
              ? "JMX agent at " + target + " requires credentials: give --user NAME"
              : "JMX agent at " + target + " refused the credentials",
          e);
    } catch (IOException e) {
      throw new IOException(unreachable + rootMessage(e), e);
    }
    // Listening from here on: a connection lost before the session exists fails the attach
    AtomicReference<LiveJfrSession> holder = new AtomicReference<>();
    AtomicReference<String> lostEarly = new AtomicReference<>();
    String lost = "connection to " + target + " lost";
    Consumer<String> onLost =
        reason -> {
          LiveJfrSession session = holder.get();
          if (session != null) {
            session.connectionLost(reason);
          } else {
            lostEarly.compareAndSet(null, reason);
          }
        };
    // CLOSED when the agent closed the connection, FAILED when the connector gave up on it (and
    // CLOSED when this session closed it: connectionLost then returns, the session is closed)
    connector.addConnectionNotificationListener(
        (notification, handback) -> {
          if (JMXConnectionNotification.FAILED.equals(notification.getType())
              || JMXConnectionNotification.CLOSED.equals(notification.getType())) {
            onLost.accept(lost);
          }
        },
        null,
        null);
    RemoteRecordingStream stream = null;
    JmxWatchdog watchdog = null;
    try {
      MBeanServerConnection mbeans = connector.getMBeanServerConnection();
      int pid = -1;
      try {
        pid =
            (int)
                ManagementFactory.newPlatformMXBeanProxy(
                        mbeans, ManagementFactory.RUNTIME_MXBEAN_NAME, RuntimeMXBean.class)
                    .getPid();
      } catch (RuntimeException | IOException e) {
        // informational only: the session works without it
      }
      try {
        stream = new RemoteRecordingStream(mbeans);
      } catch (SecurityException e) {
        throw new IOException(
            "JMX user '"
                + user
                + "' may not start a recording on "
                + target
                + " (it needs readwrite access)",
            e);
      } catch (IOException | IllegalArgumentException e) {
        // IllegalArgumentException: the MXBean proxy, when the JVM has no FlightRecorderMXBean
        throw new IOException(
            "the JVM at " + target + " offers no JFR over JMX: " + rootMessage(e), e);
      }
      JmxWatchdog dog =
          new JmxWatchdog(
              mbeans::getMBeanCount,
              PING_PERIOD,
              PING_TIMEOUT,
              reason ->
                  onLost.accept(reason.startsWith("no answer") ? lost + ": " + reason : lost));
      watchdog = dog;
      LiveJfrSession session =
          LiveJfrSession.remote(
              pid,
              target,
              () -> {
                dog.close();
                connector.close();
              },
              stream);
      holder.set(session);
      if (lostEarly.get() != null) {
        throw new IOException(lostEarly.get());
      }
      session.start();
      return session;
    } catch (IOException | RuntimeException e) {
      if (watchdog != null) {
        watchdog.close();
      }
      if (stream != null) {
        try {
          stream.close(); // the recording it created on the target, and its local copy
        } catch (RuntimeException ignored) {
          // the attach failed; report that
        }
      }
      try {
        connector.close();
      } catch (IOException ignored) {
        // the attach failed; report that
      }
      throw e;
    }
  }

  /** How {@link #connect} opens a connector (the JDK's {@code JMXConnectorFactory::connect}). */
  @FunctionalInterface
  interface Connector {
    JMXConnector connect(JMXServiceURL url, Map<String, ?> env) throws IOException;
  }

  /** The JNDI property naming the socket factory the RMI registry lookup uses. */
  static final String REGISTRY_SOCKET_FACTORY = "com.sun.jndi.rmi.factory.socket";

  /**
   * Connects to the agent at {@code url}; when its RMI registry does not answer as plain RMI
   * ({@code non-JRMP server at remote endpoint}: the target set {@code
   * com.sun.management.jmxremote.registry.ssl=true}), looks it up again over TLS (#332). The TLS
   * lookup trusts what this JVM trusts ({@code javax.net.ssl.trustStore}), and presents this JVM's
   * key ({@code javax.net.ssl.keyStore}) when the agent asks for one. The connector's own TLS needs
   * nothing here: the registry hands out a stub that carries it.
   */
  static JMXConnector connect(JMXServiceURL url, Map<String, Object> env, Connector connector)
      throws IOException {
    try {
      return connector.connect(url, env);
    } catch (IOException plain) {
      if (!rootMessage(plain).contains("non-JRMP server")) {
        throw plain;
      }
      Map<String, Object> tls = new HashMap<>(env);
      tls.put(REGISTRY_SOCKET_FACTORY, new javax.rmi.ssl.SslRMIClientSocketFactory());
      try {
        return connector.connect(url, tls);
      } catch (IOException overTls) {
        // No cause: the message is what the user reads (rootMessage follows causes); both
        // attempts stay attached
        IOException failed =
            new IOException(
                "its RMI registry is not plain RMI, and over TLS: " + rootMessage(overTls));
        failed.addSuppressed(overTls);
        failed.addSuppressed(plain);
        throw failed;
      }
    }
  }

  private static String rootMessage(Throwable e) {
    Throwable root = e;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
  }

  @Override
  public Path searchedBase() {
    return JvmProcesses.tempBase();
  }
}
