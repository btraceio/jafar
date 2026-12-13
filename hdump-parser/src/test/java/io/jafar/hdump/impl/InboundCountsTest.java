package io.jafar.hdump.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.jafar.hdump.api.HeapDump;
import io.jafar.hdump.api.HeapDumpParser;
import io.jafar.hdump.api.HeapDumpParser.ParserOptions;
import io.jafar.hdump.index.InboundCountReader;
import io.jafar.hdump.test.GraphHeapDumpWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link InboundCounts} counts from the strong-reference index exactly what {@code
 * InboundIndexBuilder} counts by scanning the dump: every object field of every instance
 * (Reference.referent and .discovered included) and every object array element that names an
 * object, duplicates and self references included.
 */
class InboundCountsTest {

  @ParameterizedTest(name = "random graph seed={0}")
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20})
  void sameCountsAsTheScanOnRandomGraphs(long seed, @TempDir Path dir) throws Exception {
    Random rnd = new Random(9000 + seed);
    GraphHeapDumpWriter w =
        DominatorOracleTest.randomGraph(rnd, 200 + rnd.nextInt(800), 0.45, seed % 3 == 0, 3);
    Path file = dir.resolve("graph.hprof");
    w.write(file, 1 << 24);
    assertSameCounts(file, dir);
  }

  /** A real HotSpot dump: weak, soft, phantom and final references with live referents. */
  @Test
  void sameCountsAsTheScanOnARealDump(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("self.hprof");
    ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
        .dumpHeap(file.toString(), true);
    int[] nonStrong = assertSameCounts(file, dir);
    assertTrue(nonStrong[0] > 0, "the dump has Reference instances with a referent");
  }

  /**
   * Compares the counts and returns {non-strong references counted}, to show the Reference path was
   * taken.
   */
  private static int[] assertSameCounts(Path file, Path dir) throws Exception {
    try (HeapDump heap = HeapDumpParser.parse(file, ParserOptions.INDEXED)) {
      HeapDumpImpl dump = (HeapDumpImpl) heap;
      StrongRefsIndex stored = dump.strongRefsIndex();
      assertNotNull(stored, "strong-reference index");
      int[] counts = InboundCounts.count(dump, stored);
      assertNotNull(counts, "counts");

      Path scanDir = Files.createDirectory(dir.resolve("scan"));
      dump.scanInboundIndexInto(scanDir);
      int nonStrong = 0;
      try (InboundCountReader scanned = new InboundCountReader(scanDir)) {
        assertEquals(scanned.getEntryCount(), counts.length, "entries");
        for (int v = 0; v < counts.length; v++) {
          assertEquals(scanned.getInboundCount(v), counts[v], "inbound count of id32 " + v);
        }
      }
      IndexedRefs refs = new IndexedRefs(dump);
      for (int v = 0; v < counts.length; v++) {
        nonStrong += refs.nonStrongRefs(v);
      }
      return new int[] {nonStrong};
    }
  }
}
