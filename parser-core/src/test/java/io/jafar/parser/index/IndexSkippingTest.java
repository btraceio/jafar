package io.jafar.parser.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.TimeRange;
import io.jafar.parser.TypeFilter;
import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import io.jafar.testsupport.JfrCorpus;
import io.jafar.testsupport.ProcessorCount;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Chunk skipping by a recording index ({@code UntypedJafarParser.withIndex}): the parser-level form
 * of test 2 of {@code doc/plans/jfr-sidecar-index.md} section 9. Skipping may only drop chunks that
 * hold no event a handler wants; the handler's own start-time check then gives the same answer as a
 * parse without the index.
 */
class IndexSkippingTest {

  /**
   * In the processor-count matrix (doc/agents/Gates.md): the index builder runs on every chunk
   * thread.
   */
  @BeforeAll
  static void assertProcessorCountMatrixReachedThisJvm() {
    ProcessorCount.assertExpected();
  }

  /** Per chunk order and type: the decoded start times, {@code null} for an unknown one. */
  private static final class Timeline {
    final Map<Integer, Map<String, List<Long>>> byChunk = new TreeMap<>();

    void add(int order, String type, Long startTime) {
      synchronized (this) {
        byChunk
            .computeIfAbsent(order, k -> new TreeMap<>())
            .computeIfAbsent(type, k -> new ArrayList<>())
            .add(startTime);
      }
    }

    /** The chunks holding an event of {@code type} a handler with {@code range} cannot drop. */
    Set<Integer> needed(String type, TimeRange range) {
      Set<Integer> out = new TreeSet<>();
      for (Map.Entry<Integer, Map<String, List<Long>>> chunk : byChunk.entrySet()) {
        List<Long> times = chunk.getValue().get(type);
        if (times == null) {
          continue;
        }
        for (Long t : times) {
          if (t == null || (t >= range.fromEpochNanos() && t <= range.toEpochNanos())) {
            out.add(chunk.getKey());
            break;
          }
        }
      }
      return out;
    }

    Set<Integer> holding(String type) {
      Set<Integer> out = new TreeSet<>();
      for (Map.Entry<Integer, Map<String, List<Long>>> chunk : byChunk.entrySet()) {
        if (chunk.getValue().containsKey(type)) {
          out.add(chunk.getKey());
        }
      }
      return out;
    }

    /** What a handler with {@code range} counts: events in range, plus those it cannot judge. */
    long matching(String type, TimeRange range) {
      long n = 0;
      for (Map<String, List<Long>> chunk : byChunk.values()) {
        List<Long> times = chunk.get(type);
        if (times != null) {
          for (Long t : times) {
            if (t == null || (t >= range.fromEpochNanos() && t <= range.toEpochNanos())) {
              n++;
            }
          }
        }
      }
      return n;
    }
  }

  private static Timeline timeline(Path recording) throws Exception {
    Timeline timeline = new Timeline();
    Map<Long, Integer> orders = new ConcurrentHashMap<>();
    ChunkParserListener ids =
        new ChunkParserListener() {
          @Override
          public boolean onChunkStart(
              ParserContext context,
              int chunkIndex,
              io.jafar.parser.internal_api.ChunkHeader header) {
            orders.put(
                context.get(io.jafar.parser.api.Control.ChunkInfo.class).chunkId(), chunkIndex);
            return true;
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(recording).withParserListener(ids)) {
      parser.handle(
          (type, value, ctl) -> {
            Object t = value.get("startTime");
            timeline.add(
                orders.get(ctl.chunkInfo().chunkId()),
                type.getName(),
                t instanceof Long ? (Long) t : null);
          });
      // an undecodable event still holds its type; its start time is unknown
      parser.onDecodeError(
          f -> {
            if (f.getTypeName() != null) {
              timeline.add(f.getChunkIndex(), f.getTypeName(), null);
            }
            return true;
          });
      parser.run();
    }
    return timeline;
  }

  private static RecordingIndex index(Path recording) throws Exception {
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      return parser.buildIndex();
    }
  }

