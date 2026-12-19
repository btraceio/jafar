package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A decorated event lists the event's own fields in their order, then the decorator's. Its entries
 * were collected in a HashSet, ordered by key and value hashes (identity hashes for nested events),
 * so {@code decorateByKey(...)} printed its columns in another order on every run and in each
 * shell.
 */
class DecoratedEventMapOrderTest {

  @Test
  void decoratedEventKeepsTheEventsFieldOrderThenTheDecorators() {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("startTime", 1L);
    event.put("duration", 2L);
    event.put("eventThread", new Object()); // hashes by identity
    event.put("bytesRead", 3L);
    event.put("path", "/tmp/a");
    Map<String, Object> decorator = new LinkedHashMap<>();
    decorator.put("javaName", "main");
    decorator.put("group", "system");

    Decorators.DecoratedEventMap decorated =
        new Decorators.DecoratedEventMap(event, List.of(decorator), List.of("javaName", "group"));

    assertEquals(
        List.of(
            "startTime",
            "duration",
            "eventThread",
            "bytesRead",
            "path",
            "$decorator.javaName",
            "$decorator.group"),
        List.copyOf(decorated.keySet()));
  }
}
