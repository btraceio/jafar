package io.jafar.parser.internal_api;

import io.jafar.parser.api.ParserContext;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import io.jafar.utils.CustomByteBuffer;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Streaming, almost zero-allocation, JFR chunk parser implementation. <br>
 * This is an MVP of a chunk parser allowing to stream the JFR events efficiently. The parser
 * notifies its listeners as the data becomes available. Because of this it is possible for the
 * metadata events to come 'out-of-band' (although not very probable) and it is up to the caller to
 * deal with that eventuality. <br>
 */
public final class StreamingChunkParser implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(StreamingChunkParser.class);

  private final ExecutorService executor;

  /** The name prefix of the chunk parsing threads; each is numbered. */
  static final String WORKER_THREAD_PREFIX = "jafar-chunk-parser-";

  /** Numbers the chunk parsing threads across parsers, so that thread dumps tell them apart. */
  private static final java.util.concurrent.atomic.AtomicInteger WORKER_COUNT =
      new java.util.concurrent.atomic.AtomicInteger();

  /** How long close() waits, in all, for the chunk parsing threads to end. */
  private static final long CLOSE_TIMEOUT_MILLIS = 5_000;

  /** The part of {@link #CLOSE_TIMEOUT_MILLIS} left to tasks interrupted at its end. */
  private static final long CLOSE_INTERRUPT_RESERVE_MILLIS = 250;

  /** The pool's threads, so close() can wait for them to end. */
  private final java.util.Queue<Thread> workers =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  private boolean closed = false;
  private final ParserContextFactory contextFactory;

  /**
   * Constructs a new StreamingChunkParser with the specified context factory.
   *
   * @param contextFactory the factory for creating parser contexts
   */
  public StreamingChunkParser(ParserContextFactory contextFactory) {
    this(contextFactory, 0);
  }

  /**
   * Constructs a new StreamingChunkParser with the specified context factory and number of chunk
   * parsing threads.
   *
   * <p>Chunks are submitted in file order to a first-in-first-out queue, so with one thread they
   * are parsed, and their listener callbacks delivered, strictly one after another in file order.
   *
   * @param contextFactory the factory for creating parser contexts
   * @param parallelism the number of chunk parsing threads; {@code 0} selects the default, {@link
   *     #defaultParallelism()}
   * @throws IllegalArgumentException if {@code parallelism} is negative
   */
  public StreamingChunkParser(ParserContextFactory contextFactory, int parallelism) {
    if (parallelism < 0) {
      throw new IllegalArgumentException("parallelism must not be negative: " + parallelism);
    }
    this.contextFactory = contextFactory;
    this.executor =
        Executors.newFixedThreadPool(
            parallelism == 0 ? defaultParallelism() : parallelism,
            r -> {
              Thread t = new Thread(r, WORKER_THREAD_PREFIX + WORKER_COUNT.incrementAndGet());
              t.setDaemon(true);
              workers.add(t);
              return t;
            });
  }

  /**
   * The number of chunk parsing threads used when none is requested.
   *
   * <p>Every processor: on 4 processors, 4 threads parsed a 4.16 GB recording 1.6-1.7x faster than
   * 2 (header walk, one type decoded, every event decoded), and 6 or 8 threads were no faster than
   * 4 (doc/performance/ParserParallelism.md). Lower it with {@link
   * io.jafar.parser.api.ParsingContext#withParallelism(int)}.
   *
   * @return {@code availableProcessors}, which is at least 1
   */
  public static int defaultParallelism() {
    return Runtime.getRuntime().availableProcessors();
  }

  /**
   * Parse the given JFR recording based on a file path.<br>
   * The parser will process the recording stream and call the provided listener in this order:
   *
   * <ol>
   *   <li>listener.onRecordingStart()
   *   <li>listener.onChunkStart()
   *   <li>listener.onMetadata()
   *   <li>listener.onCheckpoint()
   *   <li>listener.onEvent()
   *   <li>listener.onChunkEnd()
   *   <li>listener.onRecordingEnd()
   * </ol>
   *
   * @param path the JFR recording path
   * @param listener the parser listener
   * @throws IOException if an I/O error occurs during parsing
   */
  public void parse(Path path, ChunkParserListener listener) throws IOException {
    if (closed) {
      throw new IOException("Parser is closed");
    }
    CompressionDetector.Format fmt = CompressionDetector.detect(path);
    if (fmt != CompressionDetector.Format.NONE) {
      throw new IOException(
          "JFR file is "
              + fmt.label
              + "-compressed and cannot be parsed directly. "
              + fmt.hint
              + " (file: "
              + path
              + ")");
    }
    try (RecordingStream stream = new RecordingStream(path, contextFactory.newContext())) {
      parse(stream, listener);
    }
  }

  /**
   * Parse a JFR recording held in memory: the bytes between the buffer's position and its limit.
   * Chunks are parsed as for a file, concurrently up to this parser's parallelism; nothing is
   * mapped or copied. The buffer's position and limit are not changed.
   *
   * @param buffer the buffer holding the recording
   * @param listener the parser listener
   * @throws IOException if the recording cannot be parsed
   */
  public void parse(ByteBuffer buffer, ChunkParserListener listener) throws IOException {
    if (closed) {
      throw new IOException("Parser is closed");
    }
    byte[] magic = new byte[Math.min(4, buffer.remaining())];
    buffer.duplicate().get(magic);
    CompressionDetector.Format fmt = CompressionDetector.detect(magic, magic.length);
    if (fmt != CompressionDetector.Format.NONE) {
      throw new IOException(
          "JFR recording is "
              + fmt.label
              + "-compressed and cannot be parsed directly. "
              + fmt.hint);
    }
    try (RecordingStream stream =
        new RecordingStream(RecordingStreamReader.wrap(buffer), contextFactory.newContext())) {
      parse(stream, listener);
    }
  }

  /**
   * Parse the given JFR recording based on an InputStream.<br>
   * The parser will process the recording stream and call the provided listener in this order:
   *
   * <ol>
   *   <li>listener.onRecordingStart()
   *   <li>listener.onChunkStart()
   *   <li>listener.onMetadata()
   *   <li>listener.onCheckpoint()
   *   <li>listener.onEvent()
   *   <li>listener.onChunkEnd()
   *   <li>listener.onRecordingEnd()
   * </ol>
   *
   * <p>Note: Unlike {@link #parse(Path, ChunkParserListener)}, this method processes chunks
   * sequentially as it reads from the stream, reading each chunk whole before processing it. The
   * recording ends where the stream ends before a chunk's first byte; a stream that ends inside a
   * chunk fails the parse.
   *
   * @param inputStream the InputStream containing the JFR recording
   * @param listener the parser listener
   * @throws IOException if an I/O error occurs during parsing
   */
  public void parse(InputStream inputStream, ChunkParserListener listener) throws IOException {
    if (closed) {
      throw new IOException("Parser is closed");
    }
    ParserContext recordingContext = contextFactory.newContext();
    try {
      listener.onRecordingStart(recordingContext);
      int chunkCounter = 1;
      long chunkOffset = 0;
      byte[] headerBytes = new byte[68];
      while (true) {
        // The end of the stream before a chunk's first byte ends the recording; anywhere else in
        // the chunk it is an error. (available() cannot tell: a pipe or socket returns 0 while it
        // waits for data.)
        int first = inputStream.read();
        if (first == -1) {
          return;
        }
        headerBytes[0] = (byte) first;
        if (readFully(inputStream, headerBytes, 1, 3) < 3) {
          throw new IOException("Unexpected EOF while reading JFR magic of chunk " + chunkCounter);
        }
        // Validate the JFR magic (FLR\0, LE-assembled = 0x00524C46)
        int magic =
            (headerBytes[0] & 0xFF)
                | ((headerBytes[1] & 0xFF) << 8)
                | ((headerBytes[2] & 0xFF) << 16)
                | ((headerBytes[3] & 0xFF) << 24);
        if (magic != 0x00524C46) {
          throw new IOException(
              "Invalid JFR Magic Number in chunk "
                  + chunkCounter
                  + ": 0x"
                  + Integer.toHexString(magic));
        }
        // The rest of ChunkHeader's 68-byte extent
        if (readFully(inputStream, headerBytes, 4, 64) < 64) {
          throw new IOException("Unexpected EOF while reading the header of chunk " + chunkCounter);
        }

        // Parse the header; use wrap() so nativeOrder=false matches the file-mapped path
        RecordingStream headerStream =
            new RecordingStream(
                new BufferedRecordingStreamReader(CustomByteBuffer.wrap(headerBytes)),
                contextFactory.newContext(recordingContext, chunkCounter));
        ChunkHeader parsedHeader = new ChunkHeader(headerStream, chunkCounter, chunkOffset);
        int headerSize = (int) headerStream.position();

        // Build chunkData = header bytes + payload, then hand it to processChunk
        int totalSize = parsedHeader.size;
        int payloadSize = totalSize - headerSize;
        if (payloadSize < 0) {
          throw new IOException(
              "Chunk "
                  + chunkCounter
                  + " size "
                  + totalSize
                  + " is smaller than its header "
                  + headerSize);
        }
        byte[] chunkData;
        if (parsedHeader.markedUnfinished()) {
          // A stream cannot say how many bytes are left before reading them: read what there is,
          // then decide as the file path does with the length known.
          chunkData =
              readChunkOrRest(inputStream, headerBytes, headerSize, totalSize, chunkCounter);
          long left = chunkData.length;
          if (left == totalSize && (parsedHeader.metaOffset == 0 || parsedHeader.cpOffset == 0)) {
            int next = inputStream.read();
            if (next != -1) {
              left = Long.MAX_VALUE; // another chunk follows: not the tail
            }
          }
          if (parsedHeader.isUnfinishedTail(left)) {
            reportUnfinished(parsedHeader, left);
            listener.onUnfinishedChunk(recordingContext, parsedHeader);
            return;
          }
          if (chunkData.length < totalSize) {
            throw endOfStream(chunkCounter, chunkData.length, totalSize);
          }
        } else {
          chunkData = readChunk(inputStream, headerBytes, headerSize, totalSize, chunkCounter);
        }

        RecordingStream chunkStream =
            new RecordingStream(
                new BufferedRecordingStreamReader(CustomByteBuffer.wrap(chunkData)),
                contextFactory.newContext(recordingContext, chunkCounter));
        try {
          processChunk(chunkStream, parsedHeader, listener, headerSize);
        } finally {
          chunkStream.close();
        }
        chunkOffset += totalSize;
        chunkCounter++;
      }
    } finally {
      listener.onRecordingEnd(recordingContext);
    }
  }

  /** The most a chunk's buffer grows by at once while the stream has not yet shown it is there. */
  private static final int CHUNK_READ_STEP = 1 << 20;

  /**
   * The chunk whose header is the first {@code headerSize} bytes of {@code header}: those bytes and
   * the rest of the chunk's {@code totalSize}, read from {@code in}.
   *
   * <p>The buffer grows as the bytes arrive instead of being allocated at the declared size: a
   * corrupt or hostile header may declare up to 2 GiB, and a stream that ends long before that must
   * fail with an {@link IOException}, not an {@link OutOfMemoryError}.
   */
  private static byte[] readChunk(
      InputStream in, byte[] header, int headerSize, int totalSize, int chunkCounter)
      throws IOException {
    byte[] chunk = readChunkOrRest(in, header, headerSize, totalSize, chunkCounter);
    if (chunk.length < totalSize) {
      throw endOfStream(chunkCounter, chunk.length, totalSize);
    }
    return chunk;
  }

  private static IOException endOfStream(int chunkCounter, int filled, int totalSize) {
    return new IOException(
        "Unexpected end of stream while reading chunk "
            + chunkCounter
            + ": "
            + filled
            + " of its declared "
            + totalSize
            + " byte(s)");
  }

  /**
   * Like {@link #readChunk}, but a stream that ends early gives the bytes read so far, a shorter
   * array, instead of an error.
   */
  private static byte[] readChunkOrRest(
      InputStream in, byte[] header, int headerSize, int totalSize, int chunkCounter)
      throws IOException {
    byte[] chunk = new byte[Math.min(totalSize, headerSize + CHUNK_READ_STEP)];
    System.arraycopy(header, 0, chunk, 0, headerSize);
    int filled = headerSize;
    while (filled < totalSize) {
      if (filled == chunk.length) {
        int grown = (int) Math.min(totalSize, 2L * chunk.length);
        chunk = java.util.Arrays.copyOf(chunk, grown);
      }
      int got = readFully(in, chunk, filled, chunk.length - filled);
      filled += got;
      if (filled < chunk.length) {
        return java.util.Arrays.copyOf(chunk, filled);
      }
    }
    return chunk;
  }

  /**
   * Reads up to {@code length} bytes into {@code buffer} at {@code offset}, stopping early only at
   * the end of the stream.
   *
   * @return the number of bytes read
   */
  private static int readFully(InputStream in, byte[] buffer, int offset, int length)
      throws IOException {
    int read = 0;
    while (read < length) {
      int got = in.read(buffer, offset + read, length - read);
      if (got == -1) {
        break;
      }
      read += got;
    }
    return read;
  }

  private void processChunk(
      RecordingStream chunkStream,
      ChunkHeader chunkHeader,
      ChunkParserListener listener,
      long headerSize)
      throws IOException {
    int chunkCounter = chunkHeader.order;
    ParserContext chunkContext = chunkStream.getContext();
    try {
      // Skip empty chunks with no payload beyond the header
      if (chunkHeader.size <= headerSize) {
        listener.onChunkStart(chunkContext, chunkCounter, chunkHeader);
        listener.onChunkEnd(chunkContext, chunkCounter, true);
        return;
      }
      if (!listener.onChunkStart(chunkContext, chunkCounter, chunkHeader)) {
        log.debug(
            "'onChunkStart' returned false. Skipping metadata and events for chunk {}",
            chunkCounter);
        listener.onChunkEnd(chunkContext, chunkCounter, true);
        return;
      }
      // A chunk with a payload has its metadata and at least one checkpoint; the header of one
      // that was never finished still carries zeros. Following a zero offset would decode the
      // chunk header itself as an event.
      if (chunkHeader.metaOffset == 0 || chunkHeader.cpOffset == 0) {
        throw new IOException(
            "Chunk "
                + chunkCounter
                + " has no "
                + (chunkHeader.metaOffset == 0 ? "metadata" : "constant pool")
                + " offset; the chunk is incomplete");
      }
      // read metadata
      if (!readMetadata(chunkStream, chunkHeader, listener, false)) {
        log.debug("'onMetadata' returned false. Skipping events for chunk {}", chunkCounter);
        listener.onChunkEnd(chunkContext, chunkCounter, true);
        return;
      }
      if (!readConstantPool(chunkStream, chunkHeader, listener)) {
        log.debug("'onCheckpoint' returned false. Skipping the rest of the chunk {}", chunkCounter);
        listener.onChunkEnd(chunkContext, chunkCounter, true);
        return;
      }
      chunkStream.position(headerSize);
      while (chunkStream.position() < chunkHeader.size) {
        long eventStartPos = chunkStream.position();
        chunkStream.mark(); // max 2 varints ahead
        // A chunk whose event framing is broken is not read to its end, so it fails: ending it
        // here quietly (as this loop did, with a warning in the log) returned a part of the
        // recording as if it were all of it.
        long declaredSize;
        try {
          declaredSize = chunkStream.readVarint();
        } catch (UncheckedIOException e) {
          throw new IOException(
              "Chunk "
                  + chunkCounter
                  + ": the size of the event at position "
                  + eventStartPos
                  + " cannot be read; the chunk is damaged or cut short",
              e.getCause());
        }
        if (declaredSize > chunkHeader.size - eventStartPos) {
          throw new IOException(
              "Chunk "
                  + chunkCounter
                  + ": the event at position "
                  + eventStartPos
                  + " has size "
                  + declaredSize
                  + " and runs past the end of the chunk ("
                  + chunkHeader.size
                  + " bytes)");
        }
        // within the chunk, so within an int; zero or less is padding, read on from the next byte
        int eventSize = (int) declaredSize;
        if (eventSize > 0) {
          long eventType;
          try {
            eventType = chunkStream.readVarint();
          } catch (UncheckedIOException e) {
            throw new IOException(
                "Chunk "
                    + chunkCounter
                    + ": the type of the event at position "
                    + eventStartPos
                    + " cannot be read; the chunk is damaged or cut short",
                e.getCause());
          }
          if (eventType > 1) { // skip metadata and checkpoint events
            long currentPos = chunkStream.position();
            if (!listener.onEvent(
                chunkContext,
                eventType,
                eventStartPos,
                eventSize,
                eventSize - (currentPos - eventStartPos))) {
              log.debug(
                  "'onEvent({}, stream, {})' returned false. Skipping the rest of the chunk {}",
                  eventType,
                  eventSize - (currentPos - eventStartPos),
                  chunkCounter);
              listener.onChunkEnd(chunkContext, chunkCounter, true);
              return;
            }
          }
          // always skip any unconsumed event data to get the stream into consistent state
          chunkStream.position(eventStartPos + eventSize);
        }
      }
      listener.onChunkEnd(chunkContext, chunkCounter, false);
    } catch (IOException e) {
      throw e;
    } catch (UncheckedIOException e) {
      // RecordingStream reports running off the end of the chunk this way because its read methods
      // declare no checked exception; here, where IOException can be thrown again, unwrap it.
      throw e.getCause();
    } catch (Throwable t) {
      throw new RuntimeException(t);
    }
  }

  @Override
  public void close() throws Exception {
    if (!closed) {
      closed = true;
      executor.shutdown();
      // Wait for the workers to end. Until a thread ends, its thread-locals keep the last parse's
      // data reachable, and through it the mapped file: a collection requested right after close,
      // as jfr-mcp's jfr_close does, could miss it and leave the file mapped (#279). A worker
      // closing its own parser cannot wait for itself.
      if (!workers.contains(Thread.currentThread())) {
        awaitWorkers();
      }
      workers.clear();
    }
  }

  /**
   * Waits up to {@link #CLOSE_TIMEOUT_MILLIS} in all for the pool to terminate and its threads to
   * end; the pool reports termination just before its threads end. Interrupts the tasks still
   * running near the deadline, or when the caller is interrupted (its interrupt status is kept),
   * and leaves the interrupted tasks the rest of the time to end.
   */
  private void awaitWorkers() {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_TIMEOUT_MILLIS);
    try {
      if (!executor.awaitTermination(
          CLOSE_TIMEOUT_MILLIS - CLOSE_INTERRUPT_RESERVE_MILLIS, TimeUnit.MILLISECONDS)) {
        executor.shutdownNow();
      }
      for (Thread worker : workers) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          break;
        }
        // Ceiling, so a positive remainder never becomes join(0), which waits forever
        worker.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left + 999_999)));
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
    if (!executor.isTerminated()) {
      // A task still runs; a thread of a terminated pool is only ending
      for (Thread worker : workers) {
        if (worker.isAlive()) {
          log.warn(
              "Chunk parsing thread {} is still running after close(); the recording it reads may"
                  + " stay open until it ends",
              worker.getName());
        }
      }
    }
  }

  private Future<Boolean> submitParsingTask(
      ChunkHeader chunkHeader,
      RecordingStream chunkStream,
      ChunkParserListener listener,
      long headerSize) {
    return executor.submit(
        () -> {
          try {
            processChunk(chunkStream, chunkHeader, listener, headerSize);
            return true;
          } finally {
            chunkStream.close();
          }
        });
  }

  private void parse(RecordingStream stream, ChunkParserListener listener) throws IOException {
    if (stream.available() == 0) {
      return;
    }
    List<Future<Boolean>> results = new ArrayList<>();
    try {
      listener.onRecordingStart(stream.getContext());
      int chunkCounter = 1;
      while (stream.available() > 0) {
        ChunkHeader header = new ChunkHeader(stream, chunkCounter);
        long headerSize = (stream.position() - header.offset);
        long left = stream.available() + headerSize;
        if (header.isUnfinishedTail(left)) {
          // The producer is still writing this chunk; every chunk before it is complete.
          reportUnfinished(header, left);
          listener.onUnfinishedChunk(stream.getContext(), header);
          break;
        }
        if (header.size > left) {
          // Without this the slice below fails on the buffer's own bounds, and a recording cut off
          // mid-chunk is indistinguishable from a parser bug.
          throw new IOException(
              "Chunk "
                  + chunkCounter
                  + " at offset "
                  + header.offset
                  + " declares size "
                  + header.size
                  + " but only "
                  + left
                  + " byte(s) are left");
        }

        RecordingStream chunkStream =
            stream.slice(
                header.offset,
                header.size,
                contextFactory.newContext(stream.getContext(), chunkCounter));
        stream.position(header.offset + header.size);

        results.add(submitParsingTask(header, chunkStream, listener, headerSize));
        chunkCounter++;
      }
      results.forEach(
          f -> {
            try {
              f.get();
            } catch (Throwable t) {
              throw new RuntimeException("Failed to process chunk", t);
            }
          });
    } catch (EOFException e) {
      // Cancel any pending tasks before propagating exception
      results.forEach(f -> f.cancel(true));
      throw new IOException("Invalid buffer encountered during parsing", e);
    } catch (Throwable t) {
      // Cancel any pending tasks before propagating exception
      results.forEach(f -> f.cancel(true));
      throw new IOException("Error occurred while parsing JFR recording" + rootCauseSuffix(t), t);
    } finally {
      listener.onRecordingEnd(stream.getContext());
    }
  }

  /**
   * Says, once per parse, that the recording's last chunk is unfinished and is not read: a scan of
   * a recording that is still being written reads its finished chunks only.
   */
  private static void reportUnfinished(ChunkHeader header, long left) {
    log.warn(
        "Chunk {} at offset {} is still being written (declares {} byte(s), {} left; duration {},"
            + " file state {}); reading the {} finished chunk(s) before it",
        header.order,
        header.offset,
        header.size,
        left,
        header.duration,
        header.fileState,
        header.order - 1);
  }

  private boolean readMetadata(
      RecordingStream stream,
      ChunkHeader header,
      ChunkParserListener listener,
      boolean forceConstantPools)
      throws IOException {
    stream.mark();
    stream.position(header.metaOffset);
    MetadataEvent m = new MetadataEvent(stream, forceConstantPools);

    ParserContext ctx = stream.getContext();
    contextFactory.onChunkMetadata(ctx, header);

    if (!listener.onMetadata(ctx, m)) {
      return false;
    }
    ctx.onMetadataReady();
    stream.reset();
    return true;
  }

  private boolean readConstantPool(
      RecordingStream stream, ChunkHeader header, ChunkParserListener listener) throws IOException {
    return readConstantPool(stream, header.cpOffset, listener);
  }

  private boolean readConstantPool(
      RecordingStream stream, int position, ChunkParserListener listener) throws IOException {
    // The chain may run forwards or backwards (each checkpoint carries a signed delta to the
    // next), so a corrupted delta can point anywhere - including back at a checkpoint already
    // read, which never terminates.
    //
    // A chain that keeps one direction cannot revisit a position. That is the ordinary case - the
    // JDK links each checkpoint back to the one before it - so nothing is tracked, and nothing
    // allocated (a boxed set per chunk put the untyped parse 7.6 KB over its allocation budget),
    // until the direction first reverses. From then on positions are recorded: a cycle revisits
    // each of its positions without end, so recording from any point on still catches it at the
    // second visit.
    int direction = 0;
    Set<Integer> visited = null;
    long length = stream.position() + stream.available();
    while (true) {
      stream.position(position);
      CheckpointEvent event = new CheckpointEvent(stream);
      event.readConstantPools();
      if (!listener.onCheckpoint(stream.getContext(), event)) {
        return false;
      }
      int delta = event.nextOffsetDelta;
      if (delta == 0) {
        break;
      }
      long next = (long) position + delta;
      if (next < 0 || next >= length) {
        throw new IOException(
            "Checkpoint at "
                + position
                + ": next checkpoint offset "
                + next
                + " is outside the chunk");
      }
      int sign = Integer.signum(delta);
      if (direction == 0) {
        direction = sign;
      } else if (sign != direction && visited == null) {
        visited = new HashSet<>();
      }
      if (visited != null && !visited.add((int) next)) {
        throw new IOException("Checkpoint at " + position + ": cyclic checkpoint chain");
      }
      position = (int) next;
    }
    stream.getContext().onConstantPoolsReady();
    return true;
  }

  /**
   * Describes why parsing failed, as {@code ": <message>"}, for the caller-facing wrapper.
   *
   * <p>Chunks are parsed on worker threads, so a failure reaches the caller wrapped several times
   * (task, future, chunk). Callers that print only {@link Throwable#getMessage()} - both shells do
   * - would otherwise show "Error occurred while parsing JFR recording" and nothing about why.
   *
   * <p>The message used is the outermost one in the cause chain that still contains the innermost
   * cause's message, skipping wrappers whose message is only their cause's {@code toString()}. That
   * keeps context a layer added on the way out ("Constant pool jdk.types.Symbol, index 16778023:
   * Unexpected string constant id: 127") without the wrapper noise. When the innermost cause has no
   * message, its class name stands in.
   */
  private static String rootCauseSuffix(Throwable t) {
    List<Throwable> chain = new ArrayList<>();
    for (Throwable c = t; c != null && !chain.contains(c); c = c.getCause()) {
      chain.add(c);
    }
    Throwable root = chain.get(chain.size() - 1);
    String rootMsg = root.getMessage();
    if (rootMsg == null || rootMsg.isEmpty()) {
      return ": " + root.getClass().getName();
    }
    for (Throwable c : chain) {
      String msg = c.getMessage();
      boolean autoWrapper = c.getCause() != null && String.valueOf(c.getCause()).equals(msg);
      if (msg != null && !autoWrapper && msg.contains(rootMsg)) {
        return ": " + msg;
      }
    }
    return ": " + rootMsg;
  }
}
