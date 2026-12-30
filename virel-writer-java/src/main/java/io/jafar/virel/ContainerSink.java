package io.jafar.virel;

import java.io.IOException;
import java.util.Arrays;
import java.util.zip.Checksum;

/**
 * Frames everything written to it as one stream of a VIREL container ({@code .virc}, spec section
 * 3).
 *
 * <p>It writes the 32-byte container header and a STREAM record with the stream's descriptor on
 * creation, then a DATA record per {@link #write}. A {@link VirelWriter} hands a chunk that fits
 * its buffer over in one write, so it becomes one DATA record (spec 3.4.3: "one chunk" per record);
 * a larger chunk is split at event boundaries. The record that starts a chunk is marked RESYNC, and
 * records carry the chunk's start time and, on its last record, its end time, when the writer knows
 * them. {@link #finish()} (or {@link #close()}) writes an empty DATA record with STREAM_END, a
 * MANIFEST (one stream, no record index) and the END record naming it. Every record is CLOSED,
 * written to the inner sink in one write, and carries its payload CRC-32C; a container cut short
 * keeps every record before the cut. The bytes are those the Rust writer ({@code virel-writer/})
 * writes for the same chunks, where a chunk fits half the writer's buffer; larger ones may be split
 * at other events.
 *
 * <p>A container is append only: it takes streaming chunks only ({@link #canPatch()} is false).
 */
public final class ContainerSink implements VirelSink {
  private static final byte[] SIGNATURE = {'V', 'I', 'R', 'C', '\r', '\n', 0x1a, '\n'};
  private static final int CONTAINER_HEADER = 32;
  private static final int RECORD_HEADER = 56;
  private static final int KIND_STREAM = 1;
  private static final int KIND_DATA = 2;
  private static final int KIND_MANIFEST = 3;
  private static final int KIND_END = 4;
  private static final int F_STREAM_END = 1;
  private static final int F_PAYLOAD_CRC = 2;
  private static final int F_RESYNC = 8;

  private final VirelSink inner;
  private final int streamId;
  private final Checksum crc = Crc32c.create();

  /** The record being written: header, then payload; one write to {@link #inner}. */
  private byte[] scratch = new byte[RECORD_HEADER + 1024];

  private int sequence;
  private boolean finished;
  private boolean streamEnded; // the STREAM_END record is written; MANIFEST and END may not be
  private long offset; // container-relative offset of the next record
  private long payloadBytes;
  private boolean resync;
  private long recordStart;
  private long recordEnd;
  private long streamStart;
  private long streamEnd;
  private boolean timesKnown = true;

  /**
   * Writes the container header and the STREAM record to {@code inner}. If that fails, {@code
   * inner} is closed.
   */
  public ContainerSink(VirelSink inner, ContainerOptions options) throws IOException {
    if (inner == null || options == null) {
      throw new NullPointerException(inner == null ? "inner" : "options");
    }
    this.inner = inner;
    this.streamId = options.streamId;
    boolean ok = false;
    try {
      // descriptor: count, then (varint length, key, varint length, value)*
      byte[] format = Bytes.utf8(options.format);
      byte[] label = options.label == null ? null : Bytes.utf8(options.label);
      int max = 9 + 9 + 6 + 9 + format.length + (label == null ? 0 : 9 + 5 + 9 + label.length);
      byte[] d = new byte[CONTAINER_HEADER + RECORD_HEADER + max];
      int p = CONTAINER_HEADER + RECORD_HEADER;
      p = Bytes.putVarint(d, p, label == null ? 1 : 2);
      p = string(d, p, Bytes.utf8("format"));
      p = string(d, p, format);
      if (label != null) {
        p = string(d, p, Bytes.utf8("label"));
        p = string(d, p, label);
      }
      int len = p - CONTAINER_HEADER - RECORD_HEADER;
      System.arraycopy(SIGNATURE, 0, d, 0, SIGNATURE.length);
      // major 0, minor 0 at 8..12
      Bytes.putShort(d, 12, CONTAINER_HEADER);
      Bytes.putLong(d, 16, options.containerId);
      Bytes.putInt(d, 28, crc(d, 0, 28));
      header(d, CONTAINER_HEADER, KIND_STREAM, options.streamId, 0, 0, len, 0, 0);
      inner.write(d, 0, p); // the container header and the STREAM record, as one write
      offset = p;
      ok = true;
    } finally {
      if (!ok) {
        inner.close();
      }
    }
  }

  private static int string(byte[] d, int p, byte[] s) {
    p = Bytes.putVarint(d, p, s.length);
    System.arraycopy(s, 0, d, p, s.length);
    return p + s.length;
  }

  private int crc(byte[] b, int off, int len) {
    crc.reset();
    crc.update(b, off, len);
    return (int) crc.getValue();
  }