  /**
   * The chunks a parse with {@code index} reads for one named-filter handler with {@code range}:
   * read up to their metadata, which is where the index decision for a named filter has been made,
   * and no further.
   */
  private static Set<Integer> chunksKept(
      Path recording, RecordingIndex index, String type, TimeRange range) throws Exception {
    Set<Integer> kept = Collections.synchronizedSet(new TreeSet<>());
    ChunkParserListener observer =
        new ChunkParserListener() {
          @Override
          public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
            kept.add(context.getChunkIndex());
            return false; // decided; nothing more of the chunk is needed
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(recording).withParserListener(observer)) {
      parser.withIndex(index);
      parser.handle(TypeFilter.named(type), range, (t, v, c) -> {});
      parser.run();
    }
    return kept;
  }

  /** The start times at which skipping can change: chunk edges and each type's bounds +- 1 ns. */
  private static List<Long> instants(RecordingIndex index, String type) {
    Set<Long> out = new TreeSet<>();
    for (ChunkStats chunk : index.chunks()) {
      out.add(chunk.startNanos());
      out.add(chunk.startNanos() + chunk.durationNanos());
      int i = chunk.indexOf(type);
      if (i >= 0 && chunk.minStartTime(i) != ChunkStats.NO_START_TIME) {
        for (long d = -1; d <= 1; d++) {
          out.add(chunk.minStartTime(i) + d);
          out.add(chunk.maxStartTime(i) + d);
        }
      }
    }
    return new ArrayList<>(out);
  }

  private static List<TimeRange> ranges(List<Long> instants) {
    List<TimeRange> out = new ArrayList<>();
    out.add(TimeRange.all());
    for (long t : instants) {
      out.add(TimeRange.since(t));
      out.add(TimeRange.until(t));
      out.add(TimeRange.between(t - 1, t + 1));
    }
    return out;
  }

  /**
   * On every recording that indexes: for every type and every range from the instants where
   * skipping can change, the chunks read include every chunk holding an event the handler wants,
   * and never a chunk without the type.
   */
  @Test
  void aSkippedChunkNeverHoldsAWantedEvent() throws Exception {
    int recordings = 0;
    long checked = 0;
    for (Path recording : IndexFixtures.recordings()) {
      RecordingIndex index;
      try {
        index = index(recording);
      } catch (Exception refused) {
        continue; // RecordingIndexTest covers what a refused recording gives
      }
      checked += checkDecisions(recording, index, timeline(recording));
      recordings++;
    }
    assertTrue(recordings >= 10, "recordings checked: " + recordings);
    assertTrue(checked > 1000, "decisions checked: " + checked);
  }

  /** Returns the number of decisions checked; fails on the first wrong skip. */
  private static long checkDecisions(Path recording, RecordingIndex index, Timeline timeline)
      throws Exception {
    long checked = 0;
    for (String type : index.counts().keySet()) {
      for (TimeRange range : ranges(instants(index, type))) {
        Set<Integer> kept = chunksKept(recording, index, type, range);
        Set<Integer> needed = timeline.needed(type, range);
        String where = recording.getFileName() + " " + type + " " + range;
        assertTrue(kept.containsAll(needed), where + ": needed " + needed + ", read " + kept);
        assertTrue(timeline.holding(type).containsAll(kept), where + ": read " + kept);
        checked++;
      }
    }
    return checked;
  }

