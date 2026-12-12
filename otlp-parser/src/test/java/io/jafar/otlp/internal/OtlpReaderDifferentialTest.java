package io.jafar.otlp.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.jafar.otlp.MinimalOtlpBuilder;
import io.jafar.otlp.api.OtlpProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds {@link OtlpReader} equal to {@link ReferenceOtlpReader}, the reader it replaced: on every
 * input both return equal data, or both fail with the same exception class and the same message.
 *
 * <p>The inputs are the real async-profiler files of {@code otlp-shell} (the 4.1 one included,
 * which both refuse), two built profiles, and seeded mutations of all of them: a file cut short, a
 * span deleted, bytes overwritten or bit-flipped. Roughly a third of the mutations still parse, so
 * both the values and the failures are compared in numbers; the test fails if either side of that
 * goes missing, since a comparison that only ever saw failures would prove nothing (R9).
 */
class OtlpReaderDifferentialTest {

  private static final int MUTATIONS = 20_000;

  @TempDir static Path tempDir;

  private static final List<byte[]> corpus = new ArrayList<>();

  @BeforeAll
  static void loadCorpus() throws IOException {
    Path real = Path.of(System.getProperty("jafar.otlp.real"));
    try (Stream<Path> files = Files.list(real)) {
      for (Path file : files.filter(p -> p.toString().endsWith(".otlp")).sorted().toList()) {
        corpus.add(Files.readAllBytes(file));
      }
    }
    assertEquals(9, corpus.size(), "real OTLP fixtures in " + real);

    MinimalOtlpBuilder basic = new MinimalOtlpBuilder();
    basic.setSampleType(basic.addString("cpu"), basic.addString("nanoseconds"));
    basic.setDurationNanos(5_000_000_000L);
    int fn = basic.addFunction(basic.addString("com.example.Foo.bar"), basic.addString("Foo.java"));
    int stack = basic.addStack(List.of(basic.addLocation(fn, 42)));
    int attr = basic.addAttribute(basic.addString("thread"), "main");
    basic.addSample(stack, List.of(attr), List.of(1_234_567L));
    corpus.add(Files.readAllBytes(basic.write(tempDir)));

    // Lists longer than the reader's initial scratch arrays, and numbers of every varint length.
    MinimalOtlpBuilder wide = new MinimalOtlpBuilder();
    wide.setSampleType(wide.addString("wall"), wide.addString("count"));
    List<Integer> locations = new ArrayList<>();
    List<Integer> attrs = new ArrayList<>();
    List<Long> values = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      int f = wide.addFunction(wide.addString("fn" + i), wide.addString("File" + i + ".java"));
      locations.add(wide.addLocation(f, i));
      attrs.add(wide.addAttribute(wide.addString("key" + i), "value" + i));
      values.add(i == 0 ? -1L : 1L << (i % 63));
    }
    wide.addSample(wide.addStack(locations), attrs, values);
    wide.addSample(
        wide.addStack(locations.subList(0, 2)), attrs.subList(0, 2), values.subList(0, 2));
    corpus.add(Files.readAllBytes(wide.write(tempDir)));
  }

  @Test
  void readsEveryInputAsTheReferenceReaderDoes() {
    Random random = new Random(42);
    int bothRead = 0;
    int bothFailed = 0;
    for (byte[] input : corpus) {
      if (compare(input)) bothRead++;
      else bothFailed++;
    }
    assertEquals(10, bothRead, "unmutated files both readers read");
    assertEquals(1, bothFailed, "unmutated files both readers refuse (async-profiler 4.1)");

    for (int i = 0; i < MUTATIONS; i++) {
      byte[] input = mutate(corpus.get(random.nextInt(corpus.size())), random);
      if (compare(input)) bothRead++;
      else bothFailed++;
    }
    // Seen with this seed: about a third read and two thirds failed. Either side at zero means the
    // mutations stopped exercising half of the contract.
    assertTrue(bothRead > MUTATIONS / 10, "mutations that still parse: " + bothRead);
    assertTrue(bothFailed > MUTATIONS / 10, "mutations that fail: " + bothFailed);
  }

  /** Returns whether both readers read the input; fails the test on any difference. */
  private static boolean compare(byte[] input) {
    Object expected = outcome(input, true);
    Object actual = outcome(input, false);
    if (expected instanceof OtlpProfile.ProfilesData e
        && actual instanceof OtlpProfile.ProfilesData a) {
      // Both directions: the reference lists are the JDK's immutable ones, the reader's are not.
      if (!e.equals(a) || !a.equals(e) || e.hashCode() != a.hashCode()) {
        fail("different data for input " + hex(input));
      }
      assertEquals(e.toString(), a.toString(), () -> "input " + hex(input));
      return true;
    }
    assertEquals(expected, actual, () -> "input " + hex(input));
    return false;
  }

  /** The parsed data, or the failure as {@code class: message}. */
  private static Object outcome(byte[] input, boolean reference) {
    try {
      return reference ? ReferenceOtlpReader.parse(input) : OtlpReader.parse(input);
    } catch (IOException | RuntimeException e) {
      return e.getClass().getName() + ": " + e.getMessage();
    }
  }

  private static byte[] mutate(byte[] original, Random random) {
    byte[] b = original.clone();
    switch (random.nextInt(6)) {
      case 0 -> b = Arrays.copyOf(b, random.nextInt(b.length)); // cut short
      case 1 -> { // a span deleted
        int from = random.nextInt(b.length);
        int len = random.nextInt(Math.min(64, b.length - from) + 1);
        byte[] cut = new byte[b.length - len];
        System.arraycopy(b, 0, cut, 0, from);
        System.arraycopy(b, from + len, cut, from, b.length - from - len);
        b = cut;
      }
      default -> { // one to eight bytes changed
        int changes = 1 + random.nextInt(8);
        for (int c = 0; c < changes; c++) {
          int at = random.nextInt(b.length);
          switch (random.nextInt(4)) {
            case 0 -> b[at] = (byte) random.nextInt(256);
            case 1 -> b[at] ^= (byte) (1 << random.nextInt(8));
            case 2 -> b[at] = (byte) 0xFF; // a varint that goes on, a huge length
            default -> b[at] = (byte) random.nextInt(8); // a tag of field 0 with any wire type
          }
        }
      }
    }
    return b;
  }

  private static String hex(byte[] input) {
    String hex = HexFormat.of().formatHex(input);
    return input.length + " bytes: " + (hex.length() > 4000 ? hex.substring(0, 4000) + "…" : hex);
  }
}
