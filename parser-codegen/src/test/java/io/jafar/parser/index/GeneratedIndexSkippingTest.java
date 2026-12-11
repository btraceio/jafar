package io.jafar.parser.index;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

/**
 * parser-core's {@link IndexSkippingTest}, every test of it, run with the generated untyped reader
 * ({@code EventStreamGenerated}): chunk skipping by a recording index on the path {@code
 * UntypedJafarParser} takes whenever parser-codegen is on the classpath.
 *
 * <p>The tests are inherited, not copied, so the two modules cannot drift apart: a test added to
 * {@code IndexSkippingTest} runs on both readers. They are in the processor-count matrix like their
 * parser-core twin (doc/agents/Gates.md).
 */
class GeneratedIndexSkippingTest extends IndexSkippingTest {

  @BeforeAll
  static void readsWithTheGeneratedReader() throws Exception {
    GeneratedReader.assertInUse();
  }

  /** Checked again per test: a test that forced the generic reader must have restored it. */
  @BeforeEach
  void stillReadsWithTheGeneratedReader() throws Exception {
    GeneratedReader.assertInUse();
  }
}
