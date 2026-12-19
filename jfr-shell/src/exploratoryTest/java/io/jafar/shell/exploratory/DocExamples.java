package io.jafar.shell.exploratory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The JfrPath queries a user guide shows, read from its fenced code blocks. A query is a line that
 * starts with a root ({@code events/}, {@code metadata}, {@code chunks}, {@code constants}, {@code
 * cp}), optionally after {@code show}; a query that is not finished on its line (open parentheses)
 * or whose next lines start with {@code |} is joined with them. Lines typed at a prompt ({@code
 * jfr>}) and lines with placeholders ({@code <type>}, {@code ...}) are not queries to run.
 */
final class DocExamples {
  private static final Pattern ROOT =
      Pattern.compile("^(show\\s+)?(events/|metadata\\b|chunks\\b|constants\\b|cp\\b)");

  private static final Pattern PLACEHOLDER = Pattern.compile("<[A-Za-z][A-Za-z0-9_-]*>");

  /** A query and where the guide shows it. */
  record Example(String file, int line, String query) {
    String where() {
      return file + ":" + line;
    }
  }

  private DocExamples() {}

  static List<Example> read(Path doc, String name) throws IOException {
    List<String> lines = Files.readAllLines(doc);
    List<Example> out = new ArrayList<>();
    boolean inBlock = false;
    for (int i = 0; i < lines.size(); i++) {
      String raw = lines.get(i);
      if (raw.startsWith("```")) {
        inBlock = !inBlock;
        continue;
      }
      String s = raw.strip();
      if (!inBlock || !ROOT.matcher(s).find()) {
        continue;
      }
      int start = i;
      StringBuilder q = new StringBuilder(stripComment(s));
      while (i + 1 < lines.size()
          && !lines.get(i + 1).startsWith("```")
          && (!QueryText.balanced(q.toString()) || lines.get(i + 1).strip().startsWith("|"))) {
        i++;
        q.append(' ').append(stripComment(lines.get(i).strip()));
      }
      String query = q.toString(); // pieces are stripped and joined by one space
      if (QueryText.balanced(query)
          && !PLACEHOLDER.matcher(query).find()
          && !query.contains("...")) {
        out.add(new Example(name, start + 1, query.strip()));
      }
    }
    return out;
  }

  /** The line without a trailing {@code # comment} outside string literals. */
  private static String stripComment(String s) {
    boolean[] code = QueryText.code(s);
    for (int i = 0; i < s.length(); i++) {
      if (code[i] && s.charAt(i) == '#' && (i == 0 || Character.isWhitespace(s.charAt(i - 1)))) {
        return s.substring(0, i).strip();
      }
    }
    return s;
  }
}
