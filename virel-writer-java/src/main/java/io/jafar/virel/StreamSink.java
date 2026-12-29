package io.jafar.virel;

import java.io.IOException;
import java.io.OutputStream;

/**
 * An output stream: append only, so streaming chunks only. A write that fails may have sent part of
 * its bytes, and nobody can tell how much, so nothing is written after it: a retry would repeat
 * them.
 */
final class StreamSink implements VirelSink {
  private final OutputStream out;
  private boolean failed;

  StreamSink(OutputStream out) {
    if (out == null) {
      throw new NullPointerException("out");
    }
    this.out = out;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    if (failed) {
      throw new IOException("VIREL stream sink: an earlier write failed, perhaps part way");
    }
    failed = true; // until the write returns
    out.write(b, off, len);
    failed = false;
  }

  @Override
  public void flush() throws IOException {
    out.flush();
  }

  @Override
  public void close() throws IOException {
    out.close();
  }
}
