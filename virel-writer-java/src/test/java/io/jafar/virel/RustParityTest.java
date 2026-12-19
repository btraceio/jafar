package io.jafar.virel;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.VirelContainer;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The Java and Rust writers write the same bytes for the same calls.
 *
 * <p>{@code rust-demo/} holds what {@code virel-writer/examples/demo.c} writes through the Rust
 * writer ({@code virel-writer/scripts/check.sh} leaves it in {@code target/check/out/}); {@link
 * Demo} makes the same calls through this writer. A container's record boundaries depend on when
 * each writer hands bytes over, so for {@code cont.virc} the stream the records carry is compared.
 * Regenerate the fixtures after a deliberate format change in both writers.
 */
class RustParityTest {
  @TempDir static Path dir;

  @BeforeAll
  static void writeDemo() throws Exception {
    Demo.writeAll(dir);
  }

  private static Path rust(String name) throws Exception {
    return Paths.get(
        new File(RustParityTest.class.getClassLoader().getResource("rust-demo/" + name).toURI())
            .getAbsolutePath());
  }

  @ParameterizedTest
  @ValueSource(strings = {"fin.virl", "stream.virl", "mem.virl"})
  void chunksAreByteIdentical(String name) throws Exception {
    assertArrayEquals(Files.readAllBytes(rust(name)), Files.readAllBytes(dir.resolve(name)), name);
  }

  @Test
  void containerStreamsAreByteIdentical() throws Exception {
    VirelContainer r = VirelContainer.read(rust("cont.virc"));
    VirelContainer j = VirelContainer.read(dir.resolve("cont.virc"));
    assertTrue(r.clean() && j.clean());
    assertArrayEquals(r.stream(1).extract(), j.stream(1).extract());
  }
}