  /**
   * A CLOSED record header at {@code at}, before its {@code len}-byte payload (spec 3.3): static
   * part with its CRC, dynamic part with its CRC.
   */
  private void header(
      byte[] h, int at, int kind, int stream, int seq, int flags, int len, long t0, long t1) {
    h[at] = 'V';
    h[at + 1] = 'R';
    h[at + 2] = 'E';
    h[at + 3] = 'C';
    Bytes.putShort(h, at + 4, kind);
    Bytes.putShort(h, at + 6, RECORD_HEADER);
    Bytes.putInt(h, at + 8, stream);
    Bytes.putInt(h, at + 12, seq);
    Bytes.putInt(h, at + 16, crc(h, at, 16));
    h[at + 20] = 0; // state CLOSED
    h[at + 21] = (byte) (flags | F_PAYLOAD_CRC);
    h[at + 22] = 0;
    h[at + 23] = 0;
    Bytes.putLong(h, at + 24, len);
    Bytes.putLong(h, at + 32, t0); // 0 = unknown
    Bytes.putLong(h, at + 40, t1);
    Bytes.putInt(h, at + 48, crc(h, at + RECORD_HEADER, len));
    Bytes.putInt(h, at + 52, crc(h, at + 20, 32));
  }

  private void data(byte[] b, int off, int len, int flags) throws IOException {
    if (streamEnded) {
      throw new IllegalStateException("VIREL container: stream already finished");
    }
    if (sequence == -1) {
      throw new IllegalStateException("VIREL container: record sequence exhausted");
    }
    boolean first = resync && len > 0;
    if (first) {
      flags |= F_RESYNC;
    }
    long t0 = len > 0 ? recordStart : 0;
    long t1 = len > 0 ? recordEnd : 0;
    if (scratch.length < RECORD_HEADER + len) {
      scratch = Arrays.copyOf(scratch, RECORD_HEADER + len);
    }
    System.arraycopy(b, off, scratch, RECORD_HEADER, len);
    header(scratch, 0, KIND_DATA, streamId, sequence, flags, len, t0, t1);
    inner.write(scratch, 0, RECORD_HEADER + len);
    if (first) {
      resync = false; // only once written: a retried record keeps it
    }
    sequence++;
    offset += RECORD_HEADER + len;
    payloadBytes += len;
    if (t1 != 0) {
      recordEnd = 0; // the chunk ended with this record
    }
  }

  /** A chunk starts: its first record is marked RESYNC and records carry its start time. */
  void chunkStart(long startNanos) {
    resync = true;
    recordStart = startNanos;
    recordEnd = 0;
    if (startNanos == 0) {
      timesKnown = false;
    } else if (streamStart == 0 || startNanos < streamStart) {
      streamStart = startNanos;
    }
  }

  /** The chunk ends with the next record, which carries its end time (0: unknown). */
  void chunkEnd(long endNanos) {
    recordEnd = endNanos;
    if (endNanos == 0) {
      timesKnown = false;
    } else if (endNanos > streamEnd) {
      streamEnd = endNanos;
    }
  }

  /** Writes one DATA record holding these bytes (none for an empty write). */
  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    Bytes.checkRange(b, off, len);
    if (len > 0) {
      data(b, off, len, 0);
    }
  }

  @Override
  public void flush() throws IOException {
    inner.flush();
  }

  /**
   * Ends the stream (an empty DATA record with STREAM_END) and the container (a MANIFEST, then the
   * END record naming it). Nothing may be written afterwards. Repeated calls do nothing once it
   * succeeded; after a failure they write what is missing.
   */
  public void finish() throws IOException {
    if (finished) {
      return;
    }
    if (!streamEnded) {
      data(scratch, 0, 0, F_STREAM_END);
      streamEnded = true;
    }
    // manifest (spec 3.5): one stream, no record index
    long t0 = timesKnown ? streamStart : 0;
    long t1 = timesKnown ? streamEnd : 0;
    byte[] m = new byte[RECORD_HEADER + 10 * 9 + RECORD_HEADER + 8];
    int p = RECORD_HEADER;
    long[] fields = {
      1, // version
      1, // stream count
      streamId & 0xFFFFFFFFL,
      CONTAINER_HEADER, // the stream's STREAM record
      sequence & 0xFFFFFFFFL, // DATA records, the STREAM_END one included
      payloadBytes,
      t0,
      t1,
      1, // ENDED
      0 // no record index
    };
    for (long v : fields) {
      p = Bytes.putVarint(m, p, v);
    }
    int n = p - RECORD_HEADER;
    header(m, 0, KIND_MANIFEST, 0, 0, 0, n, 0, 0);
    Bytes.putLong(m, p + RECORD_HEADER, offset); // END payload: the manifest's offset
    header(m, p, KIND_END, 0, 0, 0, 8, 0, 0);
    inner.write(m, 0, p + RECORD_HEADER + 8);
    offset += p + RECORD_HEADER + 8;
    finished = true;
    inner.flush();
  }

  /**
   * {@link #finish()}, then closes the inner sink (also when finishing fails). The first failure is
   * thrown, a later one added to it as suppressed.
   */
  @Override
  public void close() throws IOException {
    try {
      finish();
    } catch (IOException | RuntimeException | Error e) {
      try {
        inner.close();
      } catch (IOException | RuntimeException | Error s) {
        e.addSuppressed(s);
      }
      throw e;
    }
    inner.close();
  }
}
