package io.jafar.virel;

/** Big-endian and varint encoding into byte arrays. */
final class Bytes {
  /** The largest value a 4-byte padded varint holds. */
  static final int PADDED_MAX = (1 << 28) - 1;

  private Bytes() {}

  static void putShort(byte[] b, int at, int v) {
    b[at] = (byte) (v >>> 8);
    b[at + 1] = (byte) v;
  }

  static void putInt(byte[] b, int at, int v) {
    b[at] = (byte) (v >>> 24);
    b[at + 1] = (byte) (v >>> 16);
    b[at + 2] = (byte) (v >>> 8);
    b[at + 3] = (byte) v;
  }

  static void putLong(byte[] b, int at, long v) {
    putInt(b, at, (int) (v >>> 32));
    putInt(b, at + 4, (int) v);
  }

  /**
   * The JFR/VIREL varint at {@code at} (9 bytes free): 7 bits per byte, low groups first, a 9th
   * byte holding the top 8 bits (spec section 4.1). Returns the position after it.
   */
  static int putVarint(byte[] b, int at, long v) {
    int p = at;
    for (int i = 0; i < 8; i++) {
      if ((v & ~0x7FL) == 0) {
        b[p] = (byte) v;
        return p + 1;
      }
      b[p++] = (byte) ((v & 0x7F) | 0x80);
      v >>>= 7;
    }
    b[p] = (byte) v;
    return p + 1;
  }

  /** {@code v} (at most {@link #PADDED_MAX}) as a 4-byte padded varint at {@code at}. */
  static void putPadded4(byte[] b, int at, int v) {
    b[at] = (byte) ((v & 0x7F) | 0x80);
    b[at + 1] = (byte) (((v >>> 7) & 0x7F) | 0x80);
    b[at + 2] = (byte) (((v >>> 14) & 0x7F) | 0x80);
    b[at + 3] = (byte) ((v >>> 21) & 0x7F);
  }
}
