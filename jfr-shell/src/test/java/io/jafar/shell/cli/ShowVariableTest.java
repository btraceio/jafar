package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.shell.JFRSession;
import io.jafar.shell.core.Session;
import io.jafar.shell.core.SessionManager;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code show ${v}} and {@code show ${v} | <pipeline>} answer as the query the variable holds,
 * typed out ({@link VariablePipe}). {@code show ${v}} alone substituted the variable as text, its
 * first value, and failed with "Unknown root: ...". test-ap.jfr holds 8000 jdk.ExecutionSample
 * events.
 */
class ShowVariableTest {

  private SessionManager<Session> sessions;
  private CommandDispatcher dispatcher;
  private ShowQeFindingsTest.BufferIO io;

  @BeforeEach
  void open() throws Exception {
    ParsingContext ctx = ParsingContext.create();
    sessions = new SessionManager<>((path, c) -> new JFRSession(path, (ParsingContext) c), ctx);
    io = new ShowQeFindingsTest.BufferIO();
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

  private String run(String line) {
    io.out.setLength(0);
    io.err.setLength(0);
    dispatcher.dispatch(line);
    assertEquals("", io.err.toString(), "error from: " + line);
    return io.out.toString();
  }

  @Test
  void aVariableAloneShowsWhatItsQueryShows() {
    run("set v = events/jdk.ExecutionSample/sampledThread/javaName");
    assertEquals(
        run("show events/jdk.ExecutionSample/sampledThread/javaName --limit 3"),
        run("show ${v} --limit 3"));
    run("set w = events/jdk.ExecutionSample | select(startTime, state)");
    String rows = run("show ${w} --limit 2 --format json");
    assertEquals(
        run("show events/jdk.ExecutionSample | select(startTime, state) --limit 2 --format json"),
        rows);
    assertTrue(rows.contains("startTime"), rows);
  }

  @Test
  void aVariablePipesWhatItsQueryNames() {
    run("set v = events/jdk.ExecutionSample/startTime");
    assertEquals(
        run("show events/jdk.ExecutionSample/startTime | stats() --format json"),
        run("show ${v} | stats() --format json"));
    // and the pipeline's own variables are substituted
    run("set w = events/jdk.ExecutionSample | select(startTime, state)");
    run("set n = 2");
    assertEquals(
        run("show events/jdk.ExecutionSample | select(startTime, state) | head(2) --format json"),
        run("show ${w} | head(${n}) --format json"));
  }

  @Test
  void aVariableOnAProjectedStructPipesItsFields() {
    // Each thread was piped as {value: {...}}, so groupBy(javaName) found no key and gave []
    run("set t = events/jdk.ExecutionSample/sampledThread");
    String grouped = run("show ${t} | groupBy(javaName) --format json");
    // the rows route of the query typed out (the streamed one orders its columns count, key)
    assertEquals(
        run(
            "show events/jdk.ExecutionSample/sampledThread | head(1000000000) | groupBy(javaName)"
                + " --format json"),
        grouped);
    assertTrue(grouped.contains("\"key\": \"worker-7\""), grouped);
    assertTrue(grouped.contains("\"count\": 1008"), grouped);
  }
}
