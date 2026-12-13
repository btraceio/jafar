package io.jafar.hdump.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.hdump.api.GcRoot;
import io.jafar.hdump.api.HeapDump;
import io.jafar.hdump.api.HeapDumpParser;
import io.jafar.hdump.api.HeapDumpParser.ParserOptions;
import io.jafar.hdump.api.HeapObject;
import io.jafar.hdump.api.PathStep;
import io.jafar.hdump.test.GraphHeapDumpWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * INDEXED path queries answer from one cached BFS tree; every answer equals the BFS that stops at
 * its target, which they ran before the tree.
 */
class IndexedPathTreeTest {

  @ParameterizedTest(name = "random graph seed={0}")
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8})
  void everyPathEqualsTheSearchThatStopsAtItsTarget(long seed, @TempDir Path dir) throws Exception {
    Random rnd = new Random(6000 + seed);
    int n = 300 + rnd.nextInt(900);
    GraphHeapDumpWriter w = DominatorOracleTest.randomGraph(rnd, n, 0.45, seed % 2 == 0, 3);
    for (int i = 0; i < 5; i++) {
      w.addStaticRef(rnd.nextInt(n));
    }
    Path file = dir.resolve("graph.hprof");
    w.write(file, 1 << 24);
    HeapDumpImpl closed;
    try (HeapDump heap = HeapDumpParser.parse(file, ParserOptions.INDEXED)) {
      HeapDumpImpl dump = (HeapDumpImpl) heap;
      closed = dump;
      List<GcRootImpl> roots = new ArrayList<>();
      for (GcRoot r : dump.getGcRoots()) roots.add((GcRootImpl) r);
      assertNull(dump.cachedIndexedPathTree(), "no tree before the first query");
      int nonEmpty = 0;
      PathFinder.PathTree first = null;
      for (HeapObject t : dump.getObjects().toList()) {
        List<String> tree = render(PathFinder.findShortestPath(dump, t, roots));
        List<String> search = render(PathFinder.findShortestPathByIdSearch(dump, t, roots));
        if (roots.stream().anyMatch(r -> r.getObjectId() == t.getId())) {
          continue; // a root's path is the root itself, answered before either
        }
        assertEquals(search, tree, "path to " + Long.toHexString(t.getId()));
        if (!tree.isEmpty()) nonEmpty++;
        if (first == null) {
          first = dump.cachedIndexedPathTree();
          assertNotNull(first, "the first query builds the tree");
        }
      }
      assertSame(first, dump.cachedIndexedPathTree(), "one tree for all queries");
      assertTrue(nonEmpty > 0, "no object had a path; the graph shape is wrong");
    }
    assertNull(closed.cachedIndexedPathTree(), "close() drops the tree");
  }

  private static List<String> render(List<PathStep> path) {
    List<String> out = new ArrayList<>();
    for (PathStep s : path) out.add(Long.toHexString(s.object().getId()) + " via " + s.fieldName());
    return out;
  }
}
