package io.jafar.parser.internal_api;

import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.VirelContainer;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import io.jafar.utils.CustomByteBuffer;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
    // One read of the leading bytes answers both questions: compressed, and VIREL container.
    byte[] head = new byte[8];
    int got = readHead(path, head);
    CompressionDetector.Format fmt = CompressionDetector.detect(head, got);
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
    if (VirelContainer.isContainer(head, got)) {
      parseContainer(VirelContainer.read(path), path.toString(), listener);
      return;
    }
    try (RecordingStream stream = new RecordingStream(path, contextFactory.newContext())) {
      parse(stream, listener);
    }
  }

  /** Reads up to {@code head.length} leading bytes of {@code path}; returns how many were read. */
  private static int readHead(Path path, byte[] head) throws IOException {
    int read = 0;
    try (InputStream in = java.nio.file.Files.newInputStream(path)) {
      while (read < head.length) {
        int n = in.read(head, read, head.length - read);
        if (n < 0) {
          break;
        }
        read += n;
      }
    }
    return read;
  }

  /** A container's chunk streams, concatenated, and where each of them ends. */
  static final class ChunkStreams {
    /** The concatenated streams. */
    final byte[] bytes;

    /** The end offset of each stream in {@link #bytes}, ascending; the last is its length. */
    final long[] ends;

    /**
     * For each stream in {@link #ends}, whether it is a run recovered from an incomplete container
     * stream: such a run may start, or hold a chunk that ends, at a gap, and the parser skips what
     * is not a readable chunk there instead of failing.
     */
    final boolean[] recovered;

    ChunkStreams(byte[] bytes, long[] ends, boolean[] recovered) {
      this.bytes = bytes;
      this.ends = ends;
      this.recovered = recovered;
    }
  }

  /**
   * The streams left out of a container, for the message when it holds nothing readable: the first
   * few in words, the rest as a count. A small container can declare 100,000 streams, and a line
   * for each exhausted the heap before anything was parsed.
   */
  private static final class Skipped {
    private static final int LISTED = 10;
    private final List<String> listed = new ArrayList<>();
    private int count;

    void add(VirelContainer.Stream s, String why) {
      if (count++ < LISTED) {
        listed.add(s + why);
      }
    }

    @Override
    public String toString() {
      if (count == 0) {
        return "";
      }
      return ": "
          + String.join("; ", listed)
          + (count > LISTED ? "; and " + (count - LISTED) + " more" : "");
    }
  }

  /**
   * The chunk streams of a VIREL container ({@code virel} and {@code jfr} payloads, VIREL spec
   * §3.4.1), concatenated in stream id order into one chunk stream: chunks are self-contained, so
   * the concatenation is a valid recording (spec §3.9). Where each stream ends is kept: a chunk is
   * read within its own stream, so an unterminated streaming chunk at the end of one stream does
   * not run into the next. An incomplete stream is read as the runs of its surviving records (spec
   * §3.7), each run a stream of its own whose unreadable parts the parser skips (§3.9.4); a gzip
   * stream only by its run from sequence 0. Streams in an unsupported content encoding, and runs
   * that do not decode, are left out and reported. Offsets the parser reports for a container's
   * chunks are offsets in this concatenation.
   *
   * <p>A complete stream that holds no chunk (one ended before its first chunk) counts as readable:
   * such a container is an empty recording.
   *
   * @throws IOException if the container holds no readable chunk stream
   */
  static ChunkStreams containerChunkStreams(VirelContainer container, String name)
      throws IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    Skipped skipped = new Skipped();
    List<Long> ends = new ArrayList<>();
    List<Boolean> recovered = new ArrayList<>();
    java.util.Set<Long> chunkStreams = new java.util.HashSet<>();
    // a complete stream that decodes, even to no bytes (a stream ended before its first chunk: an
    // empty recording), makes the container readable
    boolean complete = false;
    for (VirelContainer.Stream s : container.chunkStreams()) {
      chunkStreams.add(s.id());
    }
    for (VirelContainer.Stream s : container.streams()) {
      if (!chunkStreams.contains(s.id())) {
        log.debug("VIREL container {}: {} is not a chunk stream; not parsed", name, s);
        skipped.add(s, "");
        continue;
      }
      if (!s.encodingSupported()) {
        log.warn(
            "VIREL container {}: {} has content-encoding {}, which is not supported; not parsed",
            name,
            s,
            s.contentEncoding());
        skipped.add(s, " (content-encoding " + s.contentEncoding() + ")");
        continue;
      }
      if (s.complete()) {
        byte[] bytes;
        try {
          bytes = s.decodedBytes();
        } catch (IOException e) {
          log.warn(
              "VIREL container {}: {} does not decode; not parsed: {}", name, s, e.getMessage());
          skipped.add(s, " (" + e.getMessage() + ")");
          continue;
        }
        append(out, ends, recovered, bytes, false, name);
        complete = true;
        continue;
      }
      List<VirelContainer.Run> runs = s.runs();
      log.warn(
          "VIREL container {}: {} is incomplete; reading the chunks in its {} surviving run(s)",
          name,
          s,
          runs.size());
      boolean any = false;
      for (VirelContainer.Run run : runs) {
        byte[] bytes;
        try {
          bytes = run.decodedBytes(VirelContainer.maxDecodedBytes());
        } catch (IOException e) {
          log.warn(
              "VIREL container {}: stream {}, {}: not parsed: {}",
              name,
              s.id(),
              run,
              e.getMessage());
          continue;
        }
        any |= append(out, ends, recovered, bytes, true, name);
      }
      if (!any) {
        skipped.add(s, " (no run decodes)");
      }
    }
    if (out.size() == 0 && !complete) {
      throw new IOException(
          "VIREL container " + name + " holds no readable virel or jfr stream" + skipped);
    }
    long[] e = new long[ends.size()];
    boolean[] r = new boolean[ends.size()];
    for (int i = 0; i < e.length; i++) {
      e[i] = ends.get(i);
      r[i] = recovered.get(i);
    }
    return new ChunkStreams(out.toByteArray(), e, r);
  }

  /**
   * Appends one stream, or one recovered run, to the concatenation; returns whether it had bytes.
   */
  private static boolean append(
      java.io.ByteArrayOutputStream out,
      List<Long> ends,
      List<Boolean> recovered,
      byte[] bytes,
      boolean isRecovered,
      String name)
      throws IOException {
    if (bytes.length == 0) {
      return false;
    }
    if ((long) out.size() + bytes.length > Integer.MAX_VALUE - 8) {
      throw new IOException(
          "VIREL container " + name + ": its chunk streams hold more than 2 GiB together");
    }
    out.write(bytes, 0, bytes.length);
    ends.add((long) out.size());
    recovered.add(isRecovered);
    return true;
  }

  /** Parses the chunk streams of a container, each chunk within the stream that holds it. */
  private void parseContainer(VirelContainer container, String name, ChunkParserListener listener)
      throws IOException {
    ChunkStreams streams = containerChunkStreams(container, name);
    try (RecordingStream stream =
        new RecordingStream(
            RecordingStreamReader.wrap(ByteBuffer.wrap(streams.bytes)),
            contextFactory.newContext())) {
      parse(stream, listener, streams);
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
    byte[] magic = new byte[Math.min(8, buffer.remaining())];
    buffer.duplicate().get(magic);
    if (VirelContainer.isContainer(magic, magic.length)) {
      byte[] all = new byte[buffer.remaining()];
      buffer.duplicate().get(all);
      parseContainer(VirelContainer.read(all, all.length), "buffer", listener);
      return;
    }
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
   * JFR chunk fails the parse, and a VIREL native chunk it ends inside is read up to its last whole
   * event, as on the file path.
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
      ReadAhead in = new ReadAhead(inputStream);
      // The format is told by the first 8 bytes, read inside the recording callbacks so that a
      // failed read still ends the recording. Exactly those bytes are read ahead, and handed back
      // in front of the rest of the stream: nothing past what the parse consumes is taken.
      byte[] head = new byte[8];
      int headLength = readFully(in, head, 0, head.length);
      if (VirelContainer.isContainer(head, headLength)) {
        // A container is read whole: its streams' records may interleave, and only complete
        // streams are parsed (VIREL spec §3.7).
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        all.write(head, 0, headLength);
        byte[] buf = new byte[1 << 16];
        int got;
        while ((got = in.read(buf)) > 0) {
          all.write(buf, 0, got);
        }
        byte[] bytes = all.toByteArray();
        ChunkStreams streams =
            containerChunkStreams(VirelContainer.read(bytes, bytes.length), "stream");
        try (RecordingStream stream =
            new RecordingStream(
                RecordingStreamReader.wrap(ByteBuffer.wrap(streams.bytes)), recordingContext)) {
          parseChunks(stream, listener, streams, false);
        }
        return;
      }
      if (headLength > 0) {
        in.unread(head, 0, headLength);
      }
      int chunkCounter = 1;
      long chunkOffset = 0;
      byte[] headerBytes = new byte[ChunkHeader.NATIVE_SIZE];
      while (true) {
        // The end of the stream before a chunk's first byte ends the recording; anywhere else in
        // the chunk it is an error. (available() cannot tell: a pipe or socket returns 0 while it
        // waits for data.)
        int first = in.read();
        if (first == -1) {
          return;
        }
        headerBytes[0] = (byte) first;
        if (readFully(in, headerBytes, 1, 3) < 3) {
          throw new IOException("Unexpected EOF while reading JFR magic of chunk " + chunkCounter);
        }
        // Validate the magic: JFR (FLR\0, LE-assembled = 0x00524C46) or VIREL native (VIRL,
        // LE-assembled = 0x4C524956), whose header is 76 bytes rather than 68
        int magic =
            (headerBytes[0] & 0xFF)
                | ((headerBytes[1] & 0xFF) << 8)
                | ((headerBytes[2] & 0xFF) << 16)
                | ((headerBytes[3] & 0xFF) << 24);
        boolean nativeChunk = magic == 0x4C524956;
        if (magic != 0x00524C46 && !nativeChunk) {
          throw new IOException(
              "Invalid JFR Magic Number in chunk "
                  + chunkCounter
                  + ": 0x"
                  + Integer.toHexString(magic));
        }
        int headerLength = nativeChunk ? ChunkHeader.NATIVE_SIZE : ChunkHeader.SIZE;
        // The rest of ChunkHeader's extent
        if (readFully(in, headerBytes, 4, headerLength - 4) < headerLength - 4) {
          throw new IOException("Unexpected EOF while reading the header of chunk " + chunkCounter);
        }
        if (ChunkHeader.chunkClass(headerBytes, 0, headerLength, false) == ChunkHeader.FOREIGN) {
          // Not read by these rules (VIREL spec §3.9.5): scan on for the next implemented chunk.
          long[] skipped = new long[1];
          bridgeForeign(in, headerBytes, headerLength, skipped);
          reportForeign(chunkCounter, chunkOffset, chunkOffset + skipped[0]);
          chunkOffset += skipped[0];
          continue;
        }
        if (nativeChunk) {
          // A native chunk is read before its header is parsed, so that the header sees how much
          // of it there is, as on the file path: a streaming chunk through END_OF_PARTITION (VIREL
          // spec §3.9.6), a finalized one up to its declared size, either up to the end of the
          // stream if that comes first.
          byte[] chunkData;
          if (isStreamingHeader(headerBytes)) {
            chunkData = readStreamingChunk(in, headerBytes, headerLength);
          } else {
            long declared = 0;
            for (int i = 8; i < 16; i++) {
              declared = (declared << 8) | (headerBytes[i] & 0xFF);
            }
            chunkData =
                declared >= headerLength
                    ? readChunkOrRest(
                        in,
                        headerBytes,
                        headerLength,
                        (int) Math.min(declared, Integer.MAX_VALUE - 8),
                        chunkCounter)
                    : Arrays.copyOf(headerBytes, headerLength); // the header reports the size
          }
          RecordingStream headerStream =
              new RecordingStream(
                  new BufferedRecordingStreamReader(CustomByteBuffer.wrap(chunkData)),
                  contextFactory.newContext(recordingContext, chunkCounter));
          ChunkHeader parsedHeader = new ChunkHeader(headerStream, chunkCounter, chunkOffset);
          int headerSize = (int) headerStream.position();
          boolean readable = true;
          if (parsedHeader.truncated) {
            // As for a file: its whole events are read (VIREL spec §3.9.4), and the rest of the
            // stream is the torn end of this chunk, not another chunk.
            reportTruncated(parsedHeader, chunkData.length);
            readable = parsedHeader.size <= headerSize || parsedHeader.metaOffset != 0;
          }
          if (readable) {
            RecordingStream chunkStream =
                new RecordingStream(
                    new BufferedRecordingStreamReader(CustomByteBuffer.wrap(chunkData)),
                    contextFactory.newContext(recordingContext, chunkCounter));
            try {
              processChunk(chunkStream, parsedHeader, listener, headerSize);
            } finally {
              chunkStream.close();
            }
          }
          if (parsedHeader.truncated) {
            drain(in);
            return;
          }
          chunkOffset += parsedHeader.size;
          chunkCounter++;
          continue;
        }

        // Parse the header; use wrap() so nativeOrder=false matches the file-mapped path
        RecordingStream headerStream =
            new RecordingStream(
                new BufferedRecordingStreamReader(
                    CustomByteBuffer.wrap(Arrays.copyOf(headerBytes, headerLength))),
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
          chunkData = readChunkOrRest(in, headerBytes, headerSize, totalSize, chunkCounter);
          long left = chunkData.length;
          if (left == totalSize && (parsedHeader.metaOffset == 0 || parsedHeader.cpOffset == 0)) {
            int next = in.read();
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
          chunkData = readChunk(in, headerBytes, headerSize, totalSize, chunkCounter);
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

  /** Reads {@code in} to its end. */
  private static void drain(InputStream in) throws IOException {
    byte[] buf = new byte[1 << 16];
    int n;
    do {
      n = in.read(buf);
    } while (n >= 0);
  }

  /**
   * Bridges over a foreign chunk whose header, {@code headerLength} bytes, has been read from
   * {@code in}: reads on until the next implemented chunk header (VIREL spec §3.9.5) or the end of
   * the stream.
   *
   * @param skipped receives the length of the foreign span, from the foreign chunk's first byte
   * @return the stream to read on from: the next chunk's first byte, then the rest of {@code in}
   */
  private static void bridgeForeign(ReadAhead in, byte[] header, int headerLength, long[] skipped)
      throws IOException {
    byte[] win = Arrays.copyOf(header, 1 << 16);
    int n = headerLength;
    long base = 0; // the span offset of win[0]
    int q = 1;
    boolean eof = false;
    while (true) {
      if (!eof && n < q + ChunkHeader.NATIVE_SIZE) {
        if (win.length - q < 2 * ChunkHeader.NATIVE_SIZE) {
          System.arraycopy(win, q, win, 0, n - q);
          n -= q;
          base += q;
          q = 0;
        }
        int got = in.read(win, n, win.length - n);
        if (got < 0) {
          eof = true;
        } else {
          n += got;
        }
        continue;
      }
      if (q + 4 > n) {
        skipped[0] = base + n;
        return; // at its end
      }
      if (ChunkHeader.chunkClass(win, q, n, true) == ChunkHeader.IMPLEMENTED) {
        skipped[0] = base + q;
        in.unread(win, q, n - q);
        return;
      }
      q++;
    }
  }

  /**
   * An input whose last bytes read can be handed back. A read never waits for more input while it
   * holds such bytes. (A {@link java.io.SequenceInputStream} per foreign chunk nested as deep as
   * their number and overflowed the stack.)
   */
  private static final class ReadAhead extends InputStream {
    private final InputStream in;
    private byte[] held = new byte[0];
    private int at;

    ReadAhead(InputStream in) {
      this.in = in;
    }

    /** Puts the bytes in front of what is left to read. */
    void unread(byte[] b, int off, int len) {
      byte[] both = Arrays.copyOfRange(b, off, off + len + held.length - at);
      System.arraycopy(held, at, both, len, held.length - at);
      held = both;
      at = 0;
    }

    @Override
    public int read() throws IOException {
      return at < held.length ? held[at++] & 0xFF : in.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = Math.min(len, held.length - at);
      if (n <= 0) {
        return in.read(b, off, len);
      }
      System.arraycopy(held, at, b, off, n);
      at += n;
      return n;
    }
  }

  /**
   * Whether a VIREL native header (76 bytes in {@code header}) is in the streaming state: STREAMING
   * flag set and size 0 (VIREL spec §3.9.6).
   */
  private static boolean isStreamingHeader(byte[] header) {
    long size = 0;
    for (int i = 8; i < 16; i++) {
      size = (size << 8) | (header[i] & 0xFF);
    }
    return size == 0 && (header[67] & 0x04) != 0;
  }

  /**
   * Reads a streaming VIREL chunk from {@code in}: its header, already read, then its size-prefixed
   * events through END_OF_PARTITION or the end of the stream, whichever comes first.
   */
  private static byte[] readStreamingChunk(InputStream in, byte[] header, int headerLength)
      throws IOException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 16);
    out.write(header, 0, headerLength);
    byte[] varint = new byte[9];
    while (true) {
      // event = size:varint (counting itself), typeId:varint, ...
      int n = 0;
      long size = 0;
      int b;
      do {
        b = in.read();
        if (b < 0) {
          out.write(varint, 0, n);
          return out.toByteArray(); // the stream ends inside the chunk
        }
        varint[n] = (byte) b;
        size |= (n == 8 ? (long) (b & 0xFF) : (long) (b & 0x7F)) << (7 * n);
        n++;
      } while (n < 9 && (b & 0x80) != 0);
      out.write(varint, 0, n);
      if (size <= n || size > Integer.MAX_VALUE - out.size()) {
        return out.toByteArray(); // not an event: ChunkHeader reports the chunk as unterminated
      }
      int rest = (int) size - n;
      byte[] body = new byte[Math.min(rest, CHUNK_READ_STEP)];
      int left = rest;
      long type = -1;
      long typeValue = 0;
      int typeShift = 0;
      while (left > 0) {
        int want = Math.min(left, body.length);
        int got = readFully(in, body, 0, want);
        if (type == -1 && got > 0) {
          for (int i = 0; i < got; i++) {
            typeValue |= (long) (body[i] & 0x7F) << typeShift;
            typeShift += 7;
            if ((body[i] & 0x80) == 0) {
              type = typeValue;
              break;
            }
          }
        }
        out.write(body, 0, got);
        left -= got;
        if (got < want) {
          return out.toByteArray(); // the stream ends inside the event
        }
      }
      if (type == ChunkHeader.END_OF_PARTITION) {
        return out.toByteArray();
      }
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
    ((MutableMetadataLookup) chunkContext.getMetadataLookup()).setNativeChunk(chunkHeader.isNative);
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
      // A VIREL native chunk need not carry any state snapshot: one without pools has no last
      // state snapshot offset (VIREL spec §3.9.6, "0 if none").
      boolean needsCheckpoint = !chunkHeader.isNative;
      if (chunkHeader.metaOffset == 0 || (needsCheckpoint && chunkHeader.cpOffset == 0)) {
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
      if (chunkHeader.cpOffset == 0) {
        chunkContext.onConstantPoolsReady();
      } else if (!readConstantPool(chunkStream, chunkHeader, listener)) {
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
    parse(stream, listener, null);
  }

  /**
   * Parses the chunks of {@code stream}. {@code streams}, when given, says where the container
   * streams the recording was joined from end, and which of them are recovered runs: a chunk is
   * read within the stream that holds it.
   */
  private void parse(RecordingStream stream, ChunkParserListener listener, ChunkStreams streams)
      throws IOException {
    if (stream.available() == 0) {
      return;
    }
    parseChunks(stream, listener, streams, true);
  }

  /**
   * The chunk loop of {@link #parse(RecordingStream, ChunkParserListener, ChunkStreams)}; {@code
   * recordingCallbacks} says whether it also makes the recording start and end callbacks, which a
   * caller that already made the start callback does not want.
   */
  private void parseChunks(
      RecordingStream stream,
      ChunkParserListener listener,
      ChunkStreams streams,
      boolean recordingCallbacks)
      throws IOException {
    long[] ends = streams != null ? streams.ends : null;
    List<Future<Boolean>> results = new ArrayList<>();
    try {
      if (recordingCallbacks) {
        listener.onRecordingStart(stream.getContext());
      }
      int chunkCounter = 1;
      int streamIndex = 0;
      while (stream.available() > 0) {
        long pos = stream.position();
        while (ends != null && streamIndex < ends.length - 1 && ends[streamIndex] <= pos) {
          streamIndex++;
        }
        long limit = ends != null ? ends[streamIndex] : pos + stream.available();
        long bridged = ChunkHeader.foreignChunkEnd(stream, pos, limit);
        if (bridged >= 0) {
          reportForeign(chunkCounter, pos, bridged);
          stream.position(bridged);
          continue;
        }
        boolean recovered = streams != null && streams.recovered[streamIndex];
        ChunkHeader header;
        try {
          header = new ChunkHeader(stream, chunkCounter, pos, limit - pos);
        } catch (IOException | java.io.UncheckedIOException e) {
          if (!recovered) {
            throw e;
          }
          resync(stream, pos, limit, e.getMessage());
          continue;
        }
        long headerSize = (stream.position() - header.offset);
        long left = limit - header.offset;
        if (recovered && (header.size > left || header.isUnfinishedTail(left))) {
          // In a run recovered from an incomplete container stream, a chunk that runs past the run
          // ends at a gap: a JFR chunk cannot be read without its end (VIREL spec §3.9.4).
          resync(stream, pos, limit, "the chunk runs past the run, into a gap");
          continue;
        }
        if (header.isUnfinishedTail(left)) {
          // The producer is still writing this chunk; every chunk before it is complete.
          reportUnfinished(header, left);
          listener.onUnfinishedChunk(stream.getContext(), header);
          if (ends == null || streamIndex == ends.length - 1) {
            break;
          }
          stream.position(limit); // it ends its container stream, not the ones after it
          continue;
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

        if (header.truncated) {
          // The data ends inside this native chunk: its whole events are read (VIREL spec
          // §3.9.4), and the torn rest of its stream is not another chunk.
          reportTruncated(header, left);
          stream.position(limit);
          if (header.size > headerSize && header.metaOffset == 0) {
            continue; // its metadata is in the lost tail: nothing in it can be decoded
          }
        } else {
          stream.position(header.offset + header.size);
        }
        RecordingStream chunkStream =
            stream.slice(
                header.offset,
                header.size,
                contextFactory.newContext(stream.getContext(), chunkCounter));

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
      if (recordingCallbacks) {
        listener.onRecordingEnd(stream.getContext());
      }
    }
  }

  /**
   * Skips, in a run recovered from an incomplete container stream, from the unreadable chunk
   * position {@code pos} to the next implemented chunk header in the run, or its end (VIREL spec
   * §3.9.4: "seek forward within the stream for the next recognized magic").
   */
  private static void resync(RecordingStream stream, long pos, long limit, String reason) {
    long next = ChunkHeader.nextImplementedChunk(stream, pos + 1, limit);
    log.warn(
        "Bytes {}..{} of a run recovered from an incomplete VIREL container stream are not read:"
            + " no readable chunk at {} ({})",
        pos,
        next,
        pos,
        reason);
    stream.position(next);
  }

  /** Says that a native chunk is cut short and only its whole events are read. */
  private static void reportTruncated(ChunkHeader header, long left) {
    log.warn(
        "Chunk {} at offset {} is cut short ({} byte(s) left{}); reading its events up to its last"
            + " whole event at {}{}",
        header.order,
        header.offset,
        left,
        header.streaming ? ", no END_OF_PARTITION" : "",
        header.offset + header.size,
        header.metaOffset == 0 && header.size > header.headerSize()
            ? "; its metadata is lost, so none is"
            : "");
  }

  /** Says that a foreign chunk (VIREL spec §3.9.5) spans {@code [from, to)} and is not read. */
  private static void reportForeign(int order, long from, long to) {
    log.warn(
        "Bytes {}..{} before chunk {} are a foreign chunk (another JFR or VIREL native major, or a"
            + " VIRL header without the native signature) and are not read",
        from,
        to,
        order);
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
    MetadataEvent m = new MetadataEvent(stream, forceConstantPools, header.isNative);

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
