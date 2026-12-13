package io.jafar.mcp;

import io.jafar.mcp.hdump.HdumpTools;
import io.jafar.mcp.jfr.JfrAnalysisTools;
import io.jafar.mcp.jfr.JfrCompareTools;
import io.jafar.mcp.jfr.JfrHelpProvider;
import io.jafar.mcp.jfr.JfrSessionTools;
import io.jafar.mcp.jfr.JfrStreamTools;
import io.jafar.mcp.jfr.ProfileCompareTools;
import io.jafar.mcp.lifecycle.BearerAuthFilter;
import io.jafar.mcp.lifecycle.HealthServlet;
import io.jafar.mcp.lifecycle.IdleExitWatchdog;
import io.jafar.mcp.lifecycle.ShutdownServlet;
import io.jafar.mcp.lifecycle.SseAuthToken;
import io.jafar.mcp.lifecycle.SsePortRegistry;
import io.jafar.mcp.otlp.OtlpTools;
import io.jafar.mcp.pprof.PprofTools;
import io.jafar.mcp.prompt.JafarPrompts;
import io.jafar.mcp.query.DefaultQueryEvaluator;
import io.jafar.mcp.query.DefaultQueryParser;
import io.jafar.mcp.query.QueryEvaluator;
import io.jafar.mcp.query.QueryParser;
import io.jafar.mcp.resource.JafarResources;
import io.jafar.mcp.result.McpResultFactory;
import io.jafar.mcp.result.ResultLimiter;
import io.jafar.mcp.session.HeapSessionRegistry;
import io.jafar.mcp.session.LiveStreamRegistry;
import io.jafar.mcp.session.MappedFileRelease;
import io.jafar.mcp.session.McpCrossSessionContext;
import io.jafar.mcp.session.OtlpSessionRegistry;
import io.jafar.mcp.session.PprofSessionRegistry;
import io.jafar.mcp.session.SessionRegistry;
import io.jafar.mcp.tool.ActivityTrackingInterceptor;
import io.jafar.mcp.tool.ProgressReporter;
import io.jafar.mcp.transport.McpServerFactory;
import io.jafar.mcp.validation.FieldNameValidator;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.LoggingLevel;
import io.modelcontextprotocol.spec.McpSchema.LoggingMessageNotification;
import io.modelcontextprotocol.spec.McpServerSession;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Servlet;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

/**
 * MCP Server for JFR and heap dump analysis.
 *
 * <p>Exposes Jafar's JFR parsing and heap dump analysis capabilities via the Model Context
 * Protocol, enabling AI agents to analyze Java Flight Recordings and HPROF heap dumps.
 *
 * <p>JFR tools ({@code jfr_*}):
 *
 * <ul>
 *   <li>{@code jfr_open} - Open a JFR recording file
 *   <li>{@code jfr_query} - Execute JfrPath queries
 *   <li>{@code jfr_list_types} - List available event types
 *   <li>{@code jfr_close} - Close a recording session
 *   <li>{@code jfr_help} - JfrPath query language documentation
 *   <li>{@code jfr_flamegraph} - Generate flamegraphs
 *   <li>{@code jfr_callgraph} - Generate call graphs
 *   <li>{@code jfr_exceptions} - Analyze exception patterns
 *   <li>{@code jfr_summary} - Recording overview
 *   <li>{@code jfr_hotmethods} - Hot method identification
 *   <li>{@code jfr_use} - USE Method resource analysis (Utilization, Saturation, Errors)
 *   <li>{@code jfr_tsa} - Thread State Analysis (TSA Method)
 *   <li>{@code jfr_compare} - Compare two recordings for regression detection
 *   <li>{@code jfr_diagnose} - Automated performance diagnosis
 *   <li>{@code jfr_stackprofile} - Structured stack profiling with time-series and thread breakdown
 * </ul>
 *
 * <p>Heap dump tools ({@code hdump_*}):
 *
 * <ul>
 *   <li>{@code hdump_open} - Open an HPROF heap dump file
 *   <li>{@code hdump_close} - Close one or all heap dump sessions
 *   <li>{@code hdump_query} - Execute HdumpPath queries
 *   <li>{@code hdump_summary} - Quick heap dump overview
 *   <li>{@code hdump_report} - Full heap health report with severity-ranked findings
 *   <li>{@code hdump_help} - HdumpPath query language documentation
 * </ul>
 *
 * <p>pprof tools ({@code pprof_*}):
 *
 * <ul>
 *   <li>{@code pprof_open} - Open a pprof profile file (.pb.gz or .pprof)
 *   <li>{@code pprof_close} - Close a pprof session
 *   <li>{@code pprof_query} - Execute PprofPath queries
 *   <li>{@code pprof_summary} - Quick pprof profile overview
 *   <li>{@code pprof_flamegraph} - Stack profile data for flame graph visualization
 *   <li>{@code pprof_use} - USE Method resource analysis (Utilization, Saturation, Errors)
 *   <li>{@code pprof_hotmethods} - Hot method identification by direct CPU/allocation cost
 *   <li>{@code pprof_tsa} - Thread State Analysis (TSA Method) with inferred thread states
 *   <li>{@code pprof_help} - PprofPath query language documentation
 * </ul>
 *
 * <p>OpenTelemetry profiling tools ({@code otlp_*}):
 *
 * <ul>
 *   <li>{@code otlp_open} - Open an OTLP profiles file (.otlp)
 *   <li>{@code otlp_close} - Close an otlp session
 *   <li>{@code otlp_query} - Execute OtlpPath queries
 *   <li>{@code otlp_summary} - Quick OTLP profile overview
 *   <li>{@code otlp_flamegraph} - Stack profile data for flame graph visualization
 *   <li>{@code otlp_use} - USE Method resource analysis (Utilization, Saturation, Errors)
 *   <li>{@code otlp_help} - OtlpPath query language documentation
 * </ul>
 */
