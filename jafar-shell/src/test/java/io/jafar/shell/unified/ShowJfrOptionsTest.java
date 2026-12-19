package io.jafar.shell.unified;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * {@code show} options on a JFR session, read as jfr-shell reads them (ShowLine): this shell
 * removed {@code --limit} and {@code --format} from the whole line with regular expressions, inside
 * string literals too, and rejected {@code metadata/<type> --tree} with "Trailing characters".
 */
class ShowJfrOptionsTest {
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
  void anOptionWordInALiteralIsPartOfThePattern() throws Exception {
    // The regex made it [sampledThread/javaName ~ ""], which every event matches, and cut to 5
    String out =
        run(
            "show events/jdk.ExecutionSample[sampledThread/javaName ~ \"--limit 5\"] | count()"
                + " --format json");
    assertTrue(Pattern.compile("\"count\"\\s*:\\s*0\\b").matcher(out).find(), out);
  }

  @Test
  void anUnknownOptionIsAnError() throws Exception {
    String out = run("show events/jdk.ExecutionSample --limitt 2");
    assertTrue(out.contains("Unknown option: --limitt"), out);
  }

  @Test
  void metadataTreeRenders() throws Exception {
    String out = run("show metadata/jdk.types.StackTrace --tree --depth 1");
    assertFalse(out.contains("Trailing characters"), out);
    assertTrue(out.contains("frames: jdk.types.StackFrame[]"), out);
    // --depth 1 expands the field types one level
    assertTrue(out.contains("jdk.types.StackFrame\n"), out);
  }
}
