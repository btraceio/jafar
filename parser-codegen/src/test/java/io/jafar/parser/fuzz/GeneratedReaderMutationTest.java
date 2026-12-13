package io.jafar.parser.fuzz;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.UntypedStrategy;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Damaged recordings through the generated untyped reader, the one a parse uses whenever {@code
 * parser-codegen} is on the classpath.
 *
 * <p>{@code UntypedParserFuzzTest} lives in {@code parser-core}, whose tests run without {@code
 * parser-codegen}, so it only ever exercised the generic reader. The generated reader had its own
 * ways out of the contract ({@link EscapeOracle}: only {@code IOException} and {@code io.jafar.*}
 * may end a parse): an {@code IllegalStateException} for an event of an undeclared type, a {@code
 * NullPointerException} from the generator for metadata with a missing name or field type, and a
 * {@code NegativeArraySizeException} or {@code OutOfMemoryError} for an array length it did not
 * check. Each of the first three reached the caller wrapped in an {@code IOException}, with the
 * unchecked exception as its root cause. The generic reader refused the first, third and fourth
 * with an {@code IOException} and read past the second.
 *
 * <p>The mutations are seeded, so a failure names a seed that reproduces it.
 */
class GeneratedReaderMutationTest {
  private static final int KINDS = 5;

  private static byte[] recording;

  @TempDir Path dir;

  @BeforeAll
  static void load() throws IOException {
    try (InputStream in = GeneratedReaderMutationTest.class.getResourceAsStream("/test-jfr.jfr")) {
      recording = in.readAllBytes();
    }
  }

  /** Without this the class would pass on the generic reader and prove nothing about this one. */
  @Test
  void theGeneratedReaderIsTheOneUnderTest() throws Exception {
    Path jfr = write(recording);
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(jfr)) {
      assertTrue(((UntypedJafarParserImpl) parser).usesGeneratedReader());
    }
    assertEquals(2180, parse(jfr, UntypedStrategy.SPARSE_ACCESS));
  }

  @Test
  void mutatedRecordingsEndInTheContractedExceptionsOnly() {
    for (long seed = 0; seed < 5000; seed++) {
      byte[] mutant = mutate(recording, seed);
      try {
        EscapeOracle.check(mutant, () -> parseBothStrategies(mutant));
      } catch (AssertionError e) {
        throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
      }
    }
  }

  /** An event whose type id names no type: the root cause was {@code IllegalStateException}. */
  @Test
  void eventOfAnUndeclaredTypeIsRefusedWithAnIOException() throws Exception {
    assertRefused(7, "No metadata for event type id 934");
  }

  /** A field whose type id names no type: was {@code NullPointerException} in the generator. */
  @Test
  void fieldOfAnUndeclaredTypeIsRefusedInTheGenericReadersWords() throws Exception {
    assertRefused(857, "jdk.CPULoad.21: the field's type is not declared in the chunk metadata");
    assertRefused(
        16037, "jdk.CPULoad.eventThread: the field's type is not declared in the chunk metadata");
  }

  /** Was {@code NegativeArraySizeException} or {@code OutOfMemoryError}. */
  @Test
  void implausibleArrayLengthIsRefusedInTheGenericReadersWords() throws Exception {
    assertRefused(1702, "jdk.types.StackTrace.frames: implausible array length");
    assertRefused(15282, "jdk.types.StackTrace.frames: implausible array length");
  }

  /**
   * A name whose string index names no string: the generic reader reads every event of this
   * recording, and the generator threw {@code NullPointerException}.
   */
  @Test
  void metadataWithAMissingNameIsReadAsTheGenericReaderReadsIt() throws Exception {
    Path jfr = write(mutate(recording, 15482));
    assertEquals(2180, parse(jfr, UntypedStrategy.SPARSE_ACCESS));
    assertEquals(2180, parse(jfr, UntypedStrategy.FULL_ITERATION));
  }

  private void assertRefused(long seed, String message) throws Exception {
    Path jfr = write(mutate(recording, seed));
    for (UntypedStrategy strategy : UntypedStrategy.values()) {
      IOException e = assertThrows(IOException.class, () -> parse(jfr, strategy), "seed " + seed);
      Throwable root = e;
      while (root.getCause() != null) {
        root = root.getCause();
      }
      assertTrue(root instanceof IOException, "seed " + seed + " root cause " + root);
      assertTrue(
          String.valueOf(root.getMessage()).contains(message),
          "seed " + seed + " (" + strategy + "): " + root.getMessage());
    }
  }

  private Path write(byte[] data) throws IOException {
    Path jfr = Files.createTempFile(dir, "mutant", ".jfr");
    Files.write(jfr, data);
    return jfr;
  }

  private static void parseBothStrategies(byte[] data) throws Exception {
    Path jfr = Files.createTempFile("generated-mutant", ".jfr");
    try {
      Files.write(jfr, data);
      parse(jfr, UntypedStrategy.SPARSE_ACCESS);
      parse(jfr, UntypedStrategy.FULL_ITERATION);
    } finally {
      Files.deleteIfExists(jfr);
    }
  }

  private static long parse(Path jfr, UntypedStrategy strategy) throws Exception {
    AtomicLong events = new AtomicLong();
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(jfr, strategy)) {
      parser.handle((type, event, ctl) -> events.incrementAndGet());
      parser.run();
    }
    return events.get();
  }

  /**
   * The mutation for a seed: {@code seed % 5} picks truncate, delete a span, flip 1 to 8 bytes,
   * truncate and rewrite the chunk size, or delete a span and rewrite the chunk size. With the size
   * rewritten the chunk still frames, so the damage reaches the metadata and event decoders instead
   * of being refused at the chunk header.
   */
  static byte[] mutate(byte[] in, long seed) {
    // scrambled: java.util.Random's first outputs are correlated for adjacent seeds
    Random r = new Random(seed * 0x9E3779B97F4A7C15L + 0x1234567);
    int kind = (int) (seed % KINDS);
    int len = in.length;
    switch (kind) {
      case 0:
      case 3:
        {
          int n = kind == 3 ? 68 + r.nextInt(len - 68) : r.nextInt(len);
          byte[] out = Arrays.copyOf(in, n);
          return kind == 3 ? fixSize(out) : out;
        }
      case 1:
      case 4:
        {
          int off = kind == 4 ? 68 + r.nextInt(len - 68) : r.nextInt(len);
          int max = Math.min(1 << r.nextInt(13), len - off);
          int n = 1 + r.nextInt(max);
          byte[] out = new byte[len - n];
          System.arraycopy(in, 0, out, 0, off);
          System.arraycopy(in, off + n, out, off, len - off - n);
          return kind == 4 ? fixSize(out) : out;
        }
      default:
        {
          int k = 1 + r.nextInt(8);
          byte[] out = in.clone();
          for (int i = 0; i < k; i++) {
            int off = r.nextInt(len);
            out[off] ^= (byte) (1 + r.nextInt(255));
          }
          return out;
        }
    }
  }

  /** Rewrites the chunk's size field, header bytes 8 to 15, to the mutant's length. */
  private static byte[] fixSize(byte[] out) {
    ByteBuffer.wrap(out).putLong(8, out.length);
    return out;
  }
}
