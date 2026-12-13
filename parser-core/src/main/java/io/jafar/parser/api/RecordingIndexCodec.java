package io.jafar.parser.api;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * The binary format of a {@link RecordingIndex}, big-endian:
 *
 * <pre>
 * header    magic "JFRI" u4 | formatVersion u4 | flags u4
 * identity  recordingSize u8 | mtimeMillis u8 | chunkCount u4 | chunkHeaderDigest 32 bytes |
 *           builder UTF
 * strings   count u4, then count x UTF
 * chunks    per chunk: order u4 | offset u8 | size u8 | startNanos u8 | durationNanos u8 |
 *           startTicks u8 | frequency u8 | typeCount u4, then typeCount x
 *           (typeName u4 | count u8 | minStart u8 | maxStart u8 | bytes u8)
 * trailer   CRC-32 of everything above u4
 * </pre>
 *
 * <p>Flags (version 2): bit 0 marks a {@linkplain RecordingIndex#isPartial() partial} index, whose
 * {@code recordingSize} is the end of its last chunk. Any other set bit is refused.
 *
 * <p>UTF is {@link DataOutputStream#writeUTF}: a u2 byte length, then modified UTF-8.
 *
 * <p>The reader is a parser of untrusted input (an index file is a set of claims anyone with write
 * access to it can make up): it bounds the whole input, checks every count against the bytes left
 * before allocating for it, and fails with an {@link IOException} on anything it does not accept.
 */
final class RecordingIndexCodec {
  static final int MAGIC = 0x4A465249; // "JFRI"

  /** Flag bit 0: the index is {@linkplain RecordingIndex#isPartial() partial}. */
  static final int FLAG_PARTIAL = 1;

  /** Every defined flag; any other set bit is refused. */
  static final int KNOWN_FLAGS = FLAG_PARTIAL;

  /**
   * The largest input {@link #read} accepts. At the density measured for the design (about 3.4 KB
   * per chunk) this is an index of about 300,000 chunks.
   */
  static final int MAX_BYTES = 1 << 30;

  private static final int HEADER_BYTES = 12;
  private static final int CRC_BYTES = 4;
  private static final int MIN_STRING_BYTES = 2;
  private static final int CHUNK_FIXED_BYTES = 4 + 6 * 8 + 4;
  private static final int TYPE_ENTRY_BYTES = 4 + 4 * 8;
  private static final int CHUNK_HEADER_BYTES = 68;

  /** The fewest bytes one event takes: a one-byte size and a one-byte type id. */
  private static final int MIN_EVENT_BYTES = 2;

  private RecordingIndexCodec() {}

  static void write(RecordingIndex index, OutputStream target) throws IOException {
    TreeSet<String> names = new TreeSet<>();
    for (ChunkStats chunk : index.chunks()) {
      for (int i = 0; i < chunk.typeCount(); i++) {
        names.add(chunk.typeName(i));
      }
    }
    Map<String, Integer> ids = new HashMap<>();
    for (String name : names) {
      ids.put(name, ids.size());
    }

    CRC32 crc = new CRC32();
    // Not closed: closing would close the caller's stream
    DataOutputStream out = new DataOutputStream(new CheckedOutputStream(target, crc));
    out.writeInt(MAGIC);
    out.writeInt(RecordingIndex.FORMAT_VERSION);
    out.writeInt(index.isPartial() ? FLAG_PARTIAL : 0);
    out.writeLong(index.recordingSize());
    out.writeLong(index.mtimeMillis());
    out.writeInt(index.chunks().size());
    out.write(index.chunkHeaderDigest());
    out.writeUTF(index.builder());
    out.writeInt(names.size());
    for (String name : names) {
      out.writeUTF(name);
    }
    for (ChunkStats chunk : index.chunks()) {
      out.writeInt(chunk.order());
      out.writeLong(chunk.offset());
      out.writeLong(chunk.size());
      out.writeLong(chunk.startNanos());
      out.writeLong(chunk.durationNanos());
      out.writeLong(chunk.startTicks());
      out.writeLong(chunk.frequency());
      // types in name order, so that equal indexes serialize to equal bytes
      Integer[] boxed = new Integer[chunk.typeCount()];
      for (int i = 0; i < boxed.length; i++) {
        boxed[i] = i;
      }
      Arrays.sort(boxed, (a, b) -> chunk.typeName(a).compareTo(chunk.typeName(b)));
      out.writeInt(boxed.length);
      for (Integer i : boxed) {
        out.writeInt(ids.get(chunk.typeName(i)));
        out.writeLong(chunk.count(i));
        out.writeLong(chunk.minStartTime(i));
        out.writeLong(chunk.maxStartTime(i));
        out.writeLong(chunk.bytes(i));
      }
    }
    out.flush();
    int checksum = (int) crc.getValue();
    target.write(checksum >>> 24);
    target.write(checksum >>> 16);
    target.write(checksum >>> 8);
    target.write(checksum);
    target.flush();
  }

  static RecordingIndex read(InputStream in) throws IOException {
    byte[] data = readBounded(in);
    if (data.length < HEADER_BYTES + CRC_BYTES) {
      throw new IOException("index too short: " + data.length + " bytes");
    }
    int body = data.length - CRC_BYTES;
    CRC32 crc = new CRC32();
    crc.update(data, 0, body);
    int stored =
        ((data[body] & 0xFF) << 24)
            | ((data[body + 1] & 0xFF) << 16)
            | ((data[body + 2] & 0xFF) << 8)
            | (data[body + 3] & 0xFF);
    if (stored != (int) crc.getValue()) {
      throw new IOException("index checksum mismatch");
    }
    ByteArrayInputStream bytes = new ByteArrayInputStream(data, 0, body);
    DataInputStream din = new DataInputStream(bytes);
    try {
      return decode(din, bytes);
    } catch (IllegalArgumentException e) {
      // ChunkStats and RecordingIndex refuse inconsistent values with this exception
      throw new IOException("index rejected: " + e.getMessage(), e);
    }
  }

  private static RecordingIndex decode(DataInputStream in, ByteArrayInputStream left)
      throws IOException {
    int magic = in.readInt();
    if (magic != MAGIC) {
      throw new IOException("not an index: magic 0x" + Integer.toHexString(magic));
    }
    int version = in.readInt();
    if (version != RecordingIndex.FORMAT_VERSION) {
      throw new IOException(
          "index format version "
              + version
              + ", this reader knows "
              + RecordingIndex.FORMAT_VERSION);
    }
    int flags = in.readInt();
    if ((flags & ~KNOWN_FLAGS) != 0) {
      throw new IOException("unknown index flags 0x" + Integer.toHexString(flags));
    }
    long recordingSize = in.readLong();
    long mtime = in.readLong();
    int chunkCount = in.readInt();
    if (recordingSize < CHUNK_HEADER_BYTES) {
      throw new IOException("recording size " + recordingSize);
    }
    if (chunkCount < 1 || (long) chunkCount * CHUNK_FIXED_BYTES > left.available()) {
      throw new IOException("chunk count " + chunkCount + " does not fit the index");
    }
    byte[] digest = new byte[RecordingIndex.Fingerprint.DIGEST_LENGTH];
    in.readFully(digest);
    String builder = readCanonicalUTF(in, left, "builder");
    if (builder.isEmpty()) {
      throw new IOException("index names no builder");
    }

    int stringCount = in.readInt();
    if (stringCount < 0 || (long) stringCount * MIN_STRING_BYTES > left.available()) {
      throw new IOException("string count " + stringCount + " does not fit the index");
    }
    // Canonical form only, as write() produces it: names in strictly ascending order (so none
    // twice), every one used, and each chunk's types in name order. An index then has exactly one
    // serialization, and nothing in a file is left unchecked because nothing referred to it.
    String[] strings = new String[stringCount];
    boolean[] used = new boolean[stringCount];
    for (int i = 0; i < stringCount; i++) {
      strings[i] = readCanonicalUTF(in, left, "type name " + i);
      if (i > 0 && strings[i - 1].compareTo(strings[i]) >= 0) {
        throw new IOException("type names out of order at " + strings[i]);
      }
    }

    List<ChunkStats> chunks = new ArrayList<>(chunkCount);
    long expectedOffset = 0;
    for (int c = 0; c < chunkCount; c++) {
      if (left.available() < CHUNK_FIXED_BYTES) {
        throw new IOException("index ends inside chunk " + (c + 1));
      }
      int order = in.readInt();
      long offset = in.readLong();
      long size = in.readLong();
      long startNanos = in.readLong();
      long duration = in.readLong();
      long startTicks = in.readLong();
      long frequency = in.readLong();
      int typeCount = in.readInt();
      if (order != c + 1) {
        throw new IOException("chunk " + (c + 1) + " has order " + order);
      }
      if (offset != expectedOffset || size < CHUNK_HEADER_BYTES || size > recordingSize - offset) {
        throw new IOException(
            "chunk " + order + " at " + offset + " size " + size + " does not tile the recording");
      }
      if (duration <= 0) {
        throw new IOException("chunk " + order + " was not finished (duration " + duration + ")");
      }
      if (typeCount < 0
          || typeCount > stringCount
          || (long) typeCount * TYPE_ENTRY_BYTES > left.available()) {
        throw new IOException("chunk " + order + ": type count " + typeCount);
      }
      String[] names = new String[typeCount];
      long[] counts = new long[typeCount];
      long[] mins = new long[typeCount];
      long[] maxs = new long[typeCount];
      long[] byteTotals = new long[typeCount];
      long payload = size - CHUNK_HEADER_BYTES;
      long chunkBytes = 0;
      int previousName = -1;
      for (int t = 0; t < typeCount; t++) {
        int name = in.readInt();
        if (name < 0 || name >= stringCount || name <= previousName) {
          throw new IOException(
              "chunk " + order + ": type name " + name + " out of range or order");
        }
        previousName = name;
        used[name] = true;
        names[t] = strings[name];
        counts[t] = in.readLong();
        mins[t] = in.readLong();
        maxs[t] = in.readLong();
        byteTotals[t] = in.readLong();
        // Both start times unknown, or both known and in order: what ChunkStats accepts, checked
        // here so that a refusal is this reader's own and never ChunkStats' exception
        boolean unknown =
            mins[t] == ChunkStats.NO_START_TIME && maxs[t] == ChunkStats.NO_START_TIME;
        if (!unknown
            && (mins[t] == ChunkStats.NO_START_TIME
                || maxs[t] == ChunkStats.NO_START_TIME
                || mins[t] > maxs[t])) {
          throw new IOException(
              "chunk "
                  + order
                  + ": "
                  + names[t]
                  + " has start times ["
                  + mins[t]
                  + ", "
                  + maxs[t]
                  + "]");
        }
        // A count or a byte total the chunk cannot hold is a lie, whatever else is consistent
        if (counts[t] < 1
            || byteTotals[t] < 0
            || counts[t] > payload / MIN_EVENT_BYTES
            || byteTotals[t] < counts[t] * MIN_EVENT_BYTES
            || byteTotals[t] > payload - chunkBytes) {
          throw new IOException(
              "chunk "
                  + order
                  + ": "
                  + names[t]
                  + " claims "
                  + counts[t]
                  + " events in "
                  + byteTotals[t]
                  + " bytes, which the chunk cannot hold");
        }
        chunkBytes += byteTotals[t];
      }
      chunks.add(
          new ChunkStats(
              order,
              offset,
              size,
              startNanos,
              duration,
              startTicks,
              frequency,
              names,
              counts,
              mins,
              maxs,
              byteTotals));
      expectedOffset += size;
    }
    if (left.available() != 0) {
      throw new IOException(left.available() + " unexpected bytes after the last chunk");
    }
    for (int i = 0; i < stringCount; i++) {
      if (!used[i]) {
        throw new IOException("type name " + strings[i] + " is not used by any chunk");
      }
    }
    RecordingIndex index =
        new RecordingIndex(
            recordingSize, mtime, digest, builder, chunks, (flags & FLAG_PARTIAL) != 0);
    if (!index.isComplete()) {
      throw new IOException("the index does not cover the whole recording");
    }
    return index;
  }

  /**
   * {@link DataInputStream#readUTF}, refusing a string not in the form {@link
   * DataOutputStream#writeUTF} writes: {@code readUTF} also accepts a raw zero byte and overlong
   * encodings, which {@code writeUTF} never produces. Each character's canonical encoding is never
   * longer than any encoding {@code readUTF} accepts for it, so the string is canonical exactly
   * when re-encoding it takes as many bytes as were read.
   */
  private static String readCanonicalUTF(DataInputStream in, ByteArrayInputStream left, String what)
      throws IOException {
    int before = left.available();
    String value = in.readUTF();
    long read = before - left.available() - 2L;
    long canonical = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      canonical += c >= 0x0001 && c <= 0x007F ? 1 : c <= 0x07FF ? 2 : 3;
    }
    if (canonical != read) {
      throw new IOException(what + " is not in canonical modified UTF-8");
    }
    return value;
  }

  /** Reads {@code in} to its end, refusing more than {@link #MAX_BYTES}. */
  private static byte[] readBounded(InputStream in) throws IOException {
    byte[] buffer = new byte[8192];
    int filled = 0;
    while (true) {
      if (filled == buffer.length) {
        if (buffer.length >= MAX_BYTES) {
          if (in.read() < 0) {
            break;
          }
          throw new IOException("index larger than " + MAX_BYTES + " bytes");
        }
        buffer = Arrays.copyOf(buffer, (int) Math.min((long) buffer.length * 2, MAX_BYTES));
      }
      int got = in.read(buffer, filled, buffer.length - filled);
      if (got < 0) {
        break;
      }
      filled += got;
    }
    return Arrays.copyOf(buffer, filled);
  }
}