@SuppressWarnings("PMD.UnusedPrivateMethod") // legacy handlers are invoked reflectively by tests
public final class JafarMcpServer {

  private static final Logger LOG = LoggerFactory.getLogger(JafarMcpServer.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * Default idle timeout (minutes). {@code 0} = disabled (the safe default — Claude Code and other
   * MCP clients manage server lifecycle themselves; a self-terminating server strands clients with
   * stale session IDs after restart). Set {@code mcp.idle.timeout.minutes} to a positive integer
   * only if you explicitly want stdio orphan cleanup; the SSE transport ignores this property
   * entirely (see {@link #runSse()}).
   */
  private static final int DEFAULT_IDLE_TIMEOUT_MINUTES = 0;

  /** Set by the stdio bridge on the daemon it spawns; a supervised daemon never has it. */
  static final String AUTOSTARTED_PROPERTY = "mcp.daemon.autostarted";

  /** Minutes without a connected client before an auto-started daemon exits; 0 disables. */
  static final String DAEMON_IDLE_TIMEOUT_PROPERTY = "mcp.daemon.idle.timeout.minutes";

  private static final int DEFAULT_DAEMON_IDLE_TIMEOUT_MINUTES = 30;

  /**
   * Seconds between keep-alive pings on each SSE stream. The transport drops a session only when a
   * write to it fails, and nothing writes to an idle stream, so without pings a client that went
   * away stays "connected" forever — inflating the session count that the health endpoint reports
   * and the idle exit depends on. {@code 0} disables pings.
   */
  static final String SSE_KEEPALIVE_PROPERTY = "mcp.sse.keepalive.seconds";

  private static final int DEFAULT_SSE_KEEPALIVE_SECONDS = 30;

  private static Duration sseKeepAlive() {
    int seconds = Integer.getInteger(SSE_KEEPALIVE_PROPERTY, DEFAULT_SSE_KEEPALIVE_SECONDS);
    return seconds > 0 ? Duration.ofSeconds(seconds) : null;
  }

  /** Stores the port of a running SSE server so a second launch can report it and exit. */
  private static final SsePortRegistry SSE_PORT_REGISTRY = SsePortRegistry.defaultRegistry(LOG);

  /** Generates and persists the bearer token required to call the SSE daemon's endpoints. */
  private static final SseAuthToken SSE_AUTH_TOKEN = SseAuthToken.defaultToken(LOG);

  private final SessionRegistry sessionRegistry;
  private final HeapSessionRegistry heapSessionRegistry;
  private final PprofSessionRegistry pprofSessionRegistry;
  private final OtlpSessionRegistry otlpSessionRegistry;
  private final JfrSessionTools jfrSessionTools;
  private final LiveStreamRegistry liveStreamRegistry = new LiveStreamRegistry();
  private final JfrStreamTools jfrStreamTools;
  private final JfrAnalysisTools jfrAnalysisTools;
  private final JfrCompareTools jfrCompareTools;
  private final ProfileCompareTools profileCompareTools;
  private final JafarPrompts jafarPrompts;
  private final JafarResources jafarResources;
  private final HdumpTools hdumpTools;
  private final PprofTools pprofTools;
  private final OtlpTools otlpTools;
  private final McpResultFactory resultFactory = new McpResultFactory(MAPPER);
  private final ProgressReporter progressReporter = new ProgressReporter();
  private final McpServerFactory mcpServerFactory = new McpServerFactory();

  /** Timestamp of the last tool invocation, in nanoseconds. Updated on every tool call. */
  private volatile long lastActivityNanos = System.nanoTime();

  /** Number of tool calls currently in progress. Idle watchdog skips shutdown while non-zero. */
  private final AtomicInteger activeRequests = new AtomicInteger(0);

  /** Test hook: replaceable for unit tests so the watchdog does not actually kill the JVM. */
  volatile Runnable exitHook = () -> System.exit(0);

  /** Sentinel for the watchdog CAS: 0 = idle window open, -1 = shutting down. */
  private final AtomicInteger shutdownState = new AtomicInteger(0);

  /** Creates a server with default dependencies for production use. */
  public JafarMcpServer() {
    this(
        new SessionRegistry(),
        new HeapSessionRegistry(),
        new PprofSessionRegistry(),
        new OtlpSessionRegistry(),
        new DefaultQueryEvaluator(),
        new DefaultQueryParser());
  }

  /**
   * Creates a server with custom dependencies (for testing).
   *
   * @param sessionRegistry the JFR session registry
   * @param heapSessionRegistry the heap dump session registry
   * @param pprofSessionRegistry the pprof session registry
   * @param otlpSessionRegistry the otlp session registry
   * @param evaluator the query evaluator
   * @param queryParser the query parser
   */
  public JafarMcpServer(
      SessionRegistry sessionRegistry,
      HeapSessionRegistry heapSessionRegistry,
      PprofSessionRegistry pprofSessionRegistry,
      OtlpSessionRegistry otlpSessionRegistry,
      QueryEvaluator evaluator,
      QueryParser queryParser) {
    this.sessionRegistry = sessionRegistry;
    this.heapSessionRegistry = heapSessionRegistry;
    this.pprofSessionRegistry = pprofSessionRegistry;
    this.otlpSessionRegistry = otlpSessionRegistry;
    var jfrHelpProvider = new JfrHelpProvider();
    this.jfrSessionTools =
        new JfrSessionTools(
            sessionRegistry, evaluator, queryParser, resultFactory, jfrHelpProvider);
    this.jfrStreamTools =
        new JfrStreamTools(
            liveStreamRegistry,
            resultFactory,
            io.jafar.shell.live.DefaultLiveStreams.INSTANCE,
            System::getenv);
    this.jfrAnalysisTools =
        new JfrAnalysisTools(
            sessionRegistry, evaluator, queryParser, resultFactory, progressReporter);
    this.jfrCompareTools =
        new JfrCompareTools(
            sessionRegistry, evaluator, queryParser, resultFactory, this.jfrAnalysisTools);
    this.profileCompareTools =
        new ProfileCompareTools(
            sessionRegistry, pprofSessionRegistry, otlpSessionRegistry, evaluator, resultFactory);
    this.hdumpTools =
        new HdumpTools(
            heapSessionRegistry,
            resultFactory,
            new McpCrossSessionContext(heapSessionRegistry, sessionRegistry));
    this.pprofTools = new PprofTools(pprofSessionRegistry, resultFactory, progressReporter);
    this.otlpTools = new OtlpTools(otlpSessionRegistry, resultFactory, progressReporter);
    this.jafarPrompts = new JafarPrompts(sessionRegistry, heapSessionRegistry);
    this.jafarResources =
        new JafarResources(
            sessionRegistry,
            heapSessionRegistry,
            pprofSessionRegistry,
            otlpSessionRegistry,
            jfrHelpProvider,
            this.hdumpTools);
  }

  public static void main(String[] args) {
    // The jar's Main-Class is io.jafar.mcp.Main, which handles --attach before this class is even
    // loaded. This covers callers that invoke JafarMcpServer.main directly: correct, but they pay
    // for loading the server first.
    int code = Main.answerWithoutServer(args);
    if (code == 0) {
      return;
    }
    if (code > 0) {
      System.exit(code);
    }
    if (io.jafar.mcp.bridge.BridgeMain.requested(args)) {
      System.exit(io.jafar.mcp.bridge.BridgeMain.run());
    }

    var server = new JafarMcpServer();

    // Check for --stdio flag
    boolean useStdio = false;
    for (String arg : args) {
      if ("--stdio".equals(arg)) {
        useStdio = true;
        break;
      }
    }

    if (useStdio) {
      server.runStdio();
    } else {
      server.runSse();
    }
  }

  /**
   * Redirects {@link System#out} to {@link System#err} so accidental stdout writes from any
   * library, helper, or future regression cannot corrupt the JSON-RPC framing on stdio. Returns the
   * original {@link PrintStream} so the transport can still write the protocol on fd 1.
   *
   * <p>Must be called before the stdio transport is constructed.
   */
  private static PrintStream lockStdout() {
    PrintStream realStdout = System.out;
    System.setOut(System.err);
    return realStdout;
  }

  /** Run server with stdio transport (for Claude Code integration). */
  public void runStdio() {
    PrintStream protocolOut = lockStdout();
    LOG.info("Starting Jafar MCP Server with stdio transport");

    try {
      // Create stdio transport — use the captured original stdout, not the redirected one
      var transportProvider =
          new FixedStdioServerTransportProvider(
              McpJsonDefaults.getMapper(), System.in, protocolOut);

      // Build MCP server
      // Note: transport starts reading from stdin automatically when the server is built
      McpSyncServer mcpServer =
          mcpServerFactory.createSyncServer(
              transportProvider,
              createToolSpecifications(),
              jafarPrompts.createPromptSpecifications(),
              jafarResources.createResourceSpecifications());

      LOG.info("Jafar MCP Server ready (stdio mode)");

      // Shutdown hook for cleanup
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    LOG.warn("JVM shutdown hook fired");
                    sessionRegistry.shutdown();
                    heapSessionRegistry.shutdown();
                    pprofSessionRegistry.shutdown();
                    otlpSessionRegistry.shutdown();
                    liveStreamRegistry.shutdown();
                    mcpServer.close();
                  }));

      // Catch SIGTERM so we can log it before the JVM exits
      sun.misc.Signal.handle(
          new sun.misc.Signal("TERM"),
          sig -> {
            LOG.warn("Received SIGTERM — exiting");
            System.exit(0);
          });

      startIdleWatchdog();

      ShutdownAwaitable awaitable = transportProvider;
      LOG.warn("MCP server running, waiting for shutdown signal");
      awaitable.awaitShutdown().block();
      LOG.warn("awaitShutdown() returned — stdin closed or graceful stop");

    } catch (Exception e) {
      LOG.error("Failed to start server: {}", e.getMessage(), e);
      System.exit(1);
    }
  }

