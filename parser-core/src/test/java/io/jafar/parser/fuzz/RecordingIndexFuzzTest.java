package io.jafar.parser.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import io.jafar.parser.api.RecordingIndex;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.CRC32;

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
 *
 * <p>Two targets. {@link #readIndex} takes the input as a whole file, so almost every mutation
 * fails the CRC-32 trailer, the reader's first check: 759,106 executions in five minutes stayed at
 * 213 edges, the coverage of the seeds. {@link #readIndexBody} takes everything but the trailer and
 * appends the right CRC, so mutations reach the decoder (288 edges within minutes, and two findings
 * within 200 executions, in its first sessions). Its seeds, under {@code readIndexBody/}, are the
 * {@code readIndex/} seeds without their last four bytes, plus indexes of a three-chunk recording
 * and an async-profiler one.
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

  /** {@link #readIndex} of {@code body} with its CRC-32 trailer appended. */
  @FuzzTest
  void readIndexBody(byte[] body) {
    readIndex(withTrailer(body));
  }

  static byte[] withTrailer(byte[] body) {
    byte[] data = Arrays.copyOf(body, body.length + 4);
    CRC32 crc = new CRC32();
    crc.update(body, 0, body.length);
    int value = (int) crc.getValue();
    data[body.length] = (byte) (value >>> 24);
    data[body.length + 1] = (byte) (value >>> 16);
    data[body.length + 2] = (byte) (value >>> 8);
    data[body.length + 3] = (byte) value;
    return data;
  }
}
