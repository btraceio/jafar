package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.shell.JFRSession;
import io.jafar.shell.core.Session;
import io.jafar.shell.core.SessionManager;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * jfr-shell's {@code show} line, end to end on a recording: findings of an exploratory session
 * against the built shell. test-ap.jfr holds 8000 jdk.ExecutionSample events on threads named
 * worker-0 to worker-7, in one chunk.
 */
class ShowQeFindingsTest {

  static final class BufferIO implements CommandDispatcher.IO {
    final StringBuilder out = new StringBuilder();
    final StringBuilder err = new StringBuilder();

    @Override
    public void println(String s) {
      out.append(s).append('\n');
    }

    @Override
    public void printf(String fmt, Object... args) {
      out.append(String.format(fmt, args));
    }

    @Override
    public void error(String s) {
      err.append(s).append('\n');
    }
  }

  private static final Pattern CELL = Pattern.compile("\\|\\s*(-?\\d+)\\s*\\|");

  private SessionManager<Session> sessions;
  private CommandDispatcher dispatcher;
  private BufferIO io;

  @BeforeEach
  void open() throws Exception {
    ParsingContext ctx = ParsingContext.create();
    sessions = new SessionManager<>((path, c) -> new JFRSession(path, (ParsingContext) c), ctx);
    io = new BufferIO();
    dispatcher = new CommandDispatcher(sessions, io, r -> {});
    Path jfr =
        Paths.get("..", "parser-core", "src", "test", "resources", "test-ap.jfr")
            .normalize()
            .toAbsolutePath();
    dispatcher.dispatch("open " + jfr);
  }

  @AfterEach
  void close() throws Exception {
    sessions.closeAll();
  }

  /** Runs {@code line}; its output, failing on anything printed as an error. */
  private String run(String line) {
    io.out.setLength(0);
    io.err.setLength(0);
    dispatcher.dispatch(line);
    assertEquals("", io.err.toString(), "error from: " + line);
    return io.out.toString();
  }

  private String error(String line) {
    io.out.setLength(0);
    io.err.setLength(0);
    dispatcher.dispatch(line);
    return io.err.toString();
  }

  /** The single number a count() table holds. */
  private long count(String line) {
    Matcher m = CELL.matcher(run(line));
    assertTrue(m.find(), "no count in output of: " + line);
    return Long.parseLong(m.group(1));
  }

  // --- H1: option text inside a literal is part of the expression ---

  @Test
  void optionWordInsideALiteralIsNotAnOption() {
    assertEquals(0, count("events/jdk.ExecutionSample[state ~ \"--tree\"] | count()"));
    assertEquals(
        0, count("events/jdk.ExecutionSample[contains(state, \"x --limit 5\")] | count()"));
    assertEquals(0, count("show events/jdk.ExecutionSample[state ~ \"--format json\"] | count()"));
    assertEquals(
        0, count("select events/jdk.ExecutionSample[contains(state, \"show\")] | count()"));
  }

  @Test
  void limitTakesAVariableAndRejectsNonsense() {
    run("set n = 2");
    String out = run("events/jdk.ExecutionSample/sampledThread/javaName --limit ${n}");
    assertEquals(2, out.lines().filter(l -> l.startsWith("| worker-")).count(), out);
    assertTrue(error("events/jdk.ExecutionSample --limit abc").contains("Invalid --limit value"));
    assertTrue(error("events/jdk.ExecutionSample --limit -1").contains("Invalid --limit value"));
    assertTrue(error("events/jdk.ExecutionSample --limitt 2").contains("Unknown option"));
  }

  // --- H2: string templates reach the query ---

  @Test
  void stringTemplatesNameFields() {
    String out =
        run("events/jdk.ExecutionSample | select(\"T=${sampledThread/javaName}\" as t) | head(1)");
    assertTrue(out.contains("T=worker-"), out);
    out = run("events/jdk.ExecutionSample | groupBy(\"${state}\", agg=count)");
    assertTrue(out.contains("STATE_RUNNABLE"), out);
  }

  @Test
  void templateInAVariableQuerySurvivesUntilEvaluation() {
    run(
        "set t = events/jdk.ExecutionSample | select(\"T=${sampledThread/javaName}\" as t) | head(1)");
    assertTrue(run("echo ${t}").startsWith("T=worker-"));
  }

  // --- H6: --list-match applies to a predicate across an array ---

  @Test
  void listMatchAppliesToUnprefixedPredicates() {
    String f = "stackTrace/frames/lineNumber > 100";
    long any = count("events/jdk.ExecutionSample[any:" + f + "] | count()");
    long all = count("events/jdk.ExecutionSample[all:" + f + "] | count()");
    long none = count("events/jdk.ExecutionSample[none:" + f + "] | count()");
    assertTrue(any > all, "the fixture must tell any from all");
    assertEquals(any, count("events/jdk.ExecutionSample[" + f + "] | count()"));
    assertEquals(all, count("events/jdk.ExecutionSample[" + f + "] | count() --list-match all"));
    assertEquals(none, count("events/jdk.ExecutionSample[" + f + "] | count() --list-match none"));
  }

  // --- H7: a map-valued column is printed ---

  @Test
  void mapValuedColumnsArePrinted() {
    String out =
        run("events/jdk.ExecutionSample | select(sampledThread as t, startTime) | head(1)");
    assertTrue(out.contains("| t "), out);
    assertTrue(out.contains("javaName=worker-") || out.contains("javaThreadId="), out);
    out = run("events/jdk.ExecutionSample | groupBy(sampledThread) | head(1)");
    assertTrue(out.contains("key"), out);
  }

  // --- H8: a root word with a pipeline is a query ---

  @Test
  void rootWordWithAPipelineIsAQuery() {
    assertEquals(1, count("chunks | count()"));
    assertEquals(1, count("chunks|count()"));
    assertEquals(1, count("chunks[size > 0] | count()"));
    assertTrue(count("constants | count()") > 0);
    assertFalse(error("metadata | count()").isEmpty(), "metadata needs a type; say so");
    // the commands themselves still run
    assertTrue(run("chunks --summary").contains("totalChunks"));
    assertTrue(run("cp jdk.types.Symbol --limit 1").contains("string"));
  }
}
