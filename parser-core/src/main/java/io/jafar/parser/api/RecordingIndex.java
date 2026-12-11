package io.jafar.parser.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Per-chunk statistics of one recording, and the identity of the file they describe: what a sidecar
 * index stores so that event counts, the presence of a type and its time bounds can be answered
 * without reading the recording, and so that a parse can skip the chunks that cannot hold what it
 * wants ({@link UntypedJafarParser#withIndex}).
 *
 * <p>Built by {@link UntypedJafarParser#buildIndex()} from one pass over the event headers; stored
 * and read with {@link #write(OutputStream)} and {@link #read(InputStream)}. The identity — the
 * recording's size and modification time, a SHA-256 digest of every chunk's 68 header bytes, and
 * the Jafar build that made the index ({@link #currentBuilder()}) — lets a caller check that an
 * index still describes a file: see {@link #describes(Fingerprint)}. The identity does not
 * authenticate the counts: anyone who can write an index can make it lie, so only read one from a
 * place the user controls.
 *
 * <p>Immutable and thread-safe. The file format is documented in {@code
 * doc/plans/jfr-sidecar-index.md}, section 6.
 */
public final class RecordingIndex {
  /** The version of the binary layout {@link #write} produces and {@link #read} accepts. */
  public static final int FORMAT_VERSION = 1;

  private final long recordingSize;
  private final long mtimeMillis;
  private final byte[] chunkHeaderDigest;
  private final String builder;
  private final List<ChunkStats> chunks;

  /**
   * Creates an index.
   *
   * @param recordingSize the recording's size in bytes
   * @param mtimeMillis the recording's last-modified time, in milliseconds since the epoch
   * @param chunkHeaderDigest the SHA-256 digest of every chunk's 68 header bytes, in file order
   *     (see {@link Fingerprint#chunkHeaderDigest()}); 32 bytes, copied
   * @param builder the Jafar build that computed the statistics ({@link #currentBuilder()})
   * @param chunks the chunks in file order, copied
   * @throws IllegalArgumentException if the digest is not 32 bytes or a chunk is null
   */
  public RecordingIndex(
      long recordingSize,
      long mtimeMillis,
      byte[] chunkHeaderDigest,
      String builder,
      List<ChunkStats> chunks) {
    if (chunkHeaderDigest == null || chunkHeaderDigest.length != Fingerprint.DIGEST_LENGTH) {
      throw new IllegalArgumentException("the chunk header digest must be 32 bytes");
    }
    if (builder == null) {
      throw new IllegalArgumentException("builder");
    }
    List<ChunkStats> copy = new ArrayList<>(chunks);
    for (ChunkStats chunk : copy) {
      if (chunk == null) {
        throw new IllegalArgumentException("null chunk");
      }
    }
    this.recordingSize = recordingSize;
    this.mtimeMillis = mtimeMillis;
    this.chunkHeaderDigest = chunkHeaderDigest.clone();
    this.builder = builder;
    this.chunks = Collections.unmodifiableList(copy);
  }

  /**
   * The Jafar build running now, as an index records it: the parser's version, and its source
   * commit when the build knew it. An index made by another build may convert a value differently,
   * so callers treat it as stale.
   *
   * @return the build identifier, never empty
   */
  public static String currentBuilder() {
    return BuildInfo.BUILDER;
  }

  /**
   * Walks the chunk headers of {@code recording} and digests them; reads 68 bytes per chunk and no
   * event.
   *
   * @param recording a recording file
   * @return the recording's fingerprint
   * @throws IOException if the file cannot be read
   */
  public static Fingerprint fingerprint(Path recording) throws IOException {
    return Fingerprint.of(recording);
  }

  /**
   * The recording's size in bytes when the index was built.
   *
   * @return the size
   */
  public long recordingSize() {
    return recordingSize;
  }

  /**
   * The recording's last-modified time when the index was built, in epoch milliseconds.
   *
   * @return the modification time
   */
  public long mtimeMillis() {
    return mtimeMillis;
  }

  /**
   * The SHA-256 digest of every chunk's 68 header bytes, in file order.
   *
   * @return a copy of the 32-byte digest
   */
  public byte[] chunkHeaderDigest() {
    return chunkHeaderDigest.clone();
  }

  /**
   * The Jafar build that computed the statistics.
   *
   * @return the builder, as {@link #currentBuilder()} gave it then
   */
  public String builder() {
    return builder;
  }

  /**
   * The chunks, in file order.
   *
   * @return an unmodifiable list
   */
  public List<ChunkStats> chunks() {
    return chunks;
  }

  /**
   * The chunk whose {@link ChunkStats#order() order} is {@code order}, or {@code null}.
   *
   * @param order a chunk's order, from 1
   * @return the chunk, or {@code null} when the index has none of that order
   */
  public ChunkStats chunk(int order) {
    if (order >= 1 && order <= chunks.size()) {
      ChunkStats candidate = chunks.get(order - 1);
      if (candidate.order() == order) {
        return candidate;
      }
    }
    for (ChunkStats chunk : chunks) {
      if (chunk.order() == order) {
        return chunk;
      }
    }
    return null;
  }

  /**
   * Whether the index covers a whole, finished recording: chunks numbered 1, 2, ... in order, each
   * starting where the previous one ended, the last ending at {@link #recordingSize()}, and every
   * chunk finished (a positive duration). Only such an index can be written or read.
   *
   * @return {@code true} for a complete index
   */
  public boolean isComplete() {
    long expectedOffset = 0;
    for (int i = 0; i < chunks.size(); i++) {
      ChunkStats chunk = chunks.get(i);
      if (chunk.order() != i + 1
          || chunk.offset() != expectedOffset
          || chunk.size() <= 0
          || chunk.durationNanos() <= 0) {
        return false;
      }
      expectedOffset += chunk.size();
    }
    return !chunks.isEmpty() && expectedOffset == recordingSize;
  }

  /**
   * Whether this index describes the file {@code fingerprint} was taken of: same size, same
   * modification time, same chunk headers in the same places, built by the running Jafar.
   *
   * @param fingerprint the fingerprint of the file as it is now
   * @return {@code true} when the index may answer for that file
   */
  public boolean describes(Fingerprint fingerprint) {
    return mismatch(fingerprint) == null;
  }

  /**
   * Why this index does not describe the file {@code fingerprint} was taken of, or {@code null}
   * when it does (see {@link #describes}).
   *
   * @param fingerprint the fingerprint of the file as it is now
   * @return a short reason, or {@code null}
   */
  public String mismatch(Fingerprint fingerprint) {
    if (!builder.equals(currentBuilder())) {
      return "built by " + builder + ", running " + currentBuilder();
    }
    if (recordingSize != fingerprint.size()) {
      return "recording size " + fingerprint.size() + ", indexed " + recordingSize;
    }
    if (mtimeMillis != fingerprint.mtimeMillis()) {
      return "recording modified at " + fingerprint.mtimeMillis() + ", indexed " + mtimeMillis;
    }
    if (!fingerprint.isComplete()) {
      return "the recording is not complete (an unfinished chunk, or bytes after the last chunk)";
    }
    if (!Arrays.equals(chunkHeaderDigest, fingerprint.chunkHeaderDigest())) {
      return "chunk headers differ";
    }
    if (chunks.size() != fingerprint.chunkCount()) {
      return "recording has " + fingerprint.chunkCount() + " chunks, indexed " + chunks.size();
    }
    for (int i = 0; i < chunks.size(); i++) {
      ChunkStats chunk = chunks.get(i);
      if (chunk.order() != i + 1
          || chunk.offset() != fingerprint.chunkOffset(i)
          || chunk.size() != fingerprint.chunkSize(i)) {
        return "chunk " + (i + 1) + " is not where the index puts it";
      }
    }
    return null;
  }

  /**
   * The number of events of every type with at least one event, over all chunks.
   *
   * @return event counts by type name, in name order
   */
  public SortedMap<String, Long> counts() {
    SortedMap<String, Long> totals = new TreeMap<>();
    for (ChunkStats chunk : chunks) {
      for (int i = 0; i < chunk.typeCount(); i++) {
        Long sum = totals.get(chunk.typeName(i));
        totals.put(chunk.typeName(i), (sum == null ? 0L : sum) + chunk.count(i));
      }
    }
    return totals;
  }

  /**
   * The bytes taken by the events of every type with at least one event, over all chunks.
   *
   * @return byte totals by type name, in name order
   */
  public SortedMap<String, Long> bytes() {
    SortedMap<String, Long> totals = new TreeMap<>();
    for (ChunkStats chunk : chunks) {
      for (int i = 0; i < chunk.typeCount(); i++) {
        Long sum = totals.get(chunk.typeName(i));
        totals.put(chunk.typeName(i), (sum == null ? 0L : sum) + chunk.bytes(i));
      }
    }
    return totals;
  }

  /**
   * The number of events of the type named {@code typeName}, over all chunks.
   *
   * @param typeName a fully qualified event type name
   * @return the event count; 0 when the recording holds none
   */
  public long count(String typeName) {
    long total = 0;
    for (ChunkStats chunk : chunks) {
      total += chunk.count(typeName);
    }
    return total;
  }

  /**
   * Writes the index in the binary format {@link #read} reads: big-endian, with a magic, the format
   * version, the identity, a string table, the chunks and a CRC-32 trailer.
   *
   * @param out where to write; not closed
   * @throws IOException if writing fails
   * @throws IllegalStateException if the index is not {@link #isComplete() complete}
   */
  public void write(OutputStream out) throws IOException {
    if (!isComplete()) {
      throw new IllegalStateException(
          "an index of an incomplete recording is never written: an unfinished chunk, or chunks"
              + " that do not cover the file");
    }
    RecordingIndexCodec.write(this, out);
  }

  /**
   * Reads an index written by {@link #write}. The input is treated as untrusted: every length is
   * checked against the bytes present before anything is allocated for it, the CRC must match, the
   * chunks must be complete and consistent ({@link #isComplete()}), and every count and byte total
   * must fit in its chunk. Anything else fails.
   *
   * <p>Reads {@code in} to its end; does not close it.
   *
   * @param in the serialized index
   * @return the index
   * @throws IOException if the input is not a well-formed, complete index of this format version
   */
  public static RecordingIndex read(InputStream in) throws IOException {
    return RecordingIndexCodec.read(in);
  }

  /**
   * The identity of a recording file as it is now: its size, modification time, and the SHA-256
   * digest and positions of its chunk headers, from a walk over the headers alone (68 bytes per
   * chunk). See {@link RecordingIndex#describes}.
   */
  public static final class Fingerprint {
    /** The length of {@link #chunkHeaderDigest()}: SHA-256. */
    public static final int DIGEST_LENGTH = 32;

    private static final int HEADER_SIZE = 68;
    private static final int MAGIC = 0x464C5200; // "FLR\0"

    private final long size;
    private final long mtimeMillis;
    private final byte[] digest;
    private final long[] offsets;
    private final long[] sizes;
    private final boolean complete;

    private Fingerprint(
        long size,
        long mtimeMillis,
        byte[] digest,
        long[] offsets,
        long[] sizes,
        boolean complete) {
      this.size = size;
      this.mtimeMillis = mtimeMillis;
      this.digest = digest;
      this.offsets = offsets;
      this.sizes = sizes;
      this.complete = complete;
    }

    static Fingerprint of(Path recording) throws IOException {
      java.security.MessageDigest sha;
      try {
        sha = java.security.MessageDigest.getInstance("SHA-256");
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IOException("SHA-256 is not available", e);
      }
      long mtime = java.nio.file.Files.getLastModifiedTime(recording).toMillis();
      long[] offsets = new long[16];
      long[] sizes = new long[16];
      int count = 0;
      boolean complete = true;
      long fileSize;
      try (java.nio.channels.FileChannel channel =
          java.nio.channels.FileChannel.open(recording, java.nio.file.StandardOpenOption.READ)) {
        fileSize = channel.size();
        java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(HEADER_SIZE); // big-endian
        long position = 0;
        while (position < fileSize) {
          if (fileSize - position < HEADER_SIZE) {
            complete = false; // bytes after the last chunk that cannot be a chunk
            break;
          }
          header.clear();
          while (header.hasRemaining()) {
            if (channel.read(header, position + header.position()) < 0) {
              throw new java.io.EOFException("recording shrank while its headers were read");
            }
          }
          long chunkSize = header.getLong(8);
          if (header.getInt(0) != MAGIC
              || chunkSize < HEADER_SIZE
              || chunkSize > fileSize - position) {
            complete = false; // not a chunk, or one that runs past the end of the file
            break;
          }
          if (header.getLong(40) <= 0) {
            complete = false; // the chunk was never finished: no duration
          }
          sha.update(header.array(), 0, HEADER_SIZE);
          if (count == offsets.length) {
            offsets = Arrays.copyOf(offsets, count * 2);
            sizes = Arrays.copyOf(sizes, count * 2);
          }
          offsets[count] = position;
          sizes[count] = chunkSize;
          count++;
          position += chunkSize;
        }
      }
      if (count == 0) {
        complete = false;
      }
      return new Fingerprint(
          fileSize,
          mtime,
          sha.digest(),
          Arrays.copyOf(offsets, count),
          Arrays.copyOf(sizes, count),
          complete);
    }

    /**
     * The file's size in bytes.
     *
     * @return the size
     */
    public long size() {
      return size;
    }

    /**
     * The file's last-modified time, in epoch milliseconds.
     *
     * @return the modification time
     */
    public long mtimeMillis() {
      return mtimeMillis;
    }

    /**
     * The SHA-256 digest of every chunk header read, in file order.
     *
     * @return a copy of the 32-byte digest
     */
    public byte[] chunkHeaderDigest() {
      return digest.clone();
    }

    /**
     * The number of chunk headers read.
     *
     * @return the chunk count
     */
    public int chunkCount() {
      return offsets.length;
    }

    /**
     * The offset of chunk {@code i}, from 0.
     *
     * @param i the chunk's position, from 0
     * @return its offset
     */
    public long chunkOffset(int i) {
      return offsets[i];
    }

    /**
     * The size chunk {@code i}'s header declares, from 0.
     *
     * @param i the chunk's position, from 0
     * @return its size
     */
    public long chunkSize(int i) {
      return sizes[i];
    }

    /**
     * Whether the file is a finished recording: chunks that cover it exactly, each with a duration.
     * An index is never written for anything else.
     *
     * @return {@code true} for a complete recording
     */
    public boolean isComplete() {
      return complete;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Fingerprint)) {
        return false;
      }
      Fingerprint other = (Fingerprint) o;
      return size == other.size
          && mtimeMillis == other.mtimeMillis
          && complete == other.complete
          && Arrays.equals(digest, other.digest)
          && Arrays.equals(offsets, other.offsets)
          && Arrays.equals(sizes, other.sizes);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(size) + Arrays.hashCode(digest);
    }

    @Override
    public String toString() {
      return "Fingerprint{size="
          + size
          + ", mtime="
          + mtimeMillis
          + ", chunks="
          + offsets.length
          + ", complete="
          + complete
          + '}';
    }
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof RecordingIndex)) {
      return false;
    }
    RecordingIndex other = (RecordingIndex) o;
    return recordingSize == other.recordingSize
        && mtimeMillis == other.mtimeMillis
        && Arrays.equals(chunkHeaderDigest, other.chunkHeaderDigest)
        && builder.equals(other.builder)
        && chunks.equals(other.chunks);
  }

  @Override
  public int hashCode() {
    return 31 * (31 * Long.hashCode(recordingSize) + Arrays.hashCode(chunkHeaderDigest))
        + chunks.hashCode();
  }

  @Override
  public String toString() {
    long events = 0;
    for (Map.Entry<String, Long> e : counts().entrySet()) {
      events += e.getValue();
    }
    return "RecordingIndex{size="
        + recordingSize
        + ", mtime="
        + mtimeMillis
        + ", chunks="
        + chunks.size()
        + ", events="
        + events
        + ", builder="
        + builder
        + '}';
  }
}
