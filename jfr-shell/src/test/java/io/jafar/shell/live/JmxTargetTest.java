package io.jafar.shell.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** {@code --jmx host:port} (#186). */
class JmxTargetTest {

  @Test
  void hostAndPort() {
    JmxTarget t = JmxTarget.parse("prod.example:9091");
    assertEquals(new JmxTarget("prod.example", 9091), t);
    assertEquals("service:jmx:rmi:///jndi/rmi://prod.example:9091/jmxrmi", t.serviceUrl());
    assertEquals("prod.example:9091", t.toString());
    assertEquals("prod.example-9091", t.label());
  }

  @Test
  void ipv6InBrackets() {
    JmxTarget t = JmxTarget.parse("[::1]:9091");
    assertEquals(new JmxTarget("::1", 9091), t);
    assertEquals("service:jmx:rmi:///jndi/rmi://[::1]:9091/jmxrmi", t.serviceUrl());
    assertEquals("[::1]:9091", t.toString());
    assertEquals("__1-9091", t.label());
  }

  @Test
  void malformedIsRefusedWithTheForm() {
    for (String text :
        new String[] {
          "",
          "host",
          "host:",
          ":9091",
          "host:0",
          "host:65536",
          "host:port",
          "::1:9091",
          "[::1]9091",
          "[]:9091",
          "[::1]:"
        }) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> JmxTarget.parse(text), text);
      assertEquals(
          "--jmx takes host:port (an IPv6 address in brackets: [::1]:9091), got: " + text,
          e.getMessage());
    }
  }
}
