package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code ~} matches anywhere in the value, as the pprof and OTLP paths read it; {@code ^...$}
 * anchors it. It used to need the whole value, so {@code ~ "pekko"} matched nothing.
 */
class RegexOperatorTest {

  private static boolean pipelineMatch(Object value, String pattern) {
    return MatchEngine.matchOp(value, JfrPath.Op.REGEX, pattern);
  }

  /** The per-event route: a [...] filter on events, evaluated by MatchEngine.compare. */
  private static boolean bracketMatch(Object value, String pattern) {
    var q = JfrPathParser.parse("events/x[name ~ \"" + pattern + "\"]");
    return MatchEngine.matchesEvent(q, "x", Map.of("name", value), JfrPath.MatchMode.ANY);
  }

  @Test
  void matchesAnywhereInTheValue() {
    String thread = "pekko-actor-system.default-dispatcher-7";
    assertTrue(pipelineMatch(thread, "pekko"));
    assertTrue(bracketMatch(thread, "pekko"));
    assertTrue(pipelineMatch(thread, "dispatcher-\\d+"));
    assertTrue(bracketMatch(thread, "default"));
  }

  @Test
  void anchorsStillMatchTheWholeValue() {
    assertTrue(pipelineMatch("RUNNABLE", "^RUNNABLE$"));
    assertFalse(pipelineMatch("NOT_RUNNABLE", "^RUNNABLE$"));
    assertFalse(bracketMatch("NOT_RUNNABLE", "^RUNNABLE$"));
    assertTrue(bracketMatch("RUNNABLE", "^RUN"));
  }

  @Test
  void noMatchIsStillNoMatch() {
    assertFalse(pipelineMatch("main", "pekko"));
    assertFalse(bracketMatch("main", "pekko"));
  }
}
