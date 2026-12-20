package io.jafar.shell.exploratory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a query's text the way the shells do: string literals ({@code "..."}, {@code '...'},
 * backticks), brackets and parentheses are opaque, so a {@code |} or a word inside them belongs to
 * them. Only this structure is read here; what the words mean is the shells' business.
 */
final class QueryText {
  private static final Pattern CALL = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?=\\()");
  private static final Pattern NAMED_ARG = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)=(?!=)");
  private static final Pattern OPTION = Pattern.compile("--[a-z][a-z-]*");

  /**
   * Named arguments that take one of a few words, as JFRPath.md lists them: {@code agg} (Group By),
   * {@code sortBy} and {@code asc} (Group By, Sort By, Top), {@code direction} (Stack Profile,
   * Flame Graph). A misspelt value of one of them names nothing.
   */
  static final List<String> CLOSED_ARGUMENTS = List.of("agg", "sortBy", "asc", "direction");

  private QueryText() {}

  /** For each character, whether it is outside every literal, bracket and parenthesis. */
  static boolean[] topLevel(String s) {
    boolean[] top = new boolean[s.length()];
    char quote = 0;
    int depth = 0;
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
      if (c == '"' || c == '\'' || c == '`') {
        quote = c;
      } else if (c == '(' || c == '[') {
        depth++;
      } else if (c == ')' || c == ']') {
        depth = Math.max(0, depth - 1);
      } else if (depth == 0) {
        top[i] = true;
      }
    }
    return top;
  }

  /** For each character, whether it is outside every string literal. */
  static boolean[] code(String s) {
    boolean[] code = new boolean[s.length()];
    char quote = 0;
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
      if (c == '"' || c == '\'' || c == '`') {
        quote = c;
      } else {
        code[i] = true;
      }
    }
    return code;
  }

  /** Whether parentheses and brackets close and literals end: the example is one whole query. */
  static boolean balanced(String s) {
    char quote = 0;
    int depth = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (quote != 0) {
        if (c == '\\' && quote != '`' && i + 1 < s.length()) {
          i++;
        } else if (c == quote) {
          quote = 0;
        }
      } else if (c == '"' || c == '\'' || c == '`') {
        quote = c;
      } else if (c == '(' || c == '[') {
        depth++;
      } else if (c == ')' || c == ']') {
        depth--;
      }
    }
    return quote == 0 && depth == 0;
  }

  /** The index of the first top-level {@code |}, or -1. */
  static int firstPipe(String s) {
    boolean[] top = topLevel(s);
    for (int i = 0; i < s.length(); i++) {
      if (top[i] && s.charAt(i) == '|') {
        return i;
      }
    }
    return -1;
  }

  /** The query with its top-level {@code --options} (and their values) removed, and the options. */
  static String[] splitOptions(String s) {
    boolean[] top = topLevel(s);
    for (int i = 0; i + 1 < s.length(); i++) {
      if (top[i]
          && s.charAt(i) == '-'
          && s.charAt(i + 1) == '-'
          && (i == 0 || Character.isWhitespace(s.charAt(i - 1)))) {
        return new String[] {s.substring(0, i).trim(), s.substring(i).trim()};
      }
    }
    return new String[] {s.trim(), ""};
  }

  /** One way to misspell a name in a query, and the query that results. */
  record Mutant(String kind, String name, String query) {}

  /**
   * Every query that misspells one name the query uses: a function or operator called with {@code
   * (}, a named argument, a {@code --option}, or the value of a {@link #CLOSED_ARGUMENTS closed
   * argument}. Field names are left alone: a field that is not there reads as missing, by design.
   */
  static List<Mutant> mutants(String query) {
    List<Mutant> out = new ArrayList<>();
    boolean[] code = code(query);
    Matcher m = CALL.matcher(query);
    while (m.find()) {
      if (code[m.start()] && wordStart(query, m.start())) {
        out.add(new Mutant("function", m.group(), splice(query, m.end(), "zz")));
      }
    }
    m = NAMED_ARG.matcher(query);
    while (m.find()) {
      if (!code[m.start()] || !wordStart(query, m.start()) || insideBrackets(query, m.start())) {
        continue;
      }
      String name = m.group(1);
      out.add(new Mutant("argument", name, splice(query, m.end(1), "zz")));
      if (CLOSED_ARGUMENTS.contains(name)) {
        int end = m.end();
        while (end < query.length() && isValueChar(query.charAt(end))) {
          end++;
        }
        if (end > m.end()) {
          out.add(
              new Mutant(
                  "value of " + name, query.substring(m.end(), end), splice(query, end, "zz")));
        }
      }
    }
    boolean[] top = topLevel(query);
    m = OPTION.matcher(query);
    while (m.find()) {
      if (top[m.start()]
          && (m.start() == 0 || Character.isWhitespace(query.charAt(m.start() - 1)))) {
        out.add(new Mutant("option", m.group(), splice(query, m.end(), "zz")));
      }
    }
    return out;
  }

  private static boolean isValueChar(char c) {
    return Character.isLetterOrDigit(c) || c == '-' || c == '_';
  }

  private static boolean wordStart(String s, int i) {
    return i == 0
        || !(Character.isLetterOrDigit(s.charAt(i - 1))
            || s.charAt(i - 1) == '_'
            || s.charAt(i - 1) == '.'
            || s.charAt(i - 1) == '/');
  }

  /** Whether position {@code i} is inside a filter's {@code [...]}, where {@code a=b} compares. */
  private static boolean insideBrackets(String s, int i) {
    int square = 0;
    char quote = 0;
    for (int j = 0; j < i; j++) {
      char c = s.charAt(j);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        }
      } else if (c == '"' || c == '\'' || c == '`') {
        quote = c;
      } else if (c == '[') {
        square++;
      } else if (c == ']') {
        square--;
      }
    }
    return square > 0;
  }

  private static String splice(String s, int at, String text) {
    return s.substring(0, at) + text + s.substring(at);
  }
}
