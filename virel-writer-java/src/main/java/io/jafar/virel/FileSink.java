package io.jafar.virel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** A file channel: sequential writes from its position at creation, positional patches. */
final class FileSink implements VirelSink {
  private final FileChannel channel;
  private final long base;
  private final boolean owned;

  /** Part of a failed write is in the file and the channel is past it: nothing may follow. */
  private boolean torn;

  FileSink(FileChannel channel, boolean owned) throws IOException {
    this.channel = channel;
    this.base = channel.position();
    this.owned = owned;
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    if (torn) {
      throw new IOException("VIREL file sink: an earlier write failed and left part of its bytes");
    }
    ByteBuffer bb = ByteBuffer.wrap(b, off, len);
    long start = channel.position();
    try {
      while (bb.hasRemaining()) {
        channel.write(bb);
      }
    } catch (IOException | RuntimeException | Error e) {
      // back to where the write began, so that a retry overwrites what a full disk let through
      try {
        channel.position(start);
      } catch (IOException | RuntimeException s) {
        torn = true;
        e.addSuppressed(s);
      }
      throw e;
    }
  }

  @Override
  public boolean canPatch() {
    return true;
  }

  @Override
  public void patch(long offset, byte[] b, int off, int len) throws IOException {
    ByteBuffer bb = ByteBuffer.wrap(b, off, len);
    long at = base + offset;
    while (bb.hasRemaining()) {
      at += channel.write(bb, at);
    }
  }

  @Override
  public void close() throws IOException {
    if (owned) {
      channel.close();
    }
  }
}
