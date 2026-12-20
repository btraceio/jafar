package io.jafar.shell.unified;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * {@code show ${v} | <pipeline>} on a recording runs the pipeline on the variable's rows, as in
 * jfr-shell. The line was substituted as text, so {@code ${v}} became its first value and {@code
 * show ${v} | count()} failed with "Unknown root: ...".
 */
class ShowVariableTest {
  private static final Path RECORDING =
      Path.of("..", "parser-core", "src", "test", "resources", "test-ap.jfr")
          .toAbsolutePath()
          .normalize();

  /** The output of each line, in order, from one shell. */
  private static String[] run(String... lines) throws Exception {
    String[] outs = new String[lines.length];
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream print = new PrintStream(out, true);
    try (Shell shell = Shell.forScript(print, print)) {
      shell.execute("open " + RECORDING);
      for (int i = 0; i < lines.length; i++) {
        out.reset();
        shell.execute(lines[i]);
        outs[i] = out.toString();
      }
    }
    return outs;
  }

  @Test
  void aProjectedVariablePipesTheValuesItNames() throws Exception {
    String[] out =
        run(
            "set v = events/jdk.ExecutionSample/startTime",
            "show ${v} | stats() --format json",
            "show events/jdk.ExecutionSample/startTime | stats() --format json");
    assertFalse(out[1].contains("Unknown root"), out[1]);
    assertFalse(out[1].isBlank(), "no output");
    assertEquals(out[2], out[1]);
  }

  @Test
  void aRowVariablePipesItsRows() throws Exception {
    String[] out =
        run(
            "set w = events/jdk.ExecutionSample | select(startTime, state)",
            "show ${w} | count() --format json",
            "show events/jdk.ExecutionSample | select(startTime, state) | count() --format json",
            "set n = 2",
            "show ${w} | head(${n}) --limit ${n} --format json",
            "show events/jdk.ExecutionSample | select(startTime, state) | head(2) --format json");
    assertFalse(out[1].contains("Unknown root"), out[1]);
    assertEquals(out[2], out[1]);
    assertEquals(out[5], out[4]);
  }
}
