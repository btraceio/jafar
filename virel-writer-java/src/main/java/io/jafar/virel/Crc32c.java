package io.jafar.virel;

import java.util.zip.Checksum;

/**
 * CRC-32C (Castagnoli, reflected polynomial 0x82F63B78), as VIREL containers use it: {@code
 * java.util.zip.CRC32C} on Java 9 and later (hardware-accelerated where the JVM intrinsifies it), a
 * slice-by-8 table implementation on Java 8.
 */
final class Crc32c implements Checksum {
  /** Slice-by-8 tables: table 0 is the bytewise table, table k advances through k more bytes. */
  private static final int[][] T = new int[8][256];

  private static final Class<?> JDK;

  static {
    for (int i = 0; i < 256; i++) {
      int c = i;
      for (int k = 0; k < 8; k++) {
        c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
      }
      T[0][i] = c;
    }
    for (int k = 1; k < 8; k++) {
      for (int i = 0; i < 256; i++) {
        int prev = T[k - 1][i];
        T[k][i] = (prev >>> 8) ^ T[0][prev & 0xff];
      }
    }
    Class<?> c;
    try {
      c = Class.forName("java.util.zip.CRC32C");
    } catch (ClassNotFoundException | LinkageError e) {
      c = null; // Java 8
    }
    JDK = c;
  }

  private int crc = ~0;

  Crc32c() {}

  /** A CRC-32C checksum: the JDK's when it has one, else this class. */
  static Checksum create() {
    if (JDK != null) {
      try {
        return (Checksum) JDK.getConstructor().newInstance();
      } catch (ReflectiveOperationException | RuntimeException e) {
        // fall back to the table implementation
      }
    }
    return new Crc32c();
  }

  /** The CRC-32C of a range, with the table implementation (tests compare it to the JDK's). */
  static int of(byte[] b, int off, int len) {
    Crc32c c = new Crc32c();
    c.update(b, off, len);
    return (int) c.getValue();
  }

  @Override
  public void update(int b) {
    crc = T[0][(crc ^ b) & 0xff] ^ (crc >>> 8);
  }

  @Override
  public void update(byte[] b, int off, int len) {
    int c = crc;
    int i = off;
    int end = off + len;
    for (; i + 8 <= end; i += 8) {
      int lo =
          ((b[i] & 0xff)
                  | (b[i + 1] & 0xff) << 8
                  | (b[i + 2] & 0xff) << 16
                  | (b[i + 3] & 0xff) << 24)
              ^ c;
      int hi =
          (b[i + 4] & 0xff)
              | (b[i + 5] & 0xff) << 8
              | (b[i + 6] & 0xff) << 16
              | (b[i + 7] & 0xff) << 24;
      c =
          T[7][lo & 0xff]
              ^ T[6][(lo >>> 8) & 0xff]
              ^ T[5][(lo >>> 16) & 0xff]
              ^ T[4][lo >>> 24]
              ^ T[3][hi & 0xff]
              ^ T[2][(hi >>> 8) & 0xff]
              ^ T[1][(hi >>> 16) & 0xff]
              ^ T[0][hi >>> 24];
    }
    for (; i < end; i++) {
      c = T[0][(c ^ b[i]) & 0xff] ^ (c >>> 8);
    }
    crc = c;
  }

  @Override
  public long getValue() {
    return ~crc & 0xFFFFFFFFL;
  }

  @Override
  public void reset() {
    crc = ~0;
  }
}
