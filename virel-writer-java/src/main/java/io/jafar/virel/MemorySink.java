package io.jafar.virel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** A growing in-memory recording. Takes finalized and streaming chunks. */
public final class MemorySink implements VirelSink {
  private byte[] buf;
  private int size;

  MemorySink(int capacity) {
    buf = new byte[Math.max(capacity, 256)];
  }

  @Override
  public void write(byte[] b, int off, int len) {
    if (size + len > buf.length) {
      long want = Math.max((long) buf.length * 2, (long) size + len);
      if (want > Integer.MAX_VALUE - 8) {
        if ((long) size + len > Integer.MAX_VALUE - 8) {
          throw new IllegalStateException("VIREL memory sink: recording exceeds 2 GiB");
        }
        want = Integer.MAX_VALUE - 8;
      }
      buf = Arrays.copyOf(buf, (int) want);
    }
    System.arraycopy(b, off, buf, size, len);
    size += len;
  }

  @Override
  public boolean canPatch() {
    return true;
  }

  @Override
  public void patch(long offset, byte[] b, int off, int len) throws IOException {
    if (offset < 0 || offset + len > size) {
      throw new IOException("VIREL memory sink: patch outside the written bytes");
    }
    System.arraycopy(b, off, buf, (int) offset, len);
  }

  /** The number of bytes written. */
  public int size() {
    return size;
  }

  /** A copy of the bytes written. */
  public byte[] toByteArray() {
    return Arrays.copyOf(buf, size);
  }

  /** The bytes written, without a copy: valid until the next write. */
  public ByteBuffer asByteBuffer() {
    return ByteBuffer.wrap(buf, 0, size).slice().asReadOnlyBuffer();
  }

  /** Copies the bytes written to {@code out}. */
  public void writeTo(OutputStream out) throws IOException {
    out.write(buf, 0, size);
  }

  /** Forgets everything written, keeping the buffer. */
  public void reset() {
    size = 0;
  }
}
