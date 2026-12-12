package io.jafar.parser.index;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

/**
 * parser-core's {@link RecordingIndexTest}, every test of it, run with the generated untyped reader
 * ({@code EventStreamGenerated}): {@code buildIndex()} on every recording equals a decoded scan,
 * counts equal {@code countEvents()}, the index does not depend on the thread count, a skipped
 * chunk or an aborted parse gives no index, and the codec round-trips and refuses damaged input.
 *
 * <p>The tests are inherited, not copied, so the two modules cannot drift apart.
 */
class GeneratedRecordingIndexTest extends RecordingIndexTest {

  @BeforeAll
  static void readsWithTheGeneratedReader() throws Exception {
    GeneratedReader.assertInUse();
  }

  @BeforeEach
  void stillReadsWithTheGeneratedReader() throws Exception {
    GeneratedReader.assertInUse();
  }
}
