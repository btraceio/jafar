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
 * {@code --version} and {@code --help} print and exit, and an unknown argument is a usage error
 * (exit 2). Before they were handled, the server ignored all three and started the SSE server on
 * port 3000, so the JVM never exited. These run the real entry point in a fresh JVM: the exit,
 * stdout and the class-load log can only be seen from outside.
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

  @Test
  void anUnknownArgumentIsAUsageErrorAndStartsNoServer(@TempDir Path tmp) throws Exception {
    Path stderr = tmp.resolve("stderr.txt");
    List<String> out = runMain(tmp, Main.USAGE_ERROR, "--port", "8080");
    assertEquals(List.of(), out, "a usage error writes nothing to stdout");
    List<String> err = Files.readAllLines(stderr);
    assertEquals("jafar-mcp: unknown argument: --port", err.get(0));
    assertEquals(Main.USAGE.lines().toList(), err.subList(1, err.size()));
  }

  @Test
  void aMistypedStdioFlagIsAnErrorNotAnHttpServer(@TempDir Path tmp) throws Exception {
    runMain(tmp, Main.USAGE_ERROR, "-stdio");
    assertEquals(
        "jafar-mcp: unknown argument: -stdio",
        Files.readAllLines(tmp.resolve("stderr.txt")).get(0));
  }

  @Test
  void helpStillWorksNextToAnUnknownArgument(@TempDir Path tmp) throws Exception {
    assertEquals(Main.USAGE.lines().toList(), runMain(tmp, "--bogus", "--help"));
  }

  @Test
  void onlyTheDocumentedOptionsAreKnown() {
    assertEquals(null, Main.firstUnknown(new String[] {"--stdio", "--attach"}));
    assertEquals(null, Main.firstUnknown(new String[] {}));
    assertEquals("--sse", Main.firstUnknown(new String[] {"--stdio", "--sse"}));
    assertEquals("stdio", Main.firstUnknown(new String[] {"stdio"}));
  }

  private static List<String> runMain(Path tmp, String... args) throws Exception {
    return runMain(tmp, 0, args);
  }

  /**
   * Runs io.jafar.mcp.Main in a fresh JVM; asserts it exits with {@code expectedExit} without
   * loading the server, and returns its stdout. Its stderr is left in {@code stderr.txt}.
   */
  private static List<String> runMain(Path tmp, int expectedExit, String... args) throws Exception {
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
    assertEquals(expectedExit, jvm.exitValue(), "stderr: " + Files.readString(stderr));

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
