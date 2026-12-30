package io.jafar.shell.cli;

import io.jafar.shell.JFRSession;
import io.jafar.shell.jfrpath.JfrPath;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import io.jafar.shell.jfrpath.JfrPathParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code show ${v}} and {@code show ${v} | <pipeline>}: what a query variable holds, and the
 * pipeline run on it. Both shells route the line here, so a variable shows and pipes the same rows
 * in each. Substituted as text, {@code ${v}} became its first value, and {@code show ${v} | sum()}
 * failed with "Unknown root: 3879".
 */
public final class VariablePipe {
  private static final Pattern LINE =
      Pattern.compile("^\\$\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\s*(?:\\|(.+))?$", Pattern.DOTALL);

  private VariablePipe() {}

  /**
   * The variable name and the pipeline of {@code expr} when it is {@code ${name}} or {@code ${name}
   * | <pipeline>} (options already removed), else null. The pipeline is {@code ""} when there is
   * none.
   */
  public static String[] split(String expr) {
    Matcher m = LINE.matcher(expr.trim());
    if (!m.matches()) {
      return null;
    }
    return new String[] {m.group(1), m.group(2) == null ? "" : m.group(2).trim()};
  }

  /**
   * What the variable holds, with {@code pipeline} applied unless it is empty; null when it holds
   * no rows (the caller then substitutes the variable as text).
   *
   * <p>A variable defined by a projected path ({@code events/<type>/<field>}, ...) pipes the values
   * the path names, as the query typed with its pipeline does (a {@code value} column, or a
   * projected struct's own fields); its cached rows are whole events, which made {@code sum()} add
   * up the events' first numeric field.
   *
   * @param definedAs the query the variable was defined with, or null if not a JfrPath query
   * @param session the session the variable is bound to
   * @param cachedRows reads the variable's rows
   */
  public static List<Map<String, Object>> rows(
      JfrPath.Query definedAs,
      JFRSession session,
      Callable<Object> cachedRows,
      String pipeline,
      JfrPath.MatchMode listMatchMode)
      throws Exception {
    Object source;
    if (definedAs != null && ShowShape.of(definedAs) == ShowShape.VALUES) {
      JfrPathEvaluator evaluator = new JfrPathEvaluator(listMatchMode);
      // Piped, an events projection gives the rows the query's own pipeline reads: a value as
      // {value: v}, a struct as its own fields. Wrapping each struct as {value: {...}} hid them,
      // and `| groupBy(javaName)` on events/<type>/sampledThread found nothing. Shown bare, it
      // prints the values, as the query does
      source =
          definedAs.root == JfrPath.Root.EVENTS && !pipeline.isBlank()
              ? evaluator.collectAllRows(session, definedAs)
              : valueRows(ShowShape.values(evaluator, session, definedAs, null));
    } else {
      source = cachedRows.call();
    }
    if (!(source instanceof List<?> list)) {
      return null;
    }
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) list;
    if (pipeline.isBlank()) {
      return rows;
    }
    // The pipeline is parsed behind a placeholder root: only its operators are used
    var ops = JfrPathParser.parse("events/_dummy | " + pipeline).pipeline;
    if (ops == null || ops.isEmpty()) {
      return null;
    }
    return new JfrPathEvaluator(listMatchMode)
        .applyToRows(rows, ops, definedAs == null ? List.of() : definedAs.pipeline);
  }

  /** One {@code value} row per value. */
  static List<Map<String, Object>> valueRows(List<Object> values) {
    List<Map<String, Object>> rows = new ArrayList<>(values.size());
    for (Object v : values) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("value", v);
      rows.add(row);
    }
    return rows;
  }
}
