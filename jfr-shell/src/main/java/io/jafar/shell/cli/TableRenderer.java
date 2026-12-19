package io.jafar.shell.cli;

import java.lang.reflect.Array;
import java.util.*;

/** Simple table renderer for List<Map<String,Object>>. */
public final class TableRenderer {
  private TableRenderer() {}

  public static void render(List<Map<String, Object>> rows, CommandDispatcher.IO io) {
    PagedPrinter pager = PagedPrinter.forIO(io);
    if (rows == null || rows.isEmpty()) {
      pager.println("(no rows)");
      return;
    }
    // Compute columns as union of keys from the first N rows (larger sample for CP entries)
    Set<String> cols = new LinkedHashSet<>();
    int sample = Math.min(rows.size(), 200);
    for (int i = 0; i < sample; i++) cols.addAll(rows.get(i).keySet());
    // Heuristic: if very few columns detected and there are many rows, expand sample once
    if (cols.size() <= 2 && rows.size() > sample) {
      int sample2 = Math.min(rows.size(), 1000);
      for (int i = 0; i < sample2; i++) cols.addAll(rows.get(i).keySet());
    }
    // Every column is printed, a map one too: they used to be removed ("shown in detail pane
    // only"), but this renderer has no detail pane, so select(sampledThread) printed empty rows and
    // groupBy(sampledThread) printed counts without their keys. A map is shown inline (toCell).
    List<String> headers = new ArrayList<>(cols);
    // Determine which columns should never truncate (special-case: "fields")
    boolean[] noTruncate = new boolean[headers.size()];
    for (int c = 0; c < headers.size(); c++) noTruncate[c] = "fields".equals(headers.get(c));

    // Prepare cell strings with potential multiline for special columns
    List<List<String[]>> prepared = new ArrayList<>(rows.size());
    // Compute widths
    int[] widths = new int[headers.size()];
    for (int c = 0; c < headers.size(); c++) widths[c] = headers.get(c).length();
    for (Map<String, Object> row : rows) {
      List<String[]> rowCells = new ArrayList<>(headers.size());
      for (int c = 0; c < headers.size(); c++) {
        String h = headers.get(c);
        Object val = row.get(h);
        String cell;
        if (noTruncate[c] && val instanceof java.util.List<?> list) {
          // Render list elements on separate lines for readability
          StringBuilder sb = new StringBuilder();
          for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(String.valueOf(list.get(i)));
          }
          cell = sb.toString();
        } else {
          cell = toCell(val);
        }
        String[] lines = cell.split("\\n", -1);
        rowCells.add(lines);
        for (String ln : lines) {
          int cap = noTruncate[c] ? ln.length() : Math.min(40, ln.length());
          widths[c] = Math.max(widths[c], cap);
        }
      }
      prepared.add(rowCells);
    }
    // Print header
    printSingleLine(headers, widths, pager);
    // Separator
    StringBuilder sep = new StringBuilder();
    for (int w : widths) {
      sep.append("+").append("-".repeat(w + 2));
    }
    sep.append("+");
    pager.println(sep.toString());
    // Rows with multiline support
    for (List<String[]> rowCells : prepared) {
      int maxLines = 1;
      for (String[] cellLines : rowCells) maxLines = Math.max(maxLines, cellLines.length);
      for (int line = 0; line < maxLines; line++) {
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < headers.size(); c++) {
          String[] cellLines = rowCells.get(c);
          String piece = line < cellLines.length ? cellLines[line] : "";
          String v = noTruncate[c] ? piece : truncate(piece, widths[c]);
          sb.append("| ").append(pad(v, widths[c])).append(" ");
        }
        sb.append("|");
        pager.println(sb.toString());
      }
    }
  }

  public static void renderValues(List<?> values, CommandDispatcher.IO io) {
    PagedPrinter pager = PagedPrinter.forIO(io);
    if (values == null || values.isEmpty()) {
      pager.println("(no values)");
      return;
    }
    // Determine width
    int w = "value".length();
    for (Object v : values) w = Math.max(w, Math.min(80, toCell(v).length()));
    // Header
    printSingleLine(java.util.List.of("value"), new int[] {w}, pager);
    String sep = "+" + "-".repeat(w + 2) + "+";
    pager.println(sep);
    for (Object v : values) {
      printSingleLine(java.util.List.of(toCell(v)), new int[] {w}, pager);
    }
  }

  private static void printSingleLine(List<String> cols, int[] widths, PagedPrinter pager) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < cols.size(); i++) {
      String v = truncate(cols.get(i), widths[i]);
      sb.append("| ").append(pad(v, widths[i])).append(" ");
    }
    sb.append("|");
    pager.println(sb.toString());
  }

  private static String toCell(Object v) {
    if (v == null) return "";
    if (v instanceof long[] la) return TuiTableRenderer.sparkline(la);
    if (v instanceof Map<?, ?> m) {
      if (m.size() == 1) {
        return toCell(m.values().iterator().next());
      }
      if (m.containsKey("frames")) {
        int count = arrayLength(m.get("frames"));
        return count >= 0 ? "<" + count + " frames>" : "<stackTrace>";
      }
      return inline(m, 2);
    }
    if (v instanceof Collection<?> coll) {
      return "<" + coll.size() + " items>";
    }
    if (v.getClass().isArray()) {
      return "<" + Array.getLength(v) + " items>";
    }
    return String.valueOf(v);
  }

  /**
   * A map on one line, {@code {javaName=main, javaThreadId=1}}: nested maps to {@code depth}
   * levels, then {@code <N fields>}; lists and arrays as {@code <N items>}. The column width cuts
   * it.
   */
  private static String inline(Map<?, ?> m, int depth) {
    if (depth <= 0) {
      return "<" + m.size() + " fields>";
    }
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<?, ?> e : m.entrySet()) {
      if (!first) sb.append(", ");
      first = false;
      Object v = e.getValue();
      String cell;
      if (v instanceof Map<?, ?> nested && nested.size() != 1 && !nested.containsKey("frames")) {
        cell = inline(nested, depth - 1);
      } else {
        cell = toCell(v);
      }
      sb.append(e.getKey()).append('=').append(cell);
    }
    return sb.append('}').toString();
  }

  private static int arrayLength(Object v) {
    if (v == null) return -1;
    if (v.getClass().isArray()) return Array.getLength(v);
    if (v instanceof Collection<?> c) return c.size();
    return -1;
  }

  private static String pad(String s, int w) {
    if (s.length() >= w) return s;
    return s + " ".repeat(w - s.length());
  }

  private static String truncate(String s, int w) {
    if (s.length() <= w) return s;
    if (w <= 1) return s.substring(0, w);
    return s.substring(0, w - 1) + "…";
  }
}
