package io.jafar.shell.index;

import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.shell.index.RecordingIndexStore.Lookup;
import io.jafar.shell.index.RecordingIndexStore.Status;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What the {@code index} and {@code index status} commands do, for every front end that offers
 * them: {@code jfr-shell index}, the interactive {@code index} of both shells and the TUI, and
 * jfr-mcp's {@code jfr_open} with {@code index} (phase 3 of {@code
 * doc/plans/jfr-sidecar-index.md}).
 *
 * <p>{@link #build} makes sure the recording has a valid index in the user cache: one already there
 * is kept, anything else is replaced by one built in a header pass. It never copies a sidecar into
 * the cache, which would make a file the user only opted into for one setting answer without it.
 * With {@code sidecar}, it also writes {@code <recording>.jfri} beside the recording.
 *
 * <p>{@link #status} reports the lookup a query would make, the cache's and the sidecar's, and
 * which of them answers.
 */
public final class IndexCommands {
  /** The usage line of the interactive command. */
  public static final String USAGE = "Usage: index [--sidecar] | index status";

  private IndexCommands() {}

  /**
   * The outcome of {@link #build}.
   *
   * @param ok whether the recording now has a valid index in the cache (and, if asked, a sidecar)
   * @param action {@code "valid"} (an index was already there), {@code "built"} or {@code "failed"}
   * @param file the cache file, or {@code null}
   * @param sidecar the sidecar written, or {@code null}
   * @param index the index, or {@code null}
   * @param millis how long building took; 0 when nothing was built
   * @param detail why it failed, or what the cache held before a build; {@code null} otherwise
   */
  public record BuildOutcome(
      boolean ok,
      String action,
      Path file,
      Path sidecar,
      RecordingIndex index,
      long millis,
      String detail) {

    /** The outcome as lines for a person. */
    public List<String> lines(Path recording) {
      List<String> out = new ArrayList<>();
      switch (action) {
        case "valid" -> out.add("Index of " + recording + ": up to date in cache " + file);
        case "built" ->
            out.add(
                "Index of "
                    + recording
                    + ": built in "
                    + millis
                    + " ms, stored in cache "
                    + file
                    + (detail == null ? "" : " (before: " + detail + ")"));
        default -> out.add("Index of " + recording + ": not stored: " + detail);
      }
      if (index != null) {
        out.add("  " + summary(index));
      }
      if (sidecar != null) {
        out.add("Sidecar written: " + sidecar);
      }
      return out;
    }

    /** The outcome as a map, for a JSON result. */
    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("status", action);
      if (file != null) {
        m.put("file", file.toString());
      }
      if (sidecar != null) {
        m.put("sidecar", sidecar.toString());
      }
      if (index != null) {
        m.put("chunks", index.chunks().size());
        m.put("eventTypes", index.counts().size());
        m.put("events", totalEvents(index));
        m.put("builder", index.builder());
        if (index.isPartial()) {
          m.put("partial", true);
        }
      }
      if ("built".equals(action)) {
        m.put("buildMillis", millis);
      }
      if (detail != null) {
        m.put("detail", detail);
      }
      return m;
    }
  }

  /**
   * Makes sure {@code recording} has a valid index in {@code store}'s cache directory, building it
   * when there is none or it is stale, and writes the sidecar when asked to.
   *
   * @param recording the recording
   * @param sidecar whether to write {@code <recording>.jfri} beside it too
   * @param store the store
   * @return what happened; {@link BuildOutcome#ok()} is {@code false} when the index could not be
   *     built or stored
   */
  public static BuildOutcome build(Path recording, boolean sidecar, RecordingIndexStore store) {
    Lookup cached = store.lookupCache(recording);
    RecordingIndex index;
    String action;
    long millis = 0;
    String before = null;
    Path file = store.indexFile(recording);
    if (cached.status() == Status.VALID) {
      index = cached.index();
      action = "valid";
    } else if (cached.status() == Status.DISABLED || cached.status() == Status.NO_DIRECTORY) {
      return new BuildOutcome(
          false, "failed", null, null, null, 0, cached.status() + ": " + cached.detail());
    } else {
      long start = System.nanoTime();
      try {
        index =
            IndexedCounts.build(
                recording,
                ParsingContext.create(),
                cached.status() == Status.EXTENDABLE ? cached.index() : null);
      } catch (Exception e) {
        return new BuildOutcome(false, "failed", null, null, null, 0, "cannot build: " + e);
      }
      millis = (System.nanoTime() - start) / 1_000_000;
      try {
        file = store.store(recording, index);
      } catch (Exception e) {
        return new BuildOutcome(false, "failed", null, null, index, millis, e.getMessage());
      }
      action = "built";
      before = cached.status() + ", " + cached.detail();
    }
    Path written = null;
    if (sidecar) {
      try {
        written = RecordingIndexStore.writeSidecar(recording, index);
      } catch (Exception e) {
        return new BuildOutcome(
            false, action, file, null, index, millis, "sidecar not written: " + e.getMessage());
      }
    }
    return new BuildOutcome(true, action, file, written, index, millis, before);
  }

  /**
   * The lookup a query on {@code recording} would make, as lines: the cache's outcome, the
   * sidecar's, and which index answers.
   *
   * @param recording the recording
   * @param store the store
   * @return the lines
   */
  public static List<String> status(Path recording, RecordingIndexStore store) {
    Lookup cache = store.lookupCache(recording);
    Lookup side = store.lookupSidecar(recording);
    Lookup answers = store.readsSidecars() && cache.status() != Status.VALID ? side : cache;
    List<String> out = new ArrayList<>();
    out.add("Recording:  " + recording);
    out.add("Status:     " + answers.status() + " (" + answers.detail() + ")");
    out.add(
        "Answers:    "
            + (answers.status() == Status.VALID
                ? answers.origin()
                : "none: queries read the recording"));
    out.add("Cache:      " + describe(cache, store.indexFile(recording)));
    out.add(
        "Sidecar:    "
            + describe(side, RecordingIndexStore.sidecarFile(recording).toAbsolutePath())
            + (store.readsSidecars()
                ? ""
                : " [not read: -D" + RecordingIndexStore.SIDECAR_PROPERTY + " is off]"));
    if (answers.status() == Status.VALID) {
      RecordingIndex index = answers.index();
      out.add("Builder:    " + index.builder());
      out.add("Contents:   " + summary(index));
    }
    return out;
  }

  private static String describe(Lookup lookup, Path file) {
    return (file == null ? "(no directory)" : file.toString())
        + ": "
        + lookup.status()
        + " ("
        + lookup.detail()
        + ")";
  }

  /** {@code "690 chunks, 94 event types, 123456 events"}. */
  static String summary(RecordingIndex index) {
    return String.format(
        Locale.ROOT,
        "%d chunks, %d event types, %d events%s",
        index.chunks().size(),
        index.counts().size(),
        totalEvents(index),
        index.isPartial() ? ", partial (the recording is still being written)" : "");
  }

  private static long totalEvents(RecordingIndex index) {
    long events = 0;
    for (long n : index.counts().values()) {
      events += n;
    }
    return events;
  }
}
