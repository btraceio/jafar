package io.jafar.virel;

import java.io.IOException;
import java.io.OutputStream;

/** An output stream: append only, so streaming chunks only. */
final class StreamSink implements VirelSink {
  private final OutputStream out;

  StreamSink(OutputStream out) {
    if (out == null) {
      throw new NullPointerException("out");
    }
    this.out = out;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    out.write(b, off, len);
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
