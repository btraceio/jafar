import io.jafar.parser.api.ConstantPool;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.impl.MapValueBuilder;
import io.jafar.parser.impl.UntypedParserContextFactory;
import io.jafar.parser.internal_api.CheckpointEvent;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.GenericValueReader;
import io.jafar.parser.internal_api.StreamingChunkParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Measures per-chunk constant-pool string sets: decision P3 of doc/plans/jfr-sidecar-index.md,
 * section 16.4 ("P3 measured"). Not part of the build.
 *
 * <p>For every chunk it decodes every constant-pool entry (as JafarSources.loadEntries does, at
 * chunk end), collects the distinct strings found directly in the entries and the javaName of every
 * java.lang.Thread entry, and prints their counts and UTF-8 sizes, how many chunks hold each thread
 * name, and in how many chunks each name given after the mode occurs.
 *
 * <pre>
 * ./gradlew :parser-core:classes
 * CP=parser-core/build/classes/java/main:$(ls ~/.m2/repository/org/slf4j/slf4j-api/2.0.5/*.jar)
 * javac -cp "$CP" -d /tmp/cpsets doc/performance/cp-sets/CpSets.java
 * java -cp "/tmp/cpsets:$CP" CpSets recording.jfr sets main no-such-thread   # the sets
 * java -cp "/tmp/cpsets:$CP" CpSets recording.jfr threads main              # the Thread pool only
 * java -cp "/tmp/cpsets:$CP" CpSets recording.jfr count                      # countEvents, for scale
 * java -Ddump=DIR ...                    # also writes each chunk's sorted strings to DIR
 * </pre>
 */
public class CpSets {
  record Chunk(int order, long size, long entries, int strings, long stringBytes,
      int threadNames, long threadNameBytes, Set<String> threads) {}

  public static void main(String[] a) throws Exception {
    Path file = Path.of(a[0]);
    String mode = a[1];
    long t0 = System.nanoTime();
    if (mode.equals("count")) {
      try (UntypedJafarParser p = ParsingContext.create().newUntypedParser(file)) {
        long n = p.countEvents().values().stream().mapToLong(Long::longValue).sum();
        System.out.printf("count events=%d seconds=%.2f%n", n, (System.nanoTime() - t0) / 1e9);
      }
      return;
    }
    boolean onlyThreads = mode.equals("threads");
    Map<Integer, Chunk> chunks = new ConcurrentSkipListMap<>();
    try (StreamingChunkParser parser = new StreamingChunkParser(new UntypedParserContextFactory())) {
      parser.parse(file, new ChunkParserListener() {
        public boolean onChunkStart(ParserContext c, int i, ChunkHeader h) {
          c.put(GenericValueReader.class, new GenericValueReader(new MapValueBuilder(c)));
          c.put(ChunkHeader.class, h);
          return true;
        }
        public boolean onCheckpoint(ParserContext c, CheckpointEvent e) {
          return e.nextOffsetDelta != 0;
        }
        public boolean onChunkEnd(ParserContext c, int i, boolean skipped) {
          Set<String> strings = new HashSet<>();
          Set<String> threads = new HashSet<>();
          long entries = 0;
          Iterator<? extends ConstantPool> pools = c.getConstantPools().pools().iterator();
          while (pools.hasNext()) {
            ConstantPool cp = pools.next();
            boolean thread = cp.getType().getName().equals("java.lang.Thread");
            if (onlyThreads && !thread) {
              continue;
            }
            cp.ensureIndexed();
            Iterator<Long> ids = cp.ids();
            while (ids.hasNext()) {
              Object v = cp.get(ids.next());
              entries++;
              collect(v, strings, 0);
              if (thread && v instanceof Map<?, ?> m && m.get("javaName") instanceof String s) {
                threads.add(s);
              }
            }
          }
          if (System.getProperty("dump") != null) {
            try {
              java.nio.file.Files.write(Path.of(System.getProperty("dump"), "chunk-" + i + ".txt"),
                  new TreeSet<>(strings));
            } catch (java.io.IOException e) { throw new RuntimeException(e); }
          }
          ChunkHeader h = c.get(ChunkHeader.class);
          chunks.put(i, new Chunk(i, h.size, entries, strings.size(), bytes(strings),
              threads.size(), bytes(threads), threads));
          c.remove(GenericValueReader.class);
          return true;
        }
      });
    }
    double secs = (System.nanoTime() - t0) / 1e9;
    List<Chunk> list = new ArrayList<>(chunks.values());
    System.out.printf("%s chunks=%d seconds=%.2f%n", mode, list.size(), secs);
    summarize("entries", list, Chunk::entries);
    summarize("distinctStrings", list, c -> c.strings());
    summarize("stringBytes", list, Chunk::stringBytes);
    summarize("threadNames", list, c -> c.threadNames());
    summarize("threadNameBytes", list, Chunk::threadNameBytes);
    summarize("chunkBytes", list, Chunk::size);
    Map<String, Integer> presence = new TreeMap<>();
    for (Chunk c : list) for (String t : c.threads()) presence.merge(t, 1, Integer::sum);
    long skippable = 0, pairs = 0;
    int[] hist = new int[11];
    for (int n : presence.values()) {
      skippable += list.size() - n;
      pairs += list.size();
      hist[(int) Math.min(10, (10L * n) / list.size())]++;
    }
    System.out.printf("distinctThreadNames=%d meanSkippableFractionForAnExistingName=%.3f%n",
        presence.size(), pairs == 0 ? 0.0 : (double) skippable / pairs);
    System.out.println("names by share of chunks holding them (deciles, last = all): " + Arrays.toString(hist));
    Map<String, int[]> patterns = new TreeMap<>();
    for (Map.Entry<String, Integer> e : presence.entrySet()) {
      String pattern = e.getKey().replaceAll("[0-9]+", "#");
      int[] v = patterns.computeIfAbsent(pattern, k -> new int[2]);
      v[0]++;
      if (e.getValue() == list.size()) v[1]++;
    }
    patterns.forEach((k, v) -> System.out.printf("pattern %-40s names=%d inEveryChunk=%d%n", k, v[0], v[1]));
    for (String q : Arrays.copyOfRange(a, 2, a.length)) {
      int with = 0;
      for (Chunk c : list) if (c.threads().contains(q)) with++;
      System.out.printf("threadName %s: in %d of %d chunks (skippable %d)%n", q, with, list.size(), list.size() - with);
    }
  }

  static void collect(Object v, Set<String> out, int depth) {
    if (depth > 8) return;
    if (v instanceof String s) out.add(s);
    else if (v instanceof Map<?, ?> m) for (Object x : m.values()) collect(x, out, depth + 1);
    else if (v instanceof Collection<?> l) for (Object x : l) collect(x, out, depth + 1);
    else if (v instanceof Object[] arr) for (Object x : arr) collect(x, out, depth + 1);
  }

  static long bytes(Set<String> s) {
    long n = 0;
    for (String x : s) n += x.getBytes(StandardCharsets.UTF_8).length;
    return n;
  }

  static void summarize(String name, List<Chunk> list, java.util.function.ToLongFunction<Chunk> f) {
    long[] v = list.stream().mapToLong(f).sorted().toArray();
    long sum = Arrays.stream(v).sum();
    System.out.printf("%-16s min=%d median=%d max=%d total=%d%n", name, v[0], v[v.length / 2], v[v.length - 1], sum);
  }
}
