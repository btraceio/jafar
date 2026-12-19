package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ArrayType;
import io.jafar.parser.api.ComplexType;
import io.jafar.parser.api.UntypedJafarParser;
import java.io.File;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Reads VIREL native ({@code VIRL}) recordings and compares every decoded event with what the VIREL
 * reference reader decodes from the same bytes.
 *
 * <p>The fixtures in {@code virel/} were written by the VIREL reference writer ({@code
 * benchmarks/generation_writer.cpp} in https://github.com/btraceio/virel): a finalized chunk
 * ({@code fin}), a streaming chunk ({@code stream}, size 0, extent found by walking to
 * END_OF_PARTITION), two chunks ({@code multi}), a streaming chunk whose events cite pool keys
 * defined by a later state snapshot ({@code deferred}, forward pool references) and pooled stack
 * traces ({@code samples}). Each {@code .expected} file is the output of the reference reader
 * ({@code validators/tcf_reader.py}) for the fixture: one line per event with a payload, as type
 * name, raw start ticks and fields.
 */
class VirelNativeChunkTest {

  private static Path fixture(String name) throws Exception {
    return Paths.get(
        new File(VirelNativeChunkTest.class.getClassLoader().getResource("virel/" + name).toURI())
            .getAbsolutePath());
  }

  @ParameterizedTest
  @ValueSource(strings = {"fin", "stream", "multi", "deferred", "samples"})
  void decodesWhatTheReferenceReaderDecodes(String name) throws Exception {
    Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
    assertEquals(expected(name), lines(fixture(name + ".virl"), counts));
    // every chunk ends with its END_OF_PARTITION event (virel.eos, type id 8)
    assertTrue(counts.containsKey("virel.eos"), "END_OF_PARTITION events: " + counts);
  }

  /**
   * A chunk caught mid-finalization has its size written while STREAMING is still set, and its
   * other posthoc fields - here the last snapshot offset - not yet (spec §3.9.6): the snapshot is
   * found by walking the events, so pooled values still resolve as the reference reader resolves
   * them.
   */
  @Test
  void midFinalizationChunkKeepsItsPools(@TempDir Path tmp) throws Exception {
    byte[] bytes = Files.readAllBytes(fixture("samples.virl"));
    bytes[67] |= 0x04; // STREAMING, still set
    ByteBuffer.wrap(bytes).putLong(16, 0); // last snapshot offset, not written yet
    Path p = tmp.resolve("midfin.virl");
    Files.write(p, bytes);
    assertEquals(expected("samples"), lines(p, new ConcurrentHashMap<>()));
  }

  private static List<String> expected(String name) throws Exception {
    List<String> expected =
        new ArrayList<>(Files.readAllLines(fixture(name + ".expected"), StandardCharsets.UTF_8));
    Collections.sort(expected);
    return expected;
  }

  /** The events with a payload, formatted as the reference dump formats them, sorted. */
  private static List<String> lines(Path path, Map<String, AtomicLong> counts) throws Exception {
    List<String> actual = Collections.synchronizedList(new ArrayList<>());
    try (UntypedJafarParser p = UntypedJafarParser.open(path)) {
      p.handle(
          (type, value, ctl) -> {
            counts.computeIfAbsent(type.getName(), k -> new AtomicLong()).incrementAndGet();
            if (value.isEmpty()) {
              return; // the reference dump lists events with a payload only (END_OF_PARTITION)
            }
            StringBuilder sb = new StringBuilder(type.getName());
            sb.append('\t').append(value.get("startTime")).append('\t');
            boolean first = true;
            for (Map.Entry<String, Object> e : value.entrySet()) {
              if (e.getKey().equals("startTime")) {
                continue;
              }
              if (!first) {
                sb.append(' ');
              }
              first = false;
              sb.append(e.getKey()).append('=').append(format(e.getKey(), e.getValue()));
            }
            actual.add(sb.toString());
          });
      p.run();
    }
    List<String> sorted = new ArrayList<>(actual);
    Collections.sort(sorted);
    return sorted;
  }

  /** Chunk-relative native ticks convert against the chunk's start, not its start ticks. */
  @ParameterizedTest
  @ValueSource(strings = {"fin", "stream"})
  void nativeTicksAreChunkRelative(String name) throws Exception {
    byte[] bytes = Files.readAllBytes(fixture(name + ".virl"));
    ByteBuffer header = ByteBuffer.wrap(bytes); // big-endian
    long startNanos = header.getLong(32);
    long startTicks = header.getLong(48);
    long frequency = header.getLong(56);
    assertTrue(startTicks != 0, "the fixture must have non-zero start ticks to tell the two apart");
    List<long[]> seen = Collections.synchronizedList(new ArrayList<>());
    try (UntypedJafarParser p = UntypedJafarParser.open(fixture(name + ".virl"))) {
      p.handle(
          (type, value, ctl) -> {
            Object t = value.get("startTime");
            if (t instanceof Long) {
              long ticks = (Long) t;
              seen.add(new long[] {ticks, ctl.chunkInfo().asEpochNanos(ticks)});
            }
          });
      p.run();
    }
    assertTrue(!seen.isEmpty());
    for (long[] s : seen) {
      long want = startNanos + Math.round(s[0] * (1_000_000_000d / frequency));
      assertEquals(want, s[1], "ticks " + s[0]);
    }
  }

  private static Object unwrap(Object v) {
    if (v instanceof ComplexType) {
      return ((ComplexType) v).getValue();
    }
    if (v instanceof ArrayType) {
      return ((ArrayType) v).getArray();
    }
    return v;
  }

  private static String format(String field, Object raw) {
    Object v = unwrap(raw);
    if (field.equals("stackTrace") && v instanceof Map) {
      Object frames = unwrap(((Map<?, ?>) v).get("frames"));
      StringBuilder sb = new StringBuilder("[");
      int n = frames instanceof List ? ((List<?>) frames).size() : Array.getLength(frames);
      for (int i = 0; i < n; i++) {
        Object f = frames instanceof List ? ((List<?>) frames).get(i) : Array.get(frames, i);
        Map<?, ?> frame = (Map<?, ?>) unwrap(f);
        Map<?, ?> method = (Map<?, ?>) unwrap(frame.get("method"));
        if (i > 0) {
          sb.append(',');
        }
        sb.append(method.get("name")).append('@').append(frame.get("bci"));
      }
      return sb.append(']').toString();
    }
    return String.valueOf(v);
  }
}
