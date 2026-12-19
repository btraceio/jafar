package io.jafar.shell.cli;

import io.jafar.shell.JFRSession;
import io.jafar.shell.backend.BackendCapability;
import io.jafar.shell.backend.BackendRegistry;
import io.jafar.shell.backend.JfrBackend;
import io.jafar.shell.core.FlameNode;
import io.jafar.shell.core.JsonText;
import io.jafar.shell.core.LazyQueryValue;
import io.jafar.shell.core.OpenArguments;
import io.jafar.shell.core.QueryEvaluator;
import io.jafar.shell.core.Session;
import io.jafar.shell.core.SessionManager;
import io.jafar.shell.core.SessionResolver;
import io.jafar.shell.core.VariableStore;
import io.jafar.shell.core.VariableStore.ScalarValue;
import io.jafar.shell.core.VariableStore.Value;
import io.jafar.shell.core.analysis.AnalysisTarget;
import io.jafar.shell.core.analysis.JfrAnalyses;
import io.jafar.shell.core.analysis.Progress;
import io.jafar.shell.core.discovery.ProviderDiscovery;
import io.jafar.shell.core.llm.LlmSettings;
import io.jafar.shell.core.llm.PromptBuilder;
import io.jafar.shell.core.llm.SecretCommands;
import io.jafar.shell.core.scripting.ConditionalException;
import io.jafar.shell.core.scripting.ConditionalState;
import io.jafar.shell.core.scripting.Conditionals;
import io.jafar.shell.core.scripting.EvaluatorLazyValue;
import io.jafar.shell.core.scripting.LazyRows;
import io.jafar.shell.core.scripting.MapLiteralParser;
import io.jafar.shell.core.scripting.MapMerge;
import io.jafar.shell.core.scripting.ScriptRunner;
import io.jafar.shell.core.scripting.VariableScopes;
import io.jafar.shell.core.scripting.VariableSubstitutor;
import io.jafar.shell.index.IndexCommands;
import io.jafar.shell.index.RecordingIndexStore;
import io.jafar.shell.jfrpath.JfrPath;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import io.jafar.shell.jfrpath.JfrPathParser;
import io.jafar.shell.live.DefaultLiveStreams;
import io.jafar.shell.live.JmxTarget;
import io.jafar.shell.live.JvmProcess;
import io.jafar.shell.live.JvmProcesses;
import io.jafar.shell.live.LiveStreamView;
import io.jafar.shell.live.LiveStreams;
import io.jafar.shell.live.TailRunner;
import io.jafar.shell.providers.ChunkProvider;
import io.jafar.shell.providers.ConstantPoolProvider;
import io.jafar.shell.providers.MetadataProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Minimal command dispatcher for M1 session commands. */
public class CommandDispatcher {
  public interface IO {
    void println(String s);

    void printf(String fmt, Object... args);

    void error(String s);
  }

  /**
   * Marker for the TUI surface's IO: {@code tail} output must go through the bounded-ring {@code
   * TailRunner.TuiSink}, not unbounded per-event {@code println}. Selected at construction via
   * {@link #countingErrors}, which preserves the marker through its error-counting wrapper.
   */
  public interface TuiOutput extends IO {}

  public interface SessionChangeListener {
    void onCurrentSessionChanged(SessionManager.SessionRef<? extends Session> current);
  }

  private final SessionManager<Session> sessions;
  private final IO io;
  // Every io.error, so runScript fails a line that reported an error rather than counting it
  private final ScriptRunner.ErrorTally errorTally = new ScriptRunner.ErrorTally();
  private final SessionChangeListener listener;
  private final VariableStore globalStore;
  // Replaced for the duration of a script by runScript, so a script has an if-block stack of its
  // own
  private Conditionals conditionals = new Conditionals();
  // Built once: dispatch() consults them for every line
  private VariableScopes scopes;
  private final boolean verbose;

  @FunctionalInterface
  public interface JfrSelector {
    List<Map<String, Object>> select(JFRSession session, String expr) throws Exception;
  }

  private final JfrSelector selector;
  private QueryEvaluator moduleEvaluator;
  private LlmCommands llmCommands;

  // Live streaming (issue #92): injectable so tests drive connect/tail with fakes.
  private LiveStreams liveStreams = DefaultLiveStreams.INSTANCE;
  private JmxPasswords jmxPasswords = CommandDispatcher::defaultJmxPassword;
  // On unless a host turns it off (setLiveStreamingEnabled); jfr-shell and jafar-shell both keep it
  private boolean liveStreaming = true;
  // A host that runs scripts through its own runner (the unified jafar-shell) says when one runs,
  // so tail's script-mode rule holds there too; this dispatcher's own scripts count scriptDepth
  private java.util.function.BooleanSupplier hostRunsScript = () -> false;
  // >0 while dispatch is executing inside runScript — tail requires --limit there because
  // script output is buffered to script end and no interrupt path exists. Atomic: dispatch()
  // reads it on TUI executor threads while the shell thread writes it.
  private final java.util.concurrent.atomic.AtomicInteger scriptDepth =
      new java.util.concurrent.atomic.AtomicInteger();

  // The last query typed by hand and its rows, so `explain` can describe what you are looking at.
  // Held here rather than pushed into LlmCommands on every query, because constructing that is
  // what loads the LLM machinery — a shell that never runs an LLM command should never pay for it.
  private String lastResultQuery;
  private List<Map<String, Object>> lastResultRows;

  public CommandDispatcher(
      SessionManager<Session> sessions, IO io, SessionChangeListener listener) {
    this(sessions, io, listener, null, null, true);
  }

  public CommandDispatcher(
      SessionManager<Session> sessions,
      IO io,
      SessionChangeListener listener,
      JfrSelector selector) {
    this(sessions, io, listener, selector, null, true);
  }

  public CommandDispatcher(
      SessionManager<Session> sessions,
      IO io,
      SessionChangeListener listener,
      JfrSelector selector,
      VariableStore globalStore) {
    this(sessions, io, listener, selector, globalStore, true);
  }

  public CommandDispatcher(
      SessionManager<Session> sessions,
      IO io,
      SessionChangeListener listener,
      JfrSelector selector,
      VariableStore globalStore,
      boolean verbose) {
    this.sessions = sessions;
    this.io = io != null ? countingErrors(io, errorTally) : null;
    this.listener = listener;
    this.selector = selector;
    this.globalStore = globalStore != null ? globalStore : new VariableStore();
    this.verbose = verbose || isVerboseEnabled();
  }

  /**
   * The caller's IO, with each {@code error} also recorded in {@code tally}. A {@link TuiOutput}
   * caller keeps its marker through the wrapper (the runtime type of the wrapped field is what the
   * tail sink selection reads).
   */
  private static IO countingErrors(IO io, ScriptRunner.ErrorTally tally) {
    if (io instanceof TuiOutput) {
      return new TuiCountingIO(io, tally);
    }
    return new IO() {
      @Override
      public void println(String s) {
        io.println(s);
      }

      @Override
      public void printf(String fmt, Object... args) {
        io.printf(fmt, args);
      }

      @Override
      public void error(String s) {
        tally.record(s);
        io.error(s);
      }
    };
  }

  private static final class TuiCountingIO implements TuiOutput {
    private final IO io;
    private final ScriptRunner.ErrorTally tally;

    TuiCountingIO(IO io, ScriptRunner.ErrorTally tally) {
      this.io = io;
      this.tally = tally;
    }

    @Override
    public void println(String s) {
      io.println(s);
    }

    @Override
    public void printf(String fmt, Object... args) {
      io.printf(fmt, args);
    }

    @Override
    public void error(String s) {
      tally.record(s);
      io.error(s);
    }
  }

  /**
   * Sets a fallback query evaluator for non-JFR sessions. When set, the {@code show} command
   * delegates to this evaluator when the current session is not a JFR session.
   */
  public void setModuleEvaluator(QueryEvaluator evaluator) {
    this.moduleEvaluator = evaluator;
  }

  /**
   * Check if verbose mode is enabled via system property or environment variable. This allows
   * runtime control of verbosity for debugging.
   *
   * <p>{@code -Djfr.shell.verbose=true} (or {@code 1}, {@code on}), else {@code JFR_SHELL_VERBOSE}.
   * Read by both shells' script modes, so the switch means the same thing in {@code jfr-shell
   * script} and {@code jafar-shell script}.
   */
  public static boolean isVerboseEnabled() {
    String prop = System.getProperty("jfr.shell.verbose");
    if (prop != null) {
      String v = prop.trim().toLowerCase(Locale.ROOT);
      return v.equals("1") || v.equals("on") || v.equals("true");
    }
    String env = System.getenv("JFR_SHELL_VERBOSE");
    if (env != null) {
      String v = env.trim().toLowerCase(Locale.ROOT);
      return v.equals("1") || v.equals("on") || v.equals("true");
    }
    return false;
  }

  private void rememberResult(String query, List<Map<String, Object>> rows) {
    this.lastResultQuery = query;
    this.lastResultRows = rows;
  }

  /** The LLM commands, primed with the most recent result so {@code explain} has something. */
  private LlmCommands llmCommandsWithLastResult() {
    LlmCommands commands = llmCommands();
    if (lastResultQuery != null && lastResultRows != null) {
      commands.noteResult(lastResultQuery, lastResultRows);
    }
    return commands;
  }

  /**
   * Builds the LLM command handler on first use, adapting this dispatcher to {@link
   * LlmCommands.Host}. Construction is lazy so a shell that never runs an LLM command never loads
   * the backend.
   *
   * <p>Package-private rather than private so that a test can drive the adapter — in particular
   * {@code runQuery} — without needing a backend.
   */
  LlmCommands llmCommands() {
    if (llmCommands == null) {
      llmCommands =
          new LlmCommands(
              new LlmCommands.Host() {
                @Override
                public void println(String line) {
                  io.println(line);
                }

                @Override
                public void error(String line) {
                  io.error(line); // the channel 'script' counts
                }

                @Override
                public java.util.Optional<String> currentModuleId() {
                  var cur = sessions.current();
                  if (cur.isEmpty()) {
                    return java.util.Optional.empty();
                  }
                  return java.util.Optional.of(cur.get().session.getType());
                }

                @Override
                public List<String> availableTypes() {
                  var cur = sessions.current();
                  if (cur.isEmpty()) {
                    return List.of();
                  }
                  try {
                    return cur.get().session.getAvailableTypes().stream().sorted().toList();
                  } catch (Exception e) {
                    return List.of();
                  }
                }

                @Override
                public List<PromptBuilder.TypeEntry> documentedTypes() {
                  return describedTypes();
                }

                @Override
                public List<PromptBuilder.TypeEntry> fieldsOf(List<String> typeNames) {
                  return describeFields(typeNames);
                }

                @Override
                public List<String> availableAnalyses() {
                  return currentJfrSession() == null
                      ? List.of()
                      : List.of("diagnose", "use", "tsa", "summary", "hotmethods", "exceptions");
                }

                @Override
                public Map<String, Object> runAnalysis(String name) throws Exception {
                  return runJfrAnalysis(name);
                }

                @Override
                public void saveTranscript(String question, List<String> queries) {
                  writeInvestigationScript(question, queries);
                }

                @Override
                public void rememberResult(String query, List<Map<String, Object>> rows) {
                  CommandDispatcher.this.rememberResult(query, rows);
                }

                @Override
                public List<Map<String, Object>> runQuery(String query) throws Exception {
                  JFRSession jfr = currentJfrSession();
                  if (jfr != null) {
                    if (selector != null) {
                      return selector.select(jfr, query);
                    }
                    // The interactive shell constructs this dispatcher without a selector and
                    // evaluates JfrPath directly (see cmdQuery). Mirroring that here is what makes
                    // 'ask' work in the shell people actually type into, not only under -e.
                    // Default match mode: the model's query carries no --match flag.
                    return new JfrPathEvaluator().evaluate(jfr, JfrPathParser.parse(query));
                  }
                  var cur = sessions.current();
                  if (cur.isPresent() && moduleEvaluator != null) {
                    Object parsed = moduleEvaluator.parse(query);
                    Object result = moduleEvaluator.evaluate(cur.get().session, parsed);
                    if (result instanceof List<?> list) {
                      @SuppressWarnings("unchecked")
                      List<Map<String, Object>> rows = (List<Map<String, Object>>) list;
                      return rows;
                    }
                    return List.of();
                  }
                  if (cur.isPresent() && cur.get().session instanceof LiveStreamView) {
                    throw new IllegalStateException(
                        "LLM queries are not supported for a live session (use tail)");
                  }
                  throw new IllegalStateException("No query evaluator available for this session");
                }

                @Override
                public void renderRows(List<Map<String, Object>> rows) {
                  if (rows.isEmpty()) {
                    io.println("(empty result)");
                    return;
                  }
                  TableRenderer.render(rows, io);
                }

                @Override
                public java.util.Optional<String> validateQuery(String query) {
                  // Parse with the same parser that will run it, so a bad query is caught before
                  // execution and the model gets the parser's own message to correct against.
                  try {
                    if (currentJfrSession() != null) {
                      JfrPathParser.parse(query);
                      return java.util.Optional.empty();
                    }
                    if (moduleEvaluator != null) {
                      moduleEvaluator.parse(query);
                      return java.util.Optional.empty();
                    }
                    return java.util.Optional.empty();
                  } catch (RuntimeException e) {
                    String message = e.getMessage();
                    return java.util.Optional.of(
                        message == null || message.isBlank() ? e.toString() : message);
                  }
                }

                @Override
                public String setting(String name) {
                  // Session-scoped settings win over global ones, matching how 'set' behaves.
                  var cur = sessions.current();
                  if (cur.isPresent()) {
                    String value = readVar(cur.get().variables, name);
                    if (value != null) {
                      return value;
                    }
                  }
                  return readVar(globalStore, name);
                }

                private String readVar(VariableStore store, String name) {
                  if (store == null) {
                    return null;
                  }
                  VariableStore.Value value = store.get(name);
                  if (value == null) {
                    return null;
                  }
                  try {
                    Object raw = value.get();
                    return raw == null ? null : String.valueOf(raw);
                  } catch (Exception e) {
                    return null;
                  }
                }
              });
    }
    return llmCommands;
  }

  /**
   * Returns the current session as a {@link JFRSession}, or {@code null} if no session is open or
   * the current session is not a JFR session.
   */
  private JFRSession currentJfrSession() {
    var cur = sessions.current();
    if (cur.isPresent() && cur.get().session instanceof JFRSession jfr) {
      return jfr;
    }
    return null;
  }

  /** Returns the current session as a live streaming view, or {@code null}. */
  private LiveStreamView currentLiveSession() {
    var cur = sessions.current();
    if (cur.isPresent() && cur.get().session instanceof LiveStreamView live) {
      return live;
    }
    return null;
  }

  /**
   * Guard for file-bound commands while a live session is current: prints the standard message and
   * returns true (caller should stop). File sessions pass through (returns false).
   */
  private boolean liveSessionGuard(String what) {
    if (currentLiveSession() != null) {
      io.error(what + " is not supported for a live session (use tail)");
      return true;
    }
    return false;
  }

  /**
   * Where {@code connect --jmx ... --user NAME} gets the password (issue #186): returns it, or null
   * when there is none to read, with the message to show.
   */
  @FunctionalInterface
  public interface JmxPasswords {
    char[] read(String user, JmxTarget target, boolean tui);
  }

  /** The environment variable {@code connect --jmx --user} reads the password from. */
  public static final String JMX_PASSWORD_ENV = "JFRSHELL_JMX_PASSWORD";

  /**
   * {@value #JMX_PASSWORD_ENV}, else a prompt on the console without echo; none in the TUI, which
   * owns the terminal, or without a console.
   */
  private static char[] defaultJmxPassword(String user, JmxTarget target, boolean tui) {
    return tui ? passwordFromEnv() : readJmxPassword(user, target);
  }

  private static char[] passwordFromEnv() {
    String fromEnv = System.getenv(JMX_PASSWORD_ENV);
    return fromEnv == null ? null : fromEnv.toCharArray();
  }

  /**
   * {@value #JMX_PASSWORD_ENV}, else a prompt on the console without echo; null without either (the
   * one-shot {@code tail --jmx} reads it here too).
   */
  public static char[] readJmxPassword(String user, JmxTarget target) {
    char[] fromEnv = passwordFromEnv();
    if (fromEnv != null) {
      return fromEnv;
    }
    java.io.Console console = System.console();
    if (console == null) {
      return null;
    }
    console.writer().print("JMX password for " + user + " at " + target + ": ");
    console.flush();
    return console.readPassword();
  }

  /** Replaces where {@code connect --jmx --user} reads the password (tests inject one). */
  public void setJmxPasswords(JmxPasswords jmxPasswords) {
    this.jmxPasswords = java.util.Objects.requireNonNull(jmxPasswords, "jmxPasswords");
  }

  /** Replaces the live-discovery seam (tests inject fakes here). */
  public void setLiveStreams(LiveStreams liveStreams) {
    this.liveStreams = java.util.Objects.requireNonNull(liveStreams, "liveStreams");
  }

  /** A host that excludes live streaming calls this before any dispatch. */
  public void setLiveStreamingEnabled(boolean enabled) {
    this.liveStreaming = enabled;
  }

  /**
   * For a host that runs scripts through its own runner rather than {@link #runScript}: {@code
   * running} answers whether one of its scripts is running now, so {@code tail} requires {@code
   * --limit} there as it does in this dispatcher's scripts (a script has no interrupt path).
   */
  public void setHostScriptState(java.util.function.BooleanSupplier running) {
    this.hostRunsScript = java.util.Objects.requireNonNull(running, "running");
  }

