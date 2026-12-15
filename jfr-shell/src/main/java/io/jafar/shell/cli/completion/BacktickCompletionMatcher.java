package io.jafar.shell.cli.completion;

import java.util.Locale;
import java.util.Map;
import org.jline.reader.CompletingParsedLine;
import org.jline.reader.LineReader;
import org.jline.reader.impl.CompletionMatcherImpl;

/**
 * JLine keeps only the candidates that start with the word typed so far. A field whose name has
 * dots in it is offered in backticks ({@code groupBy(`_dd.trace.operation`}), which does not start
 * with what the user typed ({@code groupBy(_dd}), so JLine would drop it. This matcher compares
 * candidate and word with their backticks left out, before JLine's own matchers. Where neither has
 * a backtick it is JLine's prefix match.
 */
public final class BacktickCompletionMatcher extends CompletionMatcherImpl {

  @Override
  protected void defaultMatchers(
      Map<LineReader.Option, Boolean> options,
      boolean prefix,
      CompletingParsedLine line,
      boolean caseInsensitive,
      int errors,
      String originalGroupName) {
    super.defaultMatchers(options, prefix, line, caseInsensitive, errors, originalGroupName);
    String word = bare(line.word().substring(0, line.wordCursor()), caseInsensitive);
    matchers.add(0, simpleMatcher(candidate -> bare(candidate, caseInsensitive).startsWith(word)));
  }

  private static String bare(String s, boolean caseInsensitive) {
    String out = s.replace("`", "");
    return caseInsensitive ? out.toLowerCase(Locale.ROOT) : out;
  }
}
