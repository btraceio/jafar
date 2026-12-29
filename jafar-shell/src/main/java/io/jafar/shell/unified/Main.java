package io.jafar.shell.unified;

import io.jafar.shell.TuiShell;
import io.jafar.shell.plugin.PluginManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.concurrent.Callable;
import picocli.CommandLine;

@CommandLine.Command(
    name = "jafar-shell",
    description = "Unified analysis tool for JFR recordings and heap dumps",
    versionProvider = io.jafar.shell.Main.VersionProvider.class,
    mixinStandardHelpOptions = true,
    footer = {
      "",
      "script <file|-> [args...] [--continue-on-error] [-b <backend>]: run a script in this",
      "  shell, so it can open recordings, heap dumps and profiles.",
      "JFR commands: show, metadata, chunks, constants (cp).",
      "compare <baseline> <candidate> [options]: compare two JFR recordings, pprof or",
      "  OTLP profiles, in any pairing (see 'jafar-shell compare --help').",
      "ps: list local JVMs. tail <pid> [filter] | tail --jmx <host:port> [filter]: stream a",
      "  running JVM's events until Ctrl-C (see 'jafar-shell tail --help').",
      "JFR options: --backend, --plugin-dir, --install-plugin.",
      "--offline (anywhere before '--'): never use the network for plugins; a backend that is",
      "  not installed is not downloaded (also -Djfr.shell.offline=true, JFRSHELL_OFFLINE=true)."
    })
public final class Main implements Callable<Integer> {

  // The command line jfr-shell has always had, so 'jafar-shell show x.jfr ...' keeps working.
  // 'script' is not among them: it runs in this shell, so a script can open any format, and its
  // -b/--backend picks the backend for recordings there. (The jfr-shell jbang alias launches
  // io.jafar.shell.Main directly and never comes through here.) 'compare' runs there too: it
  // picks each side's reader from the modules this jar's ServiceLoader finds, so through this jar
  // it compares pprof and OTLP profiles as well as recordings.
  // 'ps' and 'tail' (live streaming) run there too: they read no file and need no module.
  private static final Set<String> JFR_COMMANDS =
      Set.of("show", "metadata", "chunks", "constants", "cp", "compare", "ps", "tail");
  private static final Set<String> JFR_OPTIONS =
      Set.of("-b", "--backend", "--plugin-dir", "--install-plugin");

  @CommandLine.Option(
      names = {"-f", "--file"},
      description = "File to open immediately (interactive mode)")
  private String file;

  @CommandLine.Parameters(
      index = "0",
      arity = "0..1",
      description = "File to open (JFR or VIREL recording, HPROF heap dump, pprof or OTLP profile)")
  private String positionalFile;

  @CommandLine.Option(
      names = {"-q", "--quiet"},
      description = "Suppress banner (interactive mode)")
  private boolean quiet;

  @CommandLine.Option(
      names = {"--tui"},
      description = "Launch full-screen TUI mode instead of readline REPL")
  private boolean tui;

  static boolean isJfrCommandLine(String[] args) {
    int first = firstWordIndex(args);
    boolean script = first >= 0 && isCommand(args[first], Set.of("script"));
    // A JFR option before the command sends it to jfr-shell. After 'script' the options are the
    // script command's own ('script -b jdk f.jfrs' picks a backend in this shell), and so is a
    // -b/--backend before 'script' (#268), which main moves after it.
    int scan = first < 0 ? args.length : first;
    for (int i = 0; i < scan; i++) {
      if (script && isBackendOption(args[i])) {
        // 'jafar-shell -b jdk script f' is 'jafar-shell script -b jdk f' (#268): main moves it
        if (takesValue(args[i])) {
          i++;
        }
        continue;
      }
      if (JFR_OPTIONS.contains(args[i].split("=", 2)[0]) || isBackendOption(args[i])) {
        return true;
      }
      if (takesValue(args[i])) {
        i++; // '-f --backend' would be a file named --backend
      }
    }
    return !script && first >= 0 && isCommand(args[first], JFR_COMMANDS);
  }

  /**
   * {@code -b}/{@code --backend}, with its value or without: {@code -b}, {@code -bjdk}, {@code
   * -b=jdk}, {@code --backend}, {@code --backend=jdk}. picocli reads {@code -bjdk} as {@code -b
   * jdk}.
   */
  static boolean isBackendOption(String arg) {
    return arg.equals("--backend")
        || arg.startsWith("--backend=")
        || SHORT_BACKEND.matcher(arg).matches();
  }

  /**
   * {@code -b}, {@code -bjdk}, {@code -b=jdk}, after any {@code -q} in the same cluster ({@code
   * -qbjdk}).
   */
  private static final java.util.regex.Pattern SHORT_BACKEND =
      java.util.regex.Pattern.compile("-q*b(=?)(.*)");

