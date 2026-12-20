package io.jafar.shell.cli;

import java.util.Set;

/**
 * Tells a JFR command line ({@code chunks}, {@code metadata --summary}) from a query that starts
 * with the same word ({@code chunks | count()}). One definition for both shells: jafar-shell routes
 * a command to jfr-shell's {@link CommandDispatcher} with it, and the dispatcher reads a line that
 * is not a command as a query. Before the dispatcher used it, jfr-shell ran {@code chunks |
 * count()} as the {@code chunks} command, printed every chunk and ignored the pipeline, and
 * answered {@code metadata | count()} with "Available Types (0)".
 */
public final class JfrCommandLine {
  /**
   * Commands that jfr-shell's {@link CommandDispatcher} implements and that read only the current
   * JFR session. jafar-shell runs them on that dispatcher, and its completer offers exactly these.
   */
  public static final Set<String> COMMANDS =
      Set.of("metadata", "chunks", "chunk", "cp", "constants", "backend", "index");

  /** The commands whose word is also a JfrPath root: with a pipeline they are queries. */
  static final Set<String> QUERY_ROOTS = Set.of("metadata", "chunks", "cp", "constants");

  // The same names as an array, for the per-line match below: iterating it allocates nothing.
  private static final String[] JFR_COMMAND_NAMES = COMMANDS.toArray(new String[0]);

  private JfrCommandLine() {}

  /**
   * True for {@code metadata --summary} or {@code chunks}; false for a query that starts with the
   * same word. {@code metadata/jdk.ExecutionSample}, {@code constants/...} and {@code chunks[...]}
   * are not the bare word. A line with a pipeline ({@code chunks --format json | count()}) or
   * {@code --limit} is a query too: jfr-shell's commands have neither, so its handlers would print
   * every row and ignore the rest. Two exceptions, both jfr-shell's {@code cmdCp}: the one pipeline
   * a command takes, {@code cp <type> | crossref()} (spaces around the pipe optional), and {@code
   * --limit} on {@code cp} / {@code constants}, which that command implements.
   */
  public static boolean isCommand(String input) {
    return commandOf(input) != null;
  }

  /**
   * The JFR command {@code input} starts with, or {@code null}. Runs for every line typed or read
   * from a script, so it scans in place: no split, no regex, no lower-cased copy.
   */
  public static String commandOf(String input) {
    int n = input.length();
    int start = skipSpace(input, 0);
    int end = skipWord(input, start);
    String command = null;
    for (String name : JFR_COMMAND_NAMES) {
      if (name.length() == end - start && input.regionMatches(true, start, name, 0, end - start)) {
        command = name;
        break;
      }
    }
    if (command == null) {
      return null;
    }
    // The remaining words: a pipeline (a word starting with '|') or --limit makes it a query.
    // A '|' inside a word is an argument, e.g. 'metadata --regex ^(jdk|datadog)\..*'.
    for (int word = skipSpace(input, end); word < n; word = skipSpace(input, end)) {
      end = skipWord(input, word);
      if (input.charAt(word) == '|') {
        return isCrossref(command, input, word) ? command : null;
      }
      if (end - word == 7
          && input.startsWith("--limit", word)
          && !command.equals("cp")
          && !command.equals("constants")) {
        return null; // cp / constants take --limit; the other commands would ignore it
      }
    }
    return command;
  }

  /** {@code cp <type> | crossref()}: the form jfr-shell's {@code cmdCp} takes as a command. */
  private static boolean isCrossref(String command, String input, int pipe) {
    if (!command.equals("cp") && !command.equals("constants")) {
      return false;
    }
    int n = input.length();
    // cmdCp matches '| crossref()' with or without a space after the pipe
    int word = skipSpace(input, pipe + 1);
    int end = skipWord(input, word);
    return end - word == 10
        && input.regionMatches(true, word, "crossref()", 0, 10)
        && skipSpace(input, end) == n;
  }

  private static int skipSpace(String s, int i) {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
    return i;
  }

  private static int skipWord(String s, int i) {
    while (i < s.length() && !Character.isWhitespace(s.charAt(i))) {
      i++;
    }
    return i;
  }
}
