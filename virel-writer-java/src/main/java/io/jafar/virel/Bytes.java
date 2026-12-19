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

  /**
   * The length of {@code s} in UTF-8, with every unpaired surrogate counted as U+FFFD (3 bytes), as
   * {@link #putUtf8} writes it.
   */
  static long utf8Length(String s) {
    int n = s.length();
    long len = n;
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (c >= 0x80) {
        if (c < 0x800) {
          len += 1;
        } else if (Character.isHighSurrogate(c)
            && i + 1 < n
            && Character.isLowSurrogate(s.charAt(i + 1))) {
          len += 2; // 4 bytes for the pair's 2 chars
          i++;
        } else {
          len += 2; // a BMP character, or an unpaired surrogate as U+FFFD
        }
      }
    }
    return len;
  }

  /**
   * Writes {@code s} as UTF-8 at {@code at} ({@link #utf8Length} bytes free), an unpaired surrogate
   * as U+FFFD. Returns the position after it. Allocates nothing.
   */
  static int putUtf8(byte[] b, int at, String s) {
    int p = at;
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (c < 0x80) {
        b[p++] = (byte) c;
      } else if (c < 0x800) {
        b[p++] = (byte) (0xC0 | (c >>> 6));
        b[p++] = (byte) (0x80 | (c & 0x3F));
      } else if (Character.isSurrogate(c)) {
        if (Character.isHighSurrogate(c)
            && i + 1 < n
            && Character.isLowSurrogate(s.charAt(i + 1))) {
          int cp = Character.toCodePoint(c, s.charAt(++i));
          b[p++] = (byte) (0xF0 | (cp >>> 18));
          b[p++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
          b[p++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
          b[p++] = (byte) (0x80 | (cp & 0x3F));
        } else {
          b[p++] = (byte) 0xEF; // U+FFFD
          b[p++] = (byte) 0xBF;
          b[p++] = (byte) 0xBD;
        }
      } else {
        b[p++] = (byte) (0xE0 | (c >>> 12));
        b[p++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
        b[p++] = (byte) (0x80 | (c & 0x3F));
      }
    }
    return p;
  }

  /** {@code s} as UTF-8, unpaired surrogates as U+FFFD. */
  static byte[] utf8(String s) {
    long n = utf8Length(s);
    if (n > Integer.MAX_VALUE - 8) {
      throw new IllegalArgumentException("a string longer than 2 GiB in UTF-8");
    }
    byte[] b = new byte[(int) n];
    putUtf8(b, 0, s);
    return b;
  }

  /** Throws unless {@code off} and {@code len} name a range of {@code b}. */
  static void checkRange(byte[] b, int off, int len) {
    if (off < 0 || len < 0 || off > b.length - len) {
      throw new IndexOutOfBoundsException(
          "range [" + off + ", " + off + " + " + len + ") out of bounds for length " + b.length);
    }
  }
}
