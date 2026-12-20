package io.jafar.shell.exploratory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import io.jafar.shell.exploratory.DocExamples.Example;
import io.jafar.shell.exploratory.QueryText.Mutant;
import io.jafar.shell.exploratory.ShellScript.Outcome;
import io.jafar.shell.exploratory.ShellScript.Shell;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Exploratory checks of JfrPath as users meet it: the queries the guide shows, typed into the
 * shells users run ({@code java -jar}), on a real recording. Nothing here states what a query
 * should answer. Each check states a rule every answer must keep, so it finds defects nobody wrote
 * a test for:
 *
 * <ol>
 *   <li><b>Examples run.</b> Every query JFRPath.md shows runs without an error, in both shells.
 *   <li><b>The shells agree.</b> jfr-shell and jafar-shell give the same {@code --format json}
 *       answer, or both fail.
 *   <li><b>Routes agree.</b> A pipeline's first operator runs streamed over events, the rest run on
 *       rows. {@code | head(1000000000)} in front of it, or the base query held in a variable and
 *       piped ({@code show ${v} | ...}), moves it onto the rows and changes nothing else, so the
 *       answer must not change.
 *   <li><b>Unknown names are rejected.</b> Misspelling a function, an operator, a named argument, a
 *       {@code --option}, or the value of an argument that takes one of a few words must be an
 *       error, not a quiet answer to another question.
 * </ol>
 *
 * <p>A failure that is known and not yet fixed is listed in {@code known-findings.txt} with its
 * reason. A listed check must still fail: once it passes, the list must lose it.
 */
class ExploratoryQueryTest {
  private static final Path DOC = Path.of(System.getProperty("exploratory.doc"));
  private static final Path WORK = Path.of(System.getProperty("exploratory.work"));
  private static final Map<String, Path> RECORDINGS = new LinkedHashMap<>();

  static {
    RECORDINGS.put("exploratory.jfr", Path.of(System.getProperty("exploratory.recording")));
    RECORDINGS.put("tck-test.jfr", Path.of(System.getProperty("exploratory.tck.recording")));
  }

  /** The recording every check reads; the two-chunk tck recording also feeds the comparisons. */
  private static final String MAIN = "exploratory.jfr";

  private static final Pattern ORDERING = Pattern.compile("\\b(sortBy|top|head|tail)\\(");
  private static final String HEAD = " | head(1000000000)";

  /**
   * Operators that read the recording again and so must come first: moving them onto rows is an
   * error by design (JfrPathEvaluator rejects it), not a different answer.
   */
  private static final Pattern READS_RECORDING =
      Pattern.compile("^\\|\\s*(decorateByTime|decorateByKey)\\(");

  private static final String VAR = "__exp";

  private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
  private static final Map<String, CompletableFuture<List<Outcome>>> BATCHES =
      new LinkedHashMap<>();

  private static List<Example> examples;
  private static Set<String> known;

  @AfterAll
  static void stopPool() {
    POOL.shutdownNow();
  }

  // ---- the four checks ----

  @TestFactory
  Stream<DynamicNode> examplesRun() throws IOException {
    List<DynamicNode> tests = new ArrayList<>();
    for (Shell shell : Shell.values()) {
      Supplier<List<Outcome>> run = batch("typed", shell, MAIN, typedEntries());
      List<Example> ex = examples();
      for (int i = 0; i < ex.size(); i++) {
        int n = i;
        Example e = ex.get(i);
        String key = key("runs", shell, MAIN, e.query());
        tests.add(
            DynamicTest.dynamicTest(
                shell + " " + e.where() + " " + e.query(),
                () -> {
                  Outcome o = run.get().get(n);
                  verdict(key, o.failed() && !notInRecording(o) ? "fails: " + o.error() : null);
                }));
      }
    }
    return tests.stream().map(DynamicNode.class::cast);
  }

  @TestFactory
  Stream<DynamicNode> shellsAgree() throws IOException {
    List<DynamicNode> tests = new ArrayList<>();
    for (String rec : RECORDINGS.keySet()) {
      Supplier<List<Outcome>> jfr = batch("json", Shell.JFR_SHELL, rec, jsonEntries());
      Supplier<List<Outcome>> jafar = batch("json", Shell.JAFAR_SHELL, rec, jsonEntries());
      List<Example> ex = examples();
      for (int i = 0; i < ex.size(); i++) {
        int n = i;
        Example e = ex.get(i);
        String key = key("shells", null, rec, e.query());
        tests.add(
            DynamicTest.dynamicTest(
                rec + " " + e.where() + " " + e.query(),
                () -> {
                  Outcome a = jfr.get().get(n);
                  Outcome b = jafar.get().get(n);
                  String problem = null;
                  if (a.failed() != b.failed()) {
                    problem = "jfr-shell: " + a + "\njafar-shell: " + b;
                  } else if (!a.failed()
                      && !Canonical.of(a.output(), true).equals(Canonical.of(b.output(), true))) {
                    problem = "answers differ\njfr-shell:\n" + a + "\njafar-shell:\n" + b;
                  }
                  verdict(key, problem);
                }));
      }
    }
    return tests.stream().map(DynamicNode.class::cast);
  }