  /**
   * The backend a {@code -b} option at {@code i} names, its value attached or the next word; {@code
   * null} when it has none.
   */
  private static String backendValue(String[] args, int i) {
    String arg = args[i];
    if (arg.startsWith("--backend")) {
      return arg.startsWith("--backend=")
          ? arg.substring("--backend=".length())
          : (i + 1 < args.length ? args[i + 1] : null);
    }
    java.util.regex.Matcher m = SHORT_BACKEND.matcher(arg);
    if (!m.matches()) {
      return null;
    }
    if (!m.group(1).isEmpty() || !m.group(2).isEmpty()) {
      return m.group(2);
    }
    return i + 1 < args.length ? args[i + 1] : null;
  }

  /**
   * The arguments of {@code script}: a {@code -b} given before the command first, then the words
   * after it, so the unified {@link ScriptCommand} sees the backend wherever it was typed.
   */
  static String[] scriptArguments(String[] args) {
    int command = scriptCommandIndex(args);
    java.util.List<String> rest = new java.util.ArrayList<>();
    for (int i = 0; i < command; i++) {
      if (isBackendOption(args[i])) {
        // Passed apart from the script's own -b, so the two can be compared as jfr-shell does
        String value = backendValue(args, i);
        if (value != null) {
          // A second one before 'script' becomes the script's own, compared like one after it
          boolean first =
              rest.stream().noneMatch(a -> a.startsWith(ScriptCommand.BACKEND_BEFORE_SCRIPT));
          rest.add((first ? ScriptCommand.BACKEND_BEFORE_SCRIPT : "--backend") + "=" + value);
        }
        if (takesValue(args[i])) {
          i++;
        }
      }
    }
    rest.addAll(java.util.Arrays.asList(args).subList(command + 1, args.length));
    return rest.toArray(new String[0]);
  }

  /** {@code jafar-shell script ...} that runs in the unified shell (see {@link ScriptCommand}). */
  static boolean isScriptCommandLine(String[] args) {
    return scriptCommandIndex(args) >= 0 && !isJfrCommandLine(args);
  }

  /** Where the {@code script} command is, or {@code -1}. */
  private static int scriptCommandIndex(String[] args) {
    int first = firstWordIndex(args);
    return first >= 0 && isCommand(args[first], Set.of("script")) ? first : -1;
  }

  /**
   * The first word that is neither an option nor an option's value: {@code jafar-shell -f script}
   * opens a file named {@code script}, it does not run the script command. {@code -1} when none.
   */
  static int firstWordIndex(String[] args) {
    for (int i = 0; i < args.length; i++) {
      if (!args[i].startsWith("-")) {
        return i;
      }
      if (takesValue(args[i])) {
        i++;
      }
    }
    return -1;
  }

