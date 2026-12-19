package io.jafar.shell.cli;

import io.jafar.shell.jfrpath.JfrPath;
import java.nio.file.Path;

/**
 * {@code show metadata/<type> --tree [--depth N]}: the class tree of a type, or of one of its
 * fields for {@code metadata/<type>/fields/<field>}, {@code fields.<field>}, {@code
 * fieldsByName/<field>} or {@code fieldsByName.<field>}. Both shells render it here, so they print
 * the same tree for the same line.
 */
public final class MetadataTree {
  /** The depth used when {@code --depth} is not given. */
  public static final int DEFAULT_DEPTH = 10;

  private MetadataTree() {}

  /**
   * Renders the tree {@code q} names, read from {@code recording}, to {@code io}: with the TUI
   * renderer for {@code format} {@code tui}, as text otherwise. JSON has no tree form; the caller
   * rejects it before calling.
   *
   * @param q a {@link JfrPath.Root#METADATA} query
   * @param depth the {@code --depth} value, or null for {@link #DEFAULT_DEPTH}
   */
  public static void render(
      JfrPath.Query q, Path recording, String format, Integer depth, CommandDispatcher.IO io) {
    if (q.segments.isEmpty()) {
      io.error("--tree requires 'metadata/<type>' expression");
      return;
    }
    String typeName = q.segments.get(0);
    int maxDepth = depth != null ? Math.max(0, depth) : DEFAULT_DEPTH;
    boolean tui = "tui".equalsIgnoreCase(format);
    String fieldName = fieldName(q);
    if (fieldName != null) {
      if (tui) {
        TuiTreeRenderer.renderFieldRecursive(recording, typeName, fieldName, io, maxDepth);
      } else {
        TreeRenderer.renderFieldRecursive(recording, typeName, fieldName, io, maxDepth);
      }
    } else if (tui) {
      TuiTreeRenderer.renderMetadataRecursive(recording, typeName, io, maxDepth);
    } else {
      TreeRenderer.renderMetadataRecursive(recording, typeName, io, maxDepth);
    }
  }

  /** The field a {@code metadata/<type>/...} path focuses on, or null for the whole type. */
  private static String fieldName(JfrPath.Query q) {
    if (q.segments.size() < 2) {
      return null;
    }
    String seg1 = q.segments.get(1);
    String name = null;
    if ("fields".equals(seg1) || "fieldsByName".equals(seg1)) {
      if (q.segments.size() >= 3) {
        name = q.segments.get(2);
      }
    } else if (seg1.startsWith("fields.")) {
      name = seg1.substring("fields.".length());
    } else if (seg1.startsWith("fieldsByName.")) {
      name = seg1.substring("fieldsByName.".length());
    }
    return name == null || name.isEmpty() ? null : name;
  }
}
