package io.jafar.parser.index;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import io.jafar.testsupport.JfrCorpus;

/**
 * Which untyped reader the index tests of this module run on. parser-core's index tests run without
 * parser-codegen on the classpath, so every parse there reads with the generic {@code EventStream};
 * here the same tests run with the generated {@code EventStreamGenerated}, which wraps the index's
 * chunk-skipping listener in its own. A test that silently fell back to the generic reader would
 * repeat parser-core's proof and prove nothing about this path, so each test class asserts the
 * reader before it runs.
 */
final class GeneratedReader {
  private GeneratedReader() {}

  /** Fails unless a parse started now reads with the generated reader. */
  static void assertInUse() throws Exception {
    assertFalse(
        "false".equalsIgnoreCase(System.getProperty(UntypedJafarParserImpl.GENERATED_PROPERTY)),
        "-D" + UntypedJafarParserImpl.GENERATED_PROPERTY + "=false is set");
    try (UntypedJafarParser parser =
        ParsingContext.create().newUntypedParser(JfrCorpus.TCK_TEST.path())) {
      assertTrue(
          ((UntypedJafarParserImpl) parser).usesGeneratedReader(),
          "parse would use the generic reader, which parser-core's index tests already cover");
    }
  }

  /** Runs {@code action} with the generic reader forced, restoring the reader setting after it. */
  static <T> T withGenericReader(ThrowingSupplier<T> action) throws Exception {
    String saved = System.getProperty(UntypedJafarParserImpl.GENERATED_PROPERTY);
    System.setProperty(UntypedJafarParserImpl.GENERATED_PROPERTY, "false");
    try {
      return action.get();
    } finally {
      if (saved == null) {
        System.clearProperty(UntypedJafarParserImpl.GENERATED_PROPERTY);
      } else {
        System.setProperty(UntypedJafarParserImpl.GENERATED_PROPERTY, saved);
      }
    }
  }

  interface ThrowingSupplier<T> {
    T get() throws Exception;
  }
}
