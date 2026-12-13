package io.jafar.pprof.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.pprof.MinimalPprofBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds {@link PprofReader} to {@link ReferencePprofReader}, the reader as it was before the
 * string-table pre-scan: for the same bytes both return an equal profile, or both refuse with the
 * same exception class and message, and that exception is always an {@link IOException}.
 *
 * <p>The inputs are the real profiles of {@code pprof-shell/src/test/resources/real}, one built
 * profile whose samples carry string, numeric and repeated labels (the real ones carry few), and
 * seeded mutations of all of them (a cut, a removed span, a few changed bytes). The seed is fixed,
 * so a failure names an input that fails again.
 */
class PprofReaderDifferentialTest {

  private static final int MUTATIONS = 20_000;
  private static final int FILE_MUTATIONS = 2_000;
  private static final long SEED = 42;

  @TempDir static Path tempDir;

  /** Whole files as they are on disk: gzip, and one uncompressed. */
  private static final List<byte[]> files = new ArrayList<>();

  /** The protobuf inside each file. */
  private static final List<byte[]> messages = new ArrayList<>();

  @BeforeAll
  static void loadCorpus() throws IOException {
    Path real = Path.of(System.getProperty("jafar.pprof.real"));
    try (Stream<Path> list = Files.list(real)) {
      for (Path p : list.filter(f -> f.toString().endsWith(".pb.gz")).sorted().toList()) {
        add(Files.readAllBytes(p));
      }
    }
    files.add(Files.readAllBytes(real.resolve("ap-cpu.pprof")));
    add(Files.readAllBytes(manyLabels().write(tempDir)));
    assertTrue(messages.size() >= 10, "expected the nine real profiles and the built one");
  }

