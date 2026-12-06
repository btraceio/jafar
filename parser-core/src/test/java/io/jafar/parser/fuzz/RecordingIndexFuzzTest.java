package io.jafar.parser.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import io.jafar.parser.api.RecordingIndex;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Jazzer fuzz target for the recording index reader ({@link RecordingIndex#read}), which parses
 * files anyone with write access to an index location can make up (doc/plans/jfr-sidecar-index.md,
 * section 11).
 *
 * <p>Regression mode, as for {@link UntypedParserFuzzTest}: {@code :parser-core:test} replays the
 * files committed under {@code src/test/resources/io/jafar/parser/fuzz/
 * RecordingIndexFuzzTestInputs/readIndex/} (indexes of two corpus recordings and damaged copies of
 * them) plus the empty input. {@code JAZZER_FUZZ=1} turns it into a coverage-guided session; the
 * nightly workflow loops over the targets, this one included.
 *
 * <p>The oracle is {@link EscapeOracle}'s: only an {@code IOException} (the reader's refusal) or an
 * {@code io.jafar.*} exception may escape, never an {@code Error} (an {@code OutOfMemoryError} from
 * a length the reader trusted, or the {@code AssertionError} below) and never a hang. An input the
 * reader accepts must also write back to the same bytes: an index that reads as one thing and
 * writes as another was not checked as thoroughly as it was parsed.
 */
public class RecordingIndexFuzzTest {

  @FuzzTest
  void readIndex(byte[] data) {
    EscapeOracle.check(
        data,
        () -> {
          RecordingIndex index = RecordingIndex.read(new ByteArrayInputStream(data));
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          index.write(out);
          if (!Arrays.equals(data, out.toByteArray())) {
            throw new AssertionError(
                "an accepted index does not write back to its own bytes: " + index);
          }
        });
  }
}
