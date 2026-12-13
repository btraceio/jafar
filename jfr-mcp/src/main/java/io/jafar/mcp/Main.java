package io.jafar.mcp;

import io.jafar.mcp.bridge.BridgeMain;

/**
 * The jar's entry point. It exists to choose a mode before anything heavy is loaded.
 *
 * <p>Naming {@link JafarMcpServer} as the main class made the JVM load and verify it first, which
 * drags in Jetty, the MCP SDK and Reactor (hundreds of classes, over a second) even for {@code
 * --attach}, whose whole point is to be cheap. Here nothing references the server until we know we
 * need it.
 *
 * <p>{@code --version}, {@code --help} and unknown arguments are answered here too, for the same
 * reason: none of them may start a server.
 */
public final class Main {

  static final String VERSION_FLAG = "--version";

  static final String USAGE =
      String.join(
          System.lineSeparator(),
          "Usage: jafar-mcp [--stdio [--attach]] | --version | --help",
          "",
          "  (no option)  serve MCP over HTTP/SSE at http://127.0.0.1:3000/mcp/sse",
          "  --stdio      serve MCP over stdin/stdout, for one client (Claude Desktop, Claude Code)",
          "  --attach     with --stdio: relay to one shared daemon, starting it if needed",
          "  --version    print the server name and version, then exit",
          "  --help, -h   print this help, then exit",
          "",
          "Settings are JVM system properties, not arguments, e.g.",
          "  JAVA_TOOL_OPTIONS=\"-Dmcp.port=8080\" jafar-mcp",
          "  -Dmcp.port=<port>   HTTP/SSE port (default 3000)",
          "  -Dmcp.host=<addr>   HTTP/SSE bind address (default 127.0.0.1)",
          "",
          "More: https://github.com/btraceio/jafar/blob/main/jfr-mcp/README.md");

  private Main() {}

  public static void main(String[] args) {
    int code = answerWithoutServer(args);
    if (code == 0) {
      return;
    }
    if (code > 0) {
      System.exit(code);
    }
    if (BridgeMain.requested(args)) {
      System.exit(BridgeMain.run());
    }
    JafarMcpServer.main(args);
  }

  /** The options the jar accepts; anything else is a usage error. */
  static final java.util.Set<String> KNOWN_OPTIONS =
      java.util.Set.of("--stdio", BridgeMain.FLAG, VERSION_FLAG, "--help", "-h");

  /** Exit code for a command line the jar does not understand. */
  static final int USAGE_ERROR = 2;

  /**
   * Answers what needs no server: the help, the version, or a usage error. Returns {@code -1} when
   * the caller should go on and start a server, otherwise the exit code. Help wins over the
   * version, and both win over an unknown argument, so {@code --help} always works.
   *
   * <p>An unknown argument used to be ignored, and the HTTP server started on port 3000 whatever
   * was mistyped ({@code --port 8080}, {@code -stdio}); a client that meant stdio then waited on a
   * server that never spoke on stdout.
   */
  static int answerWithoutServer(String[] args) {
    if (helpRequested(args)) {
      System.out.println(USAGE);
      return 0;
    }
    if (versionRequested(args)) {
      System.out.println(versionLine());
      return 0;
    }
    String unknown = firstUnknown(args);
    if (unknown != null) {
      System.err.println("jafar-mcp: unknown argument: " + unknown);
      System.err.println(USAGE);
      return USAGE_ERROR;
    }
    return -1;
  }

  static String firstUnknown(String[] args) {
    for (String arg : args) {
      if (!KNOWN_OPTIONS.contains(arg)) {
        return arg;
      }
    }
    return null;
  }

  static boolean helpRequested(String[] args) {
    for (String arg : args) {
      if ("--help".equals(arg) || "-h".equals(arg)) {
        return true;
      }
    }
    return false;
  }

  static boolean versionRequested(String[] args) {
    for (String arg : args) {
      if (VERSION_FLAG.equals(arg)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The name and version the MCP handshake reports as {@code serverInfo}. The version comes from
   * the same jar manifest as {@code McpServerFactory.serverVersion()}, read here so that this class
   * does not load the MCP SDK; outside a jar it is {@code unknown}, as there.
   */
  static String versionLine() {
    String version = Main.class.getPackage().getImplementationVersion();
    return "jafar-mcp " + (version != null && !version.isBlank() ? version : "unknown");
  }
}
