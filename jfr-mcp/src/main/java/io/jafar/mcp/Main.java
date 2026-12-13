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
 * <p>{@code --version} and {@code --help} are answered here too, for the same reason, and because
 * the server starts the SSE server whatever other argument it is given.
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
    if (answeredWithoutServer(args)) {
      return;
    }
    if (BridgeMain.requested(args)) {
      System.exit(BridgeMain.run());
    }
    JafarMcpServer.main(args);
  }

  /**
   * Prints the help or the version when the command line asks for one, so that the caller returns
   * instead of starting a server. Help wins when both are given.
   */
  static boolean answeredWithoutServer(String[] args) {
    if (helpRequested(args)) {
      System.out.println(USAGE);
      return true;
    }
    if (versionRequested(args)) {
      System.out.println(versionLine());
      return true;
    }
    return false;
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
