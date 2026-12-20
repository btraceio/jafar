package io.jafar.parser.internal_api;

import io.jafar.utils.BytePacking;
import java.io.IOException;
import java.nio.ByteOrder;

/**
 * Represents the header of a JFR chunk.
 *
 * <p>A chunk header contains metadata about a JFR recording chunk, including version information,
 * timing data, and offsets to various sections.
 */
public final class ChunkHeader {
  /** Magic number for big-endian JFR chunks (FLR\0). */
  public static final int MAGIC_BE = BytePacking.pack(ByteOrder.BIG_ENDIAN, 'F', 'L', 'R', '\0');

  /**
   * Magic number of a VIREL native chunk ({@code VIRL}). The native header keeps the JFR layout of
   * offsets 4..67 and adds a 64-bit writer id: VIREL spec §3.9.2 (<a
   * href="https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md">{@code
   * doc/TraceContainerFormat.md}</a>).
   */
  public static final int MAGIC_VIRL = BytePacking.pack(ByteOrder.BIG_ENDIAN, 'V', 'I', 'R', 'L');

  /** The size of a VIREL native chunk header: the 68 JFR bytes and the writer id. */
  public static final int NATIVE_SIZE = 76;

  /** The native major this parser implements: 0, the VIREL draft (spec §3.9.2). */
  public static final int NATIVE_MAJOR = 0;

  /** The VIREL-native signature, bit 7 of the flags' high byte at offset 66 (spec §3.9.2). */
  static final int NATIVE_SIGNATURE = 0x80;

  /** The STREAMING flag, bit 2 of the flags' low byte at offset 67 (spec §3.9.6). */
  static final int FLAG_STREAMING = 0x04;

  /** The FINAL-CHUNK flag, bit 1 of the flags' low byte at offset 67 (spec §3.9.1, §3.9.2). */
  static final int FLAG_FINAL_CHUNK = 0x02;

  /** The registered END_OF_PARTITION event type id that ends a streaming chunk (spec §4.4). */
  public static final long END_OF_PARTITION = 8;

  /**
   * The size of the chunk header in bytes: magic (4), version (2 + 2), seven 64-bit fields (size,
   * constant pool offset, metadata offset, start nanos, duration, start ticks, frequency) and the
   * 32-bit features word.
   */
  public static final int SIZE = 68;

  /** The order/index of this chunk. */
  public final int order;

  /** The byte offset of this chunk in the recording. */
  public final long offset;

  /** The major version number of the JFR format. */
  public final short major;

  /** The minor version number of the JFR format. */
  public final short minor;

  /**
   * The total size of this chunk in bytes. For a streaming VIREL chunk, whose header declares 0,
   * this is the extent found by walking its events through END_OF_PARTITION (spec §3.9.6).
   */
  public final int size;

  /** Whether this is a VIREL native chunk ({@code VIRL}) rather than a JFR chunk. */
  public final boolean isNative;

  /** The writer id of a VIREL native chunk (0 = unspecified); 0 for a JFR chunk. */
  public final long writerId;

  /** Whether a VIREL native chunk's header is in the streaming state (spec §3.9.6). */
  public final boolean streaming;

  /**
   * Whether a streaming VIREL chunk ended with its END_OF_PARTITION event. Always {@code true} for
   * a finalized chunk and for JFR chunks.
   */
  public final boolean streamingComplete;

  /**
   * Whether the data ends inside this VIREL native chunk: a streaming chunk without its
   * END_OF_PARTITION, or a finalized one that declares more bytes than are left. Its {@link #size}
   * then runs to the end of its last whole event, which is what the parser reads (VIREL spec
   * section 3.9.4: "its content up to the last parseable event SHALL be consumed"); the torn rest
   * of the stream after it is not read. Always {@code false} for a JFR chunk.
   */
  public final boolean truncated;

  /** The offset to the constant pool section within this chunk. */
  public final int cpOffset;

  /** The offset to the metadata section within this chunk. */
  public final int metaOffset;

  /** The start time of this chunk in nanoseconds. */
  public final long startNanos;

  /** The duration of this chunk in nanoseconds. */
  public final long duration;

  /** The start time of this chunk in ticks. */
  public final long startTicks;

  /** The frequency of ticks for this chunk. */
  public final long frequency;

  /** Whether this chunk is compressed. */
  public final boolean compressed;

  /**
   * The file-state byte, the first byte of the features word (offset 64). The JVM keeps it non-zero
   * while it writes the chunk (255 while it rewrites the header) and sets it to 0 when the chunk is
   * finished; the JDK's own reader decides "finished" by it ({@code
   * jdk.jfr.internal.consumer.ChunkHeader.refresh()}, JDK 21).
   */
  public final int fileState;

