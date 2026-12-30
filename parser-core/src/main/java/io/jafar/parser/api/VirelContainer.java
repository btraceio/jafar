package io.jafar.parser.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * A VIREL container ({@code VIRC} file): a header and records that frame streams of any payload
 * format side by side - native VIREL, JFR, Go traces, Perfetto, OTLP - without converting them.
 *
 * <p>This reader implements container major 0 of the VIREL draft specification (<a
 * href="https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md">{@code
 * doc/TraceContainerFormat.md}</a> §3, whose container numerics are still marked PROPOSED there):
 * it validates the header and every record by their CRC-32C, recovers past damage by scanning for
 * the next valid record, merges each stream's descriptors, and extracts any stream byte-exactly. It
 * never interprets payload bytes; the chunk streams ({@code virel} and {@code jfr}) are what the
 * Jafar parser then reads, see {@link #chunkStreams()}. The manifest is not consulted: it only
 * accelerates reading, and the records are authoritative (spec §3.5).
 *
 * <p>The whole container is held in memory, so it must be smaller than 2 GiB.
 */
public final class VirelContainer {
  /** The container signature, {@code VIRC\r\n\x1a\n} (spec §3.2). */
  private static final byte[] SIGNATURE = {'V', 'I', 'R', 'C', '\r', '\n', 0x1A, '\n'};

  /** The container major this reader implements. */
  public static final int MAJOR = 0;

  private static final int CONTAINER_HEADER = 32;
  private static final int RECORD_MAGIC = 0x56524543; // "VREC"
  private static final int RECORD_HEADER = 56;

  /** Record kinds (spec §3.3.1). */
  static final int KIND_STREAM = 1;

  static final int KIND_DATA = 2;
  static final int KIND_END = 4;

  /** Record kind MANIFEST (spec §3.3.1). */
  static final int KIND_MANIFEST = 3;

  /** Record flags (spec §3.3). */
  static final int FLAG_STREAM_END = 1;

  static final int FLAG_PAYLOAD_CRC = 2;

  /** The largest array a JVM allocates. */
  private static final long MAX_ARRAY = Integer.MAX_VALUE - 8;

  /** The system property that sets {@link #maxDecodedBytes()}. */
  public static final String MAX_DECODED_PROPERTY = "jafar.virel.maxDecodedBytes";

  /** The default of {@link #maxDecodedBytes()}: 1 GiB. */
  public static final long DEFAULT_MAX_DECODED_BYTES = 1L << 30;

  private static final int STATE_OPEN = 0xFF;
  private static final int STATE_CLOSED = 0x00;

  /** Keys a later STREAM record may give again with another value (spec §3.4). */
  private static final List<String> REPEATABLE_KEYS =
      java.util.Arrays.asList("clock-anchor", "derived-from");

  /** The payload formats whose streams are chunk streams the Jafar parser reads (spec §3.9). */
  public static final List<String> CHUNK_FORMATS =
      Collections.unmodifiableList(java.util.Arrays.asList("virel", "jfr"));

  private final byte[] data;
  private final int minor;
  private final long containerId;
  private final boolean clean;
  private final List<long[]> damaged = new ArrayList<>();
  private final List<String> errors = new ArrayList<>();
  private final Map<Long, Stream> streams = new TreeMap<>();

  /** One record header, validated (spec §3.3, §3.7). */
  private static final class Record {
    long offset;
    int kind;
    long streamId;
    long sequence;
    int flags;
    int payloadStart;
    int payloadEnd;
    int headerSize;
    boolean truncated;
    boolean crcOk = true;
  }

  /**
   * A run of a stream's surviving DATA records: consecutive sequence numbers, no gap inside; see
   * {@link Stream#runs()}.
   */
  public static final class Run {
    private final Stream stream;
    private final List<Record> records;

    private Run(Stream stream, List<Record> records) {
      this.stream = stream;
      this.records = records;
    }

    /**
     * The sequence number of the run's first record; 0 when the run starts the stream.
     *
     * @return the first sequence number
     */
    public long firstSequence() {
      return records.get(0).sequence;
    }

    /**
     * The sequence number of the run's last record.
     *
     * @return the last sequence number
     */
    public long lastSequence() {
      return records.get(records.size() - 1).sequence;
    }

    /**
     * Whether the run ends the stream: its last record carries STREAM_END and is not cut short.
     *
     * @return {@code true} when nothing of the stream follows the run
     */
    public boolean endsStream() {
      Record last = records.get(records.size() - 1);
      return (last.flags & FLAG_STREAM_END) != 0 && !last.truncated;
    }

    /**
     * The run's payload bytes, concatenated in sequence order, as stored.
     *
     * @return the bytes
     * @throws IOException if the run is longer than an array can hold
     */
    public byte[] extract() throws IOException {
      long n = 0;
      for (Record r : records) {
        n += r.payloadEnd - r.payloadStart;
      }
      if (n > MAX_ARRAY) {
        throw new IOException(
            "stream " + stream.id + " run holds " + n + " bytes, more than an array can");
      }
      byte[] out = new byte[(int) n];
      int pos = 0;
      for (Record r : records) {
        int len = r.payloadEnd - r.payloadStart;
        System.arraycopy(stream.container, r.payloadStart, out, pos, len);
        pos += len;
      }
      return out;
    }

    /**
     * The run's bytes with the stream's content encoding undone, at most {@code limit} of them.
     * {@code identity} is returned as extracted. {@code gzip} can be decoded only from the start of
     * the stream, so only a run with {@link #firstSequence()} 0 decodes; if the run ends before the
     * gzip data does, the output decoded up to there is returned.
     *
     * @param limit the most decoded bytes to produce
     * @return the decoded bytes
     * @throws IOException if the encoding is unsupported, a gzip run does not start the stream or
     *     does not decode, or the output exceeds {@code limit}
     */
    public byte[] decodedBytes(long limit) throws IOException {
      if (!"identity".equals(stream.contentEncoding()) && firstSequence() != 0) {
        throw new IOException(
            "stream "
                + stream.id
                + ": a "
                + stream.contentEncoding()
                + " run that starts at sequence "
                + firstSequence()
                + ", after a gap, cannot be decoded");
      }
      return stream.decode(extract(), limit, !endsStream());
    }

    @Override
    public String toString() {
      return "sequences " + firstSequence() + ".." + lastSequence();
    }
  }

  /** One stream of the container: its merged descriptor and its DATA records. */
  public static final class Stream {
    /** The most sequence numbers {@link #gaps()} lists. */
    public static final int MAX_LISTED_GAPS = 1000;

    private final long id;
    private final Map<String, List<byte[]>> keys = new LinkedHashMap<>();
    private final List<Record> data = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final byte[] container;

    private Stream(long id, byte[] container) {
      this.id = id;
      this.container = container;
    }

    /**
     * The stream id, unique within the container.
     *
     * @return the id
     */
    public long id() {
      return id;
    }

    /**
     * The first value of a descriptor key as UTF-8, or {@code null} when the stream has none.
     *
     * @param key the key, e.g. {@code format}, {@code label}, {@code source}
     * @return the value
     */
    public String get(String key) {
      List<byte[]> v = keys.get(key);
      return v == null || v.isEmpty() ? null : new String(v.get(0), StandardCharsets.UTF_8);
    }

    /**
     * The descriptor keys and their values as UTF-8, in arrival order; a repeatable key lists every
     * value. Binary values ({@code writer-id}, {@code clock-anchor}) read as decoded UTF-8.
     *
     * @return the descriptor
     */
    public Map<String, List<String>> descriptor() {
      Map<String, List<String>> out = new LinkedHashMap<>();
      for (Map.Entry<String, List<byte[]>> e : keys.entrySet()) {
        List<String> vs = new ArrayList<>();
        for (byte[] v : e.getValue()) {
          vs.add(new String(v, StandardCharsets.UTF_8));
        }
        out.put(e.getKey(), Collections.unmodifiableList(vs));
      }
      return Collections.unmodifiableMap(out);
    }

    /**
     * The payload format id ({@code virel}, {@code jfr}, {@code go-trace}, ...), or {@code null}
     * when no valid STREAM record was found.
     *
     * @return the format id
     */
    public String format() {
      return get("format");
    }

    /**
     * The human-readable name the writer gave the stream, or {@code null}.
     *
     * @return the label
     */
    public String label() {
      return get("label");
    }

    /**
     * The stream's content encoding as its descriptor names it: {@code identity} (the default),
     * {@code gzip}, {@code zstd} or another name. This reader decodes only {@code identity} and
     * {@code gzip}; see {@link #encodingSupported()}.
     *
     * @return the encoding
     */
    public String contentEncoding() {
      String e = get("content-encoding");
      return e == null ? "identity" : e;
    }

    /**
     * Whether each DATA record is one document ({@code message}) rather than part of one byte
     * stream ({@code stream}, the default).
     *
     * @return {@code true} for message framing
     */
    public boolean messageFraming() {
      return "message".equals(get("record-framing"));
    }

    /**
     * The number of DATA records found for the stream.
     *
     * @return the record count
     */
    public int records() {
      return data.size();
    }

    /**
     * The stream's payload bytes found, in all records.
     *
     * @return the byte count
     */
    public long bytes() {
      long n = 0;
      for (Record r : data) {
        n += r.payloadEnd - r.payloadStart;
      }
      return n;
    }

    /**
     * The missing DATA sequence numbers below the highest one found, at most the first {@value
     * #MAX_LISTED_GAPS}. A sequence number is 32 bits, so a single damaged or hostile record can
     * open a gap of 4 billion numbers; the list stops at the cap, and {@link #missing()} counts all
     * of them.
     *
     * @return the gaps, ascending
     */
    public List<Long> gaps() {
      List<Long> out = new ArrayList<>();
      long expected = 0;
      for (long s : distinctSequences()) {
        for (; expected < s && out.size() < MAX_LISTED_GAPS; expected++) {
          out.add(expected);
        }
        if (out.size() == MAX_LISTED_GAPS) {
          break;
        }
        expected = s + 1;
      }
      return out;
    }

    /**
     * How many DATA sequence numbers are missing below the highest one found.
     *
     * @return the count of missing sequence numbers
     */
    public long missing() {
      long[] seqs = distinctSequences();
      return seqs.length == 0 ? 0 : seqs[seqs.length - 1] + 1 - seqs.length;
    }

    /** The DATA sequence numbers found, ascending, each once. */
    private long[] distinctSequences() {
      long[] seqs = new long[data.size()];
      for (int i = 0; i < seqs.length; i++) {
        seqs[i] = data.get(i).sequence;
      }
      java.util.Arrays.sort(seqs);
      int n = 0;
      for (int i = 0; i < seqs.length; i++) {
        if (n == 0 || seqs[i] != seqs[n - 1]) {
          seqs[n++] = seqs[i];
        }
      }
      return java.util.Arrays.copyOf(seqs, n);
    }

    /**
     * Whether the stream is complete, and so byte-exact: its DATA sequences run from 0 without gaps
     * or repeats, the last has STREAM_END, and no record is cut short or fails its payload CRC
     * (spec §3.7).
     *
     * @return {@code true} when complete
     */
    public boolean complete() {
      if (data.isEmpty()) {
        return false;
      }
      List<Record> recs = bySequence();
      // Sorted, the records are complete exactly when the i-th carries sequence i: a gap or a
      // repeat breaks that at the first place it occurs.
      for (int i = 0; i < recs.size(); i++) {
        Record r = recs.get(i);
        if (r.sequence != i || r.truncated || !r.crcOk) {
          return false;
        }
      }
      return (recs.get(recs.size() - 1).flags & FLAG_STREAM_END) != 0;
    }

    /**
     * Problems found with this stream's records or descriptors.
     *
     * @return the problems, in file order
     */
    public List<String> errors() {
      return Collections.unmodifiableList(errors);
    }

    private List<Record> bySequence() {
      List<Record> recs = new ArrayList<>(data);
      recs.sort((a, b) -> Long.compare(a.sequence, b.sequence));
      return recs;
    }

    /**
     * The stream's bytes: its DATA payloads concatenated in sequence order, exactly as written
     * (spec §3.1). For an incomplete stream these are the surviving records' payloads. The content
     * encoding is not undone; see {@link #decodedBytes()}.
     *
     * @return the bytes
     * @throws IOException if the stream is longer than an array can hold
     */
    public byte[] extract() throws IOException {
      long n = bytes();
      if (n > Integer.MAX_VALUE - 8) {
        throw new IOException("stream " + id + " holds " + n + " bytes, more than an array can");
      }
      byte[] out = new byte[(int) n];
      int pos = 0;
      for (Record r : bySequence()) {
        int len = r.payloadEnd - r.payloadStart;
        System.arraycopy(container, r.payloadStart, out, pos, len);
        pos += len;
      }
      return out;
    }

    /**
     * The runs of the stream's surviving DATA records (spec §3.7: "An incomplete stream extracts as
     * the surviving records' payloads in order, with its gaps reported"). A run is records of
     * consecutive sequence numbers, in sequence order; a gap starts a new run, and so does the
     * record after one cut short, whose bytes end early. A record that fails its payload CRC is
     * left out, as a gap: its bytes cannot be trusted. Of repeated sequence numbers the first
     * record in file order is used. A complete stream is a single run that equals {@link
     * #extract()}.
     *
     * @return the runs, in sequence order
     */
    public List<Run> runs() {
      List<Run> out = new ArrayList<>();
      List<Record> current = new ArrayList<>();
      for (Record r : bySequence()) {
        if (!r.crcOk) {
          continue;
        }
        Record prev = current.isEmpty() ? null : current.get(current.size() - 1);
        if (prev != null && r.sequence == prev.sequence) {
          continue; // a repeat: the first one stays
        }
        if (prev != null && (r.sequence != prev.sequence + 1 || prev.truncated)) {
          out.add(new Run(this, current));
          current = new ArrayList<>();
        }
        current.add(r);
      }
      if (!current.isEmpty()) {
        out.add(new Run(this, current));
      }
      return Collections.unmodifiableList(out);
    }

    /**
     * Whether {@link #decodedBytes()} can undo the stream's content encoding: {@code identity} or
     * {@code gzip}.
     *
     * @return {@code true} for a supported encoding
     */
    public boolean encodingSupported() {
      String encoding = contentEncoding();
      return "identity".equals(encoding) || "gzip".equals(encoding);
    }

    /**
     * The stream's bytes with its content encoding undone, at most {@link
     * VirelContainer#maxDecodedBytes()} of them; see {@link #decodedBytes(long)}.
     *
     * @return the decoded bytes
     * @throws IOException if the encoding is unsupported, the bytes do not decode, or they decode
     *     to more than the limit
     */
    public byte[] decodedBytes() throws IOException {
      return decodedBytes(maxDecodedBytes());
    }

    /**
     * The stream's bytes with its content encoding undone: {@code identity} as extracted, {@code
     * gzip} decompressed. {@code zstd} is not supported. Decompression stops with an {@link
     * IOException} once the output exceeds {@code limit}: a gzip stream can expand about a
     * thousandfold, so a small hostile record would otherwise exhaust the heap.
     *
     * @param limit the most decoded bytes to produce; at most {@code Integer.MAX_VALUE - 8}, the
     *     largest array
     * @return the decoded bytes
     * @throws IOException if the encoding is unsupported, the bytes do not decode, or they decode
     *     to more than {@code limit} bytes
     */
    public byte[] decodedBytes(long limit) throws IOException {
      return decode(extract(), limit, false);
    }

    /**
     * Undoes the content encoding of {@code raw}. {@code cut} says the bytes may end early, as a
     * run before a gap does: gzip output is then kept up to where the input stops.
     */
    private byte[] decode(byte[] raw, long limit, boolean cut) throws IOException {
      limit = Math.min(limit, MAX_ARRAY);
      String encoding = contentEncoding();
      if ("identity".equals(encoding)) {
        return raw;
      }
      if ("gzip".equals(encoding)) {
        ByteArrayOutputStream out =
            new ByteArrayOutputStream((int) Math.min(limit, Math.min(4L * raw.length, 1 << 26)));
        try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
          byte[] buf = new byte[1 << 16];
          int got;
          while ((got = in.read(buf)) > 0) {
            if (out.size() + (long) got > limit) {
              throw new IOException(
                  "stream "
                      + id
                      + ": gzip content decodes to more than "
                      + limit
                      + " bytes (system property "
                      + MAX_DECODED_PROPERTY
                      + ")");
            }
            out.write(buf, 0, got);
          }
        } catch (java.io.EOFException e) {
          if (!cut) {
            throw e;
          }
          // the run's bytes stop inside the gzip data: what decoded before that is kept
        }
        return out.toByteArray();
      }
      throw new IOException(
          "stream " + id + ": content-encoding " + encoding + " is not supported (identity, gzip)");
    }

    private String gapsText() {
      long m = missing();
      if (m == 0) {
        return "";
      }
      List<Long> first = gaps();
      boolean cut = first.size() > 10;
      return " gaps="
          + (cut ? first.subList(0, 10) : first)
          + (cut || m > MAX_LISTED_GAPS ? " (" + m + " missing)" : "");
    }

    @Override
    public String toString() {
      return "stream "
          + id
          + ": format="
          + format()
          + (label() != null ? " label=" + label() : "")
          + " records="
          + records()
          + " bytes="
          + bytes()
          + " complete="
          + complete()
          + gapsText()
          + (errors.isEmpty() ? "" : " errors=" + errors);
    }
  }

  private VirelContainer(byte[] data) throws IOException {
    this.data = data;
    if (!isContainer(data, data.length)) {
      throw new IOException("Not a VIREL container: no VIRC signature");
    }
    if (data.length < CONTAINER_HEADER) {
      throw new IOException("VIREL container header cut short: " + data.length + " byte(s)");
    }
    ByteBuffer b = ByteBuffer.wrap(data); // big-endian
    int major = b.getShort(8) & 0xFFFF;
    minor = b.getShort(10) & 0xFFFF;
    int headerSize = b.getShort(12) & 0xFFFF;
    containerId = b.getLong(16);
    if (major != MAJOR) {
      throw new IOException(
          "VIREL container major " + major + " is not supported; only major " + MAJOR + " is read");
    }
    if (headerSize < CONTAINER_HEADER || headerSize > data.length) {
      throw new IOException("VIREL container: bad header size " + headerSize);
    }
    if ((b.getInt(headerSize - 4) & 0xFFFFFFFFL) != crc32c(data, 0, headerSize - 4)) {
      throw new IOException("VIREL container: header CRC mismatch");
    }
    List<Record> records = walk(headerSize);
    clean = !records.isEmpty() && isEnd(records, records.size() - 1);
    collectStreams(records);
  }

  /**
   * Whether {@code records[i]} is a valid END record (spec §3.3.1): CLOSED and intact, stream id 0,
   * a 56-byte header and an 8-byte payload, and nothing after it. Its payload names the offset of
   * the MANIFEST record, which immediately precedes END, or 0. The manifest is not read, so an
   * offset that names no MANIFEST record there does not make the container unclean; it is reported
   * in {@link #errors()}, as the spec asks of a manifest that disagrees with the records (§3.5).
   */
  private boolean isEnd(List<Record> records, int i) {
    Record r = records.get(i);
    if (r.kind != KIND_END
        || r.truncated
        || !r.crcOk
        || r.streamId != 0
        || r.headerSize != RECORD_HEADER
        || r.payloadEnd - r.payloadStart != 8
        || r.payloadEnd != data.length) {
      return false;
    }
    long manifest = ByteBuffer.wrap(data).getLong(r.payloadStart);
    if (manifest != 0) {
      Record prior = i > 0 ? records.get(i - 1) : null;
      if (prior == null || prior.kind != KIND_MANIFEST || prior.offset != manifest) {
        errors.add(
            "END record @"
                + r.offset
                + " names a MANIFEST record @"
                + manifest
                + ", but the record before it is "
                + (prior == null ? "none" : "kind " + prior.kind + " @" + prior.offset));
      }
    }
    return true;
  }

  /**
   * The most bytes {@link Stream#decodedBytes()} decodes a stream to: the system property {@value
   * #MAX_DECODED_PROPERTY} if set to a positive number, else {@value #DEFAULT_MAX_DECODED_BYTES} (1
   * GiB); never more than the largest array.
   *
   * @return the limit in bytes
   */
  public static long maxDecodedBytes() {
    String v = System.getProperty(MAX_DECODED_PROPERTY);
    long limit = DEFAULT_MAX_DECODED_BYTES;
    if (v != null) {
      try {
        long parsed = Long.parseLong(v.trim());
        if (parsed > 0) {
          limit = parsed;
        }
      } catch (NumberFormatException e) {
        // keep the default
      }
    }
    return Math.min(limit, MAX_ARRAY);
  }

  /**
   * Whether {@code head} starts with the VIRC container signature.
   *
   * @param head the leading bytes of a file
   * @param length how many of them are valid
   * @return {@code true} for a VIREL container
   * @throws IllegalArgumentException if {@code length} is negative or larger than {@code
   *     head.length}
   */
  public static boolean isContainer(byte[] head, int length) {
    checkLength(head, length);
    if (length < SIGNATURE.length) {
      return false;
    }
    for (int i = 0; i < SIGNATURE.length; i++) {
      if (head[i] != SIGNATURE[i]) {
        return false;
      }
    }
    return true;
  }

  private static void checkLength(byte[] bytes, int length) {
    if (length < 0 || length > bytes.length) {
      throw new IllegalArgumentException(
          "length " + length + " is outside the array of " + bytes.length + " byte(s)");
    }
  }

  /**
   * Whether the file at {@code path} starts with the VIRC container signature.
   *
   * @param path the file
   * @return {@code true} for a VIREL container
   * @throws IOException if the file cannot be read
   */
  public static boolean isContainer(Path path) throws IOException {
    try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
      ByteBuffer head = ByteBuffer.allocate(SIGNATURE.length);
      int got;
      do {
        got = ch.read(head);
      } while (got > 0 && head.hasRemaining());
      return isContainer(head.array(), head.position());
    }
  }

  /**
   * Reads the container at {@code path}.
   *
   * @param path the file
   * @return the container
   * @throws IOException if the file cannot be read, is not a container, or is of an unsupported
   *     container major
   */
  public static VirelContainer read(Path path) throws IOException {
    try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
      long size = ch.size();
      if (size > Integer.MAX_VALUE - 8) {
        throw new IOException("VIREL container " + path + " is larger than 2 GiB");
      }
      ByteBuffer buf = ByteBuffer.allocate((int) size);
      int got;
      do {
        got = ch.read(buf);
      } while (got >= 0 && buf.hasRemaining());
      buf.flip();
      return read(buf.array(), buf.limit());
    }
  }

  /**
   * Reads a container held in memory.
   *
   * @param data the container's bytes; used in place when {@code length == data.length}, otherwise
   *     the first {@code length} bytes are copied
   * @param length how many of them belong to the container
   * @return the container
   * @throws IOException if the bytes are not a container, or of an unsupported container major
   * @throws IllegalArgumentException if {@code length} is negative or larger than {@code
   *     data.length}
   */
  public static VirelContainer read(byte[] data, int length) throws IOException {
    checkLength(data, length);
    return new VirelContainer(length == data.length ? data : java.util.Arrays.copyOf(data, length));
  }

  /**
   * The container minor version.
   *
   * @return the minor
   */
  public int minor() {
    return minor;
  }

  /**
   * The container id from the header; 0 = unspecified.
   *
   * @return the id
   */
  public long containerId() {
    return containerId;
  }

  /**
   * Whether the container was cleanly closed: it ends with a valid END record (spec §3.7).
   *
   * @return {@code true} when cleanly closed
   */
  public boolean clean() {
    return clean;
  }

  /**
   * Byte ranges {@code [first, next)} that recovery skipped because no valid record started there.
   *
   * @return the damaged spans; each call returns new arrays
   */
  public List<long[]> damagedSpans() {
    List<long[]> out = new ArrayList<>(damaged.size());
    for (long[] span : damaged) {
      out.add(span.clone());
    }
    return Collections.unmodifiableList(out);
  }

  /**
   * Problems found with records (payload CRC mismatches, an END record whose manifest offset names
   * no MANIFEST record), each listed once.
   *
   * @return the problems, in file order
   */
  public List<String> errors() {
    return Collections.unmodifiableList(errors);
  }

  /**
   * The container's streams, by id.
   *
   * @return the streams
   */
  public List<Stream> streams() {
    return Collections.unmodifiableList(new ArrayList<>(streams.values()));
  }

  /**
   * The stream with the given id, or {@code null}.
   *
   * @param id the stream id
   * @return the stream
   */
  public Stream stream(long id) {
    return streams.get(id);
  }

  /**
   * The streams whose payload is a chunk stream the Jafar parser reads: format {@code virel} (VIRL
   * native chunks) or {@code jfr} with {@code stream} record framing, in stream id order. A stream
   * of either format with {@code message} framing is left out: each of its DATA records is a
   * separate document, not part of one chunk stream.
   *
   * @return the chunk streams
   */
  public List<Stream> chunkStreams() {
    List<Stream> out = new ArrayList<>();
    for (Stream s : streams.values()) {
      if (s.format() != null && CHUNK_FORMATS.contains(s.format()) && !s.messageFraming()) {
        out.add(s);
      }
    }
    return out;
  }

  /**
   * One line per stream and a summary line, for diagnostics.
   *
   * @return the description
   */
  @Override
  public String toString() {
    StringBuilder sb =
        new StringBuilder("VIREL container id 0x")
            .append(Long.toHexString(containerId))
            .append(" clean=")
            .append(clean)
            .append(" streams=")
            .append(streams.size());
    if (!damaged.isEmpty()) {
      sb.append(" damaged=").append(damaged.size());
    }
    for (Stream s : streams.values()) {
      sb.append("\n  ").append(s);
    }
    return sb.toString();
  }

  // ---------------- record walk (spec §3.3, §3.7) ----------------

  private List<Record> walk(int start) {
    List<Record> out = new ArrayList<>();
    long p = start;
    while (p < data.length) {
      Record r = recordAt(p);
      if (r == null) {
        // The record recovery re-attaches at is the one the scan found: reading it again would
        // check its payload CRC, and report a mismatch, a second time.
        long q = p + 1;
        while ((q = nextMagic(q)) >= 0 && (r = recordAt(q)) == null) {
          q++;
        }
        damaged.add(new long[] {p, q >= 0 ? q : data.length});
        if (r == null) {
          break;
        }
      }
      out.add(r);
      p = r.payloadEnd;
    }
    return out;
  }

  private long nextMagic(long from) {
    for (long i = from; i + 4 <= data.length; i++) {
      int at = (int) i;
      if (data[at] == 'V' && data[at + 1] == 'R' && data[at + 2] == 'E' && data[at + 3] == 'C') {
        return i;
      }
    }
    return -1;
  }

  // The last answer of nextHeader, so that the OPEN candidates of one damaged span share one scan.
  private long headerScanFrom = Long.MAX_VALUE;
  private long headerScanAt = -1;

  /**
   * The offset of the first record header at or after {@code from} whose magic and static CRC are
   * valid, or -1.
   */
  private long nextHeader(long from) {
    if (from >= headerScanFrom && (headerScanAt < 0 || from <= headerScanAt)) {
      return headerScanAt;
    }
    long q = from;
    while ((q = nextMagic(q)) >= 0) {
      if (q + RECORD_HEADER <= data.length
          && (ByteBuffer.wrap(data).getInt((int) q + 16) & 0xFFFFFFFFL)
              == crc32c(data, (int) q, 16)) {
        break;
      }
      q++;
    }
    headerScanFrom = from;
    headerScanAt = q;
    return q;
  }

  /** The record at {@code p} if its header is valid there, else {@code null}. */
  private Record recordAt(long pos) {
    if (pos + RECORD_HEADER > data.length) {
      return null;
    }
    int p = (int) pos;
    ByteBuffer b = ByteBuffer.wrap(data);
    if (b.getInt(p) != RECORD_MAGIC) {
      return null;
    }
    if ((b.getInt(p + 16) & 0xFFFFFFFFL) != crc32c(data, p, 16)) {
      return null;
    }
    Record r = new Record();
    r.offset = p;
    r.kind = b.getShort(p + 4) & 0xFFFF;
    int headerSize = b.getShort(p + 6) & 0xFFFF;
    r.streamId = b.getInt(p + 8) & 0xFFFFFFFFL;
    r.sequence = b.getInt(p + 12) & 0xFFFFFFFFL;
    int state = data[p + 20] & 0xFF;
    r.flags = data[p + 21] & 0xFF;
    long length = b.getLong(p + 24);
    long payloadCrc = b.getInt(p + 48) & 0xFFFFFFFFL;
    if (headerSize < RECORD_HEADER || (long) p + headerSize > data.length) {
      return null;
    }
    r.headerSize = headerSize;
    r.payloadStart = p + headerSize;
    if (state == STATE_CLOSED) {
      // The dynamic CRC covers bytes 20..51 as written with state = CLOSED.
      if ((b.getInt(p + 52) & 0xFFFFFFFFL) != crc32c(data, p + 20, 32)) {
        return null; // a torn read, or damage
      }
      // Compared without adding: offset + length overflows for a length near 2^63.
      r.truncated = length < 0 || length > data.length - r.payloadStart;
      r.payloadEnd = r.truncated ? data.length : (int) (r.payloadStart + length);
    } else if (state == STATE_OPEN) {
      // An OPEN record is valid only as the last record (spec section 3.7): its payload runs to
      // the end of the file. One with a valid record header after it is damage, and recovery
      // re-attaches at that header.
      if (nextHeader(r.payloadStart) >= 0) {
        return null;
      }
      r.payloadEnd = data.length;
      r.truncated = true;
    } else {
      return null;
    }
    if (state == STATE_CLOSED && !r.truncated && (r.flags & FLAG_PAYLOAD_CRC) != 0) {
      r.crcOk = crc32c(data, r.payloadStart, r.payloadEnd - r.payloadStart) == payloadCrc;
      if (!r.crcOk) {
        errors.add(
            "payload CRC mismatch: record @" + p + " stream " + r.streamId + " seq " + r.sequence);
      }
    }
    return r;
  }

  // ---------------- streams (spec §3.4) ----------------

  private void collectStreams(List<Record> records) {
    for (Record r : records) {
      if (r.kind == KIND_STREAM) {
        Stream st = streams.computeIfAbsent(r.streamId, id -> new Stream(id, data));
        if (r.truncated || !r.crcOk) {
          st.errors.add("damaged STREAM record @" + r.offset);
          continue;
        }
        Map<String, List<byte[]>> entries;
        try {
          entries = decodeDescriptor(data, r.payloadStart, r.payloadEnd);
        } catch (IOException e) {
          st.errors.add("bad descriptor @" + r.offset + ": " + e.getMessage());
          continue;
        }
        boolean first = st.keys.isEmpty();
        for (Map.Entry<String, List<byte[]>> e : entries.entrySet()) {
          String k = e.getKey();
          if (k.equals("record-framing") && !first) {
            st.errors.add("record-framing outside the first STREAM record");
          }
          List<byte[]> prior = st.keys.get(k);
          if (prior != null && !REPEATABLE_KEYS.contains(k)) {
            if (!java.util.Arrays.equals(prior.get(0), e.getValue().get(0))) {
              st.errors.add("add-only violation: key " + k + " changed");
            }
            continue;
          }
          st.keys.computeIfAbsent(k, x -> new ArrayList<>()).addAll(e.getValue());
        }
      } else if (r.kind == KIND_DATA) {
        Stream st = streams.computeIfAbsent(r.streamId, id -> new Stream(id, data));
        if (st.keys.isEmpty()) {
          st.errors.add("DATA before STREAM (seq " + r.sequence + ")");
        }
        st.data.add(r);
      }
    }
  }

  private static Map<String, List<byte[]>> decodeDescriptor(byte[] d, int from, int to)
      throws IOException {
    int[] p = {from};
    long count = varint(d, p, to);
    Map<String, List<byte[]>> out = new LinkedHashMap<>();
    for (long i = 0; i < count; i++) {
      byte[] k = lengthPrefixed(d, p, to);
      byte[] v = lengthPrefixed(d, p, to);
      out.computeIfAbsent(new String(k, StandardCharsets.UTF_8), x -> new ArrayList<>()).add(v);
    }
    if (p[0] != to) {
      throw new IOException("trailing bytes in descriptor");
    }
    return out;
  }

  private static byte[] lengthPrefixed(byte[] d, int[] p, int to) throws IOException {
    long n = varint(d, p, to);
    if (n < 0 || n > to - p[0]) {
      throw new IOException("length past end");
    }
    byte[] out = java.util.Arrays.copyOfRange(d, p[0], p[0] + (int) n);
    p[0] += (int) n;
    return out;
  }

  /** VIREL Varint128 (spec §2): at most 9 bytes, the 9th carrying 8 raw bits. */
  private static long varint(byte[] d, int[] p, int to) throws IOException {
    long v = 0;
    for (int i = 0; i < 9; i++) {
      if (p[0] >= to) {
        throw new IOException("varint past end");
      }
      int b = d[p[0]++] & 0xFF;
      if (i == 8) {
        return v | ((long) b << 56);
      }
      v |= (long) (b & 0x7F) << (7 * i);
      if (b < 0x80) {
        return v;
      }
    }
    return v;
  }

  // ---------------- CRC-32C (Castagnoli, reflected 0x82F63B78) ----------------

  private static final int[] CRC_TABLE = new int[256];

  static {
    for (int i = 0; i < 256; i++) {
      int c = i;
      for (int k = 0; k < 8; k++) {
        c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
      }
      CRC_TABLE[i] = c;
    }
  }

  /** CRC-32C of {@code length} bytes from {@code offset}; Java 8 has no {@code CRC32C}. */
  static long crc32c(byte[] d, int offset, int length) {
    int crc = 0xFFFFFFFF;
    for (int i = offset, end = offset + length; i < end; i++) {
      crc = CRC_TABLE[(crc ^ d[i]) & 0xFF] ^ (crc >>> 8);
    }
    return (~crc) & 0xFFFFFFFFL;
  }
}
