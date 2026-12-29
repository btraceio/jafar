package io.jafar.virel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * A growing in-memory recording. Takes finalized and streaming chunks.
 *
 * <p>{@link #reset()} forgets the bytes held but not their count: offsets go on counting from the
 * first byte ever written, so a writer can go on, and a patch into forgotten bytes fails. Reset
 * between chunks.
 */
public final class MemorySink implements VirelSink {
  private byte[] buf;
  private int size;

  /** Bytes written before the last {@link #reset()}: the sink offset of {@code buf[0]}. */
  private long base;

  MemorySink(int capacity) {
    if (capacity < 0) {
      throw new IllegalArgumentException("VIREL memory sink: negative capacity");
    }
    buf = new byte[Math.max(capacity, 256)];
  }

  @Override
  public void write(byte[] b, int off, int len) {
    Bytes.checkRange(b, off, len);
    if (len > buf.length - size) {
      long need = (long) size + len;
      if (need > Integer.MAX_VALUE - 8) {
        throw new IllegalStateException("VIREL memory sink: recording exceeds 2 GiB");
      }
      // 1.5x: the copy briefly holds the old and the new array
      long want = Math.min(Math.max(buf.length + (buf.length >> 1), need), Integer.MAX_VALUE - 8);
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
    Bytes.checkRange(b, off, len);
    long at = offset - base;
    if (at < 0 || at + len > size) {
      throw new IOException("VIREL memory sink: patch outside the bytes held");
    }
    System.arraycopy(b, off, buf, (int) at, len);
  }

  /** Whether the byte at {@code offset} is still held (not forgotten by {@link #reset()}). */
  boolean holds(long offset) {
    return offset >= base && offset < base + size;
  }

  /** The number of bytes held (written since the last {@link #reset()}). */
  public int size() {
    return size;
  }

  /** A copy of the bytes held. */
  public byte[] toByteArray() {
    return Arrays.copyOf(buf, size);
  }

  /** The bytes held, without a copy: valid until the next write. */
  public ByteBuffer asByteBuffer() {
    return ByteBuffer.wrap(buf, 0, size).slice().asReadOnlyBuffer();
  }

  /** Copies the bytes held to {@code out}. */
  public void writeTo(OutputStream out) throws IOException {
    out.write(buf, 0, size);
  }

  /** Forgets the bytes held, keeping the buffer; offsets go on counting. */
  public void reset() {
    base += size;
    size = 0;
  }
}