  @TestFactory
  Stream<DynamicNode> routesAgree() throws IOException {
    List<DynamicNode> tests = new ArrayList<>();
    List<Example> piped = new ArrayList<>();
    for (Example e : examples()) {
      String q = bare(e.query());
      String[] split = QueryText.splitOptions(q);
      int pipe = QueryText.firstPipe(q);
      if (q.startsWith("events/")
          && split[1].isEmpty()
          && pipe > 0
          && !READS_RECORDING.matcher(q.substring(pipe)).find()) {
        piped.add(e);
      }
    }
    List<List<String>> entries = new ArrayList<>();
    for (Example e : piped) {
      String q = bare(e.query());
      int pipe = QueryText.firstPipe(q);
      String base = q.substring(0, pipe).strip();
      String rest = q.substring(pipe);
      entries.add(List.of("show " + base + HEAD + " " + rest + " --format json"));
      entries.add(
          List.of("set " + VAR + " = " + base, "show ${" + VAR + "} " + rest + " --format json"));
    }
    // In each shell: jafar-shell's variable route substituted ${v} as text and was not checked
    for (Shell shell : Shell.values()) {
      for (String rec : RECORDINGS.keySet()) {
        Supplier<List<Outcome>> direct = batch("json", shell, rec, jsonEntries());
        Supplier<List<Outcome>> routed = batch("routes", shell, rec, entries);
        List<Example> all = examples();
        for (int i = 0; i < piped.size(); i++) {
          int n = i;
          Example e = piped.get(i);
          int index = all.indexOf(e);
          boolean ordered = ORDERING.matcher(e.query()).find();
          for (String route : List.of("head", "variable")) {
            String key = key("route-" + route, shell, rec, e.query());
            int offset = route.equals("head") ? 0 : 1;
            tests.add(
                DynamicTest.dynamicTest(
                    shell + " " + route + " " + rec + " " + e.where() + " " + e.query(),
                    () -> {
                      Outcome a = direct.get().get(index);
                      Outcome b = routed.get().get(2 * n + offset);
                      String problem = null;
                      if (a.failed()) {
                        problem = null; // the direct query's own failure is the examples check's
                      } else if (b.failed()) {
                        problem = "direct answers, the " + route + " route fails: " + b.error();
                      } else if (!Canonical.of(a.output(), ordered)
                          .equals(Canonical.of(b.output(), ordered))) {
                        problem = "answers differ\ndirect:\n" + a + "\n" + route + ":\n" + b;
                      }
                      verdict(key, problem);
                    }));
          }
        }
      }
    }
    return tests.stream().map(DynamicNode.class::cast);
  }

  @TestFactory
  Stream<DynamicNode> unknownNamesAreRejected() throws IOException {
    List<DynamicNode> tests = new ArrayList<>();
    Map<String, Mutant> mutants = new LinkedHashMap<>();
    Map<String, Example> from = new LinkedHashMap<>();
    for (Example e : examples()) {
      for (Mutant m : QueryText.mutants(e.query())) {
        if (mutants.putIfAbsent(m.query(), m) == null) {
          from.put(m.query(), e);
        }
      }
    }
    List<List<String>> entries = new ArrayList<>();
    mutants.keySet().forEach(q -> entries.add(List.of(q)));
    List<Example> all = examples();
    for (Shell shell : Shell.values()) {
      Supplier<List<Outcome>> typed = batch("typed", shell, MAIN, typedEntries());
      Supplier<List<Outcome>> run = batch("mutants", shell, MAIN, entries);
      List<Mutant> list = new ArrayList<>(mutants.values());
      for (int i = 0; i < list.size(); i++) {
        int n = i;
        Mutant m = list.get(i);
        Example e = from.get(m.query());
        int index = all.indexOf(e);
        String key = key("rejects", shell, MAIN, m.query());
        tests.add(
            DynamicTest.dynamicTest(
                shell + " " + m.kind() + " " + m.name() + "zz: " + m.query(),
                () -> {
                  if (typed.get().get(index).failed()) {
                    verdict(key, null); // the example fails as written: the examples check's
                    return;
                  }
                  Outcome o = run.get().get(n);
                  verdict(
                      key,
                      o.failed()
                          ? null
                          : "accepted the misspelt "
                              + m.kind()
                              + " '"
                              + m.name()
                              + "zz' and answered:\n"
                              + o.output());
                }));
      }
    }
    return tests.stream().map(DynamicNode.class::cast);
  }