  /**
   * Pre-populates a session's {@code exchangeSink} so tool calls succeed even when {@code
   * notifications/initialized} hasn't arrived yet (e.g. after a server restart while the client
   * keeps its SSE connection open). The SDK's {@code handleIncomingRequest} waits on {@code
   * exchangeSink.asMono()} before dispatching; without this it hangs forever on stale sessions.
   *
   * <p>Uses reflection because {@code exchangeSink} is {@code private final}. A {@code Sinks.One}
   * that was already populated silently ignores the second emit, so calling this after a genuine
   * {@code notifications/initialized} round-trip is safe.
   */
  private static void eagarlyInitExchange(McpServerSession session) {
    try {
      Field sinkField = McpServerSession.class.getDeclaredField("exchangeSink");
      sinkField.setAccessible(true);
      @SuppressWarnings("unchecked")
      reactor.core.publisher.Sinks.One<McpAsyncServerExchange> sink =
          (reactor.core.publisher.Sinks.One<McpAsyncServerExchange>) sinkField.get(session);
      McpAsyncServerExchange exchange =
          new McpAsyncServerExchange(
              session.getId(), session, null, null, McpTransportContext.EMPTY);
      sink.tryEmitValue(exchange);
    } catch (Exception e) {
      LOG.warn("Could not pre-initialize session exchange: {}", e.getMessage());
    }
  }

