package io.jafar.otlp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.otlp.api.OtlpParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code parse(byte[])} and {@code parse(InputStream)} must read what {@code parse(Path)} reads.
 */
class OtlpParserInputsTest {
  @TempDir Path tempDir;

  private Path profile() throws IOException {
    MinimalOtlpBuilder b = new MinimalOtlpBuilder();
    b.setSampleType(b.addString("cpu"), b.addString("nanoseconds"));
    b.setDurationNanos(5_000_000_000L);
    int fn = b.addFunction(b.addString("com.example.Foo.bar"), b.addString("Foo.java"));
    int stack = b.addStack(List.of(b.addLocation(fn, 42)));
    int attr = b.addAttribute(b.addString("thread"), "main");
    b.addSample(stack, List.of(attr), List.of(1_234_567L));
    return b.write(tempDir);
  }

  private static final class Trickle extends ByteArrayInputStream {
    boolean closed;

    Trickle(byte[] bytes) {
      super(bytes);
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) {
      return super.read(b, off, Math.min(len, 3));
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  @Test
  void everyInputReadsTheSameData() throws Exception {
    Path file = profile();
    byte[] bytes = Files.readAllBytes(file);
    String expected = dump(OtlpParser.parse(file));
    assertTrue(expected.contains("com.example.Foo.bar"), expected);
    assertTrue(expected.contains("1234567"), expected);

    assertEquals(expected, dump(OtlpParser.parse(bytes)), "byte[]");
    Trickle in = new Trickle(bytes);
    assertEquals(expected, dump(OtlpParser.parse(in)), "InputStream");
    assertFalse(in.closed, "the caller's stream must stay open");
    assertEquals(-1, in.read(), "the stream is read to its end");
  }

  /** The array is the caller's: it is not changed, and the result does not depend on it later. */
  @Test
  void theArrayIsNotKeptOrChanged() throws Exception {
    byte[] bytes = Files.readAllBytes(profile());
    byte[] copy = bytes.clone();
    Object data = OtlpParser.parse(bytes);
    String before = dump(data);
    assertTrue(Arrays.equals(copy, bytes), "the array was changed");
    Arrays.fill(bytes, (byte) 0x7f);
    assertEquals(before, dump(data));
  }

  @Test
  void aCutMessageIsRejectedFromEveryInput() throws Exception {
    Path file = profile();
    byte[] bytes = Files.readAllBytes(file);
    byte[] cut = Arrays.copyOf(bytes, bytes.length - 3);
    Path cutFile = Files.write(tempDir.resolve("cut.otlp"), cut);
    IOException fromPath = assertThrows(IOException.class, () -> OtlpParser.parse(cutFile));
    IOException fromBytes = assertThrows(IOException.class, () -> OtlpParser.parse(cut));
    IOException fromStream =
        assertThrows(IOException.class, () -> OtlpParser.parse(new ByteArrayInputStream(cut)));
    assertEquals(fromPath.getMessage(), fromBytes.getMessage());
    assertEquals(fromPath.getMessage(), fromStream.getMessage());
    assertThrows(NullPointerException.class, () -> OtlpParser.parse((byte[]) null));
    assertThrows(NullPointerException.class, () -> OtlpParser.parse((InputStream) null));
  }

  /** Every component of every record, arrays and maps by content. */
  static String dump(Object value) throws ReflectiveOperationException {
    if (value == null) {
      return "null";
    }
    if (value.getClass().isRecord()) {
      StringBuilder sb = new StringBuilder(value.getClass().getSimpleName()).append('{');
      for (RecordComponent c : value.getClass().getRecordComponents()) {
        sb.append(c.getName()).append('=').append(dump(c.getAccessor().invoke(value))).append(' ');
      }
      return sb.append('}').toString();
    }
    if (value instanceof List<?> list) {
      StringBuilder sb = new StringBuilder("[");
      for (Object o : list) {
        sb.append(dump(o)).append(',');
      }
      return sb.append(']').toString();
    }
    if (value instanceof Map<?, ?> map) {
      StringBuilder sb = new StringBuilder("map{");
      for (Map.Entry<?, ?> e : new TreeMap<>(map).entrySet()) {
        sb.append(e.getKey()).append('=').append(dump(e.getValue())).append(',');
      }
      return sb.append('}').toString();
    }
    if (value.getClass().isArray()) {
      StringBuilder sb = new StringBuilder("array[");
      for (int i = 0; i < Array.getLength(value); i++) {
        sb.append(dump(Array.get(value, i))).append(',');
      }
      return sb.append(']').toString();
    }
    return value.getClass().getSimpleName() + ":" + value;
  }
}