  /**
   * Constructs a new ChunkHeader from the recording stream.
   *
   * @param recording the recording stream to read from
   * @param index the index/order of this chunk
   * @throws IOException if an I/O error occurs during construction
   */
  ChunkHeader(RecordingStream recording, int index) throws IOException {
    this(recording, index, recording.position());
  }

  /**
   * Constructs a new ChunkHeader from the recording stream, for a chunk at {@code offset} in the
   * recording: the stream holds the header alone, as when the recording is read from an {@code
   * InputStream}.
   *
   * @param recording the recording stream to read from, positioned at the chunk's first byte
   * @param index the index/order of this chunk
   * @param offset the chunk's offset in the recording
   * @throws IOException if an I/O error occurs during construction
   */
  ChunkHeader(RecordingStream recording, int index, long offset) throws IOException {
    this(recording, index, offset, recording.available());
  }

  /**
   * Constructs a new ChunkHeader from the recording stream, for a chunk at {@code offset} in the
   * recording whose data ends {@code available} bytes after its first byte: the end of the
   * recording, or of the container stream that holds the chunk.
   *
   * @param recording the recording stream to read from, positioned at the chunk's first byte
   * @param index the index/order of this chunk
   * @param offset the chunk's offset in the recording
   * @param available the bytes from the chunk's first byte to the end of its data; at most {@code
   *     recording.available()}
   * @throws IOException if an I/O error occurs during construction
   */
  ChunkHeader(RecordingStream recording, int index, long offset, long available)
      throws IOException {
    order = index;
    this.offset = offset;
    long left = Math.min(available, recording.available());
    // The magic is checked first, whenever there are four bytes to check: a file that is not a
    // recording at all should be told so ("Invalid JFR Magic Number"), whatever its length, and
    // only something that starts like a chunk can be a truncated one. The Go parser orders the two
    // checks the same way (checkMagic, then the header length).
    int magic = 0;
    if (left >= Integer.BYTES) {
      magic = recording.readInt();
      if (magic != MAGIC_BE && magic != MAGIC_VIRL) {
        throw new IOException("Invalid JFR Magic Number: " + Integer.toHexString(magic));
      }
    }
    isNative = magic == MAGIC_VIRL;
    int headerSize = isNative ? NATIVE_SIZE : SIZE;
    if (left < headerSize) {
      // Reading on would run off the end of the data half-way through a field.
      throw new IOException(
          "Truncated chunk "
              + index
              + " at offset "
              + offset
              + ": "
              + left
              + " byte(s) left, "
              + headerSize
              + " needed for a chunk header");
    }
    major = recording.readShort();
    minor = recording.readShort();
    long declaredSize = recording.readLong();
    long declaredCpOffset = recording.readLong();
    long declaredMetaOffset = recording.readLong();
    startNanos = recording.readLong();
    duration = recording.readLong();
    startTicks = recording.readLong();
    frequency = recording.readLong();
    int features = recording.readInt();
    fileState = features >>> 24;
    boolean streamingFlag = false;
    if (isNative) {
      int flagsHigh = (features >>> 8) & 0xFF;
      int flagsLow = features & 0xFF;
      // A VIRL chunk without the signature, or of a native major this parser does not implement,
      // is foreign (spec §3.9.5): it must not be read by these rules.
      if ((flagsHigh & NATIVE_SIGNATURE) == 0 || major != NATIVE_MAJOR) {
        throw new IOException(
            "Chunk "
                + index
                + " at offset "
                + offset
                + " is a VIREL chunk of native major "
                + major
                + ((flagsHigh & NATIVE_SIGNATURE) == 0 ? " without the native signature" : "")
                + "; only native major "
                + NATIVE_MAJOR
                + " is supported");
      }
      writerId = recording.readLong();
      // The varint regime is mandatory in native major 0 (spec §3.9.2).
      compressed = true;
      streamingFlag = (flagsLow & FLAG_STREAMING) != 0;
      streaming = streamingFlag && declaredSize == 0;
    } else {
      writerId = 0;
      compressed = features != 0;
      streaming = false;
    }
    boolean complete = true;
    boolean cut = false;
    if (streamingFlag && !streaming && declaredSize <= left && declaredCpOffset == 0) {
      // Caught mid-finalization (spec §3.9.6): the size is written, and authoritative, but the
      // other posthoc fields, written in no fixed order, may not be yet. The last state snapshot is
      // then found by the same walk as for a streaming chunk, within the declared size.
      declaredCpOffset = walkEvents(recording, declaredSize)[2];
    }
    if (streaming || (isNative && declaredSize > left)) {
      // A streaming chunk's header is never patched: its extent and its last state snapshot are
      // found by walking its size-prefixed events through END_OF_PARTITION (spec §3.9.6). A
      // non-zero size is authoritative even while the flag is still set (mid-finalization).
      // A chunk the data ends inside - a streaming one without END_OF_PARTITION, or a finalized
      // one declaring more than is left - ends at its last whole event (spec §3.9.4).
      long[] walked = walkEvents(recording, left);
      boolean terminated = walked[1] != 0;
      cut = !streaming || !terminated;
      complete = !streaming || terminated;
      declaredSize = walked[0];
      if (declaredCpOffset == 0 || declaredCpOffset >= declaredSize) {
        declaredCpOffset = walked[2];
      }
      if (declaredMetaOffset >= declaredSize) {
        declaredMetaOffset = 0; // the metadata is in the lost tail
      }
    }
    streamingComplete = complete;
    truncated = cut;
    // The three fields are 64-bit in the file and int here. Narrowing first and validating after
    // would let a corrupted value wrap into a plausible one - or into zero, where the chunk loop
    // never advances.
    if (declaredSize < headerSize || declaredSize > Integer.MAX_VALUE) {
      throw new IOException(
          "Chunk "
              + index
              + " at offset "
              + offset
              + " declares size "
              + declaredSize
              + "; a chunk is at least its "
              + headerSize
              + "-byte header and at most "
              + Integer.MAX_VALUE
              + " bytes");
    }
    size = (int) declaredSize;
    cpOffset = offsetInChunk(index, "constant pool", declaredCpOffset, declaredSize, headerSize);
    metaOffset = offsetInChunk(index, "metadata", declaredMetaOffset, declaredSize, headerSize);
  }