  private static void add(byte[] gzip) throws IOException {
    files.add(gzip);
    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
      messages.add(in.readAllBytes());
    }
  }

  /** 600 samples with one to three labels each, and one with eleven. */
  private static MinimalPprofBuilder manyLabels() {
    MinimalPprofBuilder b = new MinimalPprofBuilder();
    b.addSampleType(b.addString("cpu"), b.addString("nanoseconds"));
    int thread = b.addString("thread");
    int request = b.addString("request");
    int bytes = b.addString("bytes");
    int[] names = new int[300];
    for (int i = 0; i < names.length; i++) {
      names[i] = b.addString("worker-" + i);
    }
    long fn = b.addFunction(b.addString("main.run"), b.addString("main.go"));
    long loc = b.addLocation(fn, 7);
    for (int i = 0; i < 600; i++) {
      List<long[]> labels = new ArrayList<>();
      labels.add(new long[] {thread, names[i % names.length], 0, 0});
      if (i % 3 != 0) {
        labels.add(new long[] {request, 0, i, bytes});
      }
      if (i % 7 == 0) {
        labels.add(new long[] {thread, names[(i * 31) % names.length], 0, 0});
      }
      b.addSample(List.of(loc, loc), List.of((long) i), labels);
    }
    List<long[]> many = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      many.add(new long[] {thread, names[i], i, i % 2 == 0 ? bytes : 0});
    }
    b.addSample(List.of(loc), List.of(1L), many);
    return b;
  }

  @Test
  void readsWhatTheReferenceReads() throws Exception {
    Random random = new Random(SEED);
    int read = 0;
    int refused = 0;
    for (byte[] message : messages) {
      assertEquals(
          outcome(() -> ReferencePprofReader.parse(message, message.length)),
          outcome(() -> PprofReader.parse(message, message.length)));
      read++;
    }
    for (int i = 0; i < MUTATIONS; i++) {
      byte[] mutated = mutate(messages.get(random.nextInt(messages.size())), random);
      String expected = outcome(() -> ReferencePprofReader.parse(mutated, mutated.length));
      String actual = outcome(() -> PprofReader.parse(mutated, mutated.length));
      assertEquals(expected, actual, "mutation " + i + " of seed " + SEED);
      assertFalse(actual.startsWith("crashed "), "not an IOException: " + actual);
      if (expected.startsWith("read ")) {
        read++;
      } else {
        refused++;
      }
    }
    System.out.println("pprof differential: read=" + read + " refused=" + refused);
    assertTrue(read > MUTATIONS / 10, "too few mutations still read: " + read);
    assertTrue(refused > MUTATIONS / 10, "too few mutations refused: " + refused);
  }

  /** Through the file entry point: gzip framing, the size hint, and the uncompressed check. */
  @Test
  void readsFilesAsTheReferenceReadsThem() throws Exception {
    Random random = new Random(SEED);
    Path file = tempDir.resolve("mutated.bin");
    int read = 0;
    int refused = 0;
    for (int i = 0; i < FILE_MUTATIONS + files.size(); i++) {
      byte[] content =
          i < files.size() ? files.get(i) : mutate(files.get(random.nextInt(files.size())), random);
      Files.write(file, content);
      String expected = outcome(() -> ReferencePprofReader.read(file));
      assertEquals(expected, outcome(() -> PprofReader.read(file)), "file " + i);
      assertFalse(expected.startsWith("crashed "), "not an IOException: " + expected);
      // The streaming path, which a file over 1 GiB takes, reads gzip the same way.
      if (content.length >= 2 && content[0] == (byte) 0x1F && content[1] == (byte) 0x8B) {
        assertEquals(expected, outcome(() -> PprofReader.read(file, 0)), "file " + i + ", stream");
      }
      if (expected.startsWith("read ")) {
        read++;
      } else {
        refused++;
      }
    }
    System.out.println("pprof file differential: read=" + read + " refused=" + refused);
    assertTrue(read >= files.size(), "the unchanged files must read: " + read);
    assertTrue(refused > FILE_MUTATIONS / 2, "too few mutated files refused: " + refused);
  }

  /**
   * The gzip trailer gives the size of the last member only, so for two members the decompression
   * buffer it sized fills before the content ends and has to grow, on both paths.
   */
  @Test
  void contentLargerThanTheSizeHintIsReadWhole() throws Exception {
    for (int first = 0; first < files.size() - 1; first++) {
      byte[] a = files.get(first);
      byte[] b = files.get((first + 1) % (files.size() - 1));
      if (a[0] != (byte) 0x1F || b[0] != (byte) 0x1F) {
        continue;
      }
      byte[] both = Arrays.copyOf(a, a.length + b.length);
      System.arraycopy(b, 0, both, a.length, b.length);
      Path file = tempDir.resolve("two-members.pb.gz");
      Files.write(file, both);
      String expected = outcome(() -> ReferencePprofReader.read(file));
      assertTrue(expected.startsWith("read "), expected);
      assertEquals(expected, outcome(() -> PprofReader.read(file)), "members " + first);
      assertEquals(expected, outcome(() -> PprofReader.read(file, 0)), "members " + first);
    }
  }

  @Test
  void uncompressedFileOverTheLimitIsRefused() throws Exception {
    Path file = tempDir.resolve("plain.pprof");
    Files.write(file, messages.get(0));
    assertEquals(
        "refused java.io.IOException: Profile exceeds 1 GiB",
        outcome(() -> PprofReader.read(file, 0)));
  }

  /** The profile with its hash and text, or the exception with its message. */
  private static String outcome(Callable<Object> parse) {
    try {
      Object profile = parse.call();
      return "read " + profile.hashCode() + " " + profile;
    } catch (IOException e) {
      return "refused " + e.getClass().getName() + ": " + e.getMessage();
    } catch (Throwable t) {
      return "crashed " + t.getClass().getName() + ": " + t.getMessage();
    }
  }

  private static byte[] mutate(byte[] bytes, Random random) {
    switch (random.nextInt(10)) {
      case 0:
        return Arrays.copyOf(bytes, random.nextInt(bytes.length + 1));
      case 1:
        int start = random.nextInt(bytes.length);
        int length = 1 + random.nextInt(Math.min(64, bytes.length - start));
        byte[] shorter = new byte[bytes.length - length];
        System.arraycopy(bytes, 0, shorter, 0, start);
        System.arraycopy(bytes, start + length, shorter, start, bytes.length - start - length);
        return shorter;
      default:
        byte[] changed = bytes.clone();
        for (int n = 1 + random.nextInt(8); n > 0; n--) {
          changed[random.nextInt(changed.length)] = (byte) random.nextInt(256);
        }
        return changed;
    }
  }
}
