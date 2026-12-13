package io.jafar.parser.internal_api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/** {@link RecordingStreamReader#wrap} reads what lies between a buffer's position and limit. */
class RecordingStreamReaderWrapTest {
  private static ByteBuffer embedded(boolean direct) {
    // 3 bytes before, 13 bytes of content (a long, an int, a byte), 2 bytes after
    ByteBuffer buffer = direct ? ByteBuffer.allocateDirect(18) : ByteBuffer.allocate(18);
    buffer.put(new byte[] {0x5A, 0x5A, 0x5A});
    buffer.putLong(0x0102030405060708L).putInt(0x0A0B0C0D).put((byte) 0x7F);
    buffer.put(new byte[] {0x5A, 0x5A});
    buffer.position(3).limit(16);
    return buffer;
  }

  @Test
  void theContentStartsAtThePositionAndEndsAtTheLimit() throws Exception {
    for (boolean direct : new boolean[] {false, true}) {
      ByteBuffer buffer = embedded(direct);
      // the content is big-endian whatever order the caller's buffer is in
      buffer.order(ByteOrder.LITTLE_ENDIAN);
      RecordingStreamReader reader = RecordingStreamReader.wrap(buffer);
      assertEquals(13, reader.length());
      assertEquals(13, reader.remaining());
      assertEquals(0, reader.position());
      assertEquals(0x0102030405060708L, reader.readLong());
      assertEquals(0x0A0B0C0D, reader.readInt());
      assertEquals(0x7F, reader.read());
      assertEquals(0, reader.remaining());

      RecordingStreamReader slice = reader.slice(8, 5);
      assertEquals(5, slice.length());
      assertEquals(0x0A0B0C0D, slice.readInt());

      reader.close();
      assertEquals(3, buffer.position(), "the caller's position");
      assertEquals(16, buffer.limit(), "the caller's limit");
      assertEquals(ByteOrder.LITTLE_ENDIAN, buffer.order(), "the caller's byte order");
    }
  }
}