  /**
   * Walks a native chunk's events from the end of its header through its END_OF_PARTITION event or
   * the end of its data, {@code available} bytes after its first byte. Leaves the stream positioned
   * at the end of the header.
   *
   * @return {extent in bytes, 1 if END_OF_PARTITION was found else 0, chunk-relative offset of the
   *     last state snapshot or 0}; an unterminated chunk's extent runs to the end of its last whole
   *     event
   */
  private static long[] walkEvents(RecordingStream recording, long available) {
    long headerEnd = recording.position();
    long end = headerEnd - NATIVE_SIZE + available;
    long pos = headerEnd;
    long lastSnapshot = 0;
    long chunkStart = headerEnd - NATIVE_SIZE;
    boolean terminated = false;
    try {
      while (pos < end) {
        recording.position(pos);
        long eventSize = recording.readVarint();
        // An event holds its size and at least a type id: one no larger than its own size field is
        // not an event (the InputStream reader stops at it the same way), and stepping over it
        // would read the type from the next event's bytes.
        if (eventSize <= recording.position() - pos || eventSize > end - pos) {
          break; // a torn or incomplete event at the end of the data, or not an event
        }
        long type = recording.readVarint();
        if (type == 1) {
          lastSnapshot = pos - chunkStart;
        }
        pos += eventSize;
        if (type == END_OF_PARTITION) {
          terminated = true;
          break;
        }
      }
    } catch (java.io.UncheckedIOException e) {
      // a varint cut off by the end of the data: the chunk ends before it
    }
    recording.position(headerEnd);
    // pos is the end of the last whole event: the chunk's extent if it was cut, and a reader
    // consumes its events up to there (spec §3.9.4). The torn rest is not another chunk.
    return new long[] {pos - chunkStart, terminated ? 1 : 0, lastSnapshot};
  }

