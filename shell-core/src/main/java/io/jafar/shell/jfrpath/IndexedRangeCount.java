package io.jafar.shell.jfrpath;

import io.jafar.parser.TimeRange;
import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.RecordingIndex;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * A {@code count()} whose filter tests nothing but {@code startTime}, answered chunk by chunk from
 * the recording's index ({@code doc/plans/jfr-sidecar-index.md}, section 8): a chunk in which every
 * event of the counted types certainly matches adds its indexed count without being read; a chunk
 * in which none can match is skipped; any other chunk is read, and the filter runs on each of its
 * events as it always does.
 *
 * <p>"Certainly matches" is decided on the types' own minimum and maximum start time in the chunk,
 * never on the chunk's header bounds (an event may start long before its chunk: {@code
 * datadog.HeapLiveObject} in {@code tck-test.jfr}), against {@link StartTimeBounds#inner}, which is
 * narrower than the filter by a whole double step where the filter's double comparison cannot tell
 * neighbouring longs apart. "Cannot match" is decided against {@link StartTimeBounds#of}, the range
 * the parser already skips chunks by, which is wider than the filter. A type whose start times are
 * not all known has its chunks read.
 *
 * <p>A chunk is counted from the index only when every counted type in it is either wholly inside
 * or wholly outside: a chunk that is read delivers all of its events of those types, so none of its
 * counts may be added as well.
 */
final class IndexedRangeCount {
  private IndexedRangeCount() {}

  /**
   * What to do with each chunk.
   *
   * @param counted the events counted from the index, without reading their chunks
   * @param chunksCounted the chunks whose counts were added
   * @param chunksRead the chunks that must be read
   * @param chunksSkipped the chunks in which no event of the types can match
   * @param reading the index to parse the chunks to read with: the original, with the counted types
   *     removed from the counted chunks so that the parser skips them; {@code null} when no chunk
   *     is to be read
   */
  record Plan(
      long counted, int chunksCounted, int chunksRead, int chunksSkipped, RecordingIndex reading) {}

  /**
   * Plans the count of {@code types} in {@code index} for a filter whose events certainly match in
   * {@code inner} and cannot match outside {@code outer}.
   */
  static Plan plan(
      RecordingIndex index, Collection<String> types, TimeRange inner, TimeRange outer) {
    long counted = 0;
    int whole = 0;
    int read = 0;
    int skipped = 0;
    List<ChunkStats> reading = new ArrayList<>(index.chunks().size());
    for (ChunkStats chunk : index.chunks()) {
      long inside = 0;
      boolean mustRead = false;
      boolean any = false;
      for (String type : types) {
        int i = chunk.indexOf(type);
        if (i < 0) {
          continue;
        }
        any = true;
        long min = chunk.minStartTime(i);
        long max = chunk.maxStartTime(i);
        if (min == ChunkStats.NO_START_TIME) {
          mustRead = true; // some event's start time is unknown: only the filter can tell
        } else if (inner.fromEpochNanos() <= min && max <= inner.toEpochNanos()) {
          inside += chunk.count(i);
        } else if (max >= outer.fromEpochNanos() && min <= outer.toEpochNanos()) {
          mustRead = true; // some may match, some may not
        }
        // else none can match: the parser skips the chunk unless another type needs it
      }
      if (mustRead) {
        read++;
        reading.add(chunk);
      } else {
        if (inside > 0) {
          whole++;
          counted += inside;
        } else if (any) {
          skipped++;
        }
        reading.add(any ? without(chunk, types) : chunk);
      }
    }
    RecordingIndex forReading =
        read == 0
            ? null
            : new RecordingIndex(
                index.recordingSize(),
                index.mtimeMillis(),
                index.chunkHeaderDigest(),
                index.builder(),
                reading);
    return new Plan(counted, whole, read, skipped, forReading);
  }

  /** {@code chunk} without the statistics of {@code types}, so that a parse for them skips it. */
  private static ChunkStats without(ChunkStats chunk, Collection<String> types) {
    int n = chunk.typeCount();
    List<Integer> kept = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      if (!types.contains(chunk.typeName(i))) {
        kept.add(i);
      }
    }
    int k = kept.size();
    String[] names = new String[k];
    long[] counts = new long[k];
    long[] mins = new long[k];
    long[] maxs = new long[k];
    long[] bytes = new long[k];
    for (int j = 0; j < k; j++) {
      int i = kept.get(j);
      names[j] = chunk.typeName(i);
      counts[j] = chunk.count(i);
      mins[j] = chunk.minStartTime(i);
      maxs[j] = chunk.maxStartTime(i);
      bytes[j] = chunk.bytes(i);
    }
    return new ChunkStats(
        chunk.order(),
        chunk.offset(),
        chunk.size(),
        chunk.startNanos(),
        chunk.durationNanos(),
        chunk.startTicks(),
        chunk.frequency(),
        names,
        counts,
        mins,
        maxs,
        bytes);
  }
}
