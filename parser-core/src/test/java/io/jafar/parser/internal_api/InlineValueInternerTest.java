package io.jafar.parser.internal_api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.impl.TypedParserContext;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InlineValueInternerTest {
  @TempDir Path dir;
  private int files;

  private RecordingStream stream(byte[] bytes) throws Exception {
    Path file = Files.write(dir.resolve("bytes" + files++ + ".bin"), bytes);
    return new RecordingStream(RecordingStreamReader.mapped(file), new TypedParserContext());
  }

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = (byte) values[i];
    }
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.write(part, 0, part.length);
    }
    return out.toByteArray();
  }

  /** Looks one element up as the generated code does; decodes a miss as {@code decoded}. */
  private static Object read(
      InlineValueInterner interner, RecordingStream s, int size, Object decoded) {
    long start = s.position();
    int slot = interner.find(s);
    if (slot >= 0) {
      assertEquals(start + size, s.position(), "a hit leaves the stream after the element");
      return interner.valueAt(slot);
    }
    assertEquals(start, s.position(), "a miss leaves the stream at the element");
    s.position(start + size);
    if (slot != InlineValueInterner.NONE) {
      interner.put(slot, decoded);
    }
    return decoded;
  }

  /**
   * Reads the element at {@code at} until it is kept, which takes two sightings, and returns the
   * kept value; the element's first reading is always the caller's own.
   */
  private static Object keep(
      InlineValueInterner interner, RecordingStream s, long at, int size, String label) {
    s.position(at);
    assertEquals(
        label + " 1", read(interner, s, size, label + " 1"), "a first sighting is not kept");
    s.position(at);
    Object kept = read(interner, s, size, label + " 2");
    assertEquals(label + " 2", kept, "the second sighting is the caller's own too");
    s.position(at);
    assertSame(kept, read(interner, s, size, label + " 3"), "the third sighting is the second");
    return kept;
  }

  @Test
  void theSameBytesAreTheSameValueAndOtherBytesAreNot() throws Exception {
    // three varints each: (1, 300, 5), (1, 300, 6), then the first again
    byte[] a = bytes(0x01, 0xac, 0x02, 0x05);
    byte[] b = bytes(0x01, 0xac, 0x02, 0x06);
    RecordingStream s = stream(concat(a, b, a, b));
    InlineValueInterner interner = new InlineValueInterner(3);
    Object first = keep(interner, s, 0, 4, "a");
    Object second = keep(interner, s, 4, 4, "b");
    s.position(8);
    assertSame(first, read(interner, s, 4, "a again"));
    assertSame(second, read(interner, s, 4, "b again"));
    assertEquals(2, interner.size());
  }

  /** A value that is seen once costs no table entry. */
  @Test
  void aValueSeenOnceIsNotKept() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < 500; i++) {
      out.write(0x80 | (i & 0x7f));
      out.write(i >> 7);
    }
    RecordingStream s = stream(out.toByteArray());
    InlineValueInterner interner = new InlineValueInterner(1);
    for (int i = 0; i < 500; i++) {
      assertEquals(InlineValueInterner.NONE, interner.find(s), "value " + i);
      s.position(2L * (i + 1));
    }
    assertEquals(0, interner.size());
  }

  /**
   * Many elements that share their first eight bytes, or their last ones: wherever two of them meet
   * in the table, every key byte has to be compared to tell them apart.
   */
  @Test
  void elementsThatShareHalfTheirBytesStayApart() throws Exception {
    int n = 3000;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < n; i++) {
      boolean sameHead = i % 2 == 0;
      // a nine-byte varint, then a two-byte one: the head is the key's first word
      for (int k = 0; k < 8; k++) {
        out.write(sameHead ? 0xff : 0x80 | ((i >> (7 * (k % 2))) & 0x7f));
      }
      out.write(0x7f);
      out.write(sameHead ? 0x80 | (i & 0x7f) : 0x81);
      out.write(sameHead ? (i >> 7) & 0x7f : 0x01);
    }
    RecordingStream s = stream(out.toByteArray());
    InlineValueInterner interner = new InlineValueInterner(2);
    Object[] kept = new Object[n];
    for (int i = 0; i < n; i++) {
      kept[i] = keep(interner, s, 11L * i, 11, "value " + i);
    }
    s.position(0);
    for (int i = 0; i < n; i++) {
      assertSame(kept[i], read(interner, s, 11, "again"), "value " + i);
    }
    assertEquals(n, interner.size());
  }

  /** The ninth byte of a varint ends it whatever its high bit says, as the stream reads it. */
  @Test
  void aNineByteVarintEndsAtItsNinthByte() throws Exception {
    byte[] nine = bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0xff);
    RecordingStream s = stream(concat(nine, bytes(0x07), nine, bytes(0x07)));
    RecordingStream check = stream(concat(nine, bytes(0x07)));
    check.readVarint();
    assertEquals(9, check.position(), "the stream's own reading of the fixture");
    InlineValueInterner interner = new InlineValueInterner(2);
    Object first = keep(interner, s, 0, 10, "first");
    s.position(10);
    assertSame(first, read(interner, s, 10, "second"));
  }

  @Test
  void anElementLongerThanTheKeyIsLeftToTheCaller() throws Exception {
    byte[] nine = bytes(0x81, 0x81, 0x81, 0x81, 0x81, 0x81, 0x81, 0x81, 0x01);
    byte[] seventeen = concat(nine, bytes(0x81, 0x81, 0x81, 0x81, 0x81, 0x81, 0x81, 0x01));
    RecordingStream s = stream(seventeen);
    InlineValueInterner interner = new InlineValueInterner(2);
    for (int sighting = 0; sighting < 3; sighting++) {
      s.position(0);
      assertEquals(InlineValueInterner.NONE, interner.find(s));
      assertEquals(0, s.position());
    }
    assertEquals(0, interner.size());
  }

  /** A miss whose element then fails to decode must not answer the next lookup of those bytes. */
  @Test
  void aMissThatIsNeverPutIsStillAMiss() throws Exception {
    RecordingStream s = stream(bytes(0x01, 0x02));
    InlineValueInterner interner = new InlineValueInterner(2);
    assertEquals(InlineValueInterner.NONE, interner.find(s), "first sighting");
    int offered = interner.find(s);
    assertTrue(offered < 0 && offered != InlineValueInterner.NONE, "second sighting");
    // nothing put: the decode failed
    int slot = interner.find(s);
    assertTrue(slot < 0 && slot != InlineValueInterner.NONE, "still a miss");
    interner.put(slot, "decoded");
    assertEquals("decoded", interner.valueAt(interner.find(s)));
    assertEquals(1, interner.size());
  }

  /** Past the first table size every value is still found, and the cap stops additions only. */
  @Test
  void growsAndThenStopsAddingAtTheCap() throws Exception {
    int n = InlineValueInterner.MAX_VALUES + 10;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < n; i++) {
      // one three-byte varint and one one-byte varint per element
      out.write(0x80 | (i & 0x7f));
      out.write(0x80 | ((i >> 7) & 0x7f));
      out.write((i >> 14) & 0x7f);
      out.write(0x01);
    }
    RecordingStream s = stream(out.toByteArray());
    InlineValueInterner interner = new InlineValueInterner(2);
    Object[] kept = new Object[InlineValueInterner.MAX_VALUES];
    for (int i = 0; i < InlineValueInterner.MAX_VALUES; i++) {
      kept[i] = keep(interner, s, 4L * i, 4, "value " + i);
    }
    assertEquals(InlineValueInterner.MAX_VALUES, interner.size());
    for (int i = InlineValueInterner.MAX_VALUES; i < n; i++) {
      for (int sighting = 0; sighting < 3; sighting++) {
        s.position(4L * i);
        assertEquals(InlineValueInterner.NONE, interner.find(s), "value " + i + " past the cap");
      }
    }
    s.position(0);
    for (int i = 0; i < InlineValueInterner.MAX_VALUES; i++) {
      assertSame(kept[i], read(interner, s, 4, "again"), "value " + i);
    }
  }
}
