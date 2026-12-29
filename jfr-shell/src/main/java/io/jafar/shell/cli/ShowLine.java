package io.jafar.shell.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Splits the rest of a {@code show} line into its expression and its options.
 *
 * <p>An option is a word starting with {@code --} at the top level of the line: outside string
 * literals ({@code "..."}, {@code '...'}), outside backtick names and outside brackets and
 * parentheses. Everything else is the expression, as typed. The shells used to remove option text
 * with regular expressions over the whole line, so {@code [path ~ "--tree"]} lost its literal and
 * matched every event, and {@code contains(path, "x --limit 5")} failed to parse.
 *
 * <p>A top-level {@code --word} that is not one of the options is an error, as is a value option
 * with no value. A value is returned as written; the caller substitutes variables in it and
 * validates it ({@link #count}).
 */
public final class ShowLine {
  private final String expression;
  private final Map<String, String> options;

  private ShowLine(String expression, Map<String, String> options) {
    this.expression = expression;
    this.options = options;
  }

  /** The expression with the options removed, trimmed. */
  public String expression() {
    return expression;
  }

  /** The value of {@code name}, the last one given; {@code ""} for a flag; null when absent. */
  public String option(String name) {
    return options.get(name);
  }

  public boolean has(String name) {
    return options.containsKey(name);
  }

  /**
   * Splits {@code rest}, the line after its command word.
   *
   * @param valueOptions options that take the next word as their value
   * @param flags options that take no value
   * @throws IllegalArgumentException for an unknown option or a value option at the end of the line
   */
  public static ShowLine parse(String rest, Set<String> valueOptions, Set<String> flags) {
    List<int[]> words = topLevelWords(rest);
    Map<String, String> options = new LinkedHashMap<>();
    StringBuilder expr = new StringBuilder();
    int copied = 0;
    for (int w = 0; w < words.size(); w++) {
      int[] word = words.get(w);
      String text = rest.substring(word[0], word[1]);
      if (!text.startsWith("--") || text.length() == 2) {
        continue;
      }
      int end;
      if (flags.contains(text)) {
        options.put(text, "");
        end = word[1];
      } else if (valueOptions.contains(text)) {
        if (w + 1 >= words.size()) {
          throw new IllegalArgumentException(text + " needs a value");
        }
        int[] value = words.get(++w);
        options.put(text, rest.substring(value[0], value[1]));
        end = value[1];
      } else {
        List<String> known = new ArrayList<>(valueOptions);
        known.addAll(flags);
        known.sort(null);
        throw new IllegalArgumentException(
            "Unknown option: " + text + " (options: " + String.join(", ", known) + ")");
      }
      append(expr, rest.substring(copied, word[0]));
      copied = end;
    }
    append(expr, rest.substring(copied));
    return new ShowLine(expr.toString(), options);
  }

  /** Joins the parts around an option with one space; inside a part, spaces stay as typed. */
  private static void append(StringBuilder expr, String part) {
    String p = part.trim();
    if (!p.isEmpty()) {
      expr.append(expr.length() == 0 ? "" : " ").append(p);
    }
  }

  /**
   * The start and end of each top-level word of {@code s}: runs of non-space characters, where a
   * space inside a literal, a backtick name, brackets or parentheses does not end a word. A {@code
   * [} that starts a path segment opens nothing: it is a JVM array class name ({@code objects/[I},
   * {@code objects/[[Ljava.lang.String;}).
   */
  static List<int[]> topLevelWords(String s) {
    List<int[]> words = new ArrayList<>();
    int depth = 0;
    char quote = 0;
    int start = -1;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (quote != 0) {
        if (c == '\\' && quote != '`' && i + 1 < s.length()) {
          i++;
        } else if (c == quote) {
          quote = 0;
        }
        continue;
      }
      if (Character.isWhitespace(c) && depth == 0) {
        if (start >= 0) {
          words.add(new int[] {start, i});
          start = -1;
        }
        continue;
      }
      if (start < 0) {
        start = i;
      }
      switch (c) {
        case '"', '\'', '`' -> quote = c;
        case '[' -> {
          if (depth > 0 || !startsArrayName(s, i)) {
            depth++;
          }
        }
        case '(' -> depth++;
        case ']', ')' -> depth = Math.max(0, depth - 1);
        default -> {}
      }
    }
    if (start >= 0) {
      words.add(new int[] {start, s.length()});
    }
    return words;
  }

  /** Whether the {@code [} at {@code i} follows a {@code /}, directly or after other such ones. */
  private static boolean startsArrayName(String s, int i) {
    int j = i - 1;
    while (j >= 0 && s.charAt(j) == '[') {
      j--;
    }
    return j >= 0 && s.charAt(j) == '/';
  }

  /**
   * An option's whole-number value of 0 or more. {@code 2.0} is accepted as 2: a variable set to
   * {@code 2} holds {@code 2.0} in jfr-shell.
   */
  public static int count(String option, String value) {
    try {
      double d = Double.parseDouble(value.trim());
      if (d >= 0 && d == Math.rint(d) && d <= Integer.MAX_VALUE) {
        return (int) d;
      }
    } catch (NumberFormatException ignored) {
      // reported below
    }
    throw new IllegalArgumentException(
        "Invalid " + option + " value: " + value + " (expected a whole number of 0 or more)");
  }
}