  /**
   * Whether this option takes the next word as its value: {@code -f}/{@code --file} and the JFR
   * options, unless written {@code --file=x}; and a cluster of short options ending in {@code f},
   * such as {@code -qf}, which picocli reads as {@code -q -f}.
   */
  private static boolean takesValue(String arg) {
    if (arg.indexOf('=') >= 0) {
      return false;
    }
    if (SHORT_BACKEND.matcher(arg).matches()) {
      return arg.endsWith("b"); // -b, -qb: the next word; -bjdk, -qbjdk, -b=jdk: attached
    }
    if (arg.equals("--file") || JFR_OPTIONS.contains(arg)) {
      return true;
    }
    if (arg.startsWith("--") || arg.length() < 2 || arg.charAt(arg.length() - 1) != 'f') {
      return false;
    }
    for (int i = 1; i < arg.length(); i++) {
      if (!Character.isLetter(arg.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /** A command word, unless a file of that name exists, which is opened as it always was. */
  private static boolean isCommand(String word, Set<String> commands) {
    return commands.contains(word) && !Files.exists(Paths.get(word));
  }

  public static void main(String[] args) {
    // Before anything reads the plugin system, so no step below it can use the network (#235)
    args = io.jafar.shell.plugin.NetworkPolicy.applyFlag(args);
    if (isJfrCommandLine(args)) {
      io.jafar.shell.Main.main(args);
      return;
    }

    if (isScriptCommandLine(args)) {
      String[] rest = scriptArguments(args);
      PluginManager.initialize();
      System.exit(new CommandLine(new ScriptCommand()).execute(rest));
      return;
    }

    // Initialize plugin system before BackendRegistry is accessed
    PluginManager.initialize();

    // Debug: Verify backends are available
    if (System.getProperty("jfr.shell.completion.debug") != null) {
      try {
        io.jafar.shell.backend.BackendRegistry registry =
            io.jafar.shell.backend.BackendRegistry.getInstance();
        io.jafar.shell.backend.JfrBackend current = registry.getCurrent();
        System.err.println("[DEBUG] BackendRegistry initialized");
        System.err.println(
            "[DEBUG] Current backend: "
                + current.getId()
                + " (priority: "
                + current.getPriority()
                + ")");
        System.err.println(
            "[DEBUG] Available backends: "
                + registry.listAll().stream()
                    .map(b -> b.getId() + ":" + b.getPriority())
                    .collect(java.util.stream.Collectors.joining(", ")));
      } catch (Exception e) {
        System.err.println("[DEBUG] BackendRegistry initialization FAILED: " + e.getMessage());
        e.printStackTrace(System.err);
      }
    }

    int exitCode = new CommandLine(new Main()).execute(args);
    System.exit(exitCode);
  }

  /**
   * {@code jafar-shell script <file|-> [args...]}: runs a script through the unified shell, so its
   * lines can open and query every format this shell handles. Output goes to stdout and errors to
   * stderr; the exit status is 1 when any line failed, as in {@code jfr-shell script}.
   */
  @CommandLine.Command(
      name = "jafar-shell script",
      description = "Run a script file, or stdin with '-', in the unified shell")
  static final class ScriptCommand implements Callable<Integer> {
    @CommandLine.Parameters(
        index = "0",
        description = "Path to script file (use '-' for stdin)",
        defaultValue = "-")
    private String scriptPath;

    @CommandLine.Parameters(
        index = "1..*",
        arity = "0..*",
        description = "Positional arguments for the script ($1, $2, ...)")
    private java.util.List<String> arguments = new java.util.ArrayList<>();

    @CommandLine.Option(
        names = {"--continue-on-error"},
        description = "Run the remaining lines after a line fails")
    private boolean continueOnError;

    /** The option {@link #scriptArguments} turns a {@code -b} before {@code script} into. */
    static final String BACKEND_BEFORE_SCRIPT = "--backend-before-script";

    @CommandLine.Option(
        names = {"-b", "--backend"},
        description = "JFR backend to use for recordings, as in jfr-shell")
    private String backend;

    @CommandLine.Option(names = BACKEND_BEFORE_SCRIPT, hidden = true)
    private String backendBeforeScript;

    @CommandLine.Spec private CommandLine.Model.CommandSpec spec;

    @CommandLine.Option(
        names = {"-h", "--help"},
        usageHelp = true,
        description = "Show this help message and exit.")
    private boolean help;

    @Override
    public Integer call() throws Exception {
      if (backendBeforeScript != null) {
        if (backend != null && !backend.equalsIgnoreCase(backendBeforeScript)) {
          System.err.println(
              "Error: --backend is '"
                  + backendBeforeScript
                  + "' before 'script' and '"
                  + backend
                  + "' after it; give one");
          spec.commandLine().usage(System.err);
          return io.jafar.shell.Main.USAGE_ERROR;
        }
        backend = backend != null ? backend : backendBeforeScript;
      }
      if (backend != null) {
        // Checked as jfr-shell checks it: an unknown backend, or one JFRSHELL_BACKEND overrides, is
        // an error rather than a silent fall back to the default (#268). It also sets the
        // property the backend registry reads when a recording is first opened.
        Integer rc = io.jafar.shell.Main.validateBackend(backend);
        if (rc != 0) {
          return rc;
        }
      }
      // A shebang line ending 'script -': the kernel passes the script's own path after '-'
      var shebang = io.jafar.shell.core.scripting.ScriptRunner.shebangScript(scriptPath, arguments);
      if (shebang.isPresent()) {
        scriptPath = shebang.get().toString();
        arguments = new java.util.ArrayList<>(arguments.subList(1, arguments.size()));
      }
      java.util.List<String> lines;
      if ("-".equals(scriptPath)) {
        lines =
            new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                        System.in, java.nio.charset.Charset.defaultCharset()))
                .lines()
                .toList();
      } else {
        Path path = Paths.get(scriptPath);
        if (!Files.exists(path)) {
          System.err.println("Error: Script file not found: " + scriptPath);
          return 1;
        }
        lines = Files.readAllLines(path);
      }
      try (Shell shell = Shell.forScript(System.out, System.err)) {
        String name = "-".equals(scriptPath) ? "-" : Paths.get(scriptPath).getFileName().toString();
        return shell.runScript(name, lines, arguments, continueOnError).hasErrors() ? 1 : 0;
      }
    }
  }

  @Override
  public Integer call() throws Exception {
    // -f/--file takes precedence over positional argument
    String target = file != null ? file : positionalFile;
    Path targetPath = null;
    if (target != null) {
      targetPath = Paths.get(target);
      if (!Files.exists(targetPath)) {
        System.err.println("Error: File not found: " + target);
        return 1;
      }
    }

    if (tui) {
      try (TuiShell tuiShell = new TuiShell(targetPath)) {
        tuiShell.openIfPresent(targetPath);
        tuiShell.run();
        return 0;
      }
    }

    try (Shell shell = new Shell()) {
      shell.setQuiet(quiet);
      if (targetPath != null) {
        shell.openIfPresent(targetPath);
      }
      shell.run();
      return 0;
    }
  }
}
