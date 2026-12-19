package io.jafar.shell.cli.completion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;
import org.jline.reader.Candidate;
import org.jline.reader.CompletingParsedLine;
import org.jline.reader.Parser;
import org.jline.reader.impl.DefaultParser;
import org.junit.jupiter.api.Test;

/** JLine's prefix filter must keep a candidate that only adds backticks to what was typed. */
class BacktickCompletionMatcherTest {

  private static List<String> match(String typed, String... candidates) {
    CompletingParsedLine line =
        (CompletingParsedLine)
            new DefaultParser().parse(typed, typed.length(), Parser.ParseContext.COMPLETE);
    BacktickCompletionMatcher matcher = new BacktickCompletionMatcher();
    matcher.compile(new HashMap<>(), false, line, false, 2, null);
    List<Candidate> all =
        java.util.Arrays.stream(candidates).map(Candidate::new).collect(Collectors.toList());
    return matcher.matches(all).stream()
        .map(Candidate::value)
        .sorted()
        .collect(Collectors.toList());
  }

  @Test
  void keepsAQuotedNameForAnUnquotedWord() {
    assertEquals(
        List.of("groupBy(`_dd.trace.operation`"),
        match("show x | groupBy(_dd", "groupBy(`_dd.trace.operation`", "groupBy(eventThread"));
  }

  @Test
  void keepsPlainAndQuotedNamesTogether() {
    assertEquals(
        List.of("groupBy(`e.x`", "groupBy(eventThread"),
        match("show x | groupBy(e", "groupBy(`e.x`", "groupBy(eventThread", "groupBy(mode"));
  }

  @Test
  void isAPlainPrefixMatchWithoutBackticks() {
    assertEquals(
        List.of("groupBy(mode"), match("show x | groupBy(mo", "groupBy(mode", "groupBy(spanId"));
  }
}
