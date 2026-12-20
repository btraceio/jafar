package io.jafar.parser;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Writes VIREL containers record by record for tests, including records no conforming writer
 * produces: VIREL spec section 3 (https://github.com/btraceio/virel, doc/TraceContainerFormat.md).
 * Header 32 bytes; records 56-byte headers with a static CRC-32C over bytes 0..15 and a dynamic one
 * over bytes 20..51.
 */
final class VircBuilder {
  static final int STREAM = 1;
  static final int DATA = 2;
  static final int END = 4;
  static final int STREAM_END = 1;
  static final int PAYLOAD_CRC = 2;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  VircBuilder() {
    ByteBuffer h = ByteBuffer.allocate(32);
    h.put(new byte[] {'V', 'I', 'R', 'C', '\r', '\n', 0x1A, '\n'});
    h.putShort(8, (short) 0); // major
    h.putShort(10, (short) 1); // minor
    h.putShort(12, (short) 32); // header size
    h.putInt(28, (int) crc32c(h.array(), 0, 28));
    out.write(h.array(), 0, 32);
  }

  /** A STREAM record carrying the descriptor {@code key, value, key, value, ...}. */
  VircBuilder stream(long id, String... keyValues) {
    ByteArrayOutputStream d = new ByteArrayOutputStream();
    varint(d, keyValues.length / 2);
    for (String s : keyValues) {
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      varint(d, b.length);
      d.write(b, 0, b.length);
    }
    return record(STREAM, id, 0, 0, d.toByteArray(), -1, false);
  }

  /** A CLOSED DATA record. */
  VircBuilder data(long id, long seq, boolean last, byte[] payload) {
    return record(DATA, id, seq, last ? STREAM_END : 0, payload, -1, false);
  }

  /** The END record. */
  VircBuilder end() {
    // The payload is the MANIFEST offset; 0 = no manifest (spec §3.3.1).
    return record(END, 0, 0, 0, new byte[8], -1, false);
  }

  /**
   * A record; {@code length} below 0 writes the payload's length, and {@code open} writes the OPEN
   * state (0xFF), for which no dynamic CRC is written.
   */
  VircBuilder record(
      int kind, long id, long seq, int flags, byte[] payload, long length, boolean open) {
    ByteBuffer h = ByteBuffer.allocate(56);
    h.put(new byte[] {'V', 'R', 'E', 'C'});
    h.putShort(4, (short) kind);
    h.putShort(6, (short) 56);
    h.putInt(8, (int) id);
    h.putInt(12, (int) seq);
    h.putInt(16, (int) crc32c(h.array(), 0, 16));
    h.put(20, (byte) (open ? 0xFF : 0));
    h.put(21, (byte) (flags | PAYLOAD_CRC));
    h.putLong(24, length < 0 ? payload.length : length);
    h.putInt(48, (int) crc32c(payload, 0, payload.length));
    if (!open) {
      h.putInt(52, (int) crc32c(h.array(), 20, 32));
    }
    out.write(h.array(), 0, 56);
    out.write(payload, 0, payload.length);
    return this;
  }

  /** Raw bytes, e.g. damage. */
  VircBuilder raw(byte[] b) {
    out.write(b, 0, b.length);
    return this;
  }

  byte[] bytes() {
    return out.toByteArray();
  }

  private static void varint(ByteArrayOutputStream o, long v) {
    while (v >= 0x80) {
      o.write((int) (v & 0x7F) | 0x80);
      v >>>= 7;
    }
    o.write((int) v);
  }

  private static final int[] TABLE = new int[256];

  static {
    for (int i = 0; i < 256; i++) {
      int c = i;
      for (int k = 0; k < 8; k++) {
        c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
      }
      TABLE[i] = c;
    }
  }

  static long crc32c(byte[] d, int off, int len) {
    int c = 0xFFFFFFFF;
    for (int i = off; i < off + len; i++) {
      c = TABLE[(c ^ d[i]) & 0xFF] ^ (c >>> 8);
    }
    return ~c & 0xFFFFFFFFL;
  }
}
