package io.jafar.shell.unified;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * JfrPath string templates in this shell: its variable substitution read {@code ${path}} in {@code
 * select("File: ${path}" as d)} as a shell variable and failed with "Variable substitution failed:
 * Undefined variable". jfr-shell's side is ShowQeFindingsTest.
 */
class QueryTemplateTest {
  private static final Path RECORDING =
      Path.of("..", "parser-core", "src", "test", "resources", "test-ap.jfr")
          .toAbsolutePath()
          .normalize();

  private static String run(String... lines) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream print = new PrintStream(out, true);
    try (Shell shell = Shell.forScript(print, print)) {
      shell.execute("open " + RECORDING);
      for (String line : lines) {
        shell.execute(line);
      }
    }
    return out.toString();
  }

  @Test
  void templateInABareQuery() throws Exception {
    String out =
        run("events/jdk.ExecutionSample | select(\"T=${sampledThread/javaName}\" as t) | head(1)");
    assertTrue(out.contains("T=worker-"), out);
    assertFalse(out.contains("Undefined variable"), out);
  }

  @Test
  void templateInAShowAndInASetQuery() throws Exception {
    String out =
        run(
            "show events/jdk.ExecutionSample | groupBy(\"${state}\", agg=count)",
            "set t = events/jdk.ExecutionSample | select(\"T=${sampledThread/javaName}\" as t)"
                + " | head(1)",
            "echo first: ${t}");
    assertTrue(out.contains("STATE_RUNNABLE"), out);
    assertTrue(out.contains("first: T=worker-"), out);
  }

  @Test
  void variableOutsideALiteralIsStillAVariable() throws Exception {
    String out = run("set n = 1", "events/jdk.ExecutionSample/state | head(${n})");
    assertTrue(out.contains("STATE_RUNNABLE"), out);
    out = run("events/jdk.ExecutionSample | head(${nosuch})");
    assertTrue(out.contains("Undefined variable"), out);
  }
}
