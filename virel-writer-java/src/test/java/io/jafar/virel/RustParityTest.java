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
 * Demo} makes the same calls through this writer. Every file, the container included, is compared
 * byte for byte. CI checks that the fixtures are what the Rust demo writes now ({@code
 * .github/workflows/virel-writer.yml}); regenerate them after a deliberate format change in both
 * writers.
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
  @ValueSource(strings = {"fin.virl", "stream.virl", "mem.virl", "cont.virc"})
  void chunksAreByteIdentical(String name) throws Exception {
    assertArrayEquals(Files.readAllBytes(rust(name)), Files.readAllBytes(dir.resolve(name)), name);
  }

  @Test
  void containerStreamsReadTheSame() throws Exception {
    VirelContainer r = VirelContainer.read(rust("cont.virc"));
    VirelContainer j = VirelContainer.read(dir.resolve("cont.virc"));
    assertTrue(r.clean() && j.clean());
    assertArrayEquals(r.stream(1).extract(), j.stream(1).extract());
  }
}
