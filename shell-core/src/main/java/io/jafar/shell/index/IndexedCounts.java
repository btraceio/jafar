package io.jafar.shell.index;

import io.jafar.parser.TypeFilter;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Event counts per type, answered from a recording's index when one is valid, and the index built
 * as a by-product of the header pass that counts them when none is (decision O1 of {@code
 * doc/plans/jfr-sidecar-index.md}: build only on full header passes and on request).
 *
 * <p>Every caller that counts events from their headers goes through here: {@code count()} without
 * a predicate and {@code countAllEventTypes} (the default event source), {@code
 * TypeDiscovery.getTypeCounts}, the TUI's event summary and {@code ask}'s inventory. A counting
 * pass reads every event header of every chunk anyway, so building the index costs only the start
 * times on top of it (one varint per event in JDK recordings).
 *
 * <p>The counts are the same with or without an index: both come from the same headers (see the
 * differential tests in {@code shell-core}).
 */
public final class IndexedCounts {
  private static final Logger LOG = LoggerFactory.getLogger(IndexedCounts.class);

  private IndexedCounts() {}

  /**
   * The number of events of each type in {@code types}, or of every type when {@code types} is
   * {@code null}; a type with no event is absent.
   *
   * @param recording the recording
   * @param types the types to count, or {@code null} for all
   * @param context the parsing context of a parse, if one is needed
   * @return counts by type name, in name order
   * @throws Exception if the recording cannot be read
   */
  public static SortedMap<String, Long> count(
      Path recording, Collection<String> types, ParsingContext context) throws Exception {
    RecordingIndexStore store = RecordingIndexStore.defaultStore();
    if (store.enabled()) {
      RecordingIndexStore.Lookup lookup = store.lookup(recording);
      Optional<RecordingIndex> index = lookup.valid();
      if (index.isPresent()) {
        LOG.debug("Event counts of {} answered by the index in {}", recording, lookup.origin());
      } else {
        index =
            buildAndStore(
                recording,
                context,
                store,
                lookup.status() == RecordingIndexStore.Status.EXTENDABLE ? lookup.index() : null);
      }
      if (index.isPresent()) {
        return select(index.get().counts(), types);
      }
    }
    try (UntypedJafarParser parser = context.newUntypedParser(recording)) {
      return types == null ? parser.countEvents() : parser.countEvents(TypeFilter.named(types));
    }
  }

  /**
   * The valid stored index of {@code recording}, for a query to skip chunks by; never builds one.
   *
   * @param recording the recording
   * @return the index, or {@code null}
   */
  public static RecordingIndex forQuery(Path recording) {
    return lookupForQuery(recording).valid().orElse(null);
  }

  /**
   * {@link #forQuery}, with where the index came from (the cache or a sidecar) and why there is
   * none, for a caller that says which index answered.
   *
   * @param recording the recording
   * @return the default store's lookup; never builds an index
   */
  public static RecordingIndexStore.Lookup lookupForQuery(Path recording) {
    return RecordingIndexStore.defaultStore().lookup(recording);
  }

  /**
   * Builds {@code recording}'s index in one header pass, without looking for a stored one or
   * storing it: for the {@code index} command, which decides where it goes.
   *
   * @param recording the recording
   * @param context the parsing context
   * @return the index
   * @throws Exception if the recording cannot be read
   */
  public static RecordingIndex build(Path recording, ParsingContext context) throws Exception {
    return build(recording, context, null);
  }

  /**
   * {@link #build(Path, ParsingContext)}, reusing the chunks of {@code prefix} when it is an index
   * of the recording's first chunks ({@link RecordingIndex#isPrefixOf}): only the chunks after them
   * are read.
   *
   * @param recording the recording
   * @param context the parsing context
   * @param prefix an earlier index of the recording, or {@code null}
   * @return the index
   * @throws Exception if the recording cannot be read
   */
  public static RecordingIndex build(Path recording, ParsingContext context, RecordingIndex prefix)
      throws Exception {
    try (UntypedJafarParser parser = context.newUntypedParser(recording)) {
      return parser.buildIndex(prefix);
    }
  }

  /**
   * Builds {@code recording}'s index in one header pass and stores it (when it describes the file;
   * see {@link RecordingIndexStore#save}), reading only the chunks after {@code prefix}'s when it
   * is an earlier index of the recording's first chunks. Empty when the pass could not give an
   * index, for instance because the file changed under it; the caller then counts without one.
   */
  private static Optional<RecordingIndex> buildAndStore(
      Path recording, ParsingContext context, RecordingIndexStore store, RecordingIndex prefix)
      throws Exception {
    RecordingIndex index;
    try (UntypedJafarParser parser = context.newUntypedParser(recording)) {
      index = parser.buildIndex(prefix);
    } catch (IOException e) {
      LOG.debug("No recording index built for {}: {}", recording, e.getMessage());
      return Optional.empty();
    }
    boolean stored = store.save(recording, index);
    LOG.debug(
        "Event counts of {} counted from the event headers; recording index built{}",
        recording,
        stored ? ", stored in cache " + store.indexFile(recording) : ", not stored");
    return Optional.of(index);
  }

  private static SortedMap<String, Long> select(
      SortedMap<String, Long> counts, Collection<String> types) {
    if (types == null) {
      return counts;
    }
    SortedMap<String, Long> out = new TreeMap<>();
    for (String type : types) {
      Long n = counts.get(type);
      if (n != null) {
        out.put(type, n);
      }
    }
    return out;
  }
}
