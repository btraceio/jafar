package io.jafar.virel;

/** CRC-32C (Castagnoli, reflected polynomial 0x82F63B78), as VIREL containers use it. */
final class Crc32c {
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

  private Crc32c() {}

  /** Continues a running (pre-inverted) CRC over {@code len} bytes. Start from {@code ~0}. */
  static int update(int crc, byte[] b, int off, int len) {
    int c = crc;
    for (int i = off, end = off + len; i < end; i++) {
      c = TABLE[(c ^ b[i]) & 0xff] ^ (c >>> 8);
    }
    return c;
  }

  static int of(byte[] b, int off, int len) {
    return ~update(~0, b, off, len);
  }
}
