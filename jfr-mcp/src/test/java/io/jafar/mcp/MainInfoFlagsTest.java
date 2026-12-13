package io.jafar.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code --version} and {@code --help} print and exit. Before they were handled, the server ignored
 * both and started the SSE server on port 3000, so the JVM never exited. These run the real entry
 * point in a fresh JVM: the exit, stdout and the class-load log can only be seen from outside.
 */
class MainInfoFlagsTest {

  @Test
  void versionPrintsNameAndVersionAndExitsWithoutLoadingTheServer(@TempDir Path tmp)
      throws Exception {
    List<String> out = runMain(tmp, "--version");
    assertEquals(List.of(Main.versionLine()), out);
    assertTrue(Main.versionLine().matches("jafar-mcp \\S+"), Main.versionLine());
  }

  @Test
  void helpPrintsUsageAndExitsWithoutLoadingTheServer(@TempDir Path tmp) throws Exception {
    List<String> out = runMain(tmp, "--help");
    assertEquals(Main.USAGE.lines().toList(), out);
    assertTrue(out.get(0).startsWith("Usage: jafar-mcp"), out.get(0));
  }

  @Test
  void shortHelpFlagWorksToo(@TempDir Path tmp) throws Exception {
    assertEquals(Main.USAGE.lines().toList(), runMain(tmp, "--stdio", "-h"));
  }

  @Test
  void flagsAreRecognisedAnywhereOnTheCommandLine() {
    assertTrue(Main.versionRequested(new String[] {"--version"}));
    assertTrue(Main.versionRequested(new String[] {"--stdio", "--version"}));
    assertFalse(Main.versionRequested(new String[] {"--stdio"}));
    assertFalse(Main.versionRequested(new String[] {}));
    assertTrue(Main.helpRequested(new String[] {"--help"}));
    assertTrue(Main.helpRequested(new String[] {"--stdio", "-h"}));
    assertFalse(Main.helpRequested(new String[] {"--stdio", "--attach"}));
  }

  /** Runs io.jafar.mcp.Main in a fresh JVM; asserts it exits 0 without loading the server. */
  private static List<String> runMain(Path tmp, String... args) throws Exception {
    Path classLog = tmp.resolve("class-load.log");
    Path stdout = tmp.resolve("stdout.txt");
    Path stderr = tmp.resolve("stderr.txt");
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-Xlog:class+load:file=" + classLog);
    cmd.add("-Djafar.state.dir=" + tmp.resolve("state"));
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add("io.jafar.mcp.Main");
    cmd.addAll(List.of(args));
    Process jvm =
        new ProcessBuilder(cmd)
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile())
            .start();
    jvm.getOutputStream().close();

    boolean exited = jvm.waitFor(30, TimeUnit.SECONDS);
    if (!exited) {
      jvm.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
    }
    assertTrue(
        exited, String.join(" ", args) + " did not exit; stderr: " + Files.readString(stderr));
    assertEquals(0, jvm.exitValue(), "stderr: " + Files.readString(stderr));

    List<String> loaded = Files.readAllLines(classLog);
    for (String heavy :
        List.of("io.jafar.mcp.JafarMcpServer ", "org.eclipse.jetty.", "io.modelcontextprotocol.")) {
      assertFalse(
          loaded.stream().anyMatch(l -> l.contains(heavy)),
          String.join(" ", args) + " loaded " + heavy.trim() + ", which only the server needs");
    }
    return Files.readAllLines(stdout);
  }
}
