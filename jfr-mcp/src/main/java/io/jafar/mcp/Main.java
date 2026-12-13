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
 * <p>{@code --version} is answered here too, for the same reason: printing a version must not start
 * the SSE server (which is what the server does with any argument it does not know).
 */
public final class Main {

  static final String VERSION_FLAG = "--version";

  private Main() {}

  public static void main(String[] args) {
    if (versionRequested(args)) {
      System.out.println(versionLine());
      return;
    }
    if (BridgeMain.requested(args)) {
      System.exit(BridgeMain.run());
    }
    JafarMcpServer.main(args);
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
