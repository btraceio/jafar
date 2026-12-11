package io.jafar.parser.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.TypeFilter;
import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.testsupport.ProcessorCount;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The index answer equals the full scan, across the two untyped readers: on every recording in the
 * repository that indexes, the index the generated reader builds equals the one the generic reader
 * builds, its per-type counts equal a full decoding scan by the generic reader with no index, and a
 * type-filtered parse by the generated reader with the index delivers exactly the scan's count
 * while reading exactly the chunks the index lists the type in.
 *
 * <p>The reference side never touches index code: it is the generic reader decoding every event,
 * the path parser-core's tests hold equal to the recording. So a fault in the generated reader's
 * chunk skipping cannot be hidden by the same fault on the reference side.
 */
class GeneratedIndexDifferentialTest {

  @BeforeAll
  static void setUp() throws Exception {
    ProcessorCount.assertExpected();
    GeneratedReader.assertInUse();
  }

  @Test
  void indexAnswersEqualAFullScanOnEveryRecording() throws Exception {
    int recordings = 0;
    long types = 0;
    List<String> refused = new ArrayList<>();
    for (Path recording : IndexFixtures.recordings()) {
      RecordingIndex generated;
      try {
        generated = build(recording);
      } catch (Exception e) {
        // GeneratedRecordingIndexTest covers what a refused recording gives (no index, never a
        // partial one); the generic reader must refuse it too
        refused.add(recording.getFileName().toString());
        assertRefusedByTheGenericReader(recording);
        continue;
      }
      String where = recording.getFileName().toString();
      RecordingIndex generic = GeneratedReader.withGenericReader(() -> build(recording));
      assertEquals(generic, generated, where + ": the two readers build different indexes");

      SortedMap<String, Long> scanned = GeneratedReader.withGenericReader(() -> scan(recording));
      assertEquals(scanned, generated.counts(), where + ": index counts differ from a full scan");

      for (String type : generated.counts().keySet()) {
        Set<Integer> holding = new TreeSet<>();
        Set<Integer> lacking = new TreeSet<>();
        for (ChunkStats chunk : generated.chunks()) {
          (chunk.indexOf(type) >= 0 ? holding : lacking).add(chunk.order());
        }
        Filtered with = filtered(recording, generated, TypeFilter.named(type));
        assertEquals(scanned.get(type).longValue(), with.events, where + " " + type);
        assertEquals(lacking, with.skipped, where + " " + type + ": chunks skipped");
        assertEquals(holding, with.read, where + " " + type + ": chunks read");
        types++;
      }
      // every type at once: no chunk can be skipped, and the totals are the scan's
      Filtered all = filtered(recording, generated, TypeFilter.named(generated.counts().keySet()));
      assertEquals(Collections.emptySet(), all.skipped, where + ": all types");
      assertEquals(sum(scanned), all.events, where + ": all types");
      recordings++;
    }
    // 10 when this was written, as in RecordingIndexTest: the three corpus recordings,
    // start-time-shapes, two node-pool fixtures, adv-valid-base and the three async-profiler
    // recordings
    assertTrue(recordings >= 10, "recordings compared: " + recordings + ", refused: " + refused);
    assertTrue(types > 100, "types compared: " + types);
    System.out.println(
        "generated index-vs-scan: recordings="
            + recordings
            + " types="
            + types
            + " refused="
            + refused);
  }

  /**
   * On the two-chunk tck-test.jfr: jdk.GCHeapSummary is only in the first chunk, so a parse for it
   * with the index reads one chunk and delivers the scan's 1,892 events; without the index it reads
   * both.
   */
  @Test
  void aTypeInOneChunkReadsOneChunk() throws Exception {
    Path tck = io.jafar.testsupport.JfrCorpus.TCK_TEST.path();
    RecordingIndex index = build(tck);
    assertEquals(0, index.chunk(2).count("jdk.GCHeapSummary"), "the type is in chunk 2 now");
    Filtered with = filtered(tck, index, TypeFilter.named("jdk.GCHeapSummary"));
    Filtered without = filtered(tck, null, TypeFilter.named("jdk.GCHeapSummary"));
    assertEquals(1892, without.events);
    assertEquals(without.events, with.events);
    assertEquals(Collections.singleton(2), with.skipped);
    assertEquals(Collections.singleton(1), with.read);
    assertEquals(Collections.emptySet(), without.skipped);
  }

  // ---- helpers ----

  private static RecordingIndex build(Path recording) throws Exception {
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      return parser.buildIndex();
    }
  }

  private static void assertRefusedByTheGenericReader(Path recording) throws Exception {
    boolean refused =
        GeneratedReader.withGenericReader(
            () -> {
              try {
                build(recording);
                return false;
              } catch (Exception e) {
                return true;
              }
            });
    assertTrue(refused, recording + ": the generic reader indexes what the generated one refuses");
  }

  /**
   * Per-type event counts of a full decoding scan, no index: every decoded event, plus every event
   * of a declared type that could not be decoded (its header was read, as the index counts it).
   */
  private static SortedMap<String, Long> scan(Path recording) throws Exception {
    Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      parser.handle(
          (type, value, ctl) ->
              counts.computeIfAbsent(type.getName(), k -> new AtomicLong()).incrementAndGet());
      parser.onDecodeError(
          f -> {
            if (f.getTypeName() == null) {
              return false; // not an event of a declared type: fail, as IndexFixtures does
            }
            counts.computeIfAbsent(f.getTypeName(), k -> new AtomicLong()).incrementAndGet();
            return true;
          });
      parser.run();
    }
    SortedMap<String, Long> out = new TreeMap<>();
    for (Map.Entry<String, AtomicLong> e : counts.entrySet()) {
      out.put(e.getKey(), e.getValue().get());
    }
    return out;
  }

  private static long sum(Map<String, Long> counts) {
    long n = 0;
    for (long c : counts.values()) {
      n += c;
    }
    return n;
  }

  /** What one filtered parse delivered, and which chunks it read and skipped. */
  private static final class Filtered {
    long events;
    final Set<Integer> read = Collections.synchronizedSet(new TreeSet<>());
    final Set<Integer> skipped = Collections.synchronizedSet(new TreeSet<>());
  }

  /** A parse with one {@code filter} handler, and {@code index} unless it is {@code null}. */
  private static Filtered filtered(Path recording, RecordingIndex index, TypeFilter filter)
      throws Exception {
    Filtered out = new Filtered();
    AtomicLong events = new AtomicLong();
    ChunkParserListener observer =
        new ChunkParserListener() {
          @Override
          public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean wasSkipped) {
            (wasSkipped ? out.skipped : out.read).add(chunkIndex);
            return true;
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(recording).withParserListener(observer)) {
      if (index != null) {
        parser.withIndex(index);
      }
      parser.handle(filter, (type, value, ctl) -> events.incrementAndGet());
      parser.onDecodeError(
          f -> {
            if (f.getTypeName() == null) {
              return false;
            }
            events.incrementAndGet(); // counted by the scan too; only wanted types reach here
            return true;
          });
      parser.run();
    }
    out.events = events.get();
    return out;
  }
}