  /** Every entry of the known-findings list still names a check this suite makes. */
  @Test
  void knownFindingsNameChecks() throws IOException {
    Set<String> keys = new TreeSet<>();
    for (Example e : examples()) {
      for (Shell shell : Shell.values()) {
        keys.add(key("runs", shell, MAIN, e.query()));
        for (Mutant m : QueryText.mutants(e.query())) {
          keys.add(key("rejects", shell, MAIN, m.query()));
        }
      }
      for (String rec : RECORDINGS.keySet()) {
        keys.add(key("shells", null, rec, e.query()));
        for (Shell shell : Shell.values()) {
          keys.add(key("route-head", shell, rec, e.query()));
          keys.add(key("route-variable", shell, rec, e.query()));
        }
      }
    }
    Set<String> stale = new TreeSet<>(known());
    stale.removeAll(keys);
    assertEquals(Set.of(), stale, "known-findings.txt names checks this suite no longer makes");
  }

  // ---- plumbing ----

  private static void verdict(String key, String problem) throws IOException {
    boolean listed = known().contains(key);
    if (problem != null && !listed) {
      fail(problem + "\n\nTo list it as known, add to known-findings.txt:\n" + key);
    }
    if (problem == null && listed) {
      fail("Passes now: remove from known-findings.txt:\n" + key);
    }
  }

  /**
   * Whether the query failed only because the recording has no events of the type it names: such an
   * example needs another recording, and says nothing about the shell.
   */
  private static boolean notInRecording(Outcome o) {
    return o.failed() && NOT_IN_RECORDING.matcher(o.error()).find();
  }

  private static final Pattern NOT_IN_RECORDING =
      Pattern.compile("^(Query error: )?Event type '[^']+' not found");

  private static String key(String check, Shell shell, String recording, String query) {
    return check
        + " | "
        + (shell == null ? "both" : shell.name().toLowerCase())
        + " | "
        + recording
        + " | "
        + query;
  }

  private static String bare(String query) {
    return query.startsWith("show ") ? query.substring(5).strip() : query;
  }

  private static synchronized List<Example> examples() throws IOException {
    if (examples == null) {
      examples = DocExamples.read(DOC, DOC.getFileName().toString());
    }
    return examples;
  }

  private static List<List<String>> typedEntries() throws IOException {
    List<List<String>> entries = new ArrayList<>();
    for (Example e : examples()) {
      entries.add(List.of(e.query()));
    }
    return entries;
  }

  private static List<List<String>> jsonEntries() throws IOException {
    List<List<String>> entries = new ArrayList<>();
    for (Example e : examples()) {
      String[] split = QueryText.splitOptions(bare(e.query()));
      String options = split[1].replaceAll("--format\\s+\\S+", "").strip();
      entries.add(List.of(("show " + split[0] + " " + options).strip() + " --format json"));
    }
    return entries;
  }

  /** Starts the batch once (on the pool, so batches run side by side) and returns its result. */
  private static synchronized Supplier<List<Outcome>> batch(
      String name, Shell shell, String recording, List<List<String>> entries) {
    String id = name + "/" + shell + "/" + recording;
    CompletableFuture<List<Outcome>> f =
        BATCHES.computeIfAbsent(
            id,
            k ->
                CompletableFuture.supplyAsync(
                    () -> {
                      try {
                        Files.createDirectories(WORK);
                        return ShellScript.run(shell, RECORDINGS.get(recording), entries, WORK);
                      } catch (Exception e) {
                        throw new RuntimeException(id + ": " + e.getMessage(), e);
                      }
                    },
                    POOL));
    return f::join;
  }

  private static synchronized Set<String> known() throws IOException {
    if (known == null) {
      known = new LinkedHashSet<>();
      try (var in = ExploratoryQueryTest.class.getResourceAsStream("/known-findings.txt")) {
        if (in != null) {
          for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
            String s = line.strip();
            if (!s.isEmpty() && !s.startsWith("#")) {
              known.add(s);
            }
          }
        }
      }
    }
    return known;
  }
}