  /**
   * Where the chunk stream continues if the chunk at {@code pos} is foreign (VIREL spec section
   * 3.9.5): a {@code VIRL} chunk without the native signature or of a native major other than
   * {@value #NATIVE_MAJOR}, or a {@code FLR\0} chunk of a JFR major other than 1 or 2. Such a chunk
   * must not be read, and its own size field cannot be trusted, so the reader bridges over it by
   * scanning for the next {@code FLR\0} or {@code VIRL} whose magic and signature identify an
   * implemented class: {@code VIRL} with the signature set and native major 0, or {@code FLR\0}
   * with the signature clear and major 1 or 2.
   *
   * <p>Returns -1 when {@code pos} holds an implemented chunk, or anything that is not a whole
   * chunk header of either magic: the constructor reports those. Leaves the stream at {@code pos}.
   *
   * @param recording the recording
   * @param pos the offset of the chunk
   * @param limit the end of the chunk stream that holds it
   * @return -1, or the offset of the next implemented chunk, or {@code limit} if there is none
   */
  static long foreignChunkEnd(RecordingStream recording, long pos, long limit) {
    if (!foreignAt(recording, pos, limit)) {
      recording.position(pos);
      return -1;
    }
    byte[] header = new byte[NATIVE_SIZE];
    long next = limit;
    for (long q = pos + 1; q + 4 <= limit; q++) {
      if (chunkClass(recording, q, limit, header, true) == IMPLEMENTED) {
        next = q;
        break;
      }
    }
    recording.position(pos);
    return next;
  }

  /**
   * The offset of the first header of an implemented chunk class at or after {@code from} and
   * before {@code limit} (a scan candidate, spec section 3.9.5), or {@code limit} if there is none.
   * Leaves the stream at the offset returned.
   */
  static long nextImplementedChunk(RecordingStream recording, long from, long limit) {
    byte[] header = new byte[NATIVE_SIZE];
    for (long q = from; q + 4 <= limit; q++) {
      recording.position(q);
      int magic = recording.readInt();
      if ((magic == MAGIC_VIRL || magic == MAGIC_BE)
          && chunkClass(recording, q, limit, header, true) == IMPLEMENTED) {
        recording.position(q);
        return q;
      }
    }
    recording.position(limit);
    return limit;
  }

  /** {@link #chunkClass(byte[], int, int, boolean)}: an implemented chunk. */
  static final int IMPLEMENTED = 0;

  /** {@link #chunkClass(byte[], int, int, boolean)}: a foreign chunk (spec section 3.9.5). */
  static final int FOREIGN = 1;

  /** {@link #chunkClass(byte[], int, int, boolean)}: no whole chunk header of either magic. */
  static final int NOT_A_CHUNK = 2;

  /**
   * Whether a foreign chunk starts at {@code pos}: {@link #chunkClass(byte[], int, int, boolean)}
   * at a chunk boundary, read in place, so that the check every chunk passes allocates nothing.
   */
  private static boolean foreignAt(RecordingStream recording, long pos, long limit) {
    if (limit - pos < SIZE) {
      return false;
    }
    recording.position(pos);
    int magic = recording.readInt();
    boolean nativeMagic = magic == MAGIC_VIRL;
    if (!nativeMagic && magic != MAGIC_BE) {
      return false;
    }
    if (nativeMagic && limit - pos < NATIVE_SIZE) {
      return false;
    }
    int major = recording.readShort() & 0xFFFF;
    if (!nativeMagic) {
      return major != 1 && major != 2;
    }
    recording.position(pos + 66);
    return (recording.read() & NATIVE_SIGNATURE) == 0 || major != NATIVE_MAJOR;
  }

  private static int chunkClass(
      RecordingStream recording, long pos, long limit, byte[] header, boolean candidate) {
    int n = (int) Math.min(header.length, limit - pos);
    if (n < 4) {
      return NOT_A_CHUNK;
    }
    recording.position(pos);
    recording.read(header, 0, n);
    return chunkClass(header, 0, n, candidate);
  }

  /**
   * The class of the chunk header at {@code pos} in {@code b}, whose valid bytes end at {@code
   * limit}: {@link #IMPLEMENTED}, {@link #FOREIGN} or {@link #NOT_A_CHUNK}. {@code candidate}
   * applies the whole rule of a scan candidate (spec section 3.9.5, item 2), which also asks a JFR
   * header for a clear signature; at a chunk boundary the JFR signature bit is not checked, so that
   * no JFR recording this parser read before is refused for a bit its producer may have left set.
   */
  static int chunkClass(byte[] b, int pos, int limit, boolean candidate) {
    if (limit - pos < 4) {
      return NOT_A_CHUNK;
    }
    boolean nativeMagic =
        b[pos] == 'V' && b[pos + 1] == 'I' && b[pos + 2] == 'R' && b[pos + 3] == 'L';
    boolean jfrMagic = b[pos] == 'F' && b[pos + 1] == 'L' && b[pos + 2] == 'R' && b[pos + 3] == 0;
    if (!nativeMagic && !jfrMagic) {
      return NOT_A_CHUNK;
    }
    if (limit - pos < (nativeMagic ? NATIVE_SIZE : SIZE)) {
      return NOT_A_CHUNK;
    }
    int major = ((b[pos + 4] & 0xFF) << 8) | (b[pos + 5] & 0xFF);
    boolean signature = (b[pos + 66] & NATIVE_SIGNATURE) != 0;
    if (nativeMagic) {
      return signature && major == NATIVE_MAJOR ? IMPLEMENTED : FOREIGN;
    }
    if (candidate && signature) {
      return FOREIGN;
    }
    return major == 1 || major == 2 ? IMPLEMENTED : FOREIGN;
  }

