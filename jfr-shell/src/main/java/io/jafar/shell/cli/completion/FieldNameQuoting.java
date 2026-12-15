package io.jafar.shell.cli.completion;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Backtick quoting of field names for completion. JfrPath reads {@code /} and {@code .} as path
 * separators, so a field whose name has a dot in it (such as {@code _dd.trace.operation}) must be
 * written in backticks. Completion offers such names already quoted, and reads backtick spans in
 * what the user typed as one segment.
 */
public final class FieldNameQuoting {

  private FieldNameQuoting() {}

  /** Whether {@code name} can only be written in backticks: the parser's plain names are these. */
  public static boolean needsQuoting(String name) {
    if (name.isEmpty()) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (!(Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '-')) {
        return true;
      }
    }
    return false;
  }

  /** {@code name} as it must be typed: in backticks when it needs them. */
  public static String quote(String name) {
    return needsQuoting(name) ? "`" + name + "`" : name;
  }

  /**
   * {@code name} as a candidate for the typed {@code partial}: in backticks when it needs them, or
   * when the user has already opened one.
   */
  public static String quoteFor(String name, String partial) {
    if (partial != null && partial.startsWith("`")) {
      return "`" + name + "`";
    }
    return quote(name);
  }

  /** A typed segment without its backticks: {@code `a.b`} and an unclosed {@code `a.b} give a.b. */
  public static String unquote(String segment) {
    if (segment == null || !segment.startsWith("`")) {
      return segment;
    }
    String inner = segment.substring(1);
    return inner.endsWith("`") ? inner.substring(0, inner.length() - 1) : inner;
  }

  /** Whether field {@code name} completes the typed {@code partial}, case ignored. */
  public static boolean matches(String name, String partial) {
    String bare = unquote(partial == null ? "" : partial);
    return name.toLowerCase(Locale.ROOT).startsWith(bare.toLowerCase(Locale.ROOT));
  }

  /** The index of the last of {@code separators} in {@code text} outside backticks, or -1. */
  public static int lastSeparator(String text, String separators) {
    int last = -1;
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '`') {
        quoted = !quoted;
      } else if (!quoted && separators.indexOf(c) >= 0) {
        last = i;
      }
    }
    return last;
  }

  /**
   * Splits {@code text} on {@code separators} outside backticks, and gives the segments without
   * their backticks, leaving out empty ones.
   */
  public static List<String> split(String text, String separators) {
    List<String> segments = new ArrayList<>();
    if (text == null) {
      return segments;
    }
    StringBuilder current = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '`') {
        quoted = !quoted;
        current.append(c);
      } else if (!quoted && separators.indexOf(c) >= 0) {
        addSegment(segments, current);
      } else {
        current.append(c);
      }
    }
    addSegment(segments, current);
    return segments;
  }

  private static void addSegment(List<String> segments, StringBuilder current) {
    String segment = unquote(current.toString());
    if (!segment.isEmpty()) {
      segments.add(segment);
    }
    current.setLength(0);
  }
}
