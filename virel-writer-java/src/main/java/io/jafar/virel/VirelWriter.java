package io.jafar.virel;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Writes VIREL native chunks ({@code VIRL}): a recording that Jafar's parsers, and VIREL's own
 * tools, read like a JFR recording.
 *
 * <p>Use: declare the types with {@link #defineClass} / {@link #defineEvent}, then for each chunk
 * {@link #beginChunk}, any number of events ({@link #beginEvent}, the {@code put*} methods in field
 * order, {@link #endEvent}) and state snapshots (constant pools: {@link #beginSnapshot}, {@link
 * #beginPool}, {@link #poolEntry} and its fields, {@link #endSnapshot}), and {@link #endChunk}.
 * Pool entries may be written after the events that cite them, as long as they are in the same
 * chunk.
 *
 * <pre>{@code
 * try (VirelWriter w = new VirelWriter(VirelSink.file(path))) {
 *   w.defineClass("long", 10);
 *   w.defineEvent("demo.Tick", 100, VirelField.of("startTime", 10), VirelField.of("value", 10));
 *   w.beginChunk(ChunkOptions.builder().startNanos(System.currentTimeMillis() * 1_000_000).build());
 *   w.beginEvent(100).putLong(ticks).putLong(42).endEvent();
 *   w.endChunk(durationNanos);
 * }
 * }</pre>
 *
 * <p>Events are buffered and handed to the sink in blocks of about the buffer size; {@link
 * #flush()} hands them over at once (and flushes the sink), for a live reader of a streaming chunk.
 * A chunk that fits the buffer reaches the sink in one write. Writing an event allocates nothing.
 *
 * <p>Every chunk header is first written in the streaming state (size 0, STREAMING set, spec
 * section 3.9.6), so a chunk cut short by a crash is still readable; a finalized chunk is finalized
 * when it ends.
 *
 * <p>Not thread-safe: one writer per thread, or synchronize around each event.
 */
public final class VirelWriter implements Closeable {
  /** The registered END_OF_PARTITION event type id (spec section 4.4), named {@code virel.eos}. */
  public static final long TYPE_END_OF_PARTITION = 8;

  /**
   * The first id of the SYSTEM/RESERVED range (spec section 5.3): ids from here up, as unsigned
   * 64-bit numbers, are format-internal and refused.
   */
  public static final long TYPE_RESERVED_FROM = 1L << 62;

  /** The super type of event types. */
  public static final String EVENT = "jdk.jfr.Event";

  /** The default output buffer size. */
  public static final int DEFAULT_BUFFER_SIZE = 64 * 1024;

  /** The largest output buffer size. */
  public static final int MAX_BUFFER_SIZE = 1 << 30;

  // the largest array the writer allocates (some VMs refuse Integer.MAX_VALUE)
  private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;

  private static final int HEADER = 76;
  private static final int PAD = 4;
  private static final byte FLAG_VARINT = 0x01; // as the reference writer sets it
  private static final byte FLAG_FINAL = 0x02;
  private static final byte FLAG_STREAMING = 0x04;
  private static final byte SIGNATURE = (byte) 0x80;

  // Strings the metadata tree itself needs, interned first so their indexes are fixed.
  private static final int S_ROOT = 0;
  private static final int S_METADATA = 1;
  private static final int S_REGION = 2;
  private static final int S_CLASS = 3;
  private static final int S_FIELD = 4;
  private static final int S_NAME = 5;
  private static final int S_ID = 6;
  private static final int S_SUPER = 7;
  private static final int S_POOL = 8;
  private static final int S_DIMENSION = 9;
  private static final String[] FIXED = {
    "root",
    "metadata",
    "region",
    "class",
    "field",
    "name",
    "id",
    "superType",
    "constantPool",
    "dimension"
  };

  private static final int F_NONE = 0;
  private static final int F_EVENT = 1;
  private static final int F_SNAPSHOT = 2;
  private static final int F_POOL = 3;

  private final VirelSink sink;
  private final int flushAt;
  private byte[] buf;
  private int pos;

  // metadata: the encoded string table and the encoded class elements
  private final Map<String, Integer> strings = new HashMap<>();
  private final Set<Long> classIds = new HashSet<>();
  private final Set<Long> fieldClassIds = new HashSet<>();
  // ids checked by beginEvent and beginPool: a direct-mapped cache, so they allocate nothing
  private final long[] known = new long[16];
  private int knownValid;
  // every declared id, sorted: checkType's lookup on a cache miss, without boxing
  private long[] declared = new long[16];
  private int declaredCount;
  private byte[] stringTable = new byte[1024];
  private int stringTableLen;
  private byte[] tree = new byte[1024];
  private int treeLen;
  private int classCount;

  private long flushed;
  private boolean inChunk;
  private boolean streaming;
  private long chunkStart;
  private final byte[] header = new byte[HEADER];
  private long lastSnapshot;
  private int frame = F_NONE;
  private int eventStart;
  private int snapshotStart;
  private int poolCountAt;
  private int pools;
  private int entryCountAt;
  private int entries;
  private boolean closed;
  // END_OF_PARTITION of the open chunk is written: no record may follow it, and a retried endChunk
  // does not write it again
  private boolean endWritten;
  private boolean endedFinal;
  // the last chunk ended has a finalized header (STREAMING cleared) that close can mark FINAL
  private boolean lastFinalized;
  private long chunkStartNanos;

  /** A writer to {@code sink} with a {@value #DEFAULT_BUFFER_SIZE}-byte buffer. */
  public VirelWriter(VirelSink sink) {
    this(sink, DEFAULT_BUFFER_SIZE);
  }

  /**
   * A writer to {@code sink} that hands bytes over in blocks of about {@code bufferSize} (at least
   * 256, at most {@value #MAX_BUFFER_SIZE}). An event larger than the buffer grows it. The writer
   * owns the sink: if this constructor throws, it closes the sink, so {@code new
   * VirelWriter(VirelSink.file(path), size)} leaks nothing.
   */
  public VirelWriter(VirelSink sink, int bufferSize) {
    if (sink == null) {
      throw new NullPointerException("sink");
    }
    if (bufferSize < 256 || bufferSize > MAX_BUFFER_SIZE) {
      closeQuietly(sink);
      throw new IllegalArgumentException(
          "VIREL writer: buffer size " + bufferSize + " not in [256, " + MAX_BUFFER_SIZE + "]");
    }
    this.sink = sink;
    this.flushAt = bufferSize;
    try {
      this.buf = new byte[bufferSize + 1024];
      for (String s : FIXED) {
        intern(s);
      }
    } catch (RuntimeException | Error e) {
      closeQuietly(sink); // OutOfMemoryError included
      throw e;
    }
  }

  private static void closeQuietly(VirelSink sink) {
    try {
      sink.close();
    } catch (IOException | RuntimeException e) {
      // the constructor's exception is the one to report
    }
  }

  /** The sink this writer writes to. */
  public VirelSink sink() {
    return sink;
  }

  // ------------------------------------------------------------------ metadata

  private int intern(String s) {
    Integer i = strings.get(s);
    if (i != null) {
      return i;
    }
    long len = Bytes.utf8Length(s);
    if (len > Bytes.PADDED_MAX) {
      // the metadata event that carries it cannot exceed 256 MiB
      throw new IllegalArgumentException("VIREL writer: a type or field name exceeds 256 MiB");
    }
    int n = (int) len;
    if (stringTableLen + 1 + 9 + n > stringTable.length) {
      stringTable =
          Arrays.copyOf(stringTable, Math.max(stringTable.length * 2, stringTableLen + 10 + n));
    }
    stringTable[stringTableLen++] = 3; // UTF-8
    stringTableLen = Bytes.putVarint(stringTable, stringTableLen, n);
    stringTableLen = Bytes.putUtf8(stringTable, stringTableLen, s);
    int index = strings.size();
    strings.put(s, index);
    return index;
  }

  private void treePut(long v) {
    if (treeLen + 9 > tree.length) {
      tree = Arrays.copyOf(tree, tree.length * 2);
    }
    treeLen = Bytes.putVarint(tree, treeLen, v);
  }

  /** {@link #defineClass(String, long, String, VirelField...)} for a type without fields. */
  public VirelWriter defineClass(String name, long id) {
    return defineClass(name, id, null);
  }

  /** {@link #defineClass(String, long, String, VirelField...)} with super type {@link #EVENT}. */
  public VirelWriter defineEvent(String name, long id, VirelField... fields) {
    return defineClass(name, id, EVENT, fields);
  }

  /**
   * Declares a type. Primitives are types without fields, named as in JFR ({@code long}, {@code
   * int}, {@code boolean}, {@code double}, ...); strings are {@code java.lang.String} (or {@code
   * virel.String}). Event types have super type {@link #EVENT}; their first field is usually {@code
   * startTime}, in ticks since the chunk start. Declarations go before {@link #beginChunk} and
   * apply to every later chunk. A field may name a type declared later, but every field's type must
   * be declared when a chunk starts. {@code virel.eos} ({@link #TYPE_END_OF_PARTITION}) is declared
   * for you when the first chunk starts, if you do not declare id 8. A declaration that throws
   * changes nothing.
   *
   * @param superType the super type's name, or null
   * @throws IllegalStateException inside a chunk, or after {@link #close()}
   * @throws IllegalArgumentException for an empty name, a null field, or an id already declared
   */
  public VirelWriter defineClass(String name, long id, String superType, VirelField... fields) {
    checkOpen();
    if (inChunk) {
      throw new IllegalStateException("VIREL writer: types are declared before the chunk");
    }
    if (name == null || name.isEmpty()) {
      throw new IllegalArgumentException("VIREL writer: type name must be non-empty");
    }
    if (fields == null) {
      throw new IllegalArgumentException("VIREL writer: fields must not be null");
    }
    for (VirelField f : fields) {
      if (f == null) {
        throw new IllegalArgumentException("VIREL writer: a field of " + name + " is null");
      }
    }
    if (classIds.contains(id)) {
      throw new IllegalArgumentException("VIREL writer: type id " + id + " already declared");
    }
    if (!idAllowed(name, id, fields.length)) {
      throw new IllegalArgumentException(
          "VIREL writer: type id "
              + Long.toUnsignedString(id)
              + " is reserved (0 and 1 bootstrap, 8 virel.eos without fields, from 2^62 system)");
    }
    for (VirelField f : fields) {
      // checked before anything is interned: a declaration that throws changes nothing
      if (Bytes.utf8Length(f.name) > Bytes.PADDED_MAX) {
        throw new IllegalArgumentException("VIREL writer: a field name exceeds 256 MiB");
      }
    }
    if (Bytes.utf8Length(name) > Bytes.PADDED_MAX
        || (superType != null && Bytes.utf8Length(superType) > Bytes.PADDED_MAX)) {
      throw new IllegalArgumentException("VIREL writer: a type name exceeds 256 MiB");
    }
    // interned in the order the Rust writer (virel-writer/) uses, so both write the same bytes
    int nameIndex = intern(name);
    int idIndex = intern(Long.toUnsignedString(id));
    int superIndex = superType == null ? -1 : intern(superType);
    int zero = intern("0");
    int one = intern("1");
    treePut(S_CLASS);
    treePut(superType == null ? 2 : 3);
    treePut(S_NAME);
    treePut(nameIndex);
    treePut(S_ID);
    treePut(idIndex);
    if (superType != null) {
      treePut(S_SUPER);
      treePut(superIndex);
    }
    treePut(fields.length);
    for (VirelField f : fields) {
      treePut(S_FIELD);
      treePut(2 + (f.pooled ? 1 : 0) + (f.array ? 1 : 0));
      treePut(S_NAME);
      treePut(intern(f.name));
      treePut(S_CLASS);
      treePut(intern(Long.toUnsignedString(f.classId)));
      if (f.pooled) {
        // the reference writer writes "0"; readers take the attribute's presence
        treePut(S_POOL);
        treePut(zero);
      }
      if (f.array) {
        treePut(S_DIMENSION);
        treePut(one);
      }
      treePut(0); // no children
    }
    for (VirelField f : fields) {
      fieldClassIds.add(f.classId);
    }
    classIds.add(id);
    addDeclared(id);
    classCount++;
    return this;
  }

  /**
   * Whether a class may take {@code id}: not a bootstrap id (0 metadata, 1 checkpoint) nor one in
   * the SYSTEM/RESERVED range (spec section 5.3), and END_OF_PARTITION only as {@code virel.eos}
   * without fields (spec section 4.4).
   */
  private static boolean idAllowed(String name, long id, int fieldCount) {
    if (id == 0 || id == 1) {
      return false;
    }
    if (id == TYPE_END_OF_PARTITION) {
      return "virel.eos".equals(name) && fieldCount == 0;
    }
    return Long.compareUnsigned(id, TYPE_RESERVED_FROM) < 0;
  }

  private void addDeclared(long id) {
    if (declaredCount == declared.length) {
      declared = Arrays.copyOf(declared, declaredCount * 2);
    }
    int at = Arrays.binarySearch(declared, 0, declaredCount, id);
    at = -at - 1; // not declared yet
    System.arraycopy(declared, at, declared, at + 1, declaredCount - at);
    declared[at] = id;
    declaredCount++;
  }

  /** Whether type {@code id} is declared. */
  public boolean isDeclared(long id) {
    return classIds.contains(id);
  }

  private void checkType(long id) {
    int slot = (int) id & 15;
    if ((knownValid & (1 << slot)) != 0 && known[slot] == id) {
      return;
    }
    if (Arrays.binarySearch(declared, 0, declaredCount, id) < 0) {
      throw new IllegalArgumentException("VIREL writer: type id " + id + " is not declared");
    }
    known[slot] = id;
    knownValid |= 1 << slot;
  }

  // ------------------------------------------------------------------ output

  private void ensure(int n) {
    if (pos + (long) n > buf.length) {
      grow(n);
    }
  }

  private void grow(int n) {
    long need = pos + (long) n;
    if (need > MAX_ARRAY) {
      throw new IllegalArgumentException("VIREL writer: the buffered record exceeds 2 GiB");
    }
    buf = Arrays.copyOf(buf, (int) Math.min(MAX_ARRAY, Math.max(buf.length * 2L, need)));
  }

  private void flushOut() throws IOException {
    if (pos > 0) {
      sink.write(buf, 0, pos);
      flushed += pos;
      pos = 0;
    }
  }

  /** Hands the buffered bytes to the sink and flushes it. Not inside an event or snapshot. */
  public void flush() throws IOException {
    checkOpen();
    if (frame != F_NONE) {
      throw new IllegalStateException("VIREL writer: flush inside an event or snapshot");
    }
    flushOut();
    sink.flush();
  }

  /** The offset of the next byte from the start of the current chunk. */
  public long chunkPosition() {
    return flushed + pos - chunkStart;
  }

  /** Whether a chunk is open. */
  public boolean inChunk() {
    return inChunk;
  }

  private int reservePadded() {
    ensure(PAD);
    int at = pos;
    buf[pos] = (byte) 0x80;
    buf[pos + 1] = (byte) 0x80;
    buf[pos + 2] = (byte) 0x80;
    buf[pos + 3] = 0;
    pos += PAD;
    return at;
  }

  private void varint(long v) {
    ensure(9);
    pos = Bytes.putVarint(buf, pos, v);
  }

  // ------------------------------------------------------------------ chunks

  /**
   * Starts a chunk: writes its header and the metadata (every type declared so far).
   *
   * @throws IllegalStateException inside a chunk, after the final chunk, or for a finalized chunk
   *     on a sink that cannot patch (use {@link ChunkOptions.Builder#streaming})
   * @throws IllegalArgumentException when a field's type is not declared
   */
  public VirelWriter beginChunk(ChunkOptions o) throws IOException {
    checkOpen();
    if (inChunk) {
      throw new IllegalStateException("VIREL writer: chunk already open");
    }
    if (endedFinal) {
      throw new IllegalStateException("VIREL writer: no chunk after the final one");
    }
    if (!o.streaming && !sink.canPatch()) {
      throw new IllegalStateException(
          "VIREL writer: a finalized chunk needs a sink that can patch; use a streaming chunk");
    }
    for (Long f : fieldClassIds) {
      if (!classIds.contains(f)) {
        throw new IllegalArgumentException("VIREL writer: field type " + f + " is not declared");
      }
    }
    if (!classIds.contains(TYPE_END_OF_PARTITION)) {
      defineClass("virel.eos", TYPE_END_OF_PARTITION, EVENT);
    }
    flushOut();
    if (sink instanceof ContainerSink) {
      ((ContainerSink) sink).chunkStart(Math.max(o.startNanos, 0));
    }
    chunkStart = flushed;
    chunkStartNanos = o.startNanos;
    endWritten = false;
    lastFinalized = false;
    streaming = o.streaming;
    lastSnapshot = 0;
    byte[] h = header;
    Arrays.fill(h, (byte) 0);
    h[0] = 'V';
    h[1] = 'I';
    h[2] = 'R';
    h[3] = 'L';
    Bytes.putShort(h, 4, 0); // native major 0
    Bytes.putShort(h, 6, 1); // draft 0.1
    // size (8) stays 0 until finalized; the metadata follows the header
    Bytes.putLong(h, 24, HEADER);
    Bytes.putLong(h, 32, o.startNanos);
    Bytes.putLong(h, 48, o.startTicks);
    Bytes.putLong(h, 56, o.ticksPerSecond);
    // file state (64) 0 and STREAMING: readable as it is written; a finalized chunk is finalized
    // when it ends
    h[66] = SIGNATURE;
    h[67] = FLAG_VARINT | FLAG_STREAMING;
    Bytes.putLong(h, 68, o.writerId);
    ensure(HEADER);
    System.arraycopy(h, 0, buf, pos, HEADER);
    pos += HEADER;
    writeMetadata();
    inChunk = true;
    return this;
  }

  private void writeMetadata() {
    // [size][type 0][start 0][duration 0][metadata id 1][encoding 0][strings][tree]
    int start = reservePadded();
    varint(0);
    varint(0);
    varint(0);
    varint(1);
    varint(0);
    varint(strings.size());
    ensure(stringTableLen);
    System.arraycopy(stringTable, 0, buf, pos, stringTableLen);
    pos += stringTableLen;
    varint(S_ROOT);
    varint(0);
    varint(2);
    varint(S_METADATA);
    varint(0);
    varint(classCount);
    ensure(treeLen + 3);
    System.arraycopy(tree, 0, buf, pos, treeLen);
    pos += treeLen;
    buf[pos++] = S_REGION;
    buf[pos++] = 0;
    buf[pos++] = 0;
    int size = pos - start;
    if (size > Bytes.PADDED_MAX) {
      pos = start - HEADER;
      throw new IllegalStateException("VIREL writer: metadata exceeds 256 MiB");
    }
    Bytes.putPadded4(buf, start, size);
  }

  /** {@link #endChunk(long, boolean, boolean)}: finalized when the sink can patch, not final. */
  public void endChunk(long durationNanos) throws IOException {
    endChunk(durationNanos, true, false);
  }

  /**
   * Ends the chunk: writes END_OF_PARTITION and hands everything to the sink. A finalized chunk, or
   * a streaming one when {@code finalize} is set and the sink can patch, then gets its header
   * filled in: size, last snapshot, duration and FINAL-CHUNK (if {@code finalChunk}) first,
   * STREAMING cleared last, so a concurrent reader never sees size 0 with STREAMING clear (spec
   * section 3.9.6). Set {@code finalChunk} on the last chunk only: no chunk may follow it. If the
   * sink fails, the chunk stays open but takes no more events or snapshots; calling it again
   * retries, header patches included, without writing END_OF_PARTITION twice. An output stream
   * cannot be retried: its failed write may have sent part of the bytes, so every later write to it
   * fails.
   */
  public void endChunk(long durationNanos, boolean finalize, boolean finalChunk)
      throws IOException {
    checkOpen();
    if (!inChunk || frame != F_NONE) {
      throw new IllegalStateException("VIREL writer: no chunk to end, or an event is open");
    }
    if (!endWritten) {
      ensure(3);
      buf[pos++] = (byte) 0x83; // size 3, padded
      buf[pos++] = 0;
      buf[pos++] = (byte) TYPE_END_OF_PARTITION;
      endWritten = true;
    }
    if (sink instanceof ContainerSink) {
      long end = 0;
      if (chunkStartNanos > 0 && durationNanos > 0) {
        end = chunkStartNanos + durationNanos;
        end = end < 0 ? Long.MAX_VALUE : end; // saturating, as the Rust writer
      }
      ((ContainerSink) sink).chunkEnd(end);
    }
    flushOut();
    boolean patch = !streaming || (finalize && sink.canPatch());
    if (patch) {
      // both patches are idempotent: a retry after a failure redoes them
      byte[] h = header;
      Bytes.putLong(h, 8, flushed - chunkStart);
      Bytes.putLong(h, 16, lastSnapshot);
      Bytes.putLong(h, 40, durationNanos);
      h[67] |= FLAG_STREAMING;
      if (finalChunk) {
        h[67] |= FLAG_FINAL;
      } else {
        h[67] &= ~FLAG_FINAL;
      }
      sink.patch(chunkStart + 8, h, 8, 60);
      h[67] &= ~FLAG_STREAMING;
      sink.patch(chunkStart + 67, h, 67, 1);
    }
    sink.flush();
    inChunk = false;
    endWritten = false;
    endedFinal = finalChunk;
    lastFinalized = patch;
  }

  // ------------------------------------------------------------------ events

  /**
   * Starts an event of type {@code typeId}. Write its fields with the {@code put*} methods, in
   * declaration order, then {@link #endEvent}.
   *
   * @throws IllegalArgumentException when the type is not declared, or is END_OF_PARTITION
   */
  public VirelWriter beginEvent(long typeId) throws IOException {
    if (closed || !inChunk || frame != F_NONE || endWritten) {
      checkOpen();
      throw new IllegalStateException(
          "VIREL writer: event outside a chunk, inside another, or after the chunk's end");
    }
    if (typeId == TYPE_END_OF_PARTITION) {
      throw new IllegalArgumentException("VIREL writer: endChunk writes END_OF_PARTITION");
    }
    checkType(typeId);
    if (pos >= flushAt) {
      flushOut();
    }
    frame = F_EVENT;
    eventStart = reservePadded();
    varint(typeId);
    return this;
  }

  /**
   * Ends the event.
   *
   * @throws IllegalArgumentException when the event exceeds 256 MiB (it is dropped)
   */
  public void endEvent() {
    if (frame != F_EVENT) {
      throw new IllegalStateException("VIREL writer: no event to end");
    }
    frame = F_NONE;
    int size = pos - eventStart;
    if (size > Bytes.PADDED_MAX) {
      pos = eventStart;
      throw new IllegalArgumentException("VIREL writer: event exceeds 256 MiB; dropped");
    }
    Bytes.putPadded4(buf, eventStart, size);
  }

  /** Drops the event being written. */
  public void abortEvent() {
    if (frame == F_EVENT) {
      pos = eventStart;
      frame = F_NONE;
    }
  }

  /** A {@code long}, {@code int}, {@code short} or {@code char} field, or an array length. */
  public VirelWriter putLong(long v) {
    value();
    ensure(9);
    pos = Bytes.putVarint(buf, pos, v);
    return this;
  }

  /** A {@code byte} field. */
  public VirelWriter putByte(byte v) {
    value();
    ensure(1);
    buf[pos++] = v;
    return this;
  }

  /** A {@code boolean} field. */
  public VirelWriter putBoolean(boolean v) {
    value();
    ensure(1);
    buf[pos++] = (byte) (v ? 1 : 0);
    return this;
  }

  /** A {@code float} field. */
  public VirelWriter putFloat(float v) {
    value();
    ensure(4);
    Bytes.putInt(buf, pos, Float.floatToIntBits(v));
    pos += 4;
    return this;
  }

  /** A {@code double} field. */
  public VirelWriter putDouble(double v) {
    value();
    ensure(8);
    Bytes.putLong(buf, pos, Double.doubleToLongBits(v));
    pos += 8;
    return this;
  }

  /**
   * A string field, inline (null writes a null string), as UTF-8; an unpaired surrogate is written
   * as U+FFFD. Allocates nothing.
   */
  public VirelWriter putString(String s) {
    if (s == null) {
      return putNullString();
    }
    value();
    int chars = s.length();
    ensure(1 + 9 + chars);
    // one pass for ASCII, where the length in bytes is the length in chars
    byte[] b = buf;
    int q = Bytes.putVarint(b, pos + 1, chars);
    int bits = 0;
    for (int i = 0; i < chars; i++) {
      char c = s.charAt(i);
      bits |= c;
      b[q + i] = (byte) c;
    }
    if (bits < 0x80) {
      b[pos] = 3; // UTF-8
      pos = q + chars;
      return this;
    }
    long len = Bytes.utf8Length(s);
    if (len > Bytes.PADDED_MAX) {
      throw new IllegalArgumentException("VIREL writer: a string exceeds 256 MiB");
    }
    int n = (int) len;
    ensure(1 + 9 + n);
    buf[pos++] = 3; // UTF-8
    pos = Bytes.putVarint(buf, pos, n);
    pos = Bytes.putUtf8(buf, pos, s);
    return this;
  }

  /** A string field given as UTF-8 bytes, inline. The bytes are not checked. */
  public VirelWriter putStringUtf8(byte[] b, int off, int len) {
    value();
    Bytes.checkRange(b, off, len);
    checkValueLength(len);
    ensure(1 + 9 + len);
    buf[pos++] = 3;
    pos = Bytes.putVarint(buf, pos, len);
    System.arraycopy(b, off, buf, pos, len);
    pos += len;
    return this;
  }

  /** A null string field. */
  public VirelWriter putNullString() {
    value();
    ensure(1);
    buf[pos++] = 0;
    return this;
  }

  /** A string field holding raw bytes (VIREL BYTES, string tag 6). */
  public VirelWriter putBytes(byte[] b, int off, int len) {
    value();
    Bytes.checkRange(b, off, len);
    checkValueLength(len);
    ensure(1 + 9 + len);
    buf[pos++] = 6;
    pos = Bytes.putVarint(buf, pos, len);
    System.arraycopy(b, off, buf, pos, len);
    pos += len;
    return this;
  }

  /** A pooled string field: a key into the string pool (0 = null). */
  public VirelWriter putStringRef(long key) {
    value();
    ensure(1 + 9);
    buf[pos++] = 2;
    pos = Bytes.putVarint(buf, pos, key);
    return this;
  }

  /**
   * A field value may be written now: inside an event, or inside a pool entry. Checked before any
   * byte of the value is written, so a value that throws leaves the event as it was.
   */
  private void value() {
    if (frame != F_EVENT && (frame != F_POOL || entries == 0)) {
      throw new IllegalStateException("VIREL writer: a field value outside an event or pool entry");
    }
  }

  /** A value longer than a record may be: refused before any of its bytes is written. */
  private static void checkValueLength(int len) {
    if (len > Bytes.PADDED_MAX) {
      throw new IllegalArgumentException("VIREL writer: a value exceeds 256 MiB");
    }
  }

  /** A pooled field of another type: a key into that type's pool (0 = null). */
  public VirelWriter putRef(long key) {
    return putLong(key);
  }

  // ------------------------------------------------------------------ state snapshots

  /**
   * Starts a state snapshot: constant pools. Add pools with {@link #beginPool}.
   *
   * @param startTicks the snapshot's time, chunk-relative like event ticks: not before the events
   *     written so far (spec section 4.2)
   * @param flush marks the snapshot as a flush point (spec FLUSH flag)
   */
  public VirelWriter beginSnapshot(long startTicks, boolean flush) throws IOException {
    checkOpen();
    if (!inChunk || frame != F_NONE || endWritten) {
      throw new IllegalStateException(
          "VIREL writer: snapshot outside a chunk, inside an event, or after the chunk's end");
    }
    if (pos >= flushAt) {
      flushOut();
    }
    long at = chunkPosition();
    frame = F_SNAPSHOT;
    snapshotStart = reservePadded();
    varint(1);
    varint(startTicks);
    varint(0); // duration
    varint(lastSnapshot == 0 ? 0 : lastSnapshot - at); // back to the previous snapshot
    ensure(1);
    buf[pos++] = (byte) (flush ? 1 : 0);
    poolCountAt = reservePadded();
    pools = 0;
    entries = 0;
    return this;
  }

  /**
   * Starts the pool of type {@code typeId} (declared) in the snapshot: then for each entry {@link
   * #poolEntry} and the entry's fields.
   *
   * @throws IllegalArgumentException when the type is not declared; the snapshot stays open
   */
  public VirelWriter beginPool(long typeId) {
    if (frame != F_POOL && frame != F_SNAPSHOT) {
      throw new IllegalStateException("VIREL writer: pool outside a snapshot");
    }
    checkType(typeId);
    if (frame == F_POOL) {
      closePool();
    }
    varint(typeId);
    entryCountAt = reservePadded();
    entries = 0;
    pools++;
    frame = F_POOL;
    return this;
  }

  /** Starts a pool entry with key {@code key} (non-zero); write its fields next. */
  public VirelWriter poolEntry(long key) {
    if (frame != F_POOL) {
      throw new IllegalStateException("VIREL writer: pool entry outside a pool");
    }
    if (key == 0) {
      throw new IllegalArgumentException("VIREL writer: pool key 0 means null");
    }
    varint(key);
    entries++;
    return this;
  }

  private void closePool() {
    if (entries > Bytes.PADDED_MAX) {
      abortSnapshot();
      throw new IllegalArgumentException("VIREL writer: too many pool entries; snapshot dropped");
    }
    frame = F_SNAPSHOT;
    Bytes.putPadded4(buf, entryCountAt, entries);
    entries = 0;
  }

  /** Ends the snapshot. */
  public void endSnapshot() {
    if (frame == F_POOL) {
      closePool();
    } else if (frame != F_SNAPSHOT) {
      throw new IllegalStateException("VIREL writer: no snapshot to end");
    }
    frame = F_NONE;
    int size = pos - snapshotStart;
    if (size > Bytes.PADDED_MAX) {
      pos = snapshotStart;
      throw new IllegalArgumentException("VIREL writer: snapshot exceeds 256 MiB; dropped");
    }
    Bytes.putPadded4(buf, poolCountAt, pools);
    Bytes.putPadded4(buf, snapshotStart, size);
    lastSnapshot = chunkPosition() - size;
  }

  /** Drops the snapshot being written. */
  public void abortSnapshot() {
    if (frame == F_SNAPSHOT || frame == F_POOL) {
      pos = snapshotStart;
      frame = F_NONE;
    }
  }

  // ------------------------------------------------------------------ close

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("VIREL writer: closed");
    }
  }

  /** Whether the last chunk's header can still be patched: a memory sink may have been reset. */
  private boolean holdsLastChunk() {
    return !(sink instanceof MemorySink) || ((MemorySink) sink).holds(chunkStart + 67);
  }

  /**
   * Drops an unfinished event or snapshot, ends an open chunk (duration 0, finalized when the sink
   * can patch, as the final chunk), and closes the sink, also when ending the chunk fails. With no
   * chunk open, marks the last chunk FINAL-CHUNK when it was finalized and the sink still holds it,
   * so the stream reads as ended cleanly (spec section 3.9.6, finalization). The first failure is
   * thrown, a later one added to it as suppressed. Later calls throw {@link IllegalStateException};
   * closing again does nothing.
   */
  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    Throwable failure = null;
    try {
      abortEvent();
      abortSnapshot();
      if (inChunk) {
        endChunk(0, true, true);
      } else {
        flushOut();
        if (lastFinalized && !endedFinal && sink.canPatch() && holdsLastChunk()) {
          header[67] |= FLAG_FINAL;
          sink.patch(chunkStart + 67, header, 67, 1);
          endedFinal = true;
        }
      }
    } catch (IOException | RuntimeException | Error e) {
      failure = e;
    } finally {
      closed = true;
    }
    try {
      sink.close();
    } catch (IOException | RuntimeException | Error e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    }
    if (failure instanceof IOException) {
      throw (IOException) failure;
    } else if (failure instanceof RuntimeException) {
      throw (RuntimeException) failure;
    } else if (failure instanceof Error) {
      throw (Error) failure;
    }
  }
}