  /**
   * The bias subtracted from an event's tick value before it is scaled to nanoseconds and added to
   * {@link #startNanos}. JFR ticks are absolute on the producer's counter, so the bias is {@link
   * #startTicks}; VIREL native ticks are chunk-relative, so it is 0 (spec §4.2).
   *
   * @return the tick value that corresponds to {@link #startNanos}
   */
  public long tickOrigin() {
    return isNative ? 0 : startTicks;
  }

  /**
   * The size of this chunk's header: {@link #NATIVE_SIZE} for a VIREL native chunk, {@link #SIZE}
   * for a JFR chunk.
   *
   * @return the header size in bytes
   */
  public int headerSize() {
    return isNative ? NATIVE_SIZE : SIZE;
  }

  /**
   * Whether the header carries a producer's mark of a chunk still being written: no duration yet
   * (async-profiler's placeholder header, {@code flightRecorder.cpp} {@code writeHeader}, writes 0
   * until {@code finishChunk} patches it), or a non-zero {@linkplain #fileState file state} (the
   * JVM's). The mark alone decides nothing: {@link #isUnfinishedTail} also asks for the evidence in
   * the layout.
   *
   * @return whether the chunk is marked as unfinished
   */
  public boolean markedUnfinished() {
    if (isNative) {
      // A finalized native chunk may leave its duration 0 (unknown, spec §3.9.6); only the seqlock
      // state and a streaming chunk without its terminator mark one as still being written.
      return fileState != 0 || !streamingComplete;
    }
    return duration == 0 || fileState != 0;
  }

  /**
   * Whether this is an unfinished last chunk that a reader skips instead of rejecting: it is
   * {@linkplain #markedUnfinished() marked unfinished}, and either declares more bytes than are
   * left ({@code left}, counted from the chunk's first byte; async-profiler declares 1 GiB until it
   * finishes the chunk) or has a payload but no metadata or constant-pool offset yet and ends
   * exactly at the end of the data. A header-only chunk is the empty chunk the parser already
   * passes over. An unfinished chunk with another chunk after it is not a tail, and stays an error.
   *
   * @param left the bytes from this chunk's first byte to the end of the recording
   * @return whether the chunk is an unfinished tail
   */
  public boolean isUnfinishedTail(long left) {
    if (!markedUnfinished()) {
      return false;
    }
    if (isNative) {
      // A native chunk the data ends inside is read up to its last whole event (spec §3.9.4).
      return false;
    }
    // A header-only chunk (size == SIZE) keeps the empty-chunk path: no payload, nothing to skip.
    return size > left || (size > SIZE && (metaOffset == 0 || cpOffset == 0) && size == left);
  }

  /**
   * Narrows a chunk-relative offset from the header. Zero is kept: an unfinished chunk has no
   * metadata or checkpoint yet, and whether that is acceptable is for the code that follows the
   * offset to decide. Anything else has to point past the header and inside the chunk.
   */
  private static int offsetInChunk(
      int index, String what, long value, long chunkSize, int headerSize) throws IOException {
    if (value != 0 && (value < headerSize || value >= chunkSize)) {
      throw new IOException(
          "Chunk "
              + index
              + ": "
              + what
              + " offset "
              + value
              + " is outside the chunk (size "
              + chunkSize
              + ")");
    }
    return (int) value;
  }

  @Override
  public String toString() {
    return "ChunkHeader{"
        + "major="
        + major
        + ", minor="
        + minor
        + ", size="
        + size
        + ", offset="
        + offset
        + ", cpOffset="
        + cpOffset
        + ", metaOffset="
        + metaOffset
        + ", startNanos="
        + startNanos
        + ", duration="
        + duration
        + ", startTicks="
        + startTicks
        + ", frequency="
        + frequency
        + ", compressed="
        + compressed
        + ", fileState="
        + fileState
        + (isNative
            ? ", native, writerId=0x"
                + Long.toHexString(writerId)
                + (streaming ? ", streaming" + (streamingComplete ? "" : " (incomplete)") : "")
                + (truncated ? ", truncated" : "")
            : "")
        + '}';
  }
}