  /**
   * Test 3, R5 kept as a test: an index that claims its chunks' header bounds as every type's start
   * times (what a builder storing chunk bounds would write) makes the decision check above fail, on
   * tck-test.jfr's datadog.HeapLiveObject.
   */
  @Test
  void anIndexOfChunkBoundsIsCaught() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    RecordingIndex real = index(tck);
    RecordingIndex bounds = chunkBounds(real);
    Timeline timeline = timeline(tck);
    AssertionError caught = null;
    try {
      checkDecisions(tck, bounds, timeline);
    } catch (AssertionError e) {
      caught = e;
    }
    assertNotNull(caught, "an index of chunk bounds passed the decision check");
    // and the query a user would type gives fewer rows with it than without an index
    ChunkStats second = real.chunks().get(1);
    int i = second.indexOf("datadog.HeapLiveObject");
    TimeRange beforeChunk = TimeRange.until(second.startNanos() - 1);
    assertTrue(second.minStartTime(i) < beforeChunk.toEpochNanos());
    long expected = timeline.matching("datadog.HeapLiveObject", beforeChunk);
    assertTrue(expected > 0);
    assertEquals(expected, delivered(tck, real, "datadog.HeapLiveObject", beforeChunk));
    assertEquals(0, delivered(tck, bounds, "datadog.HeapLiveObject", beforeChunk));
  }

  /** {@code index} with each type's start times replaced by its chunk's header bounds. */
  static RecordingIndex chunkBounds(RecordingIndex index) {
    List<ChunkStats> chunks = new ArrayList<>();
    for (ChunkStats c : index.chunks()) {
      int n = c.typeCount();
      String[] names = new String[n];
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      for (int i = 0; i < n; i++) {
        names[i] = c.typeName(i);
        counts[i] = c.count(i);
        bytes[i] = c.bytes(i);
        boolean unknown = c.minStartTime(i) == ChunkStats.NO_START_TIME;
        mins[i] = unknown ? ChunkStats.NO_START_TIME : c.startNanos();
        maxs[i] = unknown ? ChunkStats.NO_START_TIME : c.startNanos() + c.durationNanos();
      }
      chunks.add(
          new ChunkStats(
              c.order(),
              c.offset(),
              c.size(),
              c.startNanos(),
              c.durationNanos(),
              c.startTicks(),
              c.frequency(),
              names,
              counts,
              mins,
              maxs,
              bytes));
    }
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks);
  }

  /**
   * What a handler of {@code type} with {@code range} counts, checking the start time itself as the
   * range's contract asks: events in range, plus those whose start time it cannot read.
   */
  private static long delivered(Path recording, RecordingIndex index, String type, TimeRange range)
      throws Exception {
    return delivered(recording, index, TypeFilter.named(type), range);
  }

  private static long delivered(
      Path recording, RecordingIndex index, TypeFilter filter, TimeRange range) throws Exception {
    AtomicLong n = new AtomicLong();
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      parser.withIndex(index);
      parser.onDecodeError(f -> true);
      parser.handle(
          filter,
          range,
          (t, value, ctl) -> {
            Object s = value.get("startTime");
            if (!(s instanceof Long)
                || ((Long) s >= range.fromEpochNanos() && (Long) s <= range.toEpochNanos())) {
              n.incrementAndGet();
            }
          });
      parser.run();
    }
    return n.get();
  }

  /**
   * End to end on tck-test.jfr: for every type, unbounded, and from and until every instant where
   * skipping can change, what the handler counts is the same with the index as without it.
   */
  @Test
  void deliveredEventsEqualAParseWithoutTheIndex() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    RecordingIndex index = index(tck);
    Timeline timeline = timeline(tck);
    int compared = 0;
    for (String type : index.counts().keySet()) {
      List<TimeRange> ranges = new ArrayList<>();
      ranges.add(TimeRange.all());
      for (long t : instants(index, type)) {
        ranges.add(TimeRange.since(t));
        ranges.add(TimeRange.until(t));
      }
      for (TimeRange range : ranges) {
        long with = delivered(tck, index, type, range);
        assertEquals(timeline.matching(type, range), with, type + " " + range);
        compared++;
      }
      // the reference parse itself, once per type
      assertEquals(
          timeline.matching(type, TimeRange.all()), delivered(tck, null, type, TimeRange.all()));
    }
    assertTrue(compared > 500, "queries compared: " + compared);
  }

  /**
   * A filter that is not a TypeFilter.named is decided after the metadata, with the same result.
   */
  @Test
  void anyOtherFilterIsDecidedAfterTheMetadata() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    RecordingIndex index = index(tck);
    Timeline timeline = timeline(tck);
    for (String type : new String[] {"datadog.HeapLiveObject", "jdk.GCHeapSummary"}) {
      TypeFilter byLambda = t -> t.getName().equals(type);
      for (TimeRange range : ranges(instants(index, type))) {
        assertEquals(
            timeline.matching(type, range),
            delivered(tck, index, byLambda, range),
            type + " " + range);
      }
      Set<Integer> skipped = skippedChunks(tck, index, byLambda);
      Set<Integer> missing = new TreeSet<>();
      for (ChunkStats chunk : index.chunks()) {
        if (chunk.indexOf(type) < 0) {
          missing.add(chunk.order());
        }
      }
      assertEquals(missing, skipped, type);
    }
  }

  private static Set<Integer> skippedChunks(Path recording, RecordingIndex index, TypeFilter filter)
      throws Exception {
    Set<Integer> skipped = Collections.synchronizedSet(new TreeSet<>());
    ChunkParserListener observer =
        new ChunkParserListener() {
          @Override
          public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean wasSkipped) {
            if (wasSkipped) {
              skipped.add(chunkIndex);
            }
            return true;
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(recording).withParserListener(observer)) {
      parser.withIndex(index);
      parser.handle(filter, (t, v, c) -> {});
      parser.run();
    }
    return skipped;
  }

  /** Unlike a range alone, an index lets an upper bound skip chunks. */
  @Test
  void anUpperBoundSkipsChunksWithAnIndex() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    RecordingIndex index = index(tck);
    long first = Long.MAX_VALUE;
    for (ChunkStats chunk : index.chunks()) {
      for (int i = 0; i < chunk.typeCount(); i++) {
        if (chunk.minStartTime(i) != ChunkStats.NO_START_TIME) {
          first = Math.min(first, chunk.minStartTime(i));
        }
      }
    }
    TypeFilter all = TypeFilter.named(index.counts().keySet());
    assertEquals(Collections.emptySet(), skippedChunks(tck, null, all));
    Set<Integer> skipped = Collections.synchronizedSet(new TreeSet<>());
    try (UntypedJafarParser parser =
        ParsingContext.create()
            .newUntypedParser(tck)
            .withParserListener(
                new ChunkParserListener() {
                  @Override
                  public boolean onChunkEnd(ParserContext c, int chunkIndex, boolean wasSkipped) {
                    if (wasSkipped) {
                      skipped.add(chunkIndex);
                    }
                    return true;
                  }
                })) {
      parser.withIndex(index);
      parser.handle(all, TimeRange.until(first - 1), (t, v, c) -> {});
      parser.run();
    }
    // no type of any chunk can start before `first`, except those whose start times are unknown
    Set<Integer> expected = new TreeSet<>();
    for (ChunkStats chunk : index.chunks()) {
      boolean unknown = false;
      for (int i = 0; i < chunk.typeCount(); i++) {
        unknown |= chunk.minStartTime(i) == ChunkStats.NO_START_TIME;
      }
      if (!unknown) {
        expected.add(chunk.order());
      }
    }
    assertFalse(expected.isEmpty());
    assertEquals(expected, skipped);
  }

  /** An unfiltered handler, a header handler or no handler at all keeps every chunk. */
  @Test
  void handlersWithoutATypeFilterKeepEveryChunk() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    RecordingIndex index = index(tck);
    for (int variant = 0; variant < 3; variant++) {
      Set<Integer> skipped = Collections.synchronizedSet(new TreeSet<>());
      try (UntypedJafarParser parser =
          ParsingContext.create()
              .newUntypedParser(tck)
              .withParserListener(
                  new ChunkParserListener() {
                    @Override
                    public boolean onChunkEnd(ParserContext c, int chunkIndex, boolean wasSkipped) {
                      if (wasSkipped) {
                        skipped.add(chunkIndex);
                      }
                      return true;
                    }
                  })) {
        parser.withIndex(index);
        // a named filter that no chunk can satisfy, next to the handler under test
        parser.handle(TypeFilter.named("no.such.Type"), (t, v, c) -> {});
        if (variant == 0) {
          parser.handle((t, v, c) -> {});
        } else if (variant == 1) {
          parser.handleHeaders(t -> true, (t, s, st, c) -> {});
        }
        parser.run();
      }
      if (variant == 2) {
        assertEquals(
            new TreeSet<>(java.util.Arrays.asList(1, 2)),
            skipped,
            "only no.such.Type: all skipped");
      } else {
        assertEquals(Collections.emptySet(), skipped, "variant " + variant);
      }
    }
  }

  /** An index of another recording, applied by mistake, skips nothing. */
  @Test
  void anIndexOfAnotherRecordingSkipsNothing() throws Exception {
    Path tck = JfrCorpus.TCK_TEST.path();
    Path other = JfrCorpus.TEST_AP.path();
    RecordingIndex wrong = index(tck);
    RecordingIndex right = index(other);
    for (String type : right.counts().keySet()) {
      assertEquals(
          right.count(type),
          delivered(other, wrong, type, TimeRange.all()),
          type + " with another recording's index");
    }
    assertEquals(
        Collections.emptySet(), skippedChunks(other, wrong, TypeFilter.named("no.such.Type")));
  }
}
