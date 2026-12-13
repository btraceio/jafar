# hdump-parser INDEXED mode: cached path tree, inbound counts from the strong-reference index — 2026-12-13

## Environment and method

- Shared 4-vCPU Linux container (Intel Xeon @ 2.30 GHz), OpenJDK 21.0.13.1, JMH 1.37, the forks'
  own flags (`-Xms2g -Xmx2g -XX:+UseParallelGC`), the whole Gradle/JMH process pinned to one CPU
  (`taskset -c 1`). Base: `main` 269fefb (with #373), from a separate worktree with the same
  fixture files.
- `./gradlew :hdump-parser:jmh -PjmhArgs="IndexedBenchmark|IndexedChainBenchmark -prof gc"`, run
  twice per side, alternating base and new. `IndexedBenchmark` measures the first query on a freshly
  opened INDEXED dump: before every invocation it deletes `inbound.idx`, `retained.idx` and the
  strong-reference index files, so each invocation builds what that query needs. Fixtures:
  `app-100000` (88.7 MB, 1,473,855 objects) and `chain-50000`.
- The table takes the median and the minimum of the 10 measured invocations per side (5 per run;
  the chain benchmark 3 per run); allocation is `gc.alloc.rate.norm`, averaged over the two runs.
  Single invocations moved by up to ±50% (one CPU, a 2 GB heap that the dump's indexes and the
  computation fill), so the medians are what to compare.
- `OperatorBenchmark` (the same computations in IN_MEMORY mode) was not re-run: nothing it executes
  changed (the path tree and the inbound counts are INDEXED-only code paths).

## Results

| benchmark | median base | median new | Δ | min base | min new | allocated base | allocated new |
|---|---:|---:|---:|---:|---:|---:|---:|
| `pathsToGcRoot20` | 1,414.1 ms | 508.1 ms | −64% | 1,138.0 ms | 436.7 ms | 548.1 MB | 313.6 MB |
| `approximateRetainedSizes` | 1,129.9 ms | 784.5 ms | −31% | 878.2 ms | 664.1 ms | 449.4 MB | 447.5 MB |
| `fullDominatorTree` | 1,374.7 ms | 993.9 ms | −28% | 1,063.1 ms | 834.3 ms | 609.8 MB | 607.7 MB |
| `hybridDominators` | 2,130.6 ms | 1,556.8 ms | −27% | 1,594.8 ms | 1,376.9 ms | 510.3 MB | 508.2 MB |
| `IndexedChainBenchmark.approximateRetainedSizes` | 161.7 ms | 145.7 ms | | 153.8 ms | 131.1 ms | 38.7 MB | 39.1 MB |

The chain fixture has 50,000 objects; its difference is within that benchmark's noise (JMH error
±310 ms base and ±446 ms new in the first runs, 3 invocations each).

`pathsToGcRoot20` still builds the strong-reference index on its first query (the benchmark deletes
it); the remaining 314 MB are that, the tree and the 20 paths.

## Where it went

JFR on base (`-prof jfr`, samples whose stack passes through the benchmark method):

- `pathsToGcRoot20`: each of the 20 queries ran a BFS from all GC roots and static fields over the
  whole strong-reference graph, allocating two `int[1,473,855]`; IN_MEMORY mode answers from a
  `PathTree` cached on the first query, INDEXED mode had no such tree.
- `fullDominatorTree` and `approximateRetainedSizes`: building the strong-reference index (an
  address-to-id32 hash lookup per reference: `IndexedRefs.add`, 22% and 29% of CPU), then the
  inbound index by scanning the whole HPROF file again with the same lookup per reference
  (`InboundIndexBuilder.scanReferencesFromHeapDump`, 21.5% and 28.1%), then the computation
  (`MinRetainedSizes.compute` 15–17%; it also does most of the allocating, its working arrays).

## What changed

1. **INDEXED path queries answer from a cached BFS tree** (`PathFinder.buildIndexedPathTree`,
   `HeapDumpImpl.indexedPathTree`). The tree is the BFS each query used to run, not stopped at a
   target: a node's parent is fixed when it is discovered and the discovery order does not depend
   on the target, so every path is the same (the argument `PathTree` already makes for IN_MEMORY
   mode). Kept for the dump's own GC roots, 4 bytes per object, dropped by `close()`. If the build
   meets an object of a class with a shadowed field name that cannot be loaded, it caches nothing
   and queries keep searching on their own, so a query fails only where it failed before.
2. **`inbound.idx` is counted from the strong-reference index** (`InboundCounts`) when that index is
   available, which it is on the paths that need inbound counts (the retained-size computations
   that follow use it). `inbound.idx` counts references from every object field and array element;
   the strong-reference index holds exactly those, already as id32, except `referent` and
   `discovered` of `Reference` instances, which are read for those instances
   (`IndexedRefs.nonStrongRefs`). Without the strong-reference index (read-only index directory),
   or if the two indexes disagree on the object count, the scan runs as before. The file format is
   unchanged.

## Tried and dropped

- Deriving `inbound.idx` from strong references alone: it would change what the index counts
  (referents of weak/soft references are counted today), so the Reference fields are read.
- Nothing in `MinRetainedSizes` or `DominatorTreeComputer`: both already run on `int[]` CSR
  arrays in linear or near-linear time, and their allocation is the working set their own
  documentation states.

## Equivalence

- `InboundCountsTest`: the derived counts equal the scan's for every id32 on 20 random graphs
  (instances, object and byte arrays, weak references; self loops, duplicate and dangling
  references) and a real HotSpot dump with live `Reference` referents.
- `IndexedPathTreeTest`: for every object of 8 random graphs (cyclic and acyclic, with static-field
  roots), the path from the cached tree equals the path of the BFS that stops at the target; one
  tree per dump, dropped by `close()`.
- `PathFinderEquivalenceTest` (indexed against the generic BFS on random graphs and on a real dump
  with shadowed field names) passes through the cached tree.
- `./gradlew :hdump-parser:test`: 177 tests, 0 failures, 2 skipped.
- Broken variants, each against the whole `hdump-parser` suite (failing tests per class):
  `referent`/`discovered` not counted: 42 (`InboundCountsTest` 21, `DominatorOracleTest` 15,
  `IndexedModeTest` 6); every field counted as non-strong: 47 (21, 19, 7); tree not cached: 8
  (`IndexedPathTreeTest`); tree built without the static-field starts: 12 (`IndexedPathTreeTest`
  8, `PathFinderEquivalenceTest` 4); `close()` keeps the tree: 8 (`IndexedPathTreeTest`).