  void retainClientScopes(Set<String> liveScopes) {
    int mapped = sessionRegistry.size() + heapSessionRegistry.size();
    sessionRegistry.retainScopes(liveScopes);
    heapSessionRegistry.retainScopes(liveScopes);
    pprofSessionRegistry.retainScopes(liveScopes);
    otlpSessionRegistry.retainScopes(liveScopes);
    liveStreamRegistry.retainScopes(liveScopes);
    if (sessionRegistry.size() + heapSessionRegistry.size() < mapped) {
      MappedFileRelease.afterClose();
    }
  }

  /** Run server with HTTP/SSE transport (for web clients). */
  public void runSse() {
    int port = Integer.getInteger("mcp.port", 3000);
    // Loopback by default: this endpoint has no authentication beyond the bearer token below,
    // and open JFR/heap-dump/pprof/otlp sessions can hold sensitive process data. Widening this
    // is an explicit opt-in (e.g. -Dmcp.host=0.0.0.0), never the default.
    String bindHost = System.getProperty("mcp.host", "127.0.0.1");
    boolean authDisabled = Boolean.getBoolean("mcp.auth.disable");

    // Check if a Jafar SSE server is already running (via port file).
    int runningPort = SSE_PORT_REGISTRY.detectRunningServer();
    if (runningPort > 0) {
      System.out.println(SSE_PORT_REGISTRY.url(runningPort));
      if (!authDisabled) {
        System.out.println("Auth token file: " + SSE_AUTH_TOKEN.path());
      }
      return;
    }

    // Bail if the desired port is taken by a foreign process.
    if (SSE_PORT_REGISTRY.isPortInUse(port)) {
      System.err.println(
          "Port " + port + " is in use by another process. Use -Dmcp.port=<port> to override.");
      System.exit(1);
      return;
    }

    LOG.info("Starting Jafar MCP Server on port {}", port);

    try {
      // Create HTTP SSE transport
      var transportProvider =
          HttpServletSseServerTransportProvider.builder()
              .jsonMapper(McpJsonDefaults.getMapper())
              .messageEndpoint("/mcp/message")
              .keepAliveInterval(sseKeepAlive())
              .build();

      // Build MCP server
      McpSyncServer mcpServer =
          mcpServerFactory.createSyncServer(
              transportProvider,
              createToolSpecifications(),
              jafarPrompts.createPromptSpecifications(),
              jafarResources.createResourceSpecifications());

      // Filled in below once the transport's live-session map has been reached by reflection;
      // until then (or if reflection fails) the health endpoint reports -1 = unknown.
      AtomicReference<IntSupplier> liveSessionCount = new AtomicReference<>(() -> -1);

      // Wrap the session factory AFTER build so every new session gets a pre-initialized
      // exchangeSink. The MCP SDK waits on exchangeSink.asMono() before dispatching non-initialize
      // requests; without this, tool calls hang forever on sessions that reconnect before
      // notifications/initialized arrives from the client (e.g. after a server restart).
      try {
        Field factoryField =
            HttpServletSseServerTransportProvider.class.getDeclaredField("sessionFactory");
        factoryField.setAccessible(true);
        McpServerSession.Factory originalFactory =
            (McpServerSession.Factory) factoryField.get(transportProvider);
        // The transport drops a session from this map on every disconnect path (close, graceful
        // close, failed write), without a callback we can hook. So on each new connection, drop
        // the per-client "current session" state of clients that are no longer connected.
        Field sessionsField =
            HttpServletSseServerTransportProvider.class.getDeclaredField("sessions");
        sessionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, McpServerSession> liveSessions =
            (Map<String, McpServerSession>) sessionsField.get(transportProvider);
        liveSessionCount.set(liveSessions::size);
        factoryField.set(
            transportProvider,
            (McpServerSession.Factory)
                transport -> {
                  retainClientScopes(Set.copyOf(liveSessions.keySet()));
                  McpServerSession session = originalFactory.create(transport);
                  eagarlyInitExchange(session);
                  return session;
                });
      } catch (Exception e) {
        LOG.warn("Could not wrap session factory for eager init: {}", e.getMessage());
      }

      // Set up Jetty, bound explicitly to bindHost rather than Jetty's default wildcard address.
      Server jettyServer = new Server();
      ServerConnector connector = new ServerConnector(jettyServer);
      connector.setPort(port);
      connector.setHost(bindHost);
      jettyServer.addConnector(connector);
      ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
      context.setContextPath("/");
      jettyServer.setHandler(context);

      // Register MCP servlet
      context.addServlet(new ServletHolder((Servlet) transportProvider), "/mcp/*");

      // Exact-path mapping wins over "/mcp/*", and the bearer filter below covers both.
      boolean autostarted = Boolean.getBoolean(AUTOSTARTED_PROPERTY);
      context.addServlet(
          new ServletHolder(
              new HealthServlet(
                  McpServerFactory.serverVersion(),
                  autostarted,
                  () -> liveSessionCount.get().getAsInt())),
          "/mcp/health");
      context.addServlet(
          new ServletHolder(
              new ShutdownServlet(
                  autostarted, () -> liveSessionCount.get().getAsInt(), this::exitSoon)),
          "/mcp/shutdown");

      if (!authDisabled) {
        String authToken = SSE_AUTH_TOKEN.generateAndWrite();
        context.addFilter(
            new FilterHolder(new BearerAuthFilter(authToken)),
            "/mcp/*",
            EnumSet.of(DispatcherType.REQUEST));
      } else {
        LOG.warn(
            "SSE auth disabled via -Dmcp.auth.disable=true — anything that can reach {}:{} can"
                + " read or manipulate open sessions.",
            bindHost,
            port);
      }

      // Shutdown hook
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    LOG.info("Shutting down...");
                    SSE_PORT_REGISTRY.delete();
                    SSE_AUTH_TOKEN.delete();
                    broadcastSseShutdownNotice(transportProvider);
                    sessionRegistry.shutdown();
                    heapSessionRegistry.shutdown();
                    pprofSessionRegistry.shutdown();
                    otlpSessionRegistry.shutdown();
                    liveStreamRegistry.shutdown();
                    mcpServer.close();
                    try {
                      jettyServer.stop();
                    } catch (Exception e) {
                      LOG.warn("Error stopping Jetty: {}", e.getMessage());
                    }
                  }));

      // Catch SIGTERM (sent by `launchctl unload`, `kill`, etc.) so the shutdown hook runs
      // and connected clients get the shutdown notification before the SSE streams close.
      // Without this the JVM may exit on the default SIGTERM action without invoking the hook.
      sun.misc.Signal.handle(
          new sun.misc.Signal("TERM"),
          sig -> {
            LOG.warn("Received SIGTERM — exiting");
            System.exit(0);
          });

      // Intentionally NOT calling startIdleWatchdog() in SSE mode: the watchdog's stated purpose
      // is stdio-orphan cleanup, and self-terminating an SSE daemon strands every connected
      // client with a stale session ID that the new JVM does not recognize. When installed as a
      // supervised service (see install.sh --daemon and doc/mcp/Daemon.md), the service manager's
      // restart policy (systemd Restart=on-failure, launchd KeepAlive) keeps the daemon up instead;
      // idle resource usage is negligible either way.
      // Start server
      jettyServer.start();
      if (autostarted) {
        startDaemonIdleExit(liveSessionCount.get());
      }
      SSE_PORT_REGISTRY.write(port);
      System.out.println(SSE_PORT_REGISTRY.url(port));
      if (!authDisabled) {
        System.out.println("Auth token file: " + SSE_AUTH_TOKEN.path());
        System.out.println(
            "Every request needs header: Authorization: Bearer <contents of that file>");
      }
      LOG.info(
          "Jafar MCP Server started — SSE: {} (bound to {})",
          SSE_PORT_REGISTRY.url(port),
          bindHost);
      jettyServer.join();

    } catch (Exception e) {
      LOG.error("Failed to start server: {}", e.getMessage(), e);
      System.exit(1);
    }
  }

  /**
   * Broadcasts a standard MCP {@code notifications/message} (logging) record to every active SSE
   * session so connected clients learn the server is going away before its streams close. The
   * server-assigned session IDs become invalid across a JVM restart, and the MCP HTTP/SSE transport
   * returns HTTP 404 {@code "Session not found"} on POSTs from clients that still hold the old IDs
   * — surfacing as "tool calls hang forever". This notice gives clients an opening to re-initialize
   * on reconnect (or at minimum to log the cause). Bounded by a short timeout so a misbehaving
   * session cannot stall the shutdown hook.
   *
   * <p>Package-private for unit tests; safe to call with no active sessions (broadcast is a no-op).
   */
  void broadcastSseShutdownNotice(HttpServletSseServerTransportProvider transportProvider) {
    if (transportProvider == null) {
      return;
    }
    LoggingMessageNotification notice =
        new LoggingMessageNotification(
            LoggingLevel.WARNING,
            "jafar-mcp",
            "Jafar MCP server is shutting down. Reconnecting clients must reinitialize:"
                + " session IDs from this JVM will not be honored after restart.");
    try {
      transportProvider
          .notifyClients("notifications/message", notice)
          .timeout(Duration.ofSeconds(2))
          .onErrorResume(
              e -> {
                LOG.warn("Failed to broadcast shutdown notice: {}", e.toString());
                return Mono.empty();
              })
          .block();
    } catch (Throwable t) {
      // Shutdown path: never let notification failures abort the rest of the shutdown sequence.
      LOG.warn("Shutdown notice broadcast threw {}", t.toString());
    }
  }

  /** Updates the last-activity timestamp. Called on every tool invocation. */
  private void touchActivity() {
    lastActivityNanos = System.nanoTime();
  }

  /**
   * Exits shortly, so the reply to the request that asked for it can leave first. A plain {@code
   * System.exit} runs the shutdown hook, which removes the port and token files and, for a daemon
   * that was training an AOT cache, lets the JVM write it.
   */
  private void exitSoon() {
    Thread t =
        new Thread(
            () -> {
              try {
                Thread.sleep(200);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              System.exit(0);
            },
            "mcp-daemon-shutdown");
    t.setDaemon(true);
    t.start();
  }

  /**
   * Makes an auto-started SSE daemon exit once no client has been connected for {@code
   * mcp.daemon.idle.timeout.minutes} (default {@value DEFAULT_DAEMON_IDLE_TIMEOUT_MINUTES}; {@code
   * 0} disables it). A supervised daemon is never auto-started, so it never takes this path.
   */
  private void startDaemonIdleExit(IntSupplier liveSessions) {
    int timeoutMinutes =
        Integer.getInteger(DAEMON_IDLE_TIMEOUT_PROPERTY, DEFAULT_DAEMON_IDLE_TIMEOUT_MINUTES);
    if (timeoutMinutes <= 0) {
      LOG.info("Daemon idle exit disabled ({}={})", DAEMON_IDLE_TIMEOUT_PROPERTY, timeoutMinutes);
      return;
    }
    if (liveSessions.getAsInt() < 0) {
      // Without a session count the daemon cannot tell "idle" from "busy"; exiting could strand
      // clients, so staying up is the safe failure.
      LOG.warn("Daemon idle exit disabled: cannot count connected sessions");
      return;
    }
    Duration timeout = Duration.ofMinutes(timeoutMinutes);
    IdleExitWatchdog.start(
        new IdleExitWatchdog(liveSessions, timeout, System::nanoTime),
        Duration.ofSeconds(Math.min(30, timeout.toSeconds())),
        () -> System.exit(0),
        LOG);
    LOG.info("Daemon idle exit armed (timeout={}m)", timeoutMinutes);
  }

  /**
   * Starts a daemon thread that exits the process when no tool has been called for the configured
   * idle timeout period. Disabled by default ({@value DEFAULT_IDLE_TIMEOUT_MINUTES}); enable via
   * system property {@code mcp.idle.timeout.minutes} (positive integer = minutes).
   */
  private void startIdleWatchdog() {
    int timeoutMinutes =
        Integer.getInteger("mcp.idle.timeout.minutes", DEFAULT_IDLE_TIMEOUT_MINUTES);
    if (timeoutMinutes <= 0) {
      LOG.info("Idle watchdog disabled (mcp.idle.timeout.minutes={})", timeoutMinutes);
      return;
    }

    long timeoutNanos = (long) timeoutMinutes * 60L * 1_000_000_000L;
    long checkIntervalMs = 30_000L; // check every 30 seconds

    Thread watchdog =
        new Thread(
            () -> {
              LOG.info("Idle watchdog started (timeout={}m)", timeoutMinutes);
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  Thread.sleep(checkIntervalMs);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                long idleNanos = System.nanoTime() - lastActivityNanos;
                if (idleNanos >= timeoutNanos && watchdogShouldExit()) {
                  LOG.info(
                      "Idle timeout reached ({}m), shutting down", idleNanos / 60_000_000_000L);
                  exitHook.run();
                  return;
                }
              }
            },
            "mcp-idle-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  /**
   * Returns true iff the watchdog won the right to terminate the process. Wins only when
   * activeRequests is zero AND no request grabs it via {@link #beginRequest()} concurrently.
   */
  boolean watchdogShouldExit() {
    if (activeRequests.get() != 0) {
      return false;
    }
    if (!shutdownState.compareAndSet(0, -1)) {
      return false;
    }
    if (activeRequests.get() != 0) {
      shutdownState.set(0); // release latch — a request slipped through
      return false;
    }
    return true;
  }

  /**
   * Wraps a tool specification so that every invocation updates the last-activity timestamp.
   *
   * @param spec the original specification
   * @return wrapped specification
   */
  private McpServerFeatures.SyncToolSpecification withActivityTracking(
      McpServerFeatures.SyncToolSpecification spec) {
    return new ActivityTrackingInterceptor(
            this::beginRequest, this::endRequest, this::touchActivity, this::errorResult, LOG)
        .apply(spec);
  }

  /** Returns false iff the watchdog has latched a shutdown intent. */
  private boolean beginRequest() {
    activeRequests.incrementAndGet();
    if (shutdownState.get() == -1) {
      activeRequests.decrementAndGet();
      return false;
    }
    return true;
  }

  private void endRequest() {
    activeRequests.decrementAndGet();
  }

  /**
   * Creates all tool specifications: the JFR tools, 3 live stream tools, 6 heap dump tools, 9 pprof
   * tools, and 7 otlp tools.
   *
   * <p>JFR tools: jfr_open, jfr_query, jfr_list_types, jfr_close, jfr_help, jfr_flamegraph,
   * jfr_callgraph, jfr_exceptions, jfr_summary, jfr_hotmethods, jfr_use, jfr_tsa, jfr_diagnose,
   * jfr_stackprofile, jfr_compare; and profile_compare, which compares a JFR recording, a pprof or
   * an OTLP profile against any of them.
   *
   * <p>Live stream tools (#186): jfr_stream_open, jfr_stream_next, jfr_stream_close.
   *
   * <p>Heap dump tools: hdump_open, hdump_close, hdump_query, hdump_summary, hdump_report,
   * hdump_help.
   *
   * <p>pprof tools: pprof_open, pprof_close, pprof_query, pprof_summary, pprof_flamegraph,
   * pprof_use, pprof_hotmethods, pprof_tsa, pprof_help.
   *
   * <p>otlp tools: otlp_open, otlp_close, otlp_query, otlp_summary, otlp_flamegraph, otlp_use,
   * otlp_help.
   */
  List<McpServerFeatures.SyncToolSpecification> createToolSpecifications() {
    List<McpServerFeatures.SyncToolSpecification> tools = new ArrayList<>();
    tools.add(withActivityTracking(jfrSessionTools.createJfrOpenTool()));
    tools.add(withActivityTracking(jfrSessionTools.createJfrQueryTool()));
    tools.add(withActivityTracking(jfrSessionTools.createJfrListTypesTool()));
    tools.add(withActivityTracking(jfrSessionTools.createJfrCloseTool()));
    tools.add(withActivityTracking(jfrSessionTools.createJfrHelpTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrFlamegraphTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrCallgraphTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrExceptionsTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrSummaryTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrHotmethodsTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrUseTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrTsaTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrDiagnoseTool()));
    tools.add(withActivityTracking(jfrAnalysisTools.createJfrStackprofileTool()));
    tools.add(withActivityTracking(jfrCompareTools.createJfrCompareTool()));
    tools.add(withActivityTracking(profileCompareTools.createProfileCompareTool()));
    tools.add(withActivityTracking(jfrStreamTools.createJfrStreamOpenTool()));
    tools.add(withActivityTracking(jfrStreamTools.createJfrStreamNextTool()));
    tools.add(withActivityTracking(jfrStreamTools.createJfrStreamCloseTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpOpenTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpCloseTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpQueryTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpSummaryTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpReportTool()));
    tools.add(withActivityTracking(hdumpTools.createHdumpHelpTool()));
    tools.add(withActivityTracking(pprofTools.createPprofOpenTool()));
    tools.add(withActivityTracking(pprofTools.createPprofCloseTool()));
    tools.add(withActivityTracking(pprofTools.createPprofQueryTool()));
    tools.add(withActivityTracking(pprofTools.createPprofSummaryTool()));
    tools.add(withActivityTracking(pprofTools.createPprofFlamegraphTool()));
    tools.add(withActivityTracking(pprofTools.createPprofUseTool()));
    tools.add(withActivityTracking(pprofTools.createPprofHotmethodsTool()));
    tools.add(withActivityTracking(pprofTools.createPprofTsaTool()));
    tools.add(withActivityTracking(pprofTools.createPprofHelpTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpOpenTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpCloseTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpQueryTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpSummaryTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpFlamegraphTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpUseTool()));
    tools.add(withActivityTracking(otlpTools.createOtlpHelpTool()));
    return tools;
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Legacy handler delegation — kept for test backward-compatibility (Phase 9).
  // Invoked reflectively by the test suite (getDeclaredMethod), so no call sites are
  // visible here; deleting them breaks the tests that assert through them.
  // ─────────────────────────────────────────────────────────────────────────────

  private CallToolResult handleJfrOpen(Map<String, Object> args) {
    return jfrSessionTools.handleJfrOpen(args);
  }

  private CallToolResult handleJfrQuery(Map<String, Object> args) {
    return jfrSessionTools.handleJfrQuery(args);
  }

  private CallToolResult handleJfrListTypes(Map<String, Object> args) {
    return jfrSessionTools.handleJfrListTypes(args);
  }

  private CallToolResult handleJfrClose(Map<String, Object> args) {
    return jfrSessionTools.handleJfrClose(args);
  }

  private McpServerFeatures.SyncToolSpecification createJfrHelpTool() {
    return jfrSessionTools.createJfrHelpTool();
  }

  private CallToolResult handleJfrHelp(Map<String, Object> args) {
    return jfrSessionTools.handleJfrHelp(args);
  }

  private String getOverviewHelp() {
    return jfrSessionTools.getOverviewHelp();
  }

  private String getFiltersHelp() {
    return jfrSessionTools.getFiltersHelp();
  }

  private String getPipelineHelp() {
    return jfrSessionTools.getPipelineHelp();
  }

  private String getFunctionsHelp() {
    return jfrSessionTools.getFunctionsHelp();
  }

  private String getExamplesHelp() {
    return jfrSessionTools.getExamplesHelp();
  }

  private String getEventTypesHelp() {
    return jfrSessionTools.getEventTypesHelp();
  }

  private String getToolsHelp() {
    return jfrSessionTools.getToolsHelp();
  }

  private CallToolResult handleJfrFlamegraph(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrFlamegraph(exchange, args, progressToken);
  }

  private CallToolResult handleJfrCallgraph(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrCallgraph(exchange, args, progressToken);
  }

  private CallToolResult handleJfrExceptions(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrExceptions(exchange, args, progressToken);
  }

  private CallToolResult handleJfrSummary(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrSummary(exchange, args, progressToken);
  }

  private CallToolResult handleJfrHotmethods(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrHotmethods(exchange, args, progressToken);
  }

  private CallToolResult handleJfrUse(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrUse(exchange, args, progressToken);
  }

  private CallToolResult handleJfrTsa(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrTsa(exchange, args, progressToken);
  }

  private CallToolResult handleJfrDiagnose(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrDiagnose(exchange, args, progressToken);
  }

  private CallToolResult handleJfrStackprofile(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return jfrAnalysisTools.handleJfrStackprofile(exchange, args, progressToken);
  }

  private String extractMethodName(Object frame) {
    return jfrAnalysisTools.extractMethodName(frame);
  }

  private CallToolResult handleHdumpOpen(Map<String, Object> args) {
    return hdumpTools.handleHdumpOpen(args);
  }

  private CallToolResult handleHdumpClose(Map<String, Object> args) {
    return hdumpTools.handleHdumpClose(args);
  }

  private CallToolResult handleJfrCompare(Map<String, Object> args) {
    return jfrCompareTools.handleJfrCompare(null, args);
  }

  private CallToolResult handleHdumpQuery(Map<String, Object> args) {
    return hdumpTools.handleHdumpQuery(args);
  }

  private CallToolResult handleHdumpSummary(Map<String, Object> args) {
    return hdumpTools.handleHdumpSummary(args);
  }

  private CallToolResult handleHdumpReport(Map<String, Object> args) {
    return hdumpTools.handleHdumpReport(args);
  }

  private CallToolResult handleHdumpHelp(Map<String, Object> args) {
    return hdumpTools.handleHdumpHelp(args);
  }

  private CallToolResult handlePprofOpen(Map<String, Object> args) {
    return pprofTools.handlePprofOpen(args);
  }

  private CallToolResult handlePprofClose(Map<String, Object> args) {
    return pprofTools.handlePprofClose(args);
  }

  private CallToolResult handlePprofQuery(Map<String, Object> args) {
    return pprofTools.handlePprofQuery(args);
  }

  private CallToolResult handlePprofSummary(Map<String, Object> args) {
    return pprofTools.handlePprofSummary(args);
  }

  private CallToolResult handlePprofFlamegraph(Map<String, Object> args) {
    return pprofTools.handlePprofFlamegraph(args);
  }

  private CallToolResult handlePprofUse(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return pprofTools.handlePprofUse(exchange, args, progressToken);
  }

  private CallToolResult handlePprofHotmethods(Map<String, Object> args) {
    return pprofTools.handlePprofHotmethods(args);
  }

  private CallToolResult handlePprofTsa(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return pprofTools.handlePprofTsa(exchange, args, progressToken);
  }

  private String getPprofHelpText() {
    return pprofTools.getPprofHelpText();
  }

  private CallToolResult handleOtlpOpen(Map<String, Object> args) {
    return otlpTools.handleOtlpOpen(args);
  }

  private CallToolResult handleOtlpClose(Map<String, Object> args) {
    return otlpTools.handleOtlpClose(args);
  }

  private CallToolResult handleOtlpQuery(Map<String, Object> args) {
    return otlpTools.handleOtlpQuery(args);
  }

  private CallToolResult handleOtlpSummary(Map<String, Object> args) {
    return otlpTools.handleOtlpSummary(args);
  }

  private CallToolResult handleOtlpFlamegraph(Map<String, Object> args) {
    return otlpTools.handleOtlpFlamegraph(args);
  }

  private CallToolResult handleOtlpUse(
      McpSyncServerExchange exchange, Map<String, Object> args, Object progressToken) {
    return otlpTools.handleOtlpUse(exchange, args, progressToken);
  }

  private String getOtlpHelpText() {
    return otlpTools.getOtlpHelpText();
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Utility methods
  // ─────────────────────────────────────────────────────────────────────────────

  /** Validates that a field name is safe to interpolate into a query string. */
  private static String requireSafeFieldName(String name, String paramName) {
    return FieldNameValidator.requireSafeFieldName(name, paramName);
  }

  private CallToolResult successResult(Map<String, Object> data) {
    return resultFactory.success(data);
  }

  private CallToolResult errorResult(String message) {
    return resultFactory.error(message);
  }

  /**
   * Caps {@code list} at {@code max} elements in place. If truncated, returns the number of removed
   * rows; the caller surfaces a truncation marker in the response.
   */
  static int truncate(List<?> list, int max) {
    return ResultLimiter.truncate(list, max);
  }
}
