package io.jafar.virel;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Where a {@link VirelWriter} puts its bytes.
 *
 * <p>A sink that can {@linkplain #patch patch} bytes it already wrote (a file, memory) takes
 * finalized chunks, whose header is filled in when the chunk ends. A sink that cannot (an {@link
 * OutputStream}, a socket, a {@linkplain ContainerSink container}) takes streaming chunks only:
 * their header is written once and readers find their end by walking to END_OF_PARTITION.
 *
 * <p>Offsets count from the first byte written to the sink.
 */
public interface VirelSink extends Closeable {

  /**
   * Appends {@code len} bytes of {@code b} from {@code off}, all of them or none: after an {@link
   * IOException} the writer may hand them over again, so a sink that took some must take them back
   * first or refuse every later write. A {@linkplain #file file} does the first, an {@linkplain
   * #stream output stream} the second.
   */
  void write(byte[] b, int off, int len) throws IOException;

  /** Whether {@link #patch} works: finalized chunks need it. */
  default boolean canPatch() {
    return false;
  }

  /** Overwrites bytes already written, at {@code offset} from the sink's start. */
  default void patch(long offset, byte[] b, int off, int len) throws IOException {
    throw new IOException("VIREL sink cannot patch written bytes");
  }

  /** Pushes written bytes on to the destination (an {@link OutputStream}'s {@code flush}). */
  default void flush() throws IOException {}

  @Override
  default void close() throws IOException {}

  /**
   * A new file at {@code path} (replaced if it exists). Takes finalized and streaming chunks;
   * {@link #close()} closes the file.
   */
  static VirelSink file(Path path) throws IOException {
    return new FileSink(
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING),
        true);
  }

  /**
   * An open file channel, written from its current position. Takes finalized and streaming chunks;
   * {@link #close()} leaves the channel open. Not a channel opened with {@code APPEND}: where
   * positional writes go on such a channel is system-dependent ({@link FileChannel#write(
   * java.nio.ByteBuffer, long)}), so finalized headers could land at the end of the file.
   */
  static VirelSink channel(FileChannel channel) throws IOException {
    return new FileSink(channel, false);
  }

  /**
   * An output stream (a socket, a pipe, a compressor). Takes streaming chunks only. {@link
   * #flush()} and {@link #close()} flush and close the stream.
   */
  static VirelSink stream(OutputStream out) {
    return new StreamSink(out);
  }

  /** A growing in-memory buffer (64 KiB at first). Takes finalized and streaming chunks. */
  static MemorySink memory() {
    return new MemorySink(64 * 1024);
  }

  /** A growing in-memory buffer of {@code initialCapacity} bytes at first (at least 256). */
  static MemorySink memory(int initialCapacity) {
    return new MemorySink(initialCapacity);
  }
}
