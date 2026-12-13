package io.jafar.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code --version} prints the server's name and version and exits. Before it was handled, the
 * server ignored the flag and started the SSE server on port 3000, so the JVM never exited. This
 * runs the real entry point in a fresh JVM: the exit, the stdout line and the class-load log can
 * only be seen from outside.
 */
class MainVersionTest {

  @Test
  void versionPrintsNameAndVersionAndExitsWithoutLoadingTheServer(@TempDir Path tmp)
      throws Exception {
    Path classLog = tmp.resolve("class-load.log");
    Path stdout = tmp.resolve("stdout.txt");
    Process jvm =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xlog:class+load:file=" + classLog,
                "-Djafar.state.dir=" + tmp.resolve("state"),
                "-cp",
                System.getProperty("java.class.path"),
                "io.jafar.mcp.Main",
                "--version")
            .redirectOutput(stdout.toFile())
            .redirectError(tmp.resolve("stderr.txt").toFile())
            .start();
    jvm.getOutputStream().close();

    boolean exited = jvm.waitFor(30, TimeUnit.SECONDS);
    if (!exited) {
      jvm.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
    }
    assertTrue(
        exited, "--version did not exit; stderr: " + Files.readString(tmp.resolve("stderr.txt")));
    assertEquals(0, jvm.exitValue());
    assertEquals(List.of(Main.versionLine()), Files.readAllLines(stdout));
    assertTrue(Main.versionLine().matches("jafar-mcp \\S+"), Main.versionLine());

    List<String> loaded = Files.readAllLines(classLog);
    for (String heavy :
        List.of("io.jafar.mcp.JafarMcpServer ", "org.eclipse.jetty.", "io.modelcontextprotocol.")) {
      assertFalse(
          loaded.stream().anyMatch(l -> l.contains(heavy)),
          "--version loaded " + heavy.trim() + ", which only the server needs");
    }
  }

  @Test
  void versionFlagIsRecognisedAnywhereOnTheCommandLine() {
    assertTrue(Main.versionRequested(new String[] {"--version"}));
    assertTrue(Main.versionRequested(new String[] {"--stdio", "--version"}));
    assertFalse(Main.versionRequested(new String[] {"--stdio"}));
    assertFalse(Main.versionRequested(new String[] {}));
  }
}
