package io.jafar.parser.index;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.Control;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import io.jafar.testsupport.JfrCorpus;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The recordings the index tests run on, and the reference an index is compared with: the same
 * per-chunk numbers computed by decoding every event, with no header handler and no index code
 * involved.
 */
final class IndexFixtures {
  private IndexFixtures() {}

  /** Every JFR fixture in the repository: the corpus, the committed recordings, the seeds. */
  static List<Path> recordings() throws IOException {
    String root = System.getProperty(JfrCorpus.REPO_ROOT_PROPERTY);
    if (root == null) {
      throw new AssertionError(JfrCorpus.REPO_ROOT_PROPERTY + " is not set; run through Gradle");
    }
    Path repo = Paths.get(root);
    List<Path> out = new ArrayList<>();
    for (JfrCorpus entry : JfrCorpus.values()) {
      out.add(entry.path());
    }
    addAll(out, repo.resolve("parser-core/src/test/resources/dd-trace-java-stripped"), "*.jfr");
    addAll(out, repo.resolve("go-parser/jfr/testdata"), "*.jfr");
    addAll(
        out,
        repo.resolve(
            "parser-core/src/test/resources/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/parseUntyped"),
        "adv-*");
    out.add(repo.resolve("pprof-shell/src/test/resources/real/ap-cpu.jfr"));
    out.add(repo.resolve("pprof-shell/src/test/resources/real/ap-wall.jfr"));
    out.add(repo.resolve("otlp-shell/src/test/resources/real/ap-cpu.jfr"));
    for (Path p : out) {
      if (!Files.isRegularFile(p)) {
        throw new AssertionError("fixture missing: " + p);
      }
    }
    return out;
  }

  private static void addAll(List<Path> out, Path dir, String glob) throws IOException {
    List<Path> found = new ArrayList<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, glob)) {
      for (Path f : files) {
        found.add(f);
      }
    }
    if (found.isEmpty()) {
      throw new AssertionError("no " + glob + " in " + dir);
    }
    found.sort(null);
    out.addAll(found);
  }

  /**
   * Whether {@code type} has a {@code long startTime} field, neither an array nor a constant-pool
   * reference: the start time an index stores. Any other shape (an {@code int}, which decodes to a
   * {@code Long} all the same) is unknown to the index, so it never skips a chunk for it.
   */
  private static boolean hasLongStartTime(MetadataClass type) {
    for (io.jafar.parser.internal_api.metadata.MetadataField field : type.getFields()) {
      if ("startTime".equals(field.getName())) {
        return field.getDimension() <= 0
            && !field.hasConstantPool()
            && field.getType() != null
            && "long".equals(field.getType().getName());
      }
    }
    return false;
  }

  /** Per chunk and type, what decoding found. */
  private static final class Acc {
    long count;
    long bytes;
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    boolean unknown;
  }

  /** What one chunk's header and metadata gave the reference listener. */
  private static final class ChunkRef {
    ChunkHeader header;
    final Map<Long, String> typeNames = new HashMap<>();
    final Map<String, Acc> types = new HashMap<>();
  }

  /**
   * The chunks of {@code recording} as an index should describe them, from a decoding parse: event
   * counts and start times from the decoded events (their {@code "startTime"} value, a {@code Long}
   * or unknown), byte totals from the chunk parser's own event sizes.
   *
   * <p>An event whose payload cannot be decoded is counted with an unknown start time.
   *
   * @throws Exception if the recording cannot be parsed; it has no reference then
   */
  static List<ChunkStats> decodedReference(Path recording) throws Exception {
    Map<Integer, ChunkRef> chunks = new ConcurrentHashMap<>();
    Map<Long, Integer> orderByChunkId = new ConcurrentHashMap<>();
    ChunkParserListener listener =
        new ChunkParserListener() {
          @Override
          public boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
            ChunkRef ref = new ChunkRef();
            ref.header = header;
            chunks.put(chunkIndex, ref);
            Control.ChunkInfo info = context.get(Control.ChunkInfo.class);
            orderByChunkId.put(info.chunkId(), chunkIndex);
            return true;
          }

          @Override
          public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
            ChunkRef ref = chunks.get(context.getChunkIndex());
            for (MetadataClass type : metadata.getClasses()) {
              ref.typeNames.put(type.getId(), type.getName());
            }
            return true;
          }

          @Override
          public boolean onEvent(
              ParserContext context,
              long typeId,
              long eventStartPos,
              long rawSize,
              long payloadSize) {
            ChunkRef ref = chunks.get(context.getChunkIndex());
            String name = ref.typeNames.get(typeId);
            if (name != null) {
              synchronized (ref) {
                ref.types.computeIfAbsent(name, k -> new Acc()).bytes += rawSize;
              }
            }
            return true;
          }
        };
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(recording).withParserListener(listener)) {
      parser.handle(
          (type, value, ctl) -> {
            int order = orderByChunkId.get(ctl.chunkInfo().chunkId());
            ChunkRef ref = chunks.get(order);
            Object startTime = value.get("startTime");
            synchronized (ref) {
              Acc acc = ref.types.computeIfAbsent(type.getName(), k -> new Acc());
              acc.count++;
              if (startTime instanceof Long && hasLongStartTime(type)) {
                long t = (Long) startTime;
                acc.min = Math.min(acc.min, t);
                acc.max = Math.max(acc.max, t);
              } else {
                acc.unknown = true;
              }
            }
          });
      // An event that cannot be decoded still counts: its header was read, its start time was
      // not (a header handler cannot read it either, since the fields before it fail too)
      parser.onDecodeError(
          failure -> {
            ChunkRef ref = chunks.get(failure.getChunkIndex());
            if (failure.getTypeName() == null) {
              return false; // a type the metadata does not declare: not an event of any type
            }
            synchronized (ref) {
              Acc acc = ref.types.computeIfAbsent(failure.getTypeName(), k -> new Acc());
              acc.count++;
              acc.unknown = true;
            }
            return true;
          });
      parser.run();
    }
    List<ChunkStats> out = new ArrayList<>();
    for (Map.Entry<Integer, ChunkRef> e : new TreeMap<>(chunks).entrySet()) {
      ChunkRef ref = e.getValue();
      List<String> names = new ArrayList<>();
      for (Map.Entry<String, Acc> t : ref.types.entrySet()) {
        if (t.getValue().count > 0) {
          names.add(t.getKey());
        }
      }
      int n = names.size();
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      for (int i = 0; i < n; i++) {
        Acc acc = ref.types.get(names.get(i));
        counts[i] = acc.count;
        bytes[i] = acc.bytes;
        boolean unknown = acc.unknown || acc.min > acc.max;
        mins[i] = unknown ? ChunkStats.NO_START_TIME : acc.min;
        maxs[i] = unknown ? ChunkStats.NO_START_TIME : acc.max;
      }
      ChunkHeader h = ref.header;
      out.add(
          new ChunkStats(
              e.getKey(),
              h.offset,
              h.size,
              h.startNanos,
              h.duration,
              h.startTicks,
              h.frequency,
              names.toArray(new String[0]),
              counts,
              mins,
              maxs,
              bytes));
    }
    return out;
  }
}