  /** Whether {@code connect}/{@code tail} are available on this dispatcher's surface. */
  public boolean supportsLiveStreaming() {
    return liveStreaming;
  }

  // The recording's own documentation for its event types, read once per recording. Parsing
  // metadata is cheap next to a question round trip, but it is not free, and `ask` is asked
  // repeatedly against the same file.
  private String describedTypesFor;
  private List<PromptBuilder.TypeEntry> describedTypesCache;

  /**
   * Event types annotated with what the recording says each one is for.
   *
   * <p>JFR carries {@code @Label} and {@code @Description} on event classes — "CPU Load",
   * "Information about the recent CPU usage of the JVM process" — which is exactly the knowledge a
   * model needs to pick a type for a question, and which no amount of guessing from the type name
   * reliably reproduces.
   *
   * <p>Event counts are deliberately not included. {@code JFRSession} only accumulates them while a
   * query runs, so before one has they are all zero, and producing real ones means scanning the
   * recording — which would make {@code ask} cost grow with file size, the one thing this design
   * exists to avoid.
   */
  public List<PromptBuilder.TypeEntry> describedTypes() {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      return List.of();
    }
    List<String> names;
    try {
      names = cur.get().session.getAvailableTypes().stream().sorted().toList();
    } catch (Exception e) {
      return List.of();
    }

    JFRSession jfr = currentJfrSession();
    if (jfr == null) {
      return names.stream().map(PromptBuilder.TypeEntry::of).toList();
    }
    String key = String.valueOf(jfr.getRecordingPath());
    if (key.equals(describedTypesFor) && describedTypesCache != null) {
      return describedTypesCache;
    }

    Map<String, Map<String, Object>> byName = metadataByName(jfr);
    if (byName.isEmpty()) {
      return names.stream().map(PromptBuilder.TypeEntry::of).toList();
    }
    Map<String, Long> counts = eventCounts(jfr);
    // A counted recording that never mentions a type holds none of it. Only when counting did not
    // happen at all is the count unknown — the distinction is the whole point: 0 is a fact the
    // model must act on, -1 is a silence it must not read anything into.
    boolean counted = !counts.isEmpty();

