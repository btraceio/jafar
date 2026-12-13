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
 * Holds {@link OtlpReader} to {@link ReferenceOtlpReader}, the reader it replaced, on every input:
 *
 * <ul>
 *   <li>what the reader accepts, the reference accepts too, and reads as equal data;
 *   <li>what the reference refuses, the reader refuses too;
 *   <li>the reader refuses with an {@link IOException} and nothing else.
 * </ul>
 *
 * <p>The reader may refuse what the reference accepts: the reference checks no length, and reads a
 * malformed file as something (see its class comment). What exactly the reader refuses is {@link
 * OtlpReaderStrictnessTest}'s subject; here it only has to stay inside the reference.
 *
 * <p>The inputs are the real async-profiler files of {@code otlp-shell} (the 4.1 one included,
 * which both refuse), two built profiles, and seeded mutations of all of them: a file cut short, a
 * span deleted, bytes overwritten or bit-flipped. The test fails if the mutations stop producing
 * inputs of either kind, since a comparison that only ever saw failures would prove nothing (R9).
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
    int[] outcomes = new int[3];
    for (byte[] input : corpus) outcomes[compare(input)]++;
    assertEquals(10, outcomes[READ], "unmutated files both readers read");
    assertEquals(1, outcomes[REFUSED], "unmutated files both refuse (async-profiler 4.1)");
    assertEquals(0, outcomes[REFUSED_BY_READER_ONLY], "unmutated files only the reader refuses");

    for (int i = 0; i < MUTATIONS; i++) {
      outcomes[compare(mutate(corpus.get(random.nextInt(corpus.size())), random))]++;
    }
    System.out.println(
        "otlp differential: read="
            + outcomes[READ]
            + " refused="
            + outcomes[REFUSED]
            + " refusedByReaderOnly="
            + outcomes[REFUSED_BY_READER_ONLY]);
    // Any of the three at zero means the mutations stopped exercising a part of the contract.
    assertTrue(outcomes[READ] > MUTATIONS / 50, "mutations both read: " + outcomes[READ]);
    assertTrue(outcomes[REFUSED] > MUTATIONS / 10, "mutations both refuse: " + outcomes[REFUSED]);
    assertTrue(
        outcomes[REFUSED_BY_READER_ONLY] > MUTATIONS / 50,
        "mutations only the reader refuses: " + outcomes[REFUSED_BY_READER_ONLY]);
  }

  private static final int READ = 0;
  private static final int REFUSED = 1;
  private static final int REFUSED_BY_READER_ONLY = 2;

  /** Returns the outcome of one input; fails the test if the contract is broken. */
  private static int compare(byte[] input) {
    Object expected = outcome(input, true);
    Object actual = outcome(input, false);
    if (actual instanceof OtlpProfile.ProfilesData a) {
      if (!(expected instanceof OtlpProfile.ProfilesData e)) {
        return fail("the reader read what the reference refuses (" + expected + "): " + hex(input));
      }
      // Both directions: the reference lists are the JDK's immutable ones, the reader's are not.
      if (!e.equals(a) || !a.equals(e) || e.hashCode() != a.hashCode()) {
        fail("different data for input " + hex(input));
      }
      assertEquals(e.toString(), a.toString(), () -> "input " + hex(input));
      return READ;
    }
    assertTrue(
        actual.toString().startsWith("java.io.IOException: "),
        () -> "the reader failed with " + actual + " on input " + hex(input));
    return expected instanceof OtlpProfile.ProfilesData ? REFUSED_BY_READER_ONLY : REFUSED;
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
