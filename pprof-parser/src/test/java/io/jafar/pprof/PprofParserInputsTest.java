package io.jafar.pprof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.pprof.api.PprofParser;
import io.jafar.pprof.api.PprofProfile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code parse(byte[])} and {@code parse(InputStream)} must read what {@code parse(Path)} reads.
 */
class PprofParserInputsTest {
  @TempDir Path tempDir;

  private Path profile(long value) throws IOException {
    MinimalPprofBuilder b = new MinimalPprofBuilder();
    b.addSampleType(b.addString("cpu"), b.addString("nanoseconds"));
    long loc = b.addLocation(b.addFunction(b.addString("Foo.bar"), b.addString("Foo.java")), 7);
    b.addSample(List.of(loc), List.of(value), List.of());
    b.setDurationNanos(1000L + value);
    return b.write(tempDir);
  }

  /** A stream that hands out a few bytes per call and records whether it was closed. */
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

  private void assertAllInputsAgree(Path file, int samples) throws Exception {
    byte[] bytes = Files.readAllBytes(file);
    String expected = dump(PprofParser.parse(file));
    assertTrue(expected.contains("Foo.bar"), expected);
    assertEquals(samples, PprofParser.parse(file).samples().size());

    assertEquals(expected, dump(PprofParser.parse(bytes)), "byte[]");
    Trickle in = new Trickle(bytes);
    assertEquals(expected, dump(PprofParser.parse(in)), "InputStream");
    assertFalse(in.closed, "the caller's stream must stay open");
    assertEquals(-1, in.read(), "the stream is read to its end");
  }

  @Test
  void gzippedProfile() throws Exception {
    assertAllInputsAgree(profile(11), 1);
  }

  @Test
  void uncompressedProfile() throws Exception {
    Path raw = tempDir.resolve("raw.pprof");
    try (InputStream in = new GZIPInputStream(Files.newInputStream(profile(11)))) {
      Files.write(raw, in.readAllBytes());
    }
    assertAllInputsAgree(raw, 1);
  }

  /** Two gzip members: the buffer sized from the last member's trailer is too small for both. */
  @Test
  void concatenatedGzipMembers() throws Exception {
    ByteArrayOutputStream both = new ByteArrayOutputStream();
    both.write(Files.readAllBytes(profile(100)));
    both.write(Files.readAllBytes(profile(200)));
    Path merged = Files.write(tempDir.resolve("merged.pb.gz"), both.toByteArray());
    assertAllInputsAgree(merged, 2);
  }

  @Test
  void whatIsNotAProfileIsRejectedFromEveryInput() {
    byte[] text = "hello this is not a profile\n".getBytes();
    byte[] empty = new byte[0];
    byte[] jfr = {'F', 'L', 'R', 0, 0, 2, 0, 1};
    byte[] cutGzip = {0x1f, (byte) 0x8b, 8, 0};
    for (byte[] bytes : List.of(text, empty, jfr)) {
      IOException e = assertThrows(IOException.class, () -> PprofParser.parse(bytes));
      assertTrue(e.getMessage().contains("Not a pprof profile"), e.getMessage());
      e = assertThrows(IOException.class, () -> PprofParser.parse(new ByteArrayInputStream(bytes)));
      assertTrue(e.getMessage().contains("Not a pprof profile"), e.getMessage());
    }
    assertThrows(IOException.class, () -> PprofParser.parse(cutGzip));
    assertThrows(IOException.class, () -> PprofParser.parse(new ByteArrayInputStream(cutGzip)));
    assertThrows(NullPointerException.class, () -> PprofParser.parse((byte[]) null));
    assertThrows(NullPointerException.class, () -> PprofParser.parse((InputStream) null));
  }

  /** Every component of every record, arrays by content. */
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
    if (value.getClass().isArray()) {
      StringBuilder sb = new StringBuilder("array[");
      for (int i = 0; i < Array.getLength(value); i++) {
        sb.append(dump(Array.get(value, i))).append(',');
      }
      return sb.append(']').toString();
    }
    return value.getClass().getSimpleName() + ":" + value;
  }

  @Test
  void theDumpSeesEveryPart() throws Exception {
    PprofProfile.Profile p = PprofParser.parse(profile(11));
    String dump = dump(p);
    assertTrue(dump.contains("Long:11"), dump);
    assertTrue(dump.contains("nanoseconds"), dump);
  }
}
