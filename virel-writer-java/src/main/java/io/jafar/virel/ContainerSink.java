package io.jafar.virel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Frames everything written to it as one stream of a VIREL container ({@code .virc}, spec section
 * 3).
 *
 * <p>It writes the 32-byte container header and a STREAM record with the stream's descriptor on
 * creation, then one DATA record per {@link #write}: a {@link VirelWriter} writes once per flush,
 * so its buffer size sets the record size. {@link #finish()} (or {@link #close()}) writes an empty
 * DATA record with STREAM_END and the END record. Every record is CLOSED and carries its payload
 * CRC-32C; a container cut short keeps every record before the cut.
 *
 * <p>A container is append only: it takes streaming chunks only ({@link #canPatch()} is false).
 */
public final class ContainerSink implements VirelSink {
  private static final byte[] SIGNATURE = {'V', 'I', 'R', 'C', '\r', '\n', 0x1a, '\n'};
  private static final int CONTAINER_HEADER = 32;
  private static final int RECORD_HEADER = 56;
  private static final int KIND_STREAM = 1;
  private static final int KIND_DATA = 2;
  private static final int KIND_END = 4;
  private static final int F_STREAM_END = 1;
  private static final int F_PAYLOAD_CRC = 2;

  private final VirelSink inner;
  private final int streamId;
  private final byte[] header = new byte[RECORD_HEADER];
  private int sequence;
  private boolean finished;

  /** Writes the container header and the STREAM record to {@code inner}. */
  public ContainerSink(VirelSink inner, ContainerOptions options) throws IOException {
    this.inner = inner;
    this.streamId = options.streamId;
    byte[] h = new byte[CONTAINER_HEADER];
    System.arraycopy(SIGNATURE, 0, h, 0, SIGNATURE.length);
    // major 0, minor 0 at 8..12
    Bytes.putShort(h, 12, CONTAINER_HEADER);
    Bytes.putLong(h, 16, options.containerId);
    Bytes.putInt(h, 28, Crc32c.of(h, 0, 28));
    inner.write(h, 0, h.length);

    // descriptor: count, then (varint length, key, varint length, value)*
    VarBytes d = new VarBytes(64);
    int count = options.label == null ? 1 : 2;
    d.putVarint(count);
    d.putString("format");
    d.putString(options.format);
    if (options.label != null) {
      d.putString("label");
      d.putString(options.label);
    }
    record(KIND_STREAM, options.streamId, 0, 0, d.buf, 0, d.len);
  }

  private void record(int kind, int stream, int seq, int flags, byte[] payload, int off, int len)
      throws IOException {
    byte[] h = header;
    h[0] = 'V';
    h[1] = 'R';
    h[2] = 'E';
    h[3] = 'C';
    Bytes.putShort(h, 4, kind);
    Bytes.putShort(h, 6, RECORD_HEADER);
    Bytes.putInt(h, 8, stream);
    Bytes.putInt(h, 12, seq);
    Bytes.putInt(h, 16, Crc32c.of(h, 0, 16));
    h[20] = 0; // state CLOSED
    h[21] = (byte) (flags | F_PAYLOAD_CRC);
    h[22] = 0;
    h[23] = 0;
    Bytes.putLong(h, 24, len);
    Bytes.putLong(h, 32, 0); // t0 unknown
    Bytes.putLong(h, 40, 0); // t1 unknown
    Bytes.putInt(h, 48, Crc32c.of(payload, off, len));
    Bytes.putInt(h, 52, Crc32c.of(h, 20, 32));
    inner.write(h, 0, RECORD_HEADER);
    if (len > 0) {
      inner.write(payload, off, len);
    }
  }

  private void data(byte[] b, int off, int len, int flags) throws IOException {
    if (finished) {
      throw new IllegalStateException("VIREL container: stream already finished");
    }
    if (sequence == -1) {
      throw new IllegalStateException("VIREL container: record sequence exhausted");
    }
    record(KIND_DATA, streamId, sequence, flags, b, off, len);
    sequence++;
  }

  /** Writes one DATA record holding these bytes (none for an empty write). */
  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    if (len > 0) {
      data(b, off, len, 0);
    }
  }

  @Override
  public void flush() throws IOException {
    inner.flush();
  }

  /**
   * Ends the stream (an empty DATA record with STREAM_END) and the container (an END record without
   * a manifest). Nothing may be written afterwards. Repeated calls do nothing.
   */
  public void finish() throws IOException {
    if (finished) {
      return;
    }
    data(new byte[0], 0, 0, F_STREAM_END);
    finished = true;
    byte[] end = new byte[8]; // manifest offset: none
    record(KIND_END, 0, 0, 0, end, 0, end.length);
    inner.flush();
  }

  /** {@link #finish()}, then closes the inner sink. */
  @Override
  public void close() throws IOException {
    try {
      finish();
    } finally {
      inner.close();
    }
  }

  /** A growing byte buffer for the descriptor. */
  private static final class VarBytes {
    byte[] buf;
    int len;

    VarBytes(int cap) {
      buf = new byte[cap];
    }

    void ensure(int n) {
      if (len + n > buf.length) {
        buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
      }
    }

    void putVarint(long v) {
      ensure(9);
      len = Bytes.putVarint(buf, len, v);
    }

    void putString(String s) {
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      putVarint(b.length);
      ensure(b.length);
      System.arraycopy(b, 0, buf, len, b.length);
      len += b.length;
    }
  }
}
