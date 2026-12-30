package io.jafar.shell.unified;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.shell.JfrModule;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * VIREL recordings open in this shell. The parser reads them, but the shell picks a module by its
 * {@code canHandle}, and the JFR module's knew the JFR magic only: "No module can handle file".
 */
class OpenVirelTest {
  private static final Path DIR =
      Path.of("..", "parser-core", "src", "test", "resources", "virel")
          .toAbsolutePath()
          .normalize();

  @TempDir Path tmp;

  private static String run(Path recording, String query) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream print = new PrintStream(out, true);
    try (Shell shell = Shell.forScript(print, print)) {
      shell.execute("open " + recording);
      shell.execute(query);
    }
    return out.toString();
  }

  private static long count(Path recording) throws Exception {
    String out = run(recording, "show events/virel.bench.event | count() --format json");
    Matcher m = Pattern.compile("\"count\"\\s*:\\s*(\\d+)\\b").matcher(out);
    assertTrue(m.find(), out);
    return Long.parseLong(m.group(1));
  }

  @Test
  void aNativeChunkFileOpens() throws Exception {
    for (String name : new String[] {"fin", "stream", "multi", "deferred"}) {
      // <name>.expected is the reference reader's decode, one event per line
      long expected;
      try (var lines = Files.lines(DIR.resolve(name + ".expected"))) {
        expected = lines.filter(l -> l.startsWith("virel.bench.event\t")).count();
      }
      assertTrue(expected > 0, name + " has events");
      assertEquals(expected, count(DIR.resolve(name + ".virl")), name);
    }
  }

  @Test
  void aContainerOpens() throws Exception {
    assertTrue(count(DIR.resolve("mixed.virc")) > 0);
  }

  @Test
  void theMagicDecidesNotTheName() throws Exception {
    Path renamed = Files.copy(DIR.resolve("fin.virl"), tmp.resolve("recording.bin"));
    assertEquals(count(DIR.resolve("fin.virl")), count(renamed));
  }

  @Test
  void otherContentIsRefusedWhateverItsName() throws Exception {
    for (String content : new String[] {"", "VIR", "VIRX....", "VIRC", "VIRC....", "FLR", "text"}) {
      for (String ext : new String[] {"virl", "virc", "jfr"}) {
        Path file = tmp.resolve("other." + ext);
        Files.write(file, content.getBytes(StandardCharsets.US_ASCII));
        assertFalse(new JfrModule().canHandle(file), content + " in " + file);
      }
    }
  }
}
