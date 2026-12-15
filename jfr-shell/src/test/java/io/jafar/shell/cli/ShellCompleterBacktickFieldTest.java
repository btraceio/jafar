package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.shell.JFRSession;
import io.jafar.shell.core.Session;
import io.jafar.shell.core.SessionManager;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.jline.reader.Candidate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A field whose name has dots in it ({@code _dd.trace.operation} on datadog.ExecutionSample in the
 * TCK recording) can only be written in backticks, since JfrPath reads dots as path separators.
 * Completion offers it quoted, and reads a backtick the user typed as the start of a name.
 */
class ShellCompleterBacktickFieldTest {

  private static final Path JFR =
      Path.of("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr")
          .normalize()
          .toAbsolutePath();

  private static ShellCompleter completer;

  @BeforeAll
  static void open() throws Exception {
    ParsingContext ctx = ParsingContext.create();
    SessionManager<Session> sessions =
        new SessionManager<>((path, c) -> new JFRSession(path, (ParsingContext) c), ctx);
    sessions.open(JFR, null);
    completer = new ShellCompleter(sessions, null);
  }

  private static List<String> complete(String line) {
    List<Candidate> cands = new ArrayList<>();
    completer.complete(null, new ShellCompleterTest.SimpleParsedLine(line), cands);
    return cands.stream().map(Candidate::value).collect(Collectors.toList());
  }

  private static void assertOffers(String line, String expected) {
    List<String> values = complete(line);
    assertTrue(
        values.contains(expected), "'" + line + "' should offer " + expected + ": " + values);
  }

  private static void assertNotOffers(String line, String unexpected) {
    List<String> values = complete(line);
    assertTrue(
        !values.contains(unexpected),
        "'" + line + "' should not offer " + unexpected + ": " + values);
  }

  @Test
  void functionArgumentOffersDottedNameQuoted() {
    String line = "show events/datadog.ExecutionSample | groupBy(_dd";
    assertOffers(line, "groupBy(`_dd.trace.operation`");
    assertNotOffers(line, "groupBy(_dd.trace.operation");
  }

  @Test
  void functionArgumentCompletesAfterAnOpenedBacktick() {
    assertOffers(
        "show events/datadog.ExecutionSample | groupBy(`_dd.tr", "groupBy(`_dd.trace.operation`");
  }

  @Test
  void functionArgumentLeavesPlainNamesUnquoted() {
    assertOffers("show events/datadog.ExecutionSample | groupBy(eventTh", "groupBy(eventThread");
  }

  @Test
  void filterOffersDottedNameQuoted() {
    String line = "show events/datadog.ExecutionSample[_dd";
    assertOffers(line, "events/datadog.ExecutionSample[`_dd.trace.operation`");
    assertNotOffers(line, "events/datadog.ExecutionSample[_dd.trace.operation");
  }

  @Test
  void filterCompletesAfterAnOpenedBacktick() {
    String line = "show events/datadog.ExecutionSample[`_dd.tr";
    assertOffers(line, "events/datadog.ExecutionSample[`_dd.trace.operation`");
    // no operator while the backtick is open: `_dd.tr= would not parse
    assertNotOffers(line, "events/datadog.ExecutionSample[`_dd.tr=");
  }

  @Test
  void pathOffersDottedNameQuoted() {
    String line = "show events/datadog.ExecutionSample/_dd";
    assertOffers(line, "events/datadog.ExecutionSample/`_dd.trace.operation`");
    assertNotOffers(line, "events/datadog.ExecutionSample/_dd.trace.operation");
  }
}