    List<PromptBuilder.TypeEntry> entries = new ArrayList<>();
    for (String name : names) {
      Map<String, Object> clazz = byName.get(name);
      long count = counts.getOrDefault(name, counted ? 0L : -1L);
      entries.add(
          clazz == null
              ? new PromptBuilder.TypeEntry(name, count, null, null, List.of(), true)
              : new PromptBuilder.TypeEntry(
                  name, count, labelOf(clazz), descriptionOf(clazz), List.of(), true));
    }
    describedTypesFor = key;
    describedTypesCache = List.copyOf(entries);
    return describedTypesCache;
  }

  // Events per type, counted once per recording. Empty when counting is off or failed, in which
  // case every count reads as unknown and nothing is claimed about it.
  private String countsFor;
  private Map<String, Long> countsCache;

  /**
   * How many events of each type the recording actually holds.
   *
   * <p>Metadata declares every type the JVM registered, whether or not it emitted anything — so a
   * recording produced by an agent that ships its own sampler lists {@code jdk.ExecutionSample}
   * with nothing in it alongside a vendor type with thousands of events. Told only the names, a
   * model picks the one it recognises and queries an empty type.
   *
   * <p>The counts come from the recording's index ({@code io.jafar.shell.index}) when it has a
   * valid one, so a recording counted in an earlier session costs no pass here. Otherwise this is
   * one pass over the event headers, which builds and stores the index for the next time. It is
   * done once per session and cached. Set {@code llm.count-events = false} to skip it on a
   * recording large enough that one extra pass is not worth the accuracy.
   */
  private Map<String, Long> eventCounts(JFRSession jfr) {
    if ("false".equalsIgnoreCase(readSetting("llm.count-events"))) {
      return Map.of();
    }
    String key = String.valueOf(jfr.getRecordingPath());
    if (key.equals(countsFor) && countsCache != null) {
      return countsCache;
    }
    try {
      // From the recording index when it is valid; else counted, and the index stored
      Map<String, Long> counted = new JfrPathEvaluator().countAllEventTypes(jfr);
      countsCache = Map.copyOf(counted);
      countsFor = key;
    } catch (Exception e) {
      // An unreadable recording is the query's problem to report, not the inventory's.
      return Map.of();
    }
    return countsCache;
  }

  /** Reads an llm.* setting the same way the LLM host adapter does. */
  private String readSetting(String name) {
    var cur = sessions.current();
    if (cur.isPresent()) {
      VariableStore.Value value = cur.get().variables.get(name);
      if (value != null) {
        try {
          Object raw = value.get();
          if (raw != null) {
            return String.valueOf(raw);
          }
        } catch (Exception ignored) {
          // fall through to the global store
        }
      }
    }
    VariableStore.Value global = globalStore == null ? null : globalStore.get(name);
    if (global != null) {
      try {
        Object raw = global.get();
        return raw == null ? null : String.valueOf(raw);
      } catch (Exception ignored) {
        return null;
      }
    }
    return null;
  }

  // Raw metadata classes by name, parsed once per recording. Both the type inventory and the
  // per-question field lookup read it, and a recording is asked about repeatedly.
  private String metadataFor;
  private Map<String, Map<String, Object>> metadataCache;

  private Map<String, Map<String, Object>> metadataByName(JFRSession jfr) {
    String key = String.valueOf(jfr.getRecordingPath());
    if (key.equals(metadataFor) && metadataCache != null) {
      return metadataCache;
    }
    Map<String, Map<String, Object>> byName = new HashMap<>();
    try {
      for (Map<String, Object> clazz : MetadataProvider.loadAllClasses(jfr.getRecordingPath())) {
        Object name = clazz.get("name");
        if (name != null) {
          byName.put(String.valueOf(name), clazz);
        }
      }
    } catch (Exception e) {
      // Metadata is an enrichment; without it the model still gets type names.
      return Map.of();
    }
    metadataFor = key;
    metadataCache = Map.copyOf(byName);
    return metadataCache;
  }

  /**
   * The fields of the named types, and of the types those fields lead to.
   *
   * <p>One level of following is what makes a path work: knowing {@code jdk.ExecutionSample} has
   * {@code sampledThread: java.lang.Thread} is only useful alongside {@code java.lang.Thread}'s own
   * fields, which is where {@code javaName} comes from. Going deeper is not free and has not been
   * needed — the model can ask again if it is.
   */
  public List<PromptBuilder.TypeEntry> describeFields(List<String> typeNames) {
    JFRSession jfr = currentJfrSession();
    if (jfr == null || typeNames == null || typeNames.isEmpty()) {
      return List.of();
    }
    Map<String, Map<String, Object>> byName = metadataByName(jfr);
    if (byName.isEmpty()) {
      return List.of();
    }

    List<PromptBuilder.TypeEntry> result = new ArrayList<>();
    Set<String> referenced = new LinkedHashSet<>();
    Set<String> seen = new LinkedHashSet<>();

    for (String requested : typeNames) {
      Map<String, Object> clazz = byName.get(requested);
      if (clazz == null || !seen.add(requested)) {
        continue;
      }
      List<PromptBuilder.FieldEntry> fields = fieldsOf(clazz, referenced);
      result.add(
          PromptBuilder.TypeEntry.event(requested, labelOf(clazz), descriptionOf(clazz), fields));
    }

    for (String name : referenced) {
      Map<String, Object> clazz = byName.get(name);
      if (clazz == null || !seen.add(name)) {
        continue;
      }
      result.add(PromptBuilder.TypeEntry.fieldType(name, fieldsOf(clazz, new LinkedHashSet<>())));
    }
    return result;
  }

  /** Reads a class's fields, recording the non-primitive types they lead to. */
  private static List<PromptBuilder.FieldEntry> fieldsOf(
      Map<String, Object> clazz, Set<String> referenced) {
    // "fields" is a list of rendered display strings; "fieldsByName" carries the structured
    // name/type/dimension. Reading the wrong one yields an empty list and no error at all.
    Object raw = clazz.get("fieldsByName");
    if (!(raw instanceof Map<?, ?> byName)) {
      return List.of();
    }
    List<PromptBuilder.FieldEntry> fields = new ArrayList<>();
    for (Object entry : byName.values()) {
      if (!(entry instanceof Map<?, ?> field)) {
        continue;
      }
      Object name = field.get("name");
      Object type = field.get("type");
      if (name == null) {
        continue;
      }
      String rendered = type == null ? "" : String.valueOf(type);
      Object dimension = field.get("dimension");
      if (dimension instanceof Number n && n.intValue() > 0) {
        rendered += "[]".repeat(n.intValue());
      }
      if (type != null && String.valueOf(type).indexOf('.') > 0) {
        referenced.add(String.valueOf(type));
      }
      fields.add(new PromptBuilder.FieldEntry(String.valueOf(name), rendered));
    }
    // fieldsByName is a HashMap, so its iteration order is arbitrary. Sort, so the same recording
    // and the same question produce the same prompt twice running.
    fields.sort(java.util.Comparator.comparing(PromptBuilder.FieldEntry::name));
    return fields;
  }

  private static String labelOf(Map<String, Object> clazz) {
    if (clazz.get("label") instanceof String label) return label;
    return annotationValue(clazz, "@Label(");
  }

  private static String descriptionOf(Map<String, Object> clazz) {
    if (clazz.get("description") instanceof String description) return description;
    return annotationValue(clazz, "@Description(");
  }

  private static String annotationValue(Map<String, Object> clazz, String prefix) {
    if (!(clazz.get("classAnnotations") instanceof List<?> list)) {
      return null;
    }
    for (Object a : list) {
      String text = String.valueOf(a);
      if (text.startsWith(prefix) && text.endsWith(")")) {
        return text.substring(prefix.length(), text.length() - 1);
      }
    }
    return null;
  }

  /**
   * The transcript's line that opens {@code recording}: {@code open} with the path in a form that
   * reads back (quoted when it has spaces, #233), or, for the rare path no form of {@code open} can
   * express, a comment saying so - a broken {@code open} line would run every later query with no
   * session.
   */
  static String transcriptOpenLine(String recording) {
    try {
      return "open " + OpenArguments.quote(recording);
    } catch (IllegalArgumentException e) {
      return "# open cannot express this recording's path; open it by hand: " + recording;
    }
  }

  /**
   * Writes an investigation's queries to a {@code .jfrs} script beside the recording's directory.
   *
   * <p>An investigation driven by a model is not reproducible; the script it ran is. This is the
   * artifact that makes the conclusion checkable — open the recording, run the script, see the same
   * numbers — and it is a normal shell script, so it can be edited, extended, or used as the
   * starting point for a real analysis.
   */
  private void writeInvestigationScript(String question, List<String> queries) {
    if (queries == null || queries.isEmpty()) {
      return;
    }
    try {
      Path directory = Paths.get(System.getProperty("user.home"), ".jafar", "investigations");
      Files.createDirectories(directory);
      String stamp =
          java.time.LocalDateTime.now()
              .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
      Path script = directory.resolve("ask-" + stamp + ".jfrs");

      StringBuilder sb = new StringBuilder();
      sb.append("# Investigation transcript\n");
      sb.append("# Question: ").append(question.replace('\n', ' ')).append('\n');
      sb.append("# Generated by 'ask'. The conclusion came from a model; these queries are\n");
      sb.append("# what it actually ran, and re-running them is how you check it.\n");
      var current = sessions.current();
      if (current.isPresent()) {
        sb.append(transcriptOpenLine(String.valueOf(current.get().session.getFilePath())))
            .append('\n');
      }
      for (String query : queries) {
        sb.append(query).append('\n');
      }
      Files.writeString(script, sb.toString());
      io.println("");
      io.println("Transcript: " + script);
    } catch (Exception e) {
      // The answer is already on screen; failing to file it away is not worth an error.
      io.println("(could not write the investigation transcript: " + e.getMessage() + ")");
    }
  }

  private JfrAnalyses jfrAnalyses;

  /**
   * Runs one of the shell's built-in analyses over the current recording.
   *
   * <p>These are the same implementations the MCP server exposes as {@code jfr_diagnose} and the
   * rest — since they moved to {@code shell-core} there is one copy, so an investigation in the
   * shell and one driven through MCP reach the same conclusions rather than merely similar ones.
   */
  private Map<String, Object> runJfrAnalysis(String name) throws Exception {
    JFRSession jfr = currentJfrSession();
    if (jfr == null) {
      throw new IllegalStateException("No JFR session is open");
    }
    if (jfrAnalyses == null) {
      jfrAnalyses = new JfrAnalyses();
    }
    var target = AnalysisTarget.of(0, jfr);
    var progress = Progress.NONE;
    // Sub-analyses are not embedded: the loop can ask for `use` or `tsa` itself if it wants them,
    // and a diagnosis that carried both would spend most of the step's character budget on data
    // the model did not ask for.
    Map<String, Object> args = Map.of("includeAnalysis", false);
    return switch (name) {
      case "diagnose" -> jfrAnalyses.diagnose(target, args, progress);
      case "use" -> jfrAnalyses.use(target, args, progress);
      case "tsa" -> jfrAnalyses.tsa(target, args, progress);
      case "summary" -> jfrAnalyses.summary(target, progress);
      case "hotmethods" -> jfrAnalyses.hotmethods(target, args, progress);
      case "exceptions" -> jfrAnalyses.exceptions(target, args, progress);
      default -> throw new IllegalArgumentException("No analysis called '" + name + "'");
    };
  }

  /** Returns the global variable store. */
  public VariableStore getGlobalStore() {
    return globalStore;
  }

  /** Returns the conditional state for tracking if-blocks. */
  public ConditionalState getConditionalState() {
    return conditionals.state();
  }

  /**
   * Runs script lines through {@link #dispatch} with an if-block stack of their own, as jafar-shell
   * does for its scripts: a script can neither leave the caller inside a block (the interactive
   * shell runs scripts on its own dispatcher, so every command typed afterwards would be silently
   * skipped) nor close one of the caller's (a stray {@code endif} is the script's error).
   *
   * <p>A script that runs to its end with blocks still open has an error for that, reported against
   * its last line. One that stopped early at an error has its open blocks closed without a second
   * error: the first one already says why.
   *
   * @param lines the script
   * @param arguments positional arguments ($1, $2, ...)
   * @param continueOnError whether to run on after a failing line
   * @return the outcome, including the open-block error if any
   */
  public ScriptRunner.ExecutionResult runScript(
      List<String> lines, List<String> arguments, boolean continueOnError) {
    Conditionals callers = conditionals;
    conditionals = new Conditionals();
    scriptDepth.incrementAndGet();
    try {
      ScriptRunner runner =
          new ScriptRunner(
              ScriptRunner.failingOnReportedErrors(this::dispatch, errorTally), arguments);
      runner.setContinueOnError(continueOnError);
      ScriptRunner.ExecutionResult result = runner.execute(lines);
      int unclosed = conditionals.state().depth();
      boolean stopped = result.hasErrors() && !continueOnError;
      if (unclosed == 0 || stopped) {
        return result;
      }
      List<ScriptRunner.ScriptError> errors = new ArrayList<>(result.getErrors());
      errors.add(
          new ScriptRunner.ScriptError(
              lines.size(), "", unclosed + " if-block(s) not closed with endif by end of script"));
      return new ScriptRunner.ExecutionResult(result.getSuccessCount(), errors);
    } finally {
      conditionals = callers;
      scriptDepth.decrementAndGet();
    }
  }

  public boolean dispatch(String line) {
    // '?' is 'ask', with or without a space after it. Taken before the line is split
    // into words so that '?why is this slow' and '? why is this slow' are the same command; no
    // query can begin with it, since every root is a bare word.
    String questioned = line.trim();
    if (questioned.startsWith("?")) {
      llmCommands().analyze(questioned.substring(1).trim());
      return true;
    }

    String[] parts = line.trim().split("\\s+");
    if (parts.length == 0 || parts[0].isEmpty()) return true;

    String cmd = parts[0].toLowerCase(Locale.ROOT);
    List<String> args = Arrays.asList(parts).subList(1, parts.length);

    try {
      // Handle conditional keywords - these must be processed even in inactive branches
      if (conditionals.handle(line, scopes())) {
        return true;
      }

      // Skip command if in inactive conditional branch
      if (!conditionals.isActive()) {
        return true; // Command "handled" (skipped)
      }

      // Handle 'events' alias (equivalent to 'show events ...')
      if (cmd.equals("events") || cmd.startsWith("events/")) {
        if (liveSessionGuard("event queries")) return true;
        if (currentJfrSession() == null) return false;
        List<String> showArgs = new ArrayList<>(args.size() + 1);
        showArgs.add(parts[0]);
        showArgs.addAll(args);
        cmdShow(showArgs, "show " + line.trim());
        return true;
      }

      // Handle 'metadata/...' as a direct query (equivalent to 'show metadata/...')
      if (cmd.startsWith("metadata/")) {
        if (liveSessionGuard("metadata queries")) return true;
        if (currentJfrSession() == null) return false;
        List<String> showArgs = new ArrayList<>(args.size() + 1);
        showArgs.add(parts[0]);
        showArgs.addAll(args);
        cmdShow(showArgs, "show " + line.trim());
        return true;
      }

      // Handle 'constants/...' as a direct query (equivalent to 'show constants/...')
      if (cmd.startsWith("constants/")) {
        if (liveSessionGuard("constants queries")) return true;
        if (currentJfrSession() == null) return false;
        List<String> showArgs = new ArrayList<>(args.size() + 1);
        showArgs.add(parts[0]);
        showArgs.addAll(args);
        cmdShow(showArgs, "show " + line.trim());
        return true;
      }

      // 'chunks | count()', 'metadata | count()', 'chunks/1', 'chunks[size>1000]': a JfrPath root
      // with a pipeline, an index or a filter is a query, not the command of the same name, as in
      // jafar-shell (JfrCommandLine). The commands used to print their listing and drop the rest.
      if (isRootQuery(cmd, line)) {
        if (liveSessionGuard("queries")) return true;
        if (currentJfrSession() == null) return false;
        List<String> showArgs = new ArrayList<>(args.size() + 1);
        showArgs.add(parts[0]);
        showArgs.addAll(args);
        cmdShow(showArgs, "show " + line.trim());
        return true;
      }

      // Handle module-specific root types as show aliases (e.g. objects/, classes, gcroots)
      if (moduleEvaluator != null && currentJfrSession() == null) {
        for (String root : moduleEvaluator.getRootTypes()) {
          if (cmd.equals(root) || cmd.startsWith(root + "/")) {
            List<String> showArgs = new ArrayList<>(args.size() + 1);
            showArgs.add(parts[0]);
            showArgs.addAll(args);
            cmdShowModule(showArgs, "show " + line.trim(), moduleEvaluator);
            return true;
          }
        }
      }

      switch (cmd) {
        case "as-query":
          llmCommands().asQuery(String.join(" ", args));
          return true;
        case "explain":
          llmCommandsWithLastResult().explain(String.join(" ", args));
          return true;
        case "ask":
        case "analyze":
        case "investigate":
          llmCommands().analyze(String.join(" ", args));
          return true;
        case "llm":
          llmCommands().llm(args);
          return true;
        case "open":
          // The unsplit rest of the line: the split above breaks a path at its spaces (#233)
          cmdOpen(line.trim().substring(parts[0].length()));
          return true;
        case "sessions":
          cmdSessions();
          return true;
        case "use":
        case "session":
          cmdUse(args);
          return true;
        case "close":
          cmdClose(args);
          return true;
        case "info":
          cmdInfo(args);
          return true;
        case "connect":
          if (!liveStreaming) {
            io.error("connect is not supported in this shell (live streaming is turned off here)");
            return true;
          }
          cmdConnect(args);
          return true;
        case "tail":
          if (!liveStreaming) {
            io.error("tail is not supported in this shell (live streaming is turned off here)");
            return true;
          }
          cmdTail(args);
          return true;
        case "show":
        case "select":
          if ("select".equals(cmd) && verbose) {
            io.println("Note: 'select' is deprecated. Use 'show' instead.");
          }
          if (liveSessionGuard("show")) {
            return true;
          }
          if (currentJfrSession() != null) {
            cmdShow(args, line);
            return true;
          }
          // Delegate to module evaluator for non-JFR sessions
          if (moduleEvaluator != null) {
            if (showSink != null) {
              io.error("show --json: only a JFR recording's results can be given as JSON");
              return true;
            }
            cmdShowModule(args, line, moduleEvaluator);
            return true;
          }
          // No JFR session and no module evaluator — report no session
          io.error("No session open");
          return true;
        case "help":
          cmdHelp(args);
          return true;
        case "metadata":
          if (liveSessionGuard("metadata")) return true;
          if (currentJfrSession() == null) return false;
          // Support: 'metadata class <name> [--tree|--json] [--fields] [--annotations]' and listing
          if (!args.isEmpty() && "class".equalsIgnoreCase(args.get(0))) {
            cmdMetadataClass(args.subList(1, args.size()));
          } else {
            cmdTypes(args);
          }
          return true;
        case "types":
          if (liveSessionGuard("types")) return true;
          if (currentJfrSession() == null) return false;
          if (verbose) {
            io.println("Note: 'types' is deprecated. Use 'metadata' instead.");
          }
          cmdTypes(args);
          return true;
        case "chunks":
          if (liveSessionGuard("chunks")) return true;
          if (currentJfrSession() == null) return false;
          cmdChunks(args);
          return true;
        case "chunk":
          if (liveSessionGuard("chunk")) return true;
          if (currentJfrSession() == null) return false;
          cmdChunk(args);
          return true;
        case "cp":
        case "constants":
          if (liveSessionGuard("constants")) return true;
          if (currentJfrSession() == null) return false;
          cmdCp(args);
          return true;
        case "set":
        case "let":
          cmdSet(args, line);
          return true;
        case "vars":
          cmdVars(args);
          return true;
        case "unset":
          cmdUnset(args);
          return true;
        case "echo":
          cmdEcho(args, line);
          return true;
        case "invalidate":
          cmdInvalidate(args);
          return true;
        case "backend":
          if (liveSessionGuard("backend")) return true;
          if (currentJfrSession() == null) return false;
          cmdBackend(args);
          return true;
        case "index":
          if (liveSessionGuard("index")) return true;
          if (currentJfrSession() == null) return false;
          cmdIndex(args);
          return true;
        default:
          // Last resort: try the module evaluator for shorthands not covered by root types
          // (e.g. checkLeaks(...)).  The evaluator's own evaluate() will reject incompatible
          // session types; that exception is caught and shown as an error by the caller.
          if (moduleEvaluator != null) {
            List<String> showArgs = new ArrayList<>(args.size() + 1);
            showArgs.add(parts[0]);
            showArgs.addAll(args);
            cmdShowModule(showArgs, "show " + line.trim(), moduleEvaluator);
            return true;
          }
          return false;
      }
    } catch (ConditionalException e) {
      // Not printed here: the caller reports it (ScriptRunner as a command error, the
      // interactive shells as an error line), so it is neither swallowed nor shown twice.
      throw e;
    } catch (Exception e) {
      io.error("Error: " + e.getMessage());
      return true;
    }
  }

  /**
   * @param rest the line after {@code open}, unsplit: a path may contain spaces, quoted or not (see
   *     {@link OpenArguments})
   */
  private void cmdOpen(String rest) throws Exception {
    if (rest.isBlank()) {
      io.error("Usage: open <path> [--alias NAME]");
      return;
    }
    OpenArguments parsed;
    try {
      parsed = OpenArguments.parse(rest);
    } catch (IllegalArgumentException e) {
      io.error(e.getMessage()); // a usage message, not a runtime failure: no "Error: " prefix
      return;
    }
    String pathStr = parsed.path();
    String alias = parsed.alias();

    // Expand ~ to user home directory
    if (pathStr.startsWith("~/")) {
      pathStr = System.getProperty("user.home") + pathStr.substring(1);
    } else if ("~".equals(pathStr)) {
      pathStr = System.getProperty("user.home");
    }

    Path path = Paths.get(pathStr);
    // Before #233 open read only the first word and ignored the rest ("open rec.jfr # main").
    // When the whole unquoted text names no file but its first word does, keep doing that, and
    // say so rather than open something the line did not plainly name.
    if (!parsed.quoted() && !Files.exists(path)) {
      String[] words = pathStr.split("\\s+", 2);
      if (words.length == 2 && Files.exists(Paths.get(words[0]))) {
        io.println(
            "Note: no file '"
                + pathStr
                + "'; opening '"
                + words[0]
                + "' and ignoring '"
                + words[1]
                + "'. Quote a path that contains spaces.");
        path = Paths.get(words[0]);
      }
    }
    openSession(path, alias);
  }

  /**
   * Opens a recording as {@code open} does, from a path that is already parsed. A path rebuilt into
   * an {@code open} line is split again at its spaces (#233), so callers holding a {@link Path} use
   * this. A failure is reported as {@link #dispatch} reports one.
   *
   * @param path the recording
   * @param alias the session alias, or {@code null}
   */
  public void open(Path path, String alias) {
    try {
      openSession(path, alias);
    } catch (Exception e) {
      io.error("Error: " + e.getMessage());
    }
  }

  private void openSession(Path path, String alias) throws Exception {
    SessionManager.SessionRef<? extends Session> ref = sessions.open(path, alias);
    if (verbose) {
      io.println(
          "Opened session #"
              + ref.id
              + (ref.alias != null ? " (" + ref.alias + ")" : "")
              + ": "
              + ref.session.getFilePath());
    }
    listener.onCurrentSessionChanged(ref);
  }

  private void cmdSessions() {
    List<? extends SessionManager.SessionRef<? extends Session>> list = sessions.list();
    if (list.isEmpty()) {
      io.println("No sessions.");
      return;
    }
    Optional<? extends SessionManager.SessionRef<? extends Session>> current = sessions.current();
    for (SessionManager.SessionRef<? extends Session> ref : list) {
      boolean isCurrent = current.isPresent() && current.get().id == ref.id;
      io.printf(
          "%s#%d %s - %s [%s]%n",
          isCurrent ? "*" : " ",
          ref.id,
          ref.alias != null ? ref.alias : "",
          String.valueOf(ref.session.getFilePath()),
          ref.session.getType());
    }
  }

  private void cmdUse(List<String> args) {
    if (args.isEmpty()) {
      io.error("Usage: use <id|alias>");
      return;
    }
    String key = args.get(0);
    boolean ok = sessions.use(key);
    if (!ok) {
      io.error("No such session: " + key);
    } else {
      sessions.current().ifPresent(listener::onCurrentSessionChanged);
    }
  }

  private static final String CONNECT_USAGE =
      "Usage: connect | connect <pid> [--alias NAME] [--repository <dir>]"
          + " | connect --jmx <host:port> [--user NAME] [--alias NAME]";

  /**
   * {@code connect} — no args: list local JVMs; {@code connect <pid> [--alias NAME] [--repository
   * DIR]}: attach a live session to the target's JFR event repository and make it current; {@code
   * connect --jmx host:port [--user NAME] [--alias NAME]}: the same over a remote JVM's JMX agent.
   */
  private void cmdConnect(List<String> args) {
    if (args.contains("--jmx")) {
      cmdConnectJmx(args);
      return;
    }
    if (args.isEmpty() || args.get(0).startsWith("--")) {
      cmdConnectList();
      return;
    }
    String pidArg = args.get(0);
    int pid;
    try {
      pid = Integer.parseInt(pidArg);
      if (pid <= 0) throw new NumberFormatException();
    } catch (NumberFormatException e) {
      io.error(CONNECT_USAGE);
      return;
    }
    String alias = null;
    Path repository = null;
    for (int i = 1; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--alias" -> {
          if (i + 1 >= args.size()) {
            io.error("--alias requires a name");
            return;
          }
          alias = args.get(++i);
        }
        case "--repository" -> {
          if (i + 1 >= args.size()) {
            io.error("--repository requires a directory");
            return;
          }
          repository = Path.of(args.get(++i));
        }
        default -> {
          io.error("Unknown connect option: " + args.get(i));
          return;
        }
      }
    }

    if (repository == null) {
      try {
        repository = liveStreams.findRepository(pid);
      } catch (Exception e) {
        io.error("connect failed: " + e.getMessage());
        return;
      }
    }

    LiveStreamView session;
    try {
      session = liveStreams.attach(pid, repository);
    } catch (Exception e) {
      io.error("connect failed: " + e.getMessage());
      return;
    }
    try {
      sessions.register(session, alias);
    } catch (RuntimeException e) {
      try {
        session.close();
      } catch (Exception ignored) {
        // the session is discarded either way; report the registration failure
      }
      io.error("connect failed: " + e.getMessage());
      return;
    }
    io.println(
        "Connected to PID "
            + pid
            + " (repository: "
            + repository
            + ")"
            + (alias != null ? " as '" + alias + "'" : "")
            + "; use 'tail' to stream events, 'close' to detach");
  }

  private void cmdConnectJmx(List<String> args) {
    JmxTarget target = null;
    String user = null;
    String alias = null;
    for (int i = 0; i < args.size(); i++) {
      String option = args.get(i);
      switch (option) {
        case "--jmx", "--user", "--alias" -> {
          if (i + 1 >= args.size() || args.get(i + 1).startsWith("--")) {
            io.error(option + " requires a value; " + CONNECT_USAGE);
            return;
          }
          String value = args.get(++i);
          if (option.equals("--jmx")) {
            try {
              target = JmxTarget.parse(value);
            } catch (IllegalArgumentException e) {
              io.error(e.getMessage());
              return;
            }
          } else if (option.equals("--user")) {
            user = value;
          } else {
            alias = value;
          }
        }
        case "--repository" -> {
          io.error("--repository is for a JVM on this machine; --jmx streams over JMX");
          return;
        }
        default -> {
          io.error(
              (option.startsWith("--") ? "Unknown connect option: " : "Unexpected argument: ")
                  + option
                  + "; "
                  + CONNECT_USAGE);
          return;
        }
      }
    }
    char[] password = null;
    if (user != null) {
      password = jmxPasswords.read(user, target, io instanceof TuiOutput);
      if (password == null) {
        io.error(
            "connect failed: no password for JMX user '"
                + user
                + "': set "
                + JMX_PASSWORD_ENV
                + (io instanceof TuiOutput
                    ? " before starting the shell (the TUI does not prompt)"
                    : ", or type it at the prompt (there is none without a console)"));
        return;
      }
    }
    LiveStreamView session;
    try {
      session = liveStreams.attachJmx(target, user, password);
    } catch (Exception e) {
      io.error("connect failed: " + e.getMessage());
      return;
    } catch (LinkageError e) {
      io.error(
          "connect failed: this Java runtime lacks the modules JFR over JMX needs"
              + " (jdk.management.jfr, java.management.rmi): "
              + e);
      return;
    } finally {
      if (password != null) {
        java.util.Arrays.fill(password, '\0');
      }
    }
    try {
      sessions.register(session, alias);
    } catch (RuntimeException e) {
      try {
        session.close();
      } catch (Exception ignored) {
        // the session is discarded either way; report the registration failure
      }
      io.error("connect failed: " + e.getMessage());
      return;
    }
    Object pid = session.getStatistics().get("pid");
    io.println(
        "Connected to "
            + target
            + " over JMX (PID "
            + pid
            + ")"
            + (alias != null ? " as '" + alias + "'" : "")
            + "; use 'tail' to stream events, 'close' to detach");
  }

  private void cmdConnectList() {
    List<JvmProcess> processes;
    try {
      processes = liveStreams.listLocalJvm();
    } catch (Exception e) {
      io.error("Could not list local JVMs: " + e.getMessage());
      return;
    }
    if (processes.isEmpty()) {
      io.println("No local JVMs found (perf-data tree under " + liveStreams.searchedBase() + ")");
      return;
    }
    io.println("Local JVMs (use 'connect <pid>' to attach):");
    for (JvmProcess p : processes) {
      io.println(JvmProcesses.renderRow(p));
    }
    io.println(JvmProcesses.JFR_LEGEND);
  }

  /**
   * {@code tail [filter] [--limit N] [--format table|json] [--every D] [--max-rows N]} — stream
   * events from the live session captured at command start until interrupted, the target closes, or
   * the limit is reached; a filter with a row-set operator aggregates instead (see {@link
   * TailRunner#run}). In script mode {@code --limit} is required (no interrupt path, buffered
   * output).
   */
  private void cmdTail(List<String> args) {
    LiveStreamView session = currentLiveSession();
    if (session == null) {
      io.error("No live session open (use 'connect <pid>' or 'connect --jmx host:port' first)");
      return;
    }
    long limit = -1;
    String format = "table";
    String every = null;
    long maxRows = -1;
    List<String> filterParts = new ArrayList<>();
    for (int i = 0; i < args.size(); i++) {
      String a = args.get(i);
      switch (a) {
        case "--limit", "-l" -> {
          if (i + 1 >= args.size()) {
            io.error("--limit requires a number");
            return;
          }
          try {
            limit = Long.parseLong(args.get(++i));
            if (limit <= 0) throw new NumberFormatException();
          } catch (NumberFormatException e) {
            io.error("--limit requires a positive number");
            return;
          }
        }
        case "--format", "-f" -> {
          if (i + 1 >= args.size()) {
            io.error("--format requires table|json");
            return;
          }
          format = args.get(++i);
        }
        case "--every" -> {
          if (i + 1 >= args.size()) {
            io.error("--every requires a duration such as 5s");
            return;
          }
          every = args.get(++i);
        }
        case "--max-rows" -> {
          if (i + 1 >= args.size()) {
            io.error("--max-rows requires a number");
            return;
          }
          try {
            maxRows = Long.parseLong(args.get(++i));
            if (maxRows <= 0) throw new NumberFormatException();
          } catch (NumberFormatException e) {
            io.error("--max-rows requires a positive number");
            return;
          }
        }
        default -> {
          // Unknown --options are rejected loudly; bare words (including single-dash tokens,
          // which JfrPath predicates legitimately contain, e.g. negative numbers) form the filter.
          if (a.startsWith("--")) {
            io.error("Unknown tail option: " + a);
            return;
          }
          filterParts.add(a);
        }
      }
    }
    if ((scriptDepth.get() > 0 || hostRunsScript.getAsBoolean()) && limit <= 0) {
      io.error("tail in script mode requires --limit (no interrupt path while a script runs)");
      return;
    }

    io.jafar.shell.jfrpath.JfrPath.Query filter = null;
    TailRunner.Format fmt;
    try {
      fmt = TailRunner.parseFormat(format);
    } catch (IllegalArgumentException e) {
      io.error(e.getMessage());
      return;
    }
    if (!filterParts.isEmpty()) {
      String expr = String.join(" ", filterParts);
      // The documented form quotes the filter, as the one-shot CLI needs ('tail "events/X |
      // count()"'); the words are split on spaces here, so one pair of quotes around the whole
      // filter is the filter's, not part of it
      if (expr.length() >= 2
          && (expr.charAt(0) == '"' || expr.charAt(0) == '\'')
          && expr.charAt(expr.length() - 1) == expr.charAt(0)) {
        expr = expr.substring(1, expr.length() - 1).trim();
      }
      try {
        filter = TailRunner.parseFilter(expr);
      } catch (IllegalArgumentException e) {
        io.error("Invalid tail filter: " + e.getMessage());
        return;
      }
    }
    java.time.Duration everyDuration = TailRunner.DEFAULT_EVERY;
    if ((every != null || maxRows > 0) && !TailRunner.aggregates(filter)) {
      io.error(
          "--every and --max-rows apply to a filter that aggregates (count(), groupBy(), ...)");
      return;
    }
    if (every != null) {
      try {
        everyDuration = TailRunner.parseEvery(every);
      } catch (IllegalArgumentException e) {
        io.error(e.getMessage());
        return;
      }
    }

    // tail binds to the session captured NOW: a later 'use' does not re-target it; closing
    // this session (or the target dying) ends the stream with a summary line. The TUI surface
    // streams through the bounded-ring TuiSink; readline/one-shot print straight through.
    TailRunner.Sink sink =
        io instanceof TuiOutput
            ? new TailRunner.TuiSink(io, limit > 0 ? (int) Math.min(limit, 10_000) : 500)
            : new TailRunner.PrintSink(io, fmt);
    TailRunner.run(
        session,
        filter,
        fmt,
        limit,
        everyDuration,
        maxRows > 0 ? maxRows : TailRunner.DEFAULT_MAX_ROWS,
        sink);
  }

  private void cmdClose(List<String> args) throws Exception {
    if (args.isEmpty()) {
      // close current
      var cur = sessions.current();
      if (cur.isEmpty()) {
        io.error("No session to close");
        return;
      }
      sessions.close(String.valueOf(cur.get().id));
      forgetSession(cur.get().id);
      if (verbose) {
        io.println("Closed session #" + cur.get().id);
      }
    } else if (args.size() == 1 && "--all".equals(args.get(0))) {
      List<Integer> ids = new ArrayList<>();
      sessions.list().forEach(r -> ids.add(r.id));
      sessions.closeAll();
      ids.forEach(this::forgetSession);
      if (verbose) {
        io.println("Closed all sessions");
      }
    } else {
      String key = args.get(0);
      var target = sessions.get(key);
      boolean ok = sessions.close(key);
      if (ok) {
        forgetSession(target.get().id);
      }
      if (!ok) io.error("No such session: " + key);
      else if (verbose) io.println("Closed session " + key);
    }
    sessions.current().ifPresent(listener::onCurrentSessionChanged);
  }

  /** Drops cached rows bound to a closed session from every surviving store, copies included. */
  private void forgetSession(int id) {
    EvaluatorLazyValue.forgetSession(globalStore, id);
    for (var ref : sessions.list()) {
      EvaluatorLazyValue.forgetSession(ref.variables, id);
    }
  }

  private void cmdInfo(List<String> args) {
    Optional<? extends SessionManager.SessionRef<? extends Session>> ref;
    if (args.isEmpty()) {
      ref = sessions.current();
      if (ref.isEmpty()) {
        io.error("No session open");
        return;
      }
    } else {
      ref = sessions.get(args.get(0));
      if (ref.isEmpty()) {
        io.error("No such session: " + args.get(0));
        return;
      }
    }
    Session s = ref.get().session;
    io.println("Session Information:");
    io.println("  Type: " + s.getType());
    io.println("  File: " + s.getFilePath());
    Map<String, Object> stats = s.getStatistics();
    if (!stats.isEmpty()) {
      for (Map.Entry<String, Object> entry : stats.entrySet()) {
        io.println("  " + entry.getKey() + ": " + entry.getValue());
      }
    }
  }

  private void cmdBackend(List<String> args) {
    BackendRegistry registry = BackendRegistry.getInstance();

    if (args.isEmpty()) {
      // Show current backend and capabilities
      JfrBackend current = registry.getCurrent();
      String curId = ProviderDiscovery.call(current::getId, "?");
      String curName = ProviderDiscovery.call(current::getName, "?");
      String curVersion = ProviderDiscovery.call(current::getVersion, "?");
      int curPriority = ProviderDiscovery.call(current::getPriority, -1);
      java.util.Set<BackendCapability> curCaps =
          ProviderDiscovery.call(
              () -> current.getCapabilities(), java.util.Set.<BackendCapability>of());
      io.println("Current backend: " + curName + " (" + curId + ")");
      io.println("Version: " + curVersion);
      io.println("Priority: " + curPriority);
      io.println(
          "Capabilities: "
              + curCaps.stream().map(BackendCapability::name).collect(Collectors.joining(", ")));
      return;
    }

    String subcmd = args.get(0).toLowerCase(Locale.ROOT);

    if ("list".equals(subcmd)) {
      io.println("Available backends:");
      JfrBackend current;
      try {
        current = registry.getCurrent();
      } catch (IllegalStateException e) {
        // Every backend broken (or none installed) — the list below and the "Failed to load"
        // section are exactly where the user looks then, so they must still print.
        current = null;
      }
      for (JfrBackend b : registry.listAll()) {
        String id = ProviderDiscovery.call(b::getId, "?");
        String name = ProviderDiscovery.call(b::getName, "?");
        int priority = ProviderDiscovery.call(b::getPriority, -1);
        String marker =
            current != null && id.equals(ProviderDiscovery.call(current::getId, "")) ? "*" : " ";
        io.printf("  %s %-10s %-20s (priority: %d)%n", marker, id, name, priority);
      }
      var failures = registry.discoveryFailures();
      if (!failures.isEmpty()) {
        io.println("");
        io.println("Failed to load:");
        for (var failure : failures) {
          io.println("  " + failure);
        }
        io.println("  Reinstall or remove the broken jar (plugins live in ~/.jfr-shell/plugins),");
        io.println("  then restart the shell.");
      }
      io.println("");
      io.println(
          "Note: Backend is selected at startup. Use --backend flag or JFRSHELL_BACKEND env var.");
      return;
    }

    io.error("Usage: backend | backend list");
  }

  /**
   * Receives what {@code show} would print as JSON, for the CLIs' {@code --json} mode (#234): the
   * command line, the value, whether {@code --limit} cut rows from it, and the limit.
   */
  public interface ShowSink {
    void accept(String command, Object value, boolean truncated, Integer limit);
  }

  private ShowSink showSink;
  private boolean showTruncated;

  /**
   * Sends every {@code show} result to {@code sink} instead of printing it; {@code null} prints
   * again. A result with no JSON form (a flame graph, a tree, the type list) is then an error, and
   * so is {@code show} on a session that is not a JFR recording.
   */
  public void setShowSink(ShowSink sink) {
    this.showSink = sink;
  }

  /** The first {@code limit} rows, noting when that leaves some out. */
  private <T> List<T> cut(List<T> rows, Integer limit) {
    if (limit != null && limit < rows.size()) {
      showTruncated = true;
      return rows.subList(0, limit);
    }
    return rows;
  }

  /**
   * The limit to evaluate with: one more than asked for a sink, so that {@link #cut} can tell a
   * result of exactly {@code limit} rows from one that had more.
   */
  private Integer probe(Integer limit) {
    if (showSink == null || limit == null || limit == Integer.MAX_VALUE) {
      return limit;
    }
    return limit + 1;
  }

  private void emitJson(String command, Object value, Integer limit) {
    if (showSink != null) {
      showSink.accept(command, value, showTruncated, limit);
    } else {
      printJson(value, io);
    }
  }

  /** With a sink, reports that {@code what} has no JSON form and returns true. */
  private boolean noJsonForm(String what) {
    if (showSink == null) {
      return false;
    }
    io.error("show --json: " + what + " has no JSON form; run it without --json");
    return true;
  }

  private static final Set<String> SHOW_VALUE_OPTIONS =
      Set.of("--limit", "--format", "--depth", "--list-match");
  private static final Set<String> SHOW_FLAGS = Set.of("--tree");
  private static final Set<String> MODULE_SHOW_OPTIONS = Set.of("--limit", "--format");

  /** The line after its first word: the command ({@code show}, {@code select}) or the root. */
  /** Whether {@code line}, whose first word is {@code cmd}, is a query on a command's root word. */
  static boolean isRootQuery(String cmd, String line) {
    if (JfrCommandLine.QUERY_ROOTS.contains(cmd)) {
      return JfrCommandLine.commandOf(line) == null;
    }
    for (String root : JfrCommandLine.QUERY_ROOTS) {
      if (cmd.length() > root.length()
          && cmd.startsWith(root)
          && "|[/".indexOf(cmd.charAt(root.length())) >= 0) {
        return true;
      }
    }
    return false;
  }

  private static String afterCommandWord(String fullLine) {
    String t = fullLine.trim();
    int space = 0;
    while (space < t.length() && !Character.isWhitespace(t.charAt(space))) space++;
    String first = t.substring(0, space).toLowerCase(Locale.ROOT);
    return "show".equals(first) || "select".equals(first) ? t.substring(space).trim() : t;
  }

  /** An option value with its {@code ${var}} references substituted ({@code --limit ${n}}). */
  private String substituteOption(String value) {
    if (!VariableSubstitutor.hasVariables(value)) {
      return value;
    }
    try {
      return new VariableSubstitutor(getSessionStore(), globalStore).substitute(value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Variable substitution failed: " + e.getMessage());
    }
  }

  private void cmdShow(List<String> args, String fullLine) throws Exception {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open");
      return;
    }
    // Options are words starting with -- outside literals, brackets and parentheses (ShowLine):
    // --limit N, --format F, --list-match M, and for metadata --tree [--depth N]
    showTruncated = false;
    ShowLine parsed;
    Integer limit = null;
    String format = cur.get().outputFormat;
    boolean tree;
    Integer depth = null;
    JfrPath.MatchMode listMatchMode = JfrPath.MatchMode.ANY;
    try {
      parsed = ShowLine.parse(afterCommandWord(fullLine), SHOW_VALUE_OPTIONS, SHOW_FLAGS);
      tree = parsed.has("--tree");
      if (parsed.has("--limit")) {
        limit = ShowLine.count("--limit", substituteOption(parsed.option("--limit")));
      }
      if (parsed.has("--format")) {
        format = substituteOption(parsed.option("--format"));
      }
      if (parsed.has("--depth")) {
        depth = ShowLine.count("--depth", substituteOption(parsed.option("--depth")));
      }
      if (parsed.has("--list-match")) {
        String mm = substituteOption(parsed.option("--list-match"));
        listMatchMode =
            switch (mm.toLowerCase(Locale.ROOT)) {
              case "any" -> JfrPath.MatchMode.ANY;
              case "all" -> JfrPath.MatchMode.ALL;
              case "none" -> JfrPath.MatchMode.NONE;
              default -> throw new IllegalArgumentException("Invalid --list-match value: " + mm);
            };
      }
    } catch (IllegalArgumentException e) {
      io.error(e.getMessage());
      return;
    }
    if (showSink != null) {
      // --json: the result goes to the sink, whatever --format says
      format = "json";
    }
    String expr = parsed.expression();
    if (expr.isEmpty()) {
      io.error(
          "Usage: show <expr> [--limit N] [--format table|json|csv|tui] [--tree] [--depth N]"
              + " [--list-match any|all|none]");
      return;
    }

    // Check for piping from lazy variable: ${var} | pipeline
    Pattern varPipePattern = Pattern.compile("^\\$\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\s*\\|(.+)$");
    Matcher varPipeMatcher = varPipePattern.matcher(expr.trim());
    if (varPipeMatcher.matches()) {
      String varName = varPipeMatcher.group(1);
      String pipelinePart = varPipeMatcher.group(2).trim();

      // Look up the variable
      Value val = null;
      if (getSessionStore() != null && getSessionStore().contains(varName)) {
        val = getSessionStore().get(varName);
      } else if (globalStore.contains(varName)) {
        val = globalStore.get(varName);
      }

      if (val instanceof LazyQueryValue lqv) {
        try {
          // Get cached result
          Object cached = lqv.get();
          if (cached instanceof List<?> cachedList) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) cachedList;

            // Parse the pipeline part using a dummy expression
            String dummyExpr = "events/_dummy | " + pipelinePart;
            var dummyQuery = JfrPathParser.parse(dummyExpr);
            if (dummyQuery.pipeline != null && !dummyQuery.pipeline.isEmpty()) {
              var eval = new JfrPathEvaluator(listMatchMode);
              rows = eval.applyToRows(rows, dummyQuery.pipeline);
              rows = cut(rows, limit);
              if (isFlameGraph(rows)) {
                if (!noJsonForm("a flame graph"))
                  FlameGraphRenderer.render((FlameNode) rows.get(0).get("__flamegraph"), io);
              } else if ("json".equalsIgnoreCase(format)) {
                emitJson(fullLine, forOutput(rows, lqv.getQueryString()), limit);
              } else if ("csv".equalsIgnoreCase(format)) {
                CsvRenderer.render(forOutput(rows, lqv.getQueryString()), io);
              } else if ("tui".equalsIgnoreCase(format)) {
                TuiTableRenderer.render(rows, io);
              } else {
                TableRenderer.render(rows, io);
              }
              return;
            }
          }
        } catch (Exception e) {
          io.error("Error piping from variable: " + e.getMessage());
          return;
        }
      }
    }

    // Substitute variables if present
    if (VariableSubstitutor.hasVariables(expr)) {
      VariableSubstitutor sub = new VariableSubstitutor(getSessionStore(), globalStore);
      expr = sub.substituteQuery(expr);
    }

    // Evaluate
    if (selector != null && cur.get().session instanceof JFRSession jfrSession) {
      List<Map<String, Object>> rows = selector.select(jfrSession, expr);
      rows = cut(rows, limit);
      rememberResult(expr, rows);
      if (isFlameGraph(rows)) {
        if (!noJsonForm("a flame graph"))
          FlameGraphRenderer.render((FlameNode) rows.get(0).get("__flamegraph"), io);
      } else if ("json".equalsIgnoreCase(format)) {
        emitJson(fullLine, forOutput(rows, expr), limit);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(forOutput(rows, expr), io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(rows, io);
      } else {
        TableRenderer.render(rows, io);
      }
      return;
    }
    var q = JfrPathParser.parse(expr);
    var eval = new JfrPathEvaluator(listMatchMode);
    // If aggregation pipeline present, always evaluate as rows (preempts other handlers)
    if (q.pipeline != null && !q.pipeline.isEmpty()) {
      var rows = eval.evaluate((JFRSession) cur.get().session, q);
      rows = cut(rows, limit);
      rememberResult(expr, rows);
      boolean unwrap = ConstantValues.holdsRecordingValues(q);
      if (isFlameGraph(rows)) {
        if (!noJsonForm("a flame graph"))
          FlameGraphRenderer.render((FlameNode) rows.get(0).get("__flamegraph"), io);
      } else if ("json".equalsIgnoreCase(format)) {
        emitJson(fullLine, forOutput(rows, unwrap), limit);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(forOutput(rows, unwrap), io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(rows, io);
      } else {
        TableRenderer.render(rows, io);
      }
      return;
    }

    // metadata tree rendering via --tree
    if (tree && q.root == JfrPath.Root.METADATA) {
      if (noJsonForm("a --tree rendering")) {
        return;
      }
      if (q.segments.isEmpty()) {
        io.error("--tree requires 'metadata/<type>' expression");
        return;
      }
      String typeName = q.segments.get(0);
      int maxDepth = depth != null ? Math.max(0, depth) : 10;
      // If path targets a specific field, render field-focused tree
      if (q.segments.size() >= 2) {
        String seg1 = q.segments.get(1);
        String fieldName = null;
        if ("fields".equals(seg1) || "fieldsByName".equals(seg1)) {
          if (q.segments.size() >= 3) {
            fieldName = q.segments.get(2);
          }
        } else if (seg1.startsWith("fields.")) {
          fieldName = seg1.substring("fields.".length());
        } else if (seg1.startsWith("fieldsByName.")) {
          fieldName = seg1.substring("fieldsByName.".length());
        }
        if (fieldName != null && !fieldName.isEmpty()) {
          if ("tui".equalsIgnoreCase(format)) {
            TuiTreeRenderer.renderFieldRecursive(
                cur.get().session.getFilePath(), typeName, fieldName, io, maxDepth);
          } else {
            TreeRenderer.renderFieldRecursive(
                cur.get().session.getFilePath(), typeName, fieldName, io, maxDepth);
          }
          return;
        }
      }
      // Otherwise, render the class tree for the requested type
      if ("tui".equalsIgnoreCase(format)) {
        TuiTreeRenderer.renderMetadataRecursive(
            cur.get().session.getFilePath(), typeName, io, maxDepth);
      } else {
        TreeRenderer.renderMetadataRecursive(
            cur.get().session.getFilePath(), typeName, io, maxDepth);
      }
      return;
    }
    if (q.root == JfrPath.Root.METADATA && q.segments.isEmpty() && q.predicates.isEmpty()) {
      // Equivalent of 'types' - but only if no filters
      if (!noJsonForm("the type list")) cmdTypes(List.of());
      return;
    }
    // events/<type>/<path>, metadata/<type>/fields, metadata/<type>/<field>, ... — the same
    // routing jafar-shell's 'show' uses
    ShowShape shape = ShowShape.of(q);
    if (shape == ShowShape.FIELD_METADATA) {
      Map<String, Object> fm = ShowShape.fieldMetadata(eval, (JFRSession) cur.get().session, q);
      if (fm == null) {
        if (showSink != null) {
          emitJson(fullLine, null, limit);
        } else if ("json".equalsIgnoreCase(format)) {
          // JSON output stays JSON (#234): the field the path names does not exist
          printJson(null, io);
        } else {
          io.println("(no rows)");
        }
      } else {
        if ("json".equalsIgnoreCase(format)) {
          emitJson(fullLine, fm, limit);
        } else if ("csv".equalsIgnoreCase(format)) {
          Map<String, Object> copy = new LinkedHashMap<>(fm);
          copy.remove("annotationsFull");
          CsvRenderer.render(List.of(copy), io);
        } else if ("tui".equalsIgnoreCase(format)) {
          Map<String, Object> copy = new LinkedHashMap<>(fm);
          copy.remove("annotationsFull");
          TuiTableRenderer.render(List.of(copy), io);
        } else {
          // Hide internal columns for field-level table view
          Map<String, Object> copy = new LinkedHashMap<>(fm);
          copy.remove("annotationsFull");
          TableRenderer.render(List.of(copy), io);
        }
      }
      return;
    }
    if (shape == ShowShape.VALUES) {
      var values = ShowShape.values(eval, (JFRSession) cur.get().session, q, probe(limit));
      values = cut(values, limit);
      List<?> shaped =
          ConstantValues.holdsRecordingValues(q) ? ConstantValues.unwrapEach(values) : values;
      if ("json".equalsIgnoreCase(format)) {
        emitJson(fullLine, shaped, limit);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.renderValues(shaped, io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.renderValues(values, io);
      } else {
        TableRenderer.renderValues(values, io);
      }
    } else {
      var rows =
          (q.root == JfrPath.Root.EVENTS)
              ? eval.evaluateWithLimit((JFRSession) cur.get().session, q, probe(limit))
              : eval.evaluate((JFRSession) cur.get().session, q);
      rows = cut(rows, limit);
      if ("json".equalsIgnoreCase(format)) {
        emitJson(fullLine, forOutput(rows, ConstantValues.holdsRecordingValues(q)), limit);
      } else if ("csv".equalsIgnoreCase(format)) {
        // Hide internal columns for metadata tables (CSV view)
        if (q.root == JfrPath.Root.METADATA && !rows.isEmpty()) {
          Map<String, Object> copy = new LinkedHashMap<>(rows.get(0));
          copy.remove("fieldsByName");
          copy.remove("classAnnotations");
          copy.remove("classAnnotationsFull");
          copy.remove("settings");
          copy.remove("settingsByName");
          copy.remove("fieldCount");
          rows = List.of(copy);
        }
        CsvRenderer.render(forOutput(rows, ConstantValues.holdsRecordingValues(q)), io);
      } else if ("tui".equalsIgnoreCase(format)) {
        // Hide internal columns for metadata tables (TUI view)
        if (q.root == JfrPath.Root.METADATA && !rows.isEmpty()) {
          Map<String, Object> copy = new LinkedHashMap<>(rows.get(0));
          copy.remove("fieldsByName");
          copy.remove("classAnnotations");
          copy.remove("classAnnotationsFull");
          copy.remove("settings");
          copy.remove("settingsByName");
          copy.remove("fieldCount");
          rows = List.of(copy);
        }
        TuiTableRenderer.render(rows, io);
      } else {
        // Hide internal columns for metadata tables (default table view)
        if (q.root == JfrPath.Root.METADATA && !rows.isEmpty()) {
          Map<String, Object> copy = new LinkedHashMap<>(rows.get(0));
          copy.remove("fieldsByName");
          copy.remove("classAnnotations");
          copy.remove("classAnnotationsFull");
          copy.remove("settings");
          copy.remove("settingsByName");
          copy.remove("fieldCount");
          rows = List.of(copy);
        }
        TableRenderer.render(rows, io);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private void cmdShowModule(List<String> args, String fullLine, QueryEvaluator evaluator)
      throws Exception {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open");
      return;
    }
    // Options outside literals, brackets and parentheses only (ShowLine)
    Integer limit = null;
    String format = cur.get().outputFormat;
    String expr;
    try {
      ShowLine parsed = ShowLine.parse(afterCommandWord(fullLine), MODULE_SHOW_OPTIONS, Set.of());
      if (parsed.has("--limit")) {
        limit = ShowLine.count("--limit", substituteOption(parsed.option("--limit")));
      }
      if (parsed.has("--format")) {
        format = substituteOption(parsed.option("--format"));
      }
      expr = parsed.expression();
    } catch (IllegalArgumentException e) {
      io.error(e.getMessage());
      return;
    }
    if (expr.isEmpty()) {
      io.error("Usage: show <expr> [--limit N] [--format table|json|csv|tui]");
      return;
    }
    // Substitute variables if present
    if (VariableSubstitutor.hasVariables(expr)) {
      VariableSubstitutor sub = new VariableSubstitutor(getSessionStore(), globalStore);
      expr = sub.substituteQuery(expr);
    }
    Object query = evaluator.parse(expr);
    @SuppressWarnings("unchecked")
    SessionResolver resolver =
        id ->
            (Optional<SessionManager.SessionRef<? extends Session>>) (Optional<?>) sessions.get(id);
    Object result = evaluator.evaluate(cur.get().session, query, resolver);
    if (result instanceof List<?> list) {
      List<Map<String, Object>> rows = (List<Map<String, Object>>) list;
      if (limit != null && limit < rows.size()) rows = rows.subList(0, limit);
      if ("json".equalsIgnoreCase(format)) {
        printJson(rows, io);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(rows, io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(rows, io);
      } else {
        TableRenderer.render(rows, io);
      }
    }
  }

  /**
   * {@code index [--sidecar]} builds or keeps the current recording's index in the user cache (and
   * writes a sidecar beside it with {@code --sidecar}); {@code index status} shows the lookup a
   * query would make. See {@link IndexCommands}.
   */
  private void cmdIndex(List<String> args) {
    boolean status = !args.isEmpty() && "status".equalsIgnoreCase(args.get(0));
    boolean sidecar = false;
    for (String a : status ? args.subList(1, args.size()) : args) {
      if (!status && "--sidecar".equals(a)) {
        sidecar = true;
      } else {
        io.error(IndexCommands.USAGE);
        return;
      }
    }
    Path recording = currentJfrSession().getRecordingPath();
    RecordingIndexStore store = RecordingIndexStore.defaultStore();
    if (status) {
      IndexCommands.status(recording, store).forEach(io::println);
      return;
    }
    IndexCommands.BuildOutcome outcome = IndexCommands.build(recording, sidecar, store);
    List<String> lines = outcome.lines(recording);
    if (outcome.ok()) {
      lines.forEach(io::println);
    } else {
      lines.forEach(io::error);
    }
  }

  private void cmdHelp(List<String> args) {
    if (args.isEmpty()) {
      boolean isJfr = currentJfrSession() != null;
      io.println("Available commands:");
      if (isJfr) {
        io.println("  events    - Query events (alias for 'show events')");
        io.println("  constants - Browse constant pool entries");
        io.println("  show      - Execute JfrPath queries (events, metadata, chunks, constants)");
        io.println("  metadata  - List and inspect metadata types");
        io.println("  chunks    - List chunk information");
        io.println("  chunk     - Show specific chunk details");
        io.println("  cp        - Browse constant pool entries (deprecated, use 'constants')");
        io.println("  index     - Build the recording's index, or show its status (index status)");
      } else if (moduleEvaluator != null) {
        io.println("  show      - Execute queries against the current session");
        io.println("");
        io.println("  Query roots: " + String.join(", ", moduleEvaluator.getRootTypes()));
        io.println("  Operators:   " + String.join(", ", moduleEvaluator.getOperators()));
      } else {
        io.println("  show      - Execute queries against the current session");
      }
      io.println("");
      io.println("Session commands:");
      io.println("  open      - Open a file");
      io.println(
          "  connect   - List local JVMs / attach a live JFR session (connect <pid>,"
              + " connect --jmx host:port)");
      io.println("  tail      - Stream events from a live session (tail [filter] [--limit N])");
      io.println("  close     - Close session");
      io.println("  sessions  - List open sessions");
      io.println("  use       - Switch to session");
      io.println("  info      - Show session information");
      io.println("");
      io.println("Variable commands:");
      io.println("  set       - Assign variable or set session options");
      io.println("  vars      - List all defined variables");
      io.println("  unset     - Remove a variable");
      io.println("  echo      - Print text with variable substitution");
      io.println("  invalidate - Clear cached result for lazy variable");
      io.println("");
      io.println("Conditionals:");
      io.println("  if        - Start conditional block");
      io.println("  elif      - Else-if branch");
      io.println("  else      - Else branch");
      io.println("  endif     - End conditional block");
      io.println("  A condition that fails to evaluate is an error, not false: no branch");
      io.println("  of its block runs, and the block stays open until its endif.");
      io.println("");
      io.println("Ask (LLM, optional):");
      io.println("  ask <q>   - Several queries, read each result, and conclude ('?' for short)");
      io.println("  as-query <q> - Turn a question into one query, show it, and run it");
      io.println("  explain   - Explain the most recent result");
      io.println("              (both take --dry-run: print the request, send nothing)");
      io.println("  llm       - status | cost");
      if (isJfr) {
        io.println("");
        io.println("System:");
        io.println("  backend   - Show current backend and list available backends");
        io.println("");
        io.println("Tab completion:");
        io.println("  Press Tab at any point for context-aware suggestions:");
        io.println("  - Query roots: events/, metadata/, constants/, chunks/");
        io.println("  - Event types, field paths, and nested fields");
        io.println("  - Filter operators, functions, and logical operators");
        io.println("  - Pipeline operators and function parameters");
        io.println("  - Command options (--limit, --format, etc.)");
      }
      io.println("");
      io.println("Type 'help <command>' for detailed usage (e.g., 'help show')");
      return;
    }
    String sub = args.get(0).toLowerCase(Locale.ROOT);
    if ("as-query".equals(sub)
        || "ask".equals(sub)
        || "?".equals(sub)
        || "analyze".equals(sub)
        || "investigate".equals(sub)
        || "explain".equals(sub)
        || "llm".equals(sub)) {
      io.println(LlmCommands.helpText());
      return;
    }
    if ("index".equals(sub)) {
      io.println(IndexCommands.USAGE);
      io.println("Build the current recording's index and store it in the user cache, so that");
      io.println("count() without a filter or with startTime bounds only, the event summaries and");
      io.println("the event-type counts are answered from it instead of reading the recording.");
      io.println("An index already valid for the recording is kept. 'index status' shows what a");
      io.println("query would use: the cache file, the sidecar, why either does not answer, and");
      io.println("the builder and contents of the one that does.");
      io.println("");
      io.println("Options:");
      io.println("  --sidecar   Also write <recording>.jfri beside the recording, to share it.");
      io.println("              Read back only with -D" + RecordingIndexStore.SIDECAR_PROPERTY);
      io.println("              =true, and only when nobody but the recording's own writers can");
      io.println("              write it.");
      io.println("");
      io.println(
          "Properties: -D" + RecordingIndexStore.ENABLED_PROPERTY + "=false turns indexes off,");
      io.println("-D" + RecordingIndexStore.DIR_PROPERTY + "=DIR moves the cache.");
      return;
    }
    if ("connect".equals(sub)) {
      io.println(CONNECT_USAGE);
      io.println("List local JVMs, or attach to a running JVM's JFR event repository");
      io.println("(JEP-349 style live streaming, no attach API), or to a remote JVM's");
      io.println("JMX agent (--jmx).");
      io.println("");
      io.println("Options:");
      io.println("  --alias NAME       Name the live session (for 'use NAME')");
      io.println("  --repository DIR   Use this JFR repository directory instead of discovery");
      io.println("  --jmx HOST:PORT    Stream over the JMX agent at this address (the target's");
      io.println("                     -Dcom.sun.management.jmxremote.port)");
      io.println("  --user NAME        JMX user; the password is read from " + JMX_PASSWORD_ENV);
      io.println("                     or prompted for (not in the TUI)");
      io.println("");
      io.println("Notes:");
      io.println("  - A local target needs a DISK-backed recording (e.g.");
      io.println("    -XX:StartFlightRecording=disk=true); in-memory recordings only");
      io.println("    reach the repository at rotation/dump.");
      io.println("  - Over JMX the shell starts a recording of its own on the target, with no");
      io.println("    settings: events enabled by default (your own jdk.jfr.Event classes) and");
      io.println("    those the target's recordings enable stream. It ends when the session");
      io.println("    closes.");
      io.println("  - While a live session is current, file-bound commands (show, metadata,");
      io.println("    chunks, cp) are not available - use 'tail' to stream events.");
      io.println("  - 'close' detaches. The target JVM is never modified.");
      return;
    }
    if ("tail".equals(sub)) {
      io.println(
          "Usage: tail [filter] [--limit N] [--format table|json] [--every D] [--max-rows N]");
      io.println("Stream events from the current live session (connect <pid> or connect --jmx");
      io.println("host:port) until Ctrl-C, the target JVM exits or its connection is lost, or");
      io.println("the limit is reached. Filter is a JfrPath expression. With a");
      io.println("row-set operator (count()/groupBy()/top()/...) the tail aggregates every");
      io.println("matching event and prints the result every --every (default 5s) and at");
      io.println("the end; --max-rows (default 100000) bounds the events it keeps.");
      io.println("");
      io.println("Examples:");
      io.println("  tail                                        # all events");
      io.println("  tail events/jdk.ExecutionSample             # one type only");
      io.println("  tail \"events/jdk.FileRead | filter(bytesRead > 0)\"");
      io.println(
          "  tail \"events/jdk.ExecutionSample | groupBy(sampledThread/javaName)\" --every 10s");
      io.println("  tail events/jdk.FileRead --limit 100 --format json");
      return;
    }
    if ("events".equals(sub)) {
      io.println("Usage: events/<type>[filter] [--limit N] [--format table|json|csv|tui]");
      io.println("Alias for 'show events'. Queries events from the current recording.");
      io.println("");
      io.println("Examples:");
      io.println("  events                                    # browse all event types");
      io.println("  events/jdk.FileRead --limit 10            # list events");
      io.println("  events/jdk.FileRead[bytesRead>1024] --limit 5 # filter events");
      io.println("  events/jdk.FileRead | count()             # aggregate");
      io.println("");
      io.println("Type 'help show' for full JfrPath query syntax.");
      return;
    }
    if ("constants".equals(sub)) {
      io.println(
          "Usage: constants [<type>] [--summary] [--range N-M] [--limit N] [--format"
              + " table|json|csv|tui]");
      io.println("       constants/<type> | crossref()");
      io.println("Browse constant pool entries in the current recording.");
      io.println("");
      io.println("Options:");
      io.println("  --summary      Show per-type counts only (default when no type specified)");
      io.println("  --range N-M    Show entries from N to M (inclusive, for specific type)");
      io.println("  --limit N      Show at most N rows (summary rows, or entries after --range)");
      io.println("Examples:");
      io.println("  constants                     # browse all CP types");
      io.println("  constants jdk.types.Symbol     # list entries for a type");
      io.println("  constants jdk.types.Method --range 0-100");
      io.println("  constants/jdk.types.StackTrace | crossref()  # crossref check");
      io.println("");
      io.println(
          "Constant pools contain indexed reference data like symbols, methods, classes, and"
              + " threads.");
      io.println("Use 'constants/<type>' for more advanced filtering with JfrPath expressions.");
      return;
    }
    if ("show".equals(sub) || "select".equals(sub)) {
      io.println(
          "Usage: show <expr> [--limit N] [--format table|json|csv|tui] [--tree] [--depth N]"
              + " [--list-match any|all|none]");
      io.println("Where <expr> is a JfrPath like:");
      io.println("  events/<type>[field/path op literal][...]");
      io.println("  metadata/<type>[/field][...]   (use --tree [--depth N] for recursive tree)");
      io.println("    Aliases for fields: fields.<name>, fieldsByName.<name>");
      io.println("  chunks[/field]");
      io.println("  constants[/<type>][/field]");
      io.println(
          "Operators: = != > >= < <= ~ (regex, matches anywhere in the value: ~ \"pekko\";"
              + " anchor with ^...$ for the whole value)");
      io.println(
          "Field names with dots go in backticks, or the dots split them into a path:"
              + " groupBy(`_dd.trace.operation`)");
      io.println("Filter functions (inside [ ... ]):");
      io.println("  contains(path, \"s\"), starts_with(path, \"pre\"), ends_with(path, \"suf\")");
      io.println(
          "  matches(path, \"re\"[, \"i\"]), exists(path), empty(path), between(path, a, b)");
      io.println("  len(path) usable in comparisons (e.g., len(frames)>10)");
      io.println("Pipeline functions (append with '|'):");
      io.println("  Aggregations:");
      io.println("    | count()                  → number of rows/events");
      io.println("    | sum([path])              → sum of numeric values");
      io.println("    | stats([path])            → min,max,avg,stddev for numeric values");
      io.println("    | quantiles(q1,q2[,path=]) → pXX columns at requested quantiles");
      io.println("    | sketch([path])           → stats + p50,p90,p99");
      io.println(
          "    | groupBy(key[, agg=count|sum|avg|min|max, value=path, sortBy=key|value,"
              + " asc=false])");
      io.println(
          "                                    → group by key and aggregate with optional sorting");
      io.println("    | sortBy(field[, asc=false])   → sort rows by field");
      io.println("    | top(n[, by=path, asc=false]) → top N rows sorted by path");
      io.println(
          "    | timerange([path][, duration=path][, format=\"...\"]) → time range with wall-clock"
              + " conversion");
      io.println("  Field projection:");
      io.println("    | select(field1, field2, ...) → project specific fields");
      io.println("    | select(field as alias)      → rename fields");
      io.println("    | select(expr as alias)       → computed expressions (alias required)");
      io.println("      Expressions support:");
      io.println("        - Arithmetic: +, -, *, /");
      io.println("        - String concat: + (when operand is string)");
      io.println("        - String templates: \"text ${expr} more text\"");
      io.println("        - Functions: if(), upper(), lower(), substring(), length(), coalesce()");
      io.println("      Examples:");
      io.println("        | select(path, bytes / 1024 as kb)");
      io.println("        | select(path + ' (' + bytes + ')' as description)");
      io.println("        | select(\"${path} (${bytesRead} bytes)\" as description)");
      io.println("        | select(if(bytes > 1000, 'large', 'small') as size)");
      io.println(
          "    | toMap(keyField, valueField) → convert rows to map (last value wins for"
              + " duplicates)");
      io.println("      Examples:");
      io.println(
          "        set config = events/jdk.ActiveSetting | select(name, value) | toMap(name,"
              + " value)");
      io.println("        echo CPU engine: ${config.cpuEngine}");
      io.println(
          "    merge(${map1}, ${map2}, ...) → merge multiple maps (last wins for duplicates)");
      io.println("      Examples:");
      io.println(
          "        set config = events/jdk.ActiveSetting | select(name, value) | toMap(name,"
              + " value)");
      io.println(
          "        set stats = events/jdk.GCHeapSummary | select(when, heapUsed) | toMap(when,"
              + " heapUsed)");
      io.println("        set report = merge(${config}, ${stats}, {\"date\": \"2024-01-15\"})");
      io.println("        echo Date: ${report.date}, CPU: ${report.cpuEngine}");
      io.println("  Value transforms (also usable in filters where applicable):");
      io.println("    | len([path])              → length of string or list/array attribute");
      io.println("    | uppercase([path])        → string uppercased");
      io.println("    | lowercase([path])        → string lowercased");
      io.println("    | trim([path])             → string trimmed");
      io.println("    | abs([path])              → absolute value of number");
      io.println("    | round([path])            → round to nearest integer");
      io.println("    | floor([path])            → floor for numbers");
      io.println("    | ceil([path])             → ceil for numbers");
      io.println("    | contains([path], \"s\")  → boolean per row (string contains substring)");
      io.println("    | replace([path], \"a\", \"b\") → string replace occurrences");
      io.println("List match modes (for array/list fields):");
      io.println("  Prefix filter with any: (default), all:, or none: to control matching");
      io.println("  Example: [any:stackTrace/frames[matches(method/name/string, \".*Foo.*\")]]");
      io.println("");
      io.println("Examples (grouped by use case):");
      io.println("  Basic event queries:");
      io.println("    events/jdk.FileRead[bytesRead>=1000] --limit 5");
      io.println("    events/jdk.ExecutionSample[thread/name~\"main\"] --limit 10");
      io.println("  Aggregations:");
      io.println("    events/jdk.FileRead | count()");
      io.println("    events/jdk.FileRead/bytesRead | sum()");
      io.println("    events/jdk.FileRead/bytesRead | stats()");
      io.println("    events/jdk.ExecutionSample | groupBy(thread/name)");
      io.println(
          "    events/jdk.ExecutionSample | groupBy(thread/name, sortBy=value)  # sorted by count"
              + " desc");
      io.println(
          "    events/jdk.ExecutionSample | groupBy(thread/name, sortBy=key, asc=true)  #"
              + " alphabetical");
      io.println("    events/jdk.FileRead | top(10, by=bytesRead)");
      io.println("    events/jdk.ExecutionSample | timerange()  # min/max startTime");
      io.println("  Field projection:");
      io.println("    events/jdk.FileRead | select(path, bytesRead / 1024 as kilobytes)");
      io.println("    events/jdk.FileRead | select(\"${path} (${bytesRead} bytes)\" as info)");
      io.println("  Metadata:");
      io.println("    show metadata/java.lang.Thread");
      io.println("    show metadata/jdk.types.StackTrace --tree --depth 2");
      io.println("  Constant pools:");
      io.println("    constants/jdk.types.Symbol[string~\"java/.*\"]");
      io.println("  Advanced (interleaved filters, list matching):");
      io.println(
          "    events/jdk.GCHeapSummary[when/when=\"After GC\"]/heapSpace[committedSize>1000000]");
      io.println(
          "    events/jdk.ExecutionSample[any:stackTrace/frames[matches(method/name/string,"
              + " \".*Foo.*\")]]");
      return;
    }
    if ("metadata".equals(sub) || "types".equals(sub)) {
      io.println("Usage: metadata [--search <glob>|--regex <pattern>] [--refresh]");
      io.println("Lists available metadata types (all classes) in the current session.");
      io.println(
          "The JDK backend includes all chunks and nested field types exposed by the JDK API.");
      io.println("Options:");
      io.println("  --search <glob>   Glob match on full type name (e.g., 'jdk.*')");
      io.println("  --regex  <pat>    Regex match on full type name");
      io.println("  --refresh         Rescan metadata to update types");
      io.println("  --events-only     Show only event types");
      io.println("  --non-events-only Show only non-event types");
      io.println("  --primitives      Show only primitive metadata types (debug)");
      io.println("  --summary         Print summary counts only");
      io.println("Examples:");
      io.println("  metadata");
      io.println("  metadata --search jdk.*");
      io.println("  metadata --regex ^custom\\..*");
      io.println("");
      io.println("Metadata class details:");
      io.println(
          "  Usage: metadata class <name> [--tree|--json] [--fields] [--annotations] [--depth N]");
      io.println("  Flags:");
      io.println(
          "    --tree         Hierarchical view (class → fields → annotations/settings); use"
              + " --depth to limit");
      io.println("    --json         Full JSON with all properties");
      io.println("    --fields       Tabular list of fields (name, type, dimension, annotations)");
      io.println("    --annotations  Class-level annotations only");
      io.println("    --depth N      Max recursion depth (default 10)");
      io.println("  Examples:");
      io.println("    metadata class java.lang.Thread");
      io.println("    metadata class java.lang.Thread --tree --depth 3");
      io.println("    metadata class jdk.types.Method --fields");
      return;
    }
    if ("chunks".equals(sub)) {
      io.println("Usage: chunks [--summary] [--range N-M] [--format table|json|csv|tui]");
      io.println("List chunks in the current recording.");
      io.println("Options:");
      io.println(
          "  --summary      Show aggregate statistics (totalChunks, totalSize, avgSize, minSize,"
              + " maxSize, compressedCount)");
      io.println("  --range N-M    Show chunks from index N to M (inclusive)");
      io.println("Examples:");
      io.println("  chunks");
      io.println("  chunks --summary");
      io.println("  chunks --range 1-5");
      io.println("");
      io.println(
          "Chunks are indexed starting from 1, in file order. Each chunk contains a portion of the"
              + " recording data.");
      return;
    }
    if ("chunk".equals(sub)) {
      io.println("Usage: chunk <index> show");
      io.println("Show detailed information about a specific chunk.");
      io.println("Examples:");
      io.println("  chunk 1 show");
      io.println("  chunk 2 show");
      io.println("");
      io.println(
          "Displays: index, offset, size, startNanos, duration, startTicks, frequency, compressed");
      return;
    }
    if ("cp".equals(sub)) {
      io.println(
          "Deprecated: use 'constants' instead. This alias will be removed in a future release.");
      io.println("");
      io.println(
          "Usage: cp [--summary] [<type>] [--range N-M] [--limit N] [--format table|json|csv|tui]");
      io.println("       cp <type> | crossref()");
      io.println("Browse constant pools in the current recording.");
      io.println("Options:");
      io.println("  --summary      Show per-type counts only (default when no type specified)");
      io.println("  --range N-M    Show entries from N to M (inclusive, for specific type)");
      io.println("  --limit N      Show at most N rows (summary rows, or entries after --range)");
      io.println("Examples:");
      io.println("  constants");
      io.println("  constants jdk.types.Symbol");
      io.println("  constants jdk.types.Method --range 0-100");
      io.println("  cp jdk.types.StackTrace | crossref()");
      return;
    }
    if ("set".equals(sub) || "let".equals(sub)) {
      io.println("Usage: set [--global] <name> = <value|expression>");
      io.println("       set output <format>");
      io.println("");
      io.println("Variable Assignment:");
      io.println("Store a variable value. Values can be:");
      io.println("  - Literal strings: set name = \"hello\"");
      io.println("  - Numbers: set count = 42");
      io.println("  - Map literals: set config = {\"key\": \"value\", \"count\": 42}");
      io.println("  - Variable copies: set backup = original or set backup = $original");
      io.println("  - JfrPath queries (lazy): set reads = events/jdk.FileRead[bytesRead>1000]");
      io.println(
          "    (in the TUI, a heap dump, pprof or OTLP session takes its own query language)");
      io.println("");
      io.println("Options:");
      io.println("  --global  Store in global scope (persists across sessions)");
      io.println("");
      io.println("Map Variables:");
      io.println("Maps use JSON-like syntax and support:");
      io.println("  - String values: {\"name\": \"test\"}");
      io.println("  - Numbers: {\"count\": 42, \"ratio\": 3.14}");
      io.println("  - Booleans: {\"enabled\": true}");
      io.println("  - Null values: {\"optional\": null}");
      io.println("  - Nested maps: {\"db\": {\"host\": \"localhost\", \"port\": 5432}}");
      io.println("  - Access nested fields: ${config.db.host}");
      io.println("  - Get map size: ${config.size}");
      io.println("");
      io.println("Lazy queries are not evaluated until accessed via ${var} substitution.");
      io.println("Results are cached after first evaluation. Use 'invalidate' to clear cache.");
      io.println("");
      io.println("Output Format:");
      io.println("  set output <format>    Set default output format for this session");
      io.println("  Valid formats: table, json, csv, tui");
      io.println("  The --format flag on commands overrides this setting");
      io.println("");
      io.println("Examples:");
      io.println("  set threshold = 1000");
      io.println("  set bigReads = events/jdk.FileRead[bytesRead>${threshold}]");
      io.println("  set config = {\"threshold\": 1000, \"pattern\": \".*Error.*\"}");
      io.println("  echo Threshold: ${config.threshold}");
      io.println("  set --global myPattern = \".*Exception.*\"");
      io.println("  set output json        # Switch to JSON output");
      io.println("  set output csv         # Export-friendly CSV");
      return;
    }
    if ("vars".equals(sub)) {
      io.println("Usage: vars [--global|--session|--all]");
      io.println("List defined variables.");
      io.println("");
      io.println("Options:");
      io.println("  --global   Show only global variables");
      io.println("  --session  Show only session variables");
      io.println("  --all      Show all (default)");
      return;
    }
    if ("unset".equals(sub)) {
      io.println("Usage: unset <name> [--global]");
      io.println("Remove a variable.");
      io.println("");
      io.println("Options:");
      io.println("  --global  Remove from global scope specifically");
      return;
    }
    if ("echo".equals(sub)) {
      io.println("Usage: echo <text>");
      io.println("Print text with variable substitution.");
      io.println("");
      io.println("Variable syntax:");
      io.println("  ${var}              - Scalar value or first value from result set");
      io.println("  ${var.size}         - Row count for lazy queries, entry count for maps");
      io.println("  ${var.field}        - Field from first row or map value");
      io.println("  ${var.a.b.c}        - Nested field access (multi-level)");
      io.println("  ${var[N].field}     - Field from row N (0-indexed)");
      io.println("  ${var[N].a.b}       - Nested field from specific row");
      io.println("");
      io.println("Examples:");
      io.println("  echo Found ${bigReads.size} large file reads");
      io.println("  echo First read was ${bigReads[0].bytes} bytes");
      io.println("  echo Database: ${config.db.host}:${config.db.port}");
      return;
    }
    if ("invalidate".equals(sub)) {
      io.println("Usage: invalidate <name>");
      io.println("Clear the cached result for a lazy variable.");
      io.println("Next access will re-evaluate the query.");
      return;
    }
    if ("script".equals(sub)) {
      io.println("Usage: script <path> [args...]");
      io.println("       script run <name> [args...]");
      io.println("       script list");
      io.println("");
      io.println("Execute a JFR Shell script with optional positional parameters.");
      io.println("");
      io.println("Positional Parameters:");
      io.println("  $1, $2, ...           - Required parameters (1-indexed)");
      io.println("  ${1}, ${2}, ...       - Optional parameters (empty if not provided)");
      io.println("  ${1:-default}         - Parameter with default value");
      io.println("  ${1:?error message}   - Required with custom error message");
      io.println("  $@                    - All arguments space-separated");
      io.println("");
      io.println("Examples:");
      io.println("  # Script: analyze.jfrs");
      io.println("  # Usage: script analyze.jfrs /path/to/recording.jfr 1000 10");
      io.println("  open $1");
      io.println("  set limit = ${2:-100}      # Default to 100 if not provided");
      io.println("  set format = ${3:-table}   # Default to table");
      io.println("  events/jdk.FileRead[bytesRead>=${limit}] --format ${format}");
      io.println("  close");
      io.println("");
      io.println("  # Required parameter with error");
      io.println("  open ${1:?recording file required}");
      io.println("");
      io.println("Run by name from ~/.jfr-shell/scripts:");
      io.println("  script run basic-analysis /tmp/app.jfr");
      io.println("");
      io.println("List available scripts:");
      io.println("  script list");
      return;
    }
    if ("if".equals(sub) || "elif".equals(sub) || "else".equals(sub) || "endif".equals(sub)) {
      io.println("Conditional execution with if/elif/else/endif blocks.");
      io.println("");
      io.println("Syntax:");
      io.println("  if <condition>");
      io.println("    <commands>");
      io.println("  elif <condition>");
      io.println("    <commands>");
      io.println("  else");
      io.println("    <commands>");
      io.println("  endif");
      io.println("");
      io.println("Condition expressions:");
      io.println("  Comparisons: ==, !=, >, >=, <, <=");
      io.println("  String: contains (substring check)");
      io.println("  Logical: && (and), || (or), ! (not) - keywords and symbols both supported");
      io.println("  Arithmetic: +, -, *, /");
      io.println("  Functions: exists(ref), empty(ref)");
      io.println("    ref: var, var.field.path, var[idx].field, or an llm.* setting name");
      io.println("  Grouping: parentheses ( )");
      io.println("");
      io.println("Examples:");
      io.println("  if ${count.count} > 0");
      io.println("    echo Found ${count.count} events");
      io.println("  endif");
      io.println("");
      io.println("  if exists(myVar) and ${myVar.size} > 100");
      io.println("    echo Large result set");
      io.println("  elif ${myVar.size} > 0");
      io.println("    echo Small result set");
      io.println("  else");
      io.println("    echo Empty result");
      io.println("  endif");
      io.println("");
      io.println("  if ${path} contains \"/tmp/\" or ${path} contains \"/var/\"");
      io.println("    echo Found in temp or var directory");
      io.println("  endif");
      return;
    }
    io.println("No specific help for '" + sub + "'. Try 'help show'.");
  }

  /**
   * Rows for CSV/JSON output: with constant-pool wrappers unwrapped when they hold recording
   * values, see {@link ConstantValues}. The table renderers collapse those cells themselves.
   */
  private static List<Map<String, Object>> forOutput(
      List<Map<String, Object>> rows, boolean recordingValues) {
    return recordingValues ? ConstantValues.unwrapCells(rows) : rows;
  }

  /**
   * As {@link #forOutput(List, boolean)}, for a route that holds only the query text, which is
   * parsed here and so only for the formats that need it.
   */
  private static List<Map<String, Object>> forOutput(List<Map<String, Object>> rows, String query) {
    return forOutput(rows, ConstantValues.holdsRecordingValues(query));
  }

  private static boolean isFlameGraph(List<Map<String, Object>> rows) {
    return rows.size() == 1 && rows.get(0).containsKey("__flamegraph");
  }

  // Very small JSON pretty-printer for Maps/Lists/values
  private static void printJson(Object obj, IO io) {
    String json = JsonText.pretty(obj);
    PagedPrinter pager = PagedPrinter.forIO(io);
    for (String line : json.split("\n", -1)) {
      pager.println(line);
    }
  }

  private void cmdTypes(List<String> args) {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open");
      return;
    }
    boolean refresh = false;
    Boolean eventsOnly = null; // null=all, true=only events, false=only non-events
    boolean primitives = false;
    boolean summaryOnly = false;
    String search = null;
    boolean regex = false;
    for (int i = 0; i < args.size(); i++) {
      String a = args.get(i);
      switch (a) {
        case "--refresh":
          refresh = true;
          break;
        case "--search":
          if (i + 1 < args.size()) {
            search = args.get(++i);
          }
          break;
        case "--regex":
          regex = true;
          break;
        case "--events-only":
          eventsOnly = Boolean.TRUE;
          break;
        case "--non-events-only":
          eventsOnly = Boolean.FALSE;
          break;
        case "--primitives":
          primitives = true;
          break;
        case "--summary":
          summaryOnly = true;
          break;
        default:
          if (search == null) search = a; // allow 'types pattern'
      }
    }
    JFRSession sess = currentJfrSession();
    if (sess == null) {
      io.error("Current session is not a JFR session");
      return;
    }
    try {
      if (refresh) {
        sess.refreshTypes();
      }
    } catch (Exception e) {
      io.error("Failed to refresh types: " + e.getMessage());
      return;
    }
    Set<String> all =
        primitives ? sess.getPrimitiveMetadataTypes() : sess.getNonPrimitiveMetadataTypes();
    Set<String> events = sess.getAvailableTypes();
    List<String> types = new ArrayList<>();
    if (primitives) {
      // primitives: ignore eventsOnly flag and just show primitives
      types.addAll(all);
    } else if (eventsOnly == null) {
      types.addAll(all);
    } else if (eventsOnly.booleanValue()) {
      types.addAll(events);
    } else {
      for (String t : all) if (!events.contains(t)) types.add(t);
    }
    // Guard against null type names from metadata classes with no name
    types.removeIf(t -> t == null);
    Collections.sort(types);
    if (search != null) {
      if (regex) {
        Pattern p = Pattern.compile(search);
        types.removeIf(t -> !p.matcher(t).find());
      } else {
        // Convert glob pattern to regex for string matching (not filesystem paths)
        String globRegex =
            search
                .replace(".", "\\.") // Escape dots
                .replace("*", ".*") // * matches any characters
                .replace("?", "."); // ? matches single character
        Pattern p = Pattern.compile(globRegex);
        types.removeIf(t -> !p.matcher(t).matches());
      }
    }
    int total = types.size();
    String scopeLabel =
        primitives
            ? "primitives"
            : ((eventsOnly == null) ? "all" : (eventsOnly ? "events only" : "non-events only"));
    long eventsCnt = types.stream().filter(events::contains).count();
    long nonEventsCnt = total - eventsCnt;
    if (summaryOnly) {
      int primitivesCnt = sess.getPrimitiveMetadataTypes().size();
      int nonPrimitiveCnt = sess.getNonPrimitiveMetadataTypes().size();
      io.println("Types Summary:");
      io.println(
          "  Non-primitive: "
              + nonPrimitiveCnt
              + " (events="
              + events.size()
              + ", non-events="
              + (nonPrimitiveCnt - events.size())
              + ")");
      io.println("  Primitives:    " + primitivesCnt);
      io.println("  All metadata:  " + (nonPrimitiveCnt + primitivesCnt));
      return;
    }
    String typesFormat = cur.get().outputFormat;
    if ("tui".equalsIgnoreCase(typesFormat)) {
      // Load full metadata for detail pane drill-down
      Map<String, Map<String, Object>> metaByName = Collections.emptyMap();
      try {
        List<Map<String, Object>> allMeta =
            MetadataProvider.loadAllClasses(cur.get().session.getFilePath());
        if (allMeta != null) {
          metaByName = new HashMap<>();
          for (Map<String, Object> m : allMeta) {
            Object n = m.get("name");
            if (n != null) metaByName.put(n.toString(), m);
          }
        }
      } catch (Exception ignore) {
        // Fall back to no metadata detail
      }

      List<Map<String, Object>> rows = new ArrayList<>();
      List<Map<String, Object>> metaClasses = new ArrayList<>();
      for (String t : types) {
        Long typeId = sess.getMetadataTypeIds().get(t);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", typeId != null ? typeId : "?");
        row.put("name", t);
        row.put("event", events.contains(t) ? "yes" : "");
        rows.add(row);
        metaClasses.add(metaByName.get(t)); // may be null
      }
      TuiTableRenderer.setLastMetadataClasses(metaClasses);
      TuiTableRenderer.render(rows, io);
    } else {
      io.println(
          "Available Types ("
              + total
              + ") ["
              + scopeLabel
              + "; events="
              + eventsCnt
              + ", non-events="
              + nonEventsCnt
              + "]:");
      for (String t : types) {
        Long typeId = sess.getMetadataTypeIds().get(t);
        String idStr = typeId != null ? String.format(Locale.ROOT, "%5d", typeId) : "    ?";
        io.println("  " + idStr + " - " + t);
      }
    }
  }

  private void cmdMetadataClass(List<String> args) {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open");
      return;
    }
    if (args.isEmpty()) {
      io.error("Usage: metadata class <name> [--tree|--json] [--fields] [--annotations]");
      return;
    }
    String typeName = args.get(0);
    boolean tree = false;
    boolean json = false;
    boolean fields = false;
    boolean annotations = false;
    int maxDepth = 10;
    for (int i = 1; i < args.size(); i++) {
      switch (args.get(i)) {
        case "--tree":
          tree = true;
          break;
        case "--json":
          json = true;
          break;
        case "--fields":
          fields = true;
          break;
        case "--annotations":
          annotations = true;
          break;
        case "--depth":
          if (i + 1 < args.size()) {
            try {
              maxDepth = Math.max(0, Integer.parseInt(args.get(++i)));
            } catch (NumberFormatException nfe) {
              io.error("Invalid --depth value: " + args.get(i));
              return;
            }
          } else {
            io.error("--depth requires a number");
            return;
          }
          break;
        default:
          io.error("Unknown option: " + args.get(i));
          return;
      }
    }
    Map<String, Object> meta;
    try {
      meta = MetadataProvider.loadClass(cur.get().session.getFilePath(), typeName);
    } catch (Exception e) {
      io.error("Failed to load metadata: " + e.getMessage());
      return;
    }
    if (meta == null) {
      io.error("Type not found: " + typeName);
      return;
    }

    if (json) {
      printJson(meta, io);
      return;
    }
    if (tree) {
      // For --tree, render recursively starting from the requested type
      String metaFormat = cur.get().outputFormat;
      if ("tui".equalsIgnoreCase(metaFormat)) {
        TuiTreeRenderer.renderMetadataRecursive(
            cur.get().session.getFilePath(), typeName, io, maxDepth);
      } else {
        TreeRenderer.renderMetadataRecursive(
            cur.get().session.getFilePath(), typeName, io, maxDepth);
      }
      return;
    }
    if (fields) {
      Object fbn = meta.get("fieldsByName");
      if (!(fbn instanceof Map<?, ?> m) || m.isEmpty()) {
        io.println("(no fields)");
        return;
      }
      List<Map<String, Object>> rows = new ArrayList<>();
      List<String> names = new ArrayList<>();
      for (Object k : m.keySet()) names.add(String.valueOf(k));
      Collections.sort(names);
      for (String fn : names) {
        Object v = m.get(fn);
        if (v instanceof Map<?, ?> fm) {
          Map<String, Object> row = new LinkedHashMap<>();
          row.put("name", fn);
          row.put("type", fm.get("type"));
          row.put("dimension", fm.get("dimension"));
          Object a = fm.get("annotations");
          row.put(
              "annotations",
              (a instanceof List<?> l)
                  ? String.join(" ", l.stream().map(String::valueOf).toList())
                  : "");
          rows.add(row);
        }
      }
      String fieldsFormat = cur.get().outputFormat;
      if ("tui".equalsIgnoreCase(fieldsFormat)) {
        TuiTableRenderer.render(rows, io);
      } else {
        TableRenderer.render(rows, io);
      }
      return;
    }
    if (annotations) {
      Object ca = meta.get("classAnnotations");
      if (!(ca instanceof List<?> list) || list.isEmpty()) {
        io.println("(no annotations)");
      } else {
        io.println("Annotations:");
        for (Object v : list) io.println("  " + String.valueOf(v));
      }
      return;
    }
    // Default: show a one-row table with curated columns
    Map<String, Object> copy = new LinkedHashMap<>(meta);
    copy.remove("fieldsByName");
    copy.remove("classAnnotations");
    copy.remove("classAnnotationsFull");
    copy.remove("settingsByName");
    copy.remove("fieldCount");
    String defaultFormat = cur.get().outputFormat;
    if ("tui".equalsIgnoreCase(defaultFormat)) {
      TuiTableRenderer.render(List.of(copy), io);
    } else {
      TableRenderer.render(List.of(copy), io);
    }
  }

  /** chunks [--summary|--list] [--range N-M] Default: list all chunks */
  private void cmdChunks(List<String> args) throws Exception {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open. Use 'open <file>' first.");
      return;
    }
    if (!ChunkProvider.isSupported()) {
      JfrBackend backend = BackendRegistry.getInstance().getCurrent();
      io.error(
          "Backend '"
              + backend.getId()
              + "' does not support chunk queries. Use 'jafar' backend for full introspection.");
      return;
    }

    boolean summary = args.contains("--summary");
    String range = extractOption(new ArrayList<>(args), "--range");
    String format = cur.get().outputFormat;

    // Parse --format option
    for (int i = 0; i < args.size(); i++) {
      if ("--format".equals(args.get(i)) && i + 1 < args.size()) {
        format = args.get(i + 1);
        break;
      }
    }

    if (summary) {
      Map<String, Object> stats = ChunkProvider.getChunkSummary(cur.get().session.getFilePath());
      if ("json".equalsIgnoreCase(format)) {
        printJson(List.of(stats), io);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(List.of(stats), io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(List.of(stats), io);
      } else {
        TableRenderer.render(List.of(stats), io);
      }
    } else {
      List<Map<String, Object>> chunks =
          ChunkProvider.loadAllChunks(cur.get().session.getFilePath());

      // Apply range filter if provided: --range 1-5 (the listed, 1-based index)
      if (range != null) {
        String[] parts = range.split("-");
        int start = Integer.parseInt(parts[0]);
        int end = parts.length > 1 ? Integer.parseInt(parts[1]) : start;
        final int fStart = start;
        final int fEnd = end;
        chunks =
            chunks.stream()
                .filter(
                    c -> {
                      int idx = (int) c.get("index");
                      return idx >= fStart && idx <= fEnd;
                    })
                .toList();
      }

      if ("json".equalsIgnoreCase(format)) {
        printJson(chunks, io);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(chunks, io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(chunks, io);
      } else {
        TableRenderer.render(chunks, io);
      }
    }
  }

  /** chunk <index> show [--header|--events|--constants] Show detailed view of a single chunk */
  private void cmdChunk(List<String> args) throws Exception {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open. Use 'open <file>' first.");
      return;
    }
    if (!ChunkProvider.isSupported()) {
      JfrBackend backend = BackendRegistry.getInstance().getCurrent();
      io.error(
          "Backend '"
              + backend.getId()
              + "' does not support chunk queries. Use 'jafar' backend for full introspection.");
      return;
    }
    if (args.isEmpty()) {
      io.error("Usage: chunk <index> show [--header|--events|--constants]");
      return;
    }

    int chunkIndex;
    try {
      chunkIndex = Integer.parseInt(args.get(0));
    } catch (NumberFormatException e) {
      io.error("Invalid chunk index: " + args.get(0));
      return;
    }

    Map<String, Object> chunk =
        ChunkProvider.loadChunk(cur.get().session.getFilePath(), chunkIndex);

    if (chunk == null) {
      io.error("Chunk " + chunkIndex + " not found");
      return;
    }

    // For now, just show header. Future: add event counts, CP refs
    String chunkFormat = cur.get().outputFormat;
    if ("tui".equalsIgnoreCase(chunkFormat)) {
      TuiTableRenderer.render(List.of(chunk), io);
    } else {
      TableRenderer.render(List.of(chunk), io);
    }
  }

  private static final Set<String> CP_OPTIONS_WITH_VALUE = Set.of("--range", "--format", "--limit");

  private static final Pattern CP_CROSSREF =
      Pattern.compile("^(.*?)\\s*\\|\\s*(?i:crossref)\\(\\s*\\)\\s*$");

  /** constants [--summary] [<kind>] [--range N-M] [--limit N] [--format F] | crossref() */
  private void cmdCp(List<String> args) throws Exception {
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open. Use 'open <file>' first.");
      return;
    }
    if (!ConstantPoolProvider.isSupported()) {
      JfrBackend backend = BackendRegistry.getInstance().getCurrent();
      io.error(
          "Backend '"
              + backend.getId()
              + "' does not support constant pool queries. Use 'jafar' backend for full"
              + " introspection.");
      return;
    }

    boolean summary = args.contains("--summary");
    // '<type> | crossref()', with or without spaces around the pipe. Matched on the words joined
    // back together: 'cp T|crossref()' arrives as the single word 'T|crossref()', and taken as a
    // type name it listed the entries of a type called that ("(no rows)").
    Matcher crossrefMatch = CP_CROSSREF.matcher(String.join(" ", args));
    boolean crossref = crossrefMatch.matches();
    List<String> cleanArgs =
        new ArrayList<>(
            crossref
                ? Arrays.asList(crossrefMatch.group(1).trim().split("\\s+"))
                : new ArrayList<>(args));
    cleanArgs.removeIf(String::isEmpty);
    cleanArgs.remove("--summary");

    String range = extractOption(cleanArgs, "--range");
    String format = extractOption(cleanArgs, "--format");
    if (format == null) {
      format = cur.get().outputFormat;
    }
    String limitText = extractOption(cleanArgs, "--limit");
    Integer limit = null;
    if (limitText != null) {
      try {
        limit = Integer.parseInt(limitText);
      } catch (NumberFormatException e) {
        limit = -1;
      }
      if (limit < 0) {
        io.error("Invalid --limit: " + limitText + " (expected a non-negative integer)");
        return;
      }
    }
    // What is left is the type name. An option left here was unknown or lacked its value; taken
    // as a type it would list the entries of a type called "--limit": "(no rows)", and no error.
    for (String a : cleanArgs) {
      if (a.startsWith("--")) {
        io.error(
            CP_OPTIONS_WITH_VALUE.contains(a)
                ? "Missing value for " + a
                : "Unknown option for constants: " + a);
        io.error(
            "Usage: constants [<type>] [--summary] [--range N-M] [--limit N] [--format"
                + " table|json|csv|tui]");
        return;
      }
    }

    if (crossref) {
      if (cleanArgs.isEmpty()) {
        io.error("Usage: cp <type> | crossref()");
        return;
      }
      // The same query as 'show constants/<type> | crossref()', so every form agrees.
      String query = "constants/" + cleanArgs.get(0) + " | crossref()";
      cmdShow(List.of(query, "--format", format), "show " + query + " --format " + format);
      return;
    }

    if (cleanArgs.isEmpty() || summary) {
      // cp or cp --summary: show type summary
      List<Map<String, Object>> summaryRows =
          ConstantPoolProvider.loadSummary(cur.get().session.getFilePath());
      if (limit != null && summaryRows.size() > limit) {
        summaryRows = summaryRows.subList(0, limit);
      }
      if ("json".equalsIgnoreCase(format)) {
        printJson(summaryRows, io);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(summaryRows, io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(summaryRows, io);
      } else {
        TableRenderer.render(summaryRows, io);
      }
    } else {
      // cp <type>: list entries
      String typeName = cleanArgs.get(0);
      List<Map<String, Object>> entries =
          ConstantPoolProvider.loadEntries(cur.get().session.getFilePath(), typeName);

      // Apply range filter if needed
      if (range != null) {
        String[] parts = range.split("-");
        int start = Integer.parseInt(parts[0]);
        int end = parts.length > 1 ? Integer.parseInt(parts[1]) : entries.size() - 1;
        entries = entries.subList(Math.max(0, start), Math.min(entries.size(), end + 1));
      }
      if (limit != null && entries.size() > limit) {
        entries = entries.subList(0, limit);
      }

      if ("json".equalsIgnoreCase(format)) {
        printJson(entries, io);
      } else if ("csv".equalsIgnoreCase(format)) {
        CsvRenderer.render(entries, io);
      } else if ("tui".equalsIgnoreCase(format)) {
        TuiTableRenderer.render(entries, io);
      } else {
        TableRenderer.render(entries, io);
      }
    }
  }

  /**
   * Helper to extract option value from args list. Modifies the args list by removing the option
   * and its value.
   */
  private String extractOption(List<String> args, String optionName) {
    int idx = args.indexOf(optionName);
    if (idx >= 0 && idx + 1 < args.size()) {
      String value = args.get(idx + 1);
      args.remove(idx + 1);
      args.remove(idx);
      return value;
    }
    return null;
  }

  // ---- Variable commands ----

  private void cmdSet(List<String> args, String fullLine) throws Exception {
    // Parse: set [--global] name = expression
    // Find '=' in full line
    int cmdEnd = fullLine.indexOf(' ');
    if (cmdEnd < 0) {
      io.error("Usage: set [--global] <name> = <expression|value>");
      return;
    }
    String rest = fullLine.substring(cmdEnd + 1).trim();

    // Handle "set output <format>" subcommand
    if (rest.startsWith("output")) {
      String[] parts = rest.split("\\s+", 2);
      if (parts.length == 1) {
        cmdSetOutput(List.of());
      } else {
        cmdSetOutput(List.of(parts[1]));
      }
      return;
    }

    boolean isGlobal = rest.startsWith("--global ");
    if (isGlobal) {
      rest = rest.substring(9).trim();
    }

    int eqPos = rest.indexOf('=');
    if (eqPos < 0) {
      io.error("Usage: set [--global] <name> = <expression|value>");
      return;
    }

    String varName = rest.substring(0, eqPos).trim();
    String exprPart = rest.substring(eqPos + 1).trim();

    if (varName.isEmpty()) {
      io.error("Variable name cannot be empty");
      return;
    }
    if (!varName.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
      // LLM settings are dotted and hyphenated on purpose ('llm.base-url'), which the variable
      // rule cannot allow in general: in an expression '${a.b}' means field b of variable a. They
      // are settings, never substituted, so they are admitted by name instead.
      if (LlmSettings.isSetting(varName)) {
        varName = varName.trim().toLowerCase(java.util.Locale.ROOT);
      } else if (LlmSettings.looksLikeSetting(varName)) {
        io.error("Unknown setting: " + varName);
        io.error("Settings are: " + String.join(", ", LlmSettings.names()));
        return;
      } else {
        io.error("Invalid variable name: " + varName);
        io.error(
            "Names may contain letters, digits and underscores, and cannot start with a digit.");
        return;
      }
    }

    VariableStore store = getTargetStore(isGlobal);

    if (LlmSettings.isSetting(varName)) {
      // A setting's value is text, and must not go through the expression machinery below. That
      // machinery reads a bare word as a variable reference and then as a query — so
      // 'set llm.backend = ollama' answered "Unknown root: ollama" — and it coerces a bare integer
      // to a double, so 'set llm.max-rows = 20' stored 20.0, which then failed to parse as an int
      // and silently fell back to the default. Both looked like they had worked.
      String literal = exprPart;
      if (VariableSubstitutor.hasVariables(literal)) {
        try {
          literal = new VariableSubstitutor(getSessionStore(), globalStore).substitute(literal);
        } catch (Exception e) {
          io.error("Variable substitution failed: " + e.getMessage());
          return;
        }
      }
      if (literal.length() >= 2
          && ((literal.startsWith("\"") && literal.endsWith("\""))
              || (literal.startsWith("'") && literal.endsWith("'")))) {
        literal = literal.substring(1, literal.length() - 1);
      }
      store.set(varName, new ScalarValue(literal));
      if (verbose) {
        String shown = LlmSettings.isSecret(varName) ? SecretCommands.mask(literal) : literal;
        io.println("Set " + varName + " = " + shown);
      }
      return;
    }

    // Check for map literal first (before substitution)
    if (exprPart.startsWith("{")) {
      try {
        Map<String, Object> map = MapLiteralParser.parse(exprPart);
        store.set(varName, new VariableStore.MapValue(map));
        if (verbose) {
          io.println("Set " + varName + " = " + new VariableStore.MapValue(map).describe());
        }
        return;
      } catch (Exception e) {
        io.error("Invalid map literal: " + e.getMessage());
        return;
      }
    }

    // Check for merge function syntax
    if (MapMerge.isMergeCall(exprPart)) {
      try {
        // Arguments resolve in the target store only, as they always have here.
        Map<String, Object> merged = MapMerge.evaluate(exprPart, store::get);
        store.set(varName, new VariableStore.MapValue(merged));
        if (verbose) {
          io.println("Set " + varName + " = " + new VariableStore.MapValue(merged).describe());
        }
        return;
      } catch (Exception e) {
        io.error("Merge function error: " + e.getMessage());
        return;
      }
    }

    // Perform variable substitution if expression contains ${...} references
    // BUT skip if it's a merge() function (which handles ${...} internally)
    if (VariableSubstitutor.hasVariables(exprPart) && !MapMerge.isMergeCall(exprPart)) {
      try {
        VariableSubstitutor sub = new VariableSubstitutor(getSessionStore(), globalStore);
        // A quoted value is text: every ${name} in it is a variable. Anything else may be a
        // query, whose string literals can hold templates ('select("${path}" as p)').
        exprPart =
            exprPart.startsWith("\"") && exprPart.endsWith("\"")
                ? sub.substitute(exprPart)
                : sub.substituteQuery(exprPart);
      } catch (Exception e) {
        io.error("Variable substitution failed: " + e.getMessage());
        return;
      }
    }

    // Check for literal string value
    if (exprPart.startsWith("\"") && exprPart.endsWith("\"")) {
      String literal = exprPart.substring(1, exprPart.length() - 1);
      store.set(varName, new ScalarValue(literal));
      if (verbose) {
        io.println("Set " + varName + " = \"" + literal + "\"");
      }
      return;
    }

    // Check for numeric literal
    if (exprPart.matches("-?\\d+(\\.\\d+)?")) {
      Number num = exprPart.contains(".") ? Double.parseDouble(exprPart) : Long.parseLong(exprPart);
      store.set(varName, new ScalarValue(num));
      if (verbose) {
        io.println("Set " + varName + " = " + num);
      }
      return;
    }

    // Check for variable reference (bare name or $varname syntax)
    String sourceVarName = null;
    if (exprPart.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
      // Bare variable name: set target = source
      sourceVarName = exprPart;
    } else if (exprPart.matches("\\$[a-zA-Z_][a-zA-Z0-9_]*")) {
      // Dollar-prefixed: set target = $source
      sourceVarName = exprPart.substring(1);
    }

    if (sourceVarName != null) {
      Value existingValue = resolveVariable(sourceVarName);
      if (existingValue != null) {
        // Copy the variable value with independent state
        // For LazyQueryValue, create a new instance so each variable has independent cache
        Value valueToCopy = existingValue;
        if (existingValue instanceof LazyQueryValue lazyValue) {
          valueToCopy = lazyValue.copy();
        } else if (existingValue instanceof EvaluatorLazyValue lazyValue) {
          valueToCopy = lazyValue.copy();
        }
        store.set(varName, valueToCopy);
        if (verbose) {
          io.println("Set " + varName + " = " + valueToCopy.describe());
        }
        return;
      }
      // If not found as variable and it's bare name, fall through to JfrPath query parsing
      // (might be an event type like "jdk.ExecutionSample")
      // If it's $-prefixed and not found, show error
      if (exprPart.startsWith("$")) {
        io.error("Variable not found: " + sourceVarName);
        return;
      }
    }

    // Treat as JfrPath query
    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open for query evaluation");
      return;
    }

    // A live session has no JfrPath query evaluator (lazy queries need file-backed rows) —
    // guarded here, AFTER the set output / LLM settings / map-literal / plain-value paths, so
    // those keep working under a live session.
    if (liveSessionGuard("lazy query variables")) {
      return;
    }

    if (!(cur.get().session instanceof JFRSession) && moduleEvaluator != null) {
      // A heap dump, pprof or OTLP session (the TUI reaches these through this dispatcher): the
      // query is in that module's language, parsed and run by its evaluator, as 'show' does.
      Object parsed;
      try {
        parsed = moduleEvaluator.parse(exprPart);
      } catch (Exception e) {
        io.error("Invalid query: " + e.getMessage());
        return;
      }
      @SuppressWarnings("unchecked")
      SessionResolver resolver =
          id ->
              (Optional<SessionManager.SessionRef<? extends Session>>)
                  (Optional<?>) sessions.get(id);
      EvaluatorLazyValue lazy =
          new EvaluatorLazyValue(moduleEvaluator, parsed, exprPart, cur.get(), resolver);
      store.set(varName, lazy);
      if (verbose) {
        io.println("Set " + varName + " = " + lazy.describe());
      }
      return;
    }

    // Parse the query (but don't evaluate yet)
    JfrPath.Query query;
    try {
      query = JfrPathParser.parse(exprPart);
    } catch (Exception e) {
      io.error("Invalid query: " + e.getMessage());
      return;
    }

    if (!(cur.get().session instanceof JFRSession)) {
      io.error("Variable assignment requires a JFR session");
      return;
    }
    @SuppressWarnings("unchecked")
    SessionManager.SessionRef<JFRSession> jfrRef =
        (SessionManager.SessionRef<JFRSession>) (SessionManager.SessionRef<?>) cur.get();
    // Use static analysis to determine if query produces a scalar
    if (isDefinitelyScalar(query)) {
      // Scalar-producing query: evaluate immediately and store as scalar
      try {
        JfrPathEvaluator evaluator = new JfrPathEvaluator();
        Object result = evaluator.evaluate((JFRSession) cur.get().session, query);
        Object scalarValue = extractScalarIfSingle(result);
        if (scalarValue != null) {
          store.set(varName, new ScalarValue(scalarValue));
          if (verbose) {
            io.println("Set " + varName + " = " + formatScalarValue(scalarValue));
          }
        } else {
          // Fallback: store as lazy (shouldn't happen for scalar queries)
          LazyQueryValue lqv = new LazyQueryValue(query, jfrRef, exprPart);
          lqv.setCachedResult(result);
          store.set(varName, lqv);
          if (verbose) {
            io.println("Set " + varName + " = lazy[" + exprPart + "]");
          }
        }
      } catch (Exception e) {
        io.error("Query evaluation failed: " + e.getMessage());
      }
    } else if (isDefinitelyMap(query)) {
      // Map-producing query: evaluate and store as MapValue
      try {
        JfrPathEvaluator evaluator = new JfrPathEvaluator();
        Object result = evaluator.evaluate((JFRSession) cur.get().session, query);

        // Extract map from single-element list result
        if (result instanceof List<?> list && list.size() == 1) {
          Object first = list.get(0);
          if (first instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mapResult = (Map<String, Object>) map;
            store.set(varName, new VariableStore.MapValue(mapResult));
            if (verbose) {
              io.println(
                  "Set " + varName + " = " + new VariableStore.MapValue(mapResult).describe());
            }
            return;
          }
        }

        // Fallback: store as lazy if not a clean map result
        LazyQueryValue lqv = new LazyQueryValue(query, jfrRef, exprPart);
        lqv.setCachedResult(result);
        store.set(varName, lqv);
        if (verbose) {
          io.println("Set " + varName + " = lazy[" + exprPart + "]");
        }
      } catch (Exception e) {
        io.error("Query evaluation failed: " + e.getMessage());
      }
    } else {
      // Non-scalar query: store as lazy (not evaluated until accessed)
      LazyQueryValue lqv = new LazyQueryValue(query, jfrRef, exprPart);
      store.set(varName, lqv);
      if (verbose) {
        io.println("Set " + varName + " = lazy[" + exprPart + "] (not evaluated)");
      }
    }
  }

  private void cmdSetOutput(List<String> args) {
    if (args.isEmpty()) {
      // Show current setting
      var cur = sessions.current();
      if (cur.isEmpty()) {
        io.println("No session open. Default format: table");
      } else {
        io.println("Current output format: " + cur.get().outputFormat);
      }
      return;
    }

    String format = args.get(0).toLowerCase(Locale.ROOT);
    if (!format.matches("table|json|csv|tui")) {
      io.error("Invalid format: " + format);
      io.error("Valid formats: table, json, csv, tui");
      return;
    }

    var cur = sessions.current();
    if (cur.isEmpty()) {
      io.error("No session open. Open a recording first with: open <path>");
      return;
    }

    cur.get().outputFormat = format;
    if (verbose) {
      io.println("Output format set to: " + format);
    }
  }

  /**
   * Determines if a query will definitely produce a single scalar value based on static analysis of
   * its pipeline operators. Only queries ending with count or sum are considered scalar.
   */
  private boolean isDefinitelyScalar(JfrPath.Query query) {
    if (query.pipeline == null || query.pipeline.isEmpty()) {
      return false; // No pipeline = produces rows, not scalar
    }
    // Check the last operator in the pipeline
    JfrPath.PipelineOp lastOp = query.pipeline.get(query.pipeline.size() - 1);
    return lastOp instanceof JfrPath.CountOp || lastOp instanceof JfrPath.SumOp;
  }

  /**
   * Determines if a query will definitely produce a map result. Currently only toMap() produces a
   * map.
   */
  private boolean isDefinitelyMap(JfrPath.Query query) {
    // One definition, shared with jafar-shell's lazy variables (JfrQueryEvaluator.producesMap)
    return query.producesMap();
  }

  private void cmdVars(List<String> args) {
    // Handle --info <name> flag
    int infoIdx = args.indexOf("--info");
    if (infoIdx >= 0) {
      if (infoIdx + 1 >= args.size()) {
        io.error("Usage: vars --info <name>");
        return;
      }
      String name = args.get(infoIdx + 1);
      showVariableInfo(name);
      return;
    }

    boolean showGlobal = args.isEmpty() || args.contains("--global") || args.contains("--all");
    boolean showSession = args.isEmpty() || args.contains("--session") || args.contains("--all");

    var cur = sessions.current();

    if (showGlobal && !globalStore.isEmpty()) {
      io.println("Global variables:");
      for (String name : globalStore.names()) {
        Value val = globalStore.get(name);
        io.println("  " + name + " = " + SecretCommands.describe(name, val));
      }
    }

    if (showSession && cur.isPresent() && !cur.get().variables.isEmpty()) {
      io.println("Session variables (session #" + cur.get().id + "):");
      for (String name : cur.get().variables.names()) {
        Value val = cur.get().variables.get(name);
        io.println("  " + name + " = " + SecretCommands.describe(name, val));
      }
    }

    if (globalStore.isEmpty() && (cur.isEmpty() || cur.get().variables.isEmpty())) {
      io.println("No variables defined");
    }
  }

  private void showVariableInfo(String name) {
    // Check session variables first, then global
    Value val = null;
    String scope = null;

    var cur = sessions.current();
    if (cur.isPresent() && cur.get().variables.contains(name)) {
      val = cur.get().variables.get(name);
      scope = "session #" + cur.get().id;
    } else if (globalStore.contains(name)) {
      val = globalStore.get(name);
      scope = "global";
    }

    if (val == null) {
      io.error("Variable not found: " + name);
      return;
    }

    io.println("Variable: " + name);
    io.println("Scope: " + scope);

    if (val instanceof VariableStore.LazyValue lqv) {
      io.println("Type: lazy query");
      io.println("Source: " + lqv.getQueryString());
      io.println("Cached: " + (lqv.isCached() ? "yes" : "no"));
      if (lqv.isCached()) {
        try {
          int size = LazyRows.size(lqv.get());
          io.println("Rows: " + size);
        } catch (Exception e) {
          io.println("Rows: error - " + e.getMessage());
        }
      }
    } else if (val instanceof VariableStore.MapValue mv) {
      io.println("Type: map");
      io.println("Size: " + mv.value().size() + " entries");
      io.println("Structure: " + mv.describe());
    } else if (val instanceof ScalarValue sv) {
      io.println("Type: scalar");
      io.println("Value: " + SecretCommands.describe(name, sv));
    }
  }

  private void cmdUnset(List<String> args) {
    if (args.isEmpty()) {
      io.error("Usage: unset <name> [--global]");
      return;
    }

    String varName = args.get(0);
    boolean isGlobal = args.contains("--global");

    if (scopes().remove(varName, isGlobal)) {
      if (verbose) {
        io.println("Removed " + varName);
      }
    } else {
      io.error("Variable not found: " + varName);
    }
  }

  private void cmdEcho(List<String> args, String fullLine) throws Exception {
    // Extract everything after 'echo '
    int cmdEnd = fullLine.indexOf(' ');
    if (cmdEnd < 0) {
      io.println("");
      return;
    }
    String text = fullLine.substring(cmdEnd + 1);

    // Substitute variables
    VariableSubstitutor sub = new VariableSubstitutor(getSessionStore(), globalStore);
    String result = sub.substitute(text);
    io.println(result);
  }

  private void cmdInvalidate(List<String> args) {
    if (args.isEmpty()) {
      io.error("Usage: invalidate <name>");
      return;
    }

    String varName = args.get(0);
    Value val = resolveVariable(varName);

    if (val == null) {
      io.error("Variable not found: " + varName);
      return;
    }

    if (val instanceof VariableStore.LazyValue lqv) {
      lqv.invalidate();
      if (verbose) {
        io.println("Invalidated cache for " + varName);
      }
    } else {
      io.error("Variable " + varName + " is not a lazy value");
    }
  }

  /** Session-then-global scoping, shared with jafar-shell. */
  private VariableScopes scopes() {
    VariableScopes s = scopes;
    if (s == null) {
      // Lazily, because test doubles subclass this dispatcher with a null IO and sessions
      s = new VariableScopes(globalStore, this::getSessionStore);
      scopes = s;
    }
    return s;
  }

  private VariableStore getTargetStore(boolean global) {
    return scopes().target(global);
  }

  private VariableStore getSessionStore() {
    var cur = sessions.current();
    return cur.isPresent() ? cur.get().variables : null;
  }

  private Value resolveVariable(String name) {
    return scopes().resolve(name);
  }

  /**
   * Extracts a scalar value if the result is a single-row, single-column result. Returns null if
   * the result is a collection or multi-column row.
   */
  @SuppressWarnings("unchecked")
  private Object extractScalarIfSingle(Object result) {
    if (result == null) {
      return null;
    }
    // Direct scalar types
    if (result instanceof String || result instanceof Number || result instanceof Boolean) {
      return result;
    }
    // Check for single-row, single-column list
    if (result instanceof List<?> list) {
      if (list.size() == 1) {
        Object item = list.get(0);
        if (item instanceof Map<?, ?> map) {
          if (map.size() == 1) {
            // Single row, single column - extract the value
            return ((Map<String, Object>) map).values().iterator().next();
          }
        } else {
          // Single non-map item
          return item;
        }
      }
    }
    return null;
  }

  private String formatScalarValue(Object value) {
    if (value == null) {
      return "null";
    }
    if (value instanceof String) {
      return "\"" + value + "\"";
    }
    return value.toString();
  }
}
