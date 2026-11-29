package io.jafar.shell.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXServiceURL;
import javax.rmi.ssl.SslRMIClientSocketFactory;
import org.junit.jupiter.api.Test;

/**
 * {@link DefaultLiveStreams#connect} (#332): a registry that does not answer as plain RMI is looked
 * up again over TLS; any other failure is not retried.
 */
class RegistryTlsFallbackTest {

  private static final JMXServiceURL URL;

  static {
    try {
      URL = new JMXServiceURL(new JmxTarget("db", 9091).serviceUrl());
    } catch (java.net.MalformedURLException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /** As the JDK reports a TLS registry to a plain lookup. */
  private static IOException nonJrmp() {
    return new IOException(
        "Failed to retrieve RMIServer stub",
        new javax.naming.CommunicationException("non-JRMP server at remote endpoint"));
  }

  private final List<Map<String, ?>> attempts = new ArrayList<>();
  private final JMXConnector connected =
      (JMXConnector)
          java.lang.reflect.Proxy.newProxyInstance(
              getClass().getClassLoader(), new Class<?>[] {JMXConnector.class}, (p, m, a) -> null);

  @Test
  void aTlsRegistryIsLookedUpAgainOverTls() throws Exception {
    Map<String, Object> env = new HashMap<>();
    env.put(JMXConnector.CREDENTIALS, new String[] {"ops", "s3cret"});
    JMXConnector result =
        DefaultLiveStreams.connect(
            URL,
            env,
            (url, e) -> {
              attempts.add(e);
              if (!e.containsKey(DefaultLiveStreams.REGISTRY_SOCKET_FACTORY)) {
                throw nonJrmp();
              }
              return connected;
            });
    assertSame(connected, result);
    assertEquals(2, attempts.size());
    assertInstanceOf(
        SslRMIClientSocketFactory.class,
        attempts.get(1).get(DefaultLiveStreams.REGISTRY_SOCKET_FACTORY));
    assertTrue(attempts.get(1).containsKey(JMXConnector.CREDENTIALS), "the credentials go along");
    assertNull(
        env.get(DefaultLiveStreams.REGISTRY_SOCKET_FACTORY), "the caller's env is not changed");
  }

  @Test
  void aPlainRegistryIsConnectedOnce() throws Exception {
    DefaultLiveStreams.connect(
        URL,
        new HashMap<>(),
        (url, e) -> {
          attempts.add(e);
          return connected;
        });
    assertEquals(1, attempts.size());
    assertFalse(attempts.get(0).containsKey(DefaultLiveStreams.REGISTRY_SOCKET_FACTORY));
  }

  @Test
  void otherFailuresAreNotRetried() {
    IOException refused = new IOException("Connection refused");
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                DefaultLiveStreams.connect(
                    URL,
                    new HashMap<>(),
                    (url, env) -> {
                      attempts.add(env);
                      throw refused;
                    }));
    assertSame(refused, e);
    assertEquals(1, attempts.size());
  }

  @Test
  void aFailedTlsLookupSaysBoth() {
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                DefaultLiveStreams.connect(
                    URL,
                    new HashMap<>(),
                    (url, env) -> {
                      attempts.add(env);
                      if (env.containsKey(DefaultLiveStreams.REGISTRY_SOCKET_FACTORY)) {
                        throw new IOException(
                            "Failed to retrieve RMIServer stub",
                            new javax.net.ssl.SSLHandshakeException(
                                "unable to find valid certification path to requested target"));
                      }
                      throw nonJrmp();
                    }));
    assertEquals(
        "its RMI registry is not plain RMI, and over TLS: unable to find valid certification"
            + " path to requested target",
        e.getMessage());
    assertEquals(2, attempts.size());
    assertEquals(2, e.getSuppressed().length);
  }
}
