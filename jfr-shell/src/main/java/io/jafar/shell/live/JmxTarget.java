package io.jafar.shell.live;

import java.util.Locale;

/**
 * A remote JVM's JMX agent, given as {@code host:port} (issue #186): the port of the target's
 * {@code -Dcom.sun.management.jmxremote.port}. An IPv6 address is written in brackets, {@code
 * [::1]:9091}.
 *
 * @param host the host name or address, without brackets
 * @param port the JMX agent's RMI registry port, 1 to 65535
 */
public record JmxTarget(String host, int port) {

  /** Parses {@code host:port} or {@code [ipv6]:port}; throws with the expected form otherwise. */
  public static JmxTarget parse(String text) {
    String usage = "--jmx takes host:port (an IPv6 address in brackets: [::1]:9091), got: " + text;
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException(usage);
    }
    String host;
    String portText;
    if (text.startsWith("[")) {
      int close = text.indexOf(']');
      if (close < 2 || close + 1 >= text.length() || text.charAt(close + 1) != ':') {
        throw new IllegalArgumentException(usage);
      }
      host = text.substring(1, close);
      portText = text.substring(close + 2);
    } else {
      int colon = text.lastIndexOf(':');
      if (colon <= 0 || text.indexOf(':') != colon) {
        // no port, no host, or an unbracketed IPv6 address
        throw new IllegalArgumentException(usage);
      }
      host = text.substring(0, colon);
      portText = text.substring(colon + 1);
    }
    int port;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(usage);
    }
    if (port < 1 || port > 65535 || host.isBlank()) {
      throw new IllegalArgumentException(usage);
    }
    return new JmxTarget(host, port);
  }

  /** The JMX service URL of the platform agent's RMI connector at this address. */
  public String serviceUrl() {
    return "service:jmx:rmi:///jndi/rmi://" + hostForUrl() + ":" + port + "/jmxrmi";
  }

  private String hostForUrl() {
    return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
  }

  /** {@code host:port} as the user wrote it (IPv6 in brackets). */
  @Override
  public String toString() {
    return hostForUrl() + ":" + port;
  }

  /** A file-name-safe label, for the session's synthetic path. */
  String label() {
    return (host + "-" + port).replaceAll("[^A-Za-z0-9._-]", "_").toLowerCase(Locale.ROOT);
  }
}
