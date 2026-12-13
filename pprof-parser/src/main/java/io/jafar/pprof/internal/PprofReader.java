package io.jafar.pprof.internal;

import io.jafar.pprof.api.PprofProfile;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Hand-rolled gzip + protobuf wire format decoder for pprof profiles.
 *
 * <p>Whether a file is compressed is decided from its first two bytes, never from its name: Go
 * tooling writes gzip, but other producers write the same protobuf uncompressed.
 *
 * <p>Supports VARINT (wire type 0) and LEN (wire type 2) fields, which cover all fields in
 * google/pprof/proto/profile.proto. Field numbers are hardcoded; no proto descriptor is needed.
 *
 * <p>Both packed and unpacked repeated fields are handled correctly.
 *
 * <p>Allocation discipline: a first walk over the top-level fields reads the string table and
 * counts the entries of each repeated field, so the decode that follows builds every record once,
 * with its strings, into an array of the final size. Stack locations, sample values, labels and
 * location lines are decoded into a handful of scratch arrays reused across all messages of one
 * profile, and copied out to exact-size arrays when the owning record is built. What one parse
 * allocates beyond the profile it returns is the file content, those scratch arrays, and one copy
 * of each top-level list.
 *
 * <p>Every length is checked against the end of the message that holds it, and every failure is an
 * {@link IOException}.
 */
public final class PprofReader {

  // Profile field numbers (profile.proto)
  private static final int PROFILE_SAMPLE_TYPE = 1;
  private static final int PROFILE_SAMPLE = 2;
  private static final int PROFILE_MAPPING = 3;
  private static final int PROFILE_LOCATION = 4;
  private static final int PROFILE_FUNCTION = 5;
  private static final int PROFILE_STRING_TABLE = 6;
  private static final int PROFILE_TIME_NANOS = 9;
  private static final int PROFILE_DURATION_NANOS = 10;
  private static final int PROFILE_PERIOD_TYPE = 11;
  private static final int PROFILE_PERIOD = 12;

  // ValueType field numbers
  private static final int VALUE_TYPE_TYPE = 1;
  private static final int VALUE_TYPE_UNIT = 2;

  // Sample field numbers
  private static final int SAMPLE_LOCATION_ID = 1;
  private static final int SAMPLE_VALUE = 2;
  private static final int SAMPLE_LABEL = 3;

  // Label field numbers
  private static final int LABEL_KEY = 1;
  private static final int LABEL_STR = 2;
  private static final int LABEL_NUM = 3;
  private static final int LABEL_NUM_UNIT = 4;

  // Location field numbers
  private static final int LOCATION_ID = 1;
  private static final int LOCATION_MAPPING_ID = 2;
  private static final int LOCATION_ADDRESS = 3;
  private static final int LOCATION_LINE = 4;
  private static final int LOCATION_IS_FOLDED = 5;

  // Line field numbers
  private static final int LINE_FUNCTION_ID = 1;
  private static final int LINE_LINE = 2;

  // Function field numbers
  private static final int FUNCTION_ID = 1;
  private static final int FUNCTION_NAME = 2;
  private static final int FUNCTION_SYSTEM_NAME = 3;
  private static final int FUNCTION_FILENAME = 4;
  private static final int FUNCTION_START_LINE = 5;

  // Mapping field numbers
  private static final int MAPPING_ID = 1;
  private static final int MAPPING_MEMORY_START = 2;
  private static final int MAPPING_MEMORY_LIMIT = 3;
  private static final int MAPPING_FILE_OFFSET = 4;
  private static final int MAPPING_FILENAME = 5;
  private static final int MAPPING_HAS_FUNCTIONS = 7;

  // Wire types
  private static final int WIRE_VARINT = 0;
  private static final int WIRE_I64 = 1;
  private static final int WIRE_LEN = 2;
  private static final int WIRE_I32 = 5;

  private static final long[] NO_LONGS = new long[0];

  private PprofReader() {}

  /** Largest file read into memory in one piece; a larger gzip file is decompressed as a stream. */
  private static final long IN_MEMORY_LIMIT = 1L << 30;

  /**
   * Reads a pprof profile, gzip-compressed or not, from the given path.
   *
   * @param path path to the .pb.gz or .pprof file
   * @return parsed profile
   * @throws IOException if reading or parsing fails
   */
  public static PprofProfile.Profile read(Path path) throws IOException {
    return read(path, IN_MEMORY_LIMIT);
  }

  /**
   * Reads a profile, taking the file into memory in one read when it is no larger than {@code
   * inMemoryLimit} bytes. The limit is a parameter only so that a test can send a small file down
   * the streaming path that otherwise needs a file over 1 GiB.
   */
  static PprofProfile.Profile read(Path path, long inMemoryLimit) throws IOException {
    if (Files.size(path) > inMemoryLimit) {
      if (!isGzip(path)) {
        throw new IOException("Profile exceeds 1 GiB");
      }
      Buffer raw = gunzip(path);
      return new Parser(raw.data, 0, raw.length).parseProfile();
    }
    byte[] file = Files.readAllBytes(path);
    if (file.length >= 2 && file[0] == (byte) 0x1F && file[1] == (byte) 0x8B) {
      Buffer raw = gunzip(file, 0, file.length);
      return new Parser(raw.data, 0, raw.length).parseProfile();
    }
    return parseUncompressed(file, 0, file.length);
  }

  /**
   * Reads a pprof profile, gzip-compressed or not, from bytes held in memory. The bytes are not
   * kept: every string and array of the result is a copy.
   *
   * @param data the array holding the profile
   * @param offset where the profile starts
   * @param length how many bytes it takes
   * @return parsed profile
   * @throws IOException if parsing fails
   */
  public static PprofProfile.Profile read(byte[] data, int offset, int length) throws IOException {
    if (length >= 2 && data[offset] == (byte) 0x1F && data[offset + 1] == (byte) 0x8B) {
      Buffer raw = gunzip(data, offset, length);
      return new Parser(raw.data, 0, raw.length).parseProfile();
    }
    return parseUncompressed(data, offset, length);
  }

  /**
   * Reads a pprof profile, gzip-compressed or not, from a stream, to its end. The stream is not
   * closed. A gzip stream is inflated as it is read, so its compressed bytes are never held whole.
   *
   * @param in the stream, positioned at the profile's first byte
   * @return parsed profile
   * @throws IOException if reading or parsing fails
   */
  public static PprofProfile.Profile read(InputStream in) throws IOException {
    // Closing the gzip stream closes what it reads from; the caller's stream stays open.
    InputStream kept =
        new FilterInputStream(in) {
          @Override
          public void close() {}
        };
    PushbackInputStream pushback = new PushbackInputStream(kept, 2);
    byte[] magic = pushback.readNBytes(2);
    pushback.unread(magic);
    if (magic.length == 2 && magic[0] == (byte) 0x1F && magic[1] == (byte) 0x8B) {
      Buffer raw;
      try (GZIPInputStream gzis = new GZIPInputStream(pushback, 65536)) {
        raw = inflate(gzis, -1);
      }
      return new Parser(raw.data, 0, raw.length).parseProfile();
    }
    byte[] data = pushback.readNBytes((1 << 30) + 1);
    if (data.length > 1 << 30) {
      throw new IOException("Profile exceeds 1 GiB");
    }
    return parseUncompressed(data, 0, data.length);
  }

  private static boolean isGzip(Path path) throws IOException {
    try (InputStream is = Files.newInputStream(path)) {
      byte[] magic = is.readNBytes(2);
      return magic.length == 2 && magic[0] == (byte) 0x1F && magic[1] == (byte) 0x8B;
    }
  }

  /**
   * Parses the content of a file holding the protobuf directly.
   *
   * <p>Without gzip's framing nothing vouches for the content, and protobuf is permissive enough
   * that an empty file or some text decodes without error. A profile's string table always holds at
   * least the empty string at index 0, so a decode that found none did not read a profile.
   */
  private static PprofProfile.Profile parseUncompressed(byte[] data, int offset, int length)
      throws IOException {
    Parser parser = new Parser(data, offset, offset + length);
    PprofProfile.Profile profile;
    try {
      profile = parser.parseProfile();
    } catch (IOException | RuntimeException e) {
      throw new IOException(
          "Not a pprof profile: neither gzip nor a protobuf Profile (" + e.getMessage() + ")", e);
    }
    if (parser.stringTable.isEmpty()) {
      throw new IOException("Not a pprof profile: neither gzip nor a protobuf Profile");
    }
    return profile;
  }

  /** Parses {@code length} bytes of protobuf, as the gzip path does once it has decompressed. */
  static PprofProfile.Profile parse(byte[] data, int length) throws IOException {
    return new Parser(data, 0, length).parseProfile();
  }

  // ---- gzip decompression ----

  /** Decompressed bytes; {@code length} may be shorter than {@code data.length}. */
  private record Buffer(byte[] data, int length) {}

  /**
   * Decompresses gzip bytes held in memory into a single buffer, sized from the gzip trailer when
   * possible.
   *
   * <p>The trailer ISIZE is only a capacity hint: it is the size of the last member modulo 2^32, so
   * concatenated members and streams larger than 4 GB make it too small. Correctness never depends
   * on it — the read loop grows the buffer whenever it fills — it only avoids the repeated doubling
   * (and the transient copies that come with it) for the common case.
   *
   * <p>Because ISIZE is attacker-controlled, the hint is additionally capped by a compression-ratio
   * bound on the compressed file: a few-byte file with a forged trailer cannot force a huge
   * allocation, and genuinely larger profiles simply take the growth path.
   */
  private static Buffer gunzip(byte[] file, int offset, int length) throws IOException {
    // The stream copies its input through a buffer of this size; one no larger than the file
    // keeps a small profile from paying for 64 KiB it cannot fill.
    int chunk = Math.max(512, Math.min(length, 65536));
    try (GZIPInputStream gzis =
        new GZIPInputStream(new ByteArrayInputStream(file, offset, length), chunk)) {
      return inflate(gzis, uncompressedSizeHint(file, offset, length));
    }
  }

  /** Decompresses a gzip file too large to hold in memory next to its content. */
  private static Buffer gunzip(Path path) throws IOException {
    int hint = uncompressedSizeHint(path);
    try (InputStream is = Files.newInputStream(path);
        GZIPInputStream gzis = new GZIPInputStream(is, 65536)) {
      return inflate(gzis, hint);
    }
  }

  private static Buffer inflate(GZIPInputStream gzis, int hint) throws IOException {
    byte[] buf = hint > 0 ? new byte[hint] : new byte[1 << 16];
    int len = 0;
    while (true) {
      if (len == buf.length) {
        // A buffer sized from an exact hint is full when the stream ends. Ask for one more byte
        // before growing: doubling here would allocate and copy the whole profile for nothing.
        int next = gzis.read();
        if (next < 0) {
          break;
        }
        // Doubling overflows int at 2^30 (<< 1 turns negative); refuse rather than throw
        // NegativeArraySizeException, so every failure surfaces as the declared IOException.
        if (buf.length >= 1 << 30) {
          throw new IOException("Decompressed profile exceeds 1 GiB");
        }
        buf = Arrays.copyOf(buf, buf.length << 1);
        buf[len++] = (byte) next;
      }
      int r = gzis.read(buf, len, buf.length - len);
      if (r < 0) {
        break;
      }
      len += r;
    }
    // The slack beyond len is never parsed; trimming it would cost one full copy.
    return new Buffer(buf, len);
  }

  /**
   * Reads the gzip ISIZE trailer, or -1 when it cannot be trusted.
   *
   * <p>The returned hint is capped: never above 1 GiB, and never above a 64:1 compression ratio of
   * the compressed file size (ISIZE is untrusted input; see {@link #gunzip(byte[], int, int)}).
   */
  private static int uncompressedSizeHint(byte[] file, int offset, int size) {
    if (size < 18) {
      return -1; // smaller than a minimal gzip member
    }
    int end = offset + size;
    return cappedHint(
        (file[end - 4] & 0xFFL)
            | (file[end - 3] & 0xFFL) << 8
            | (file[end - 2] & 0xFFL) << 16
            | (file[end - 1] & 0xFFL) << 24,
        size);
  }

  private static int uncompressedSizeHint(Path path) throws IOException {
    try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
      long size = ch.size();
      if (size < 18) {
        return -1; // smaller than a minimal gzip member
      }
      ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
      if (ch.read(b, size - 4) != 4) {
        return -1;
      }
      return cappedHint(b.getInt(0) & 0xFFFFFFFFL, size);
    }
  }

  private static int cappedHint(long isize, long fileSize) {
    if (isize == 0) {
      return 0; // exactly 4 GB, or wrapped: unknown, use default chunk
    }
    long cap = Math.min(1L << 30, Math.max(1L << 16, 64 * fileSize));
    return (int) Math.min(isize, cap);
  }

  // ---- growable long scratch ----

  /** Growable primitive long array with reset; the backing array is never shared. */
  private static final class LongVec {
    long[] a;
    int n;

    LongVec(int cap) {
      a = new long[Math.max(1, cap)];
    }

    void add(long v) throws IOException {
      if (n == a.length) {
        grow();
      }
      a[n++] = v;
    }

    private void grow() throws IOException {
      // Doubling overflows int at 2^30 elements; refuse rather than throw
      // NegativeArraySizeException, so every failure surfaces as the declared IOException.
      if (a.length >= 1 << 30) {
        throw new IOException("Profile holds more than 2^30 values in one table");
      }
      a = Arrays.copyOf(a, a.length << 1);
    }

    void clear() {
      n = 0;
    }

    /**
     * A fresh array: results become record components (e.g. Sample.locationIds). The one array
     * shared between results is the empty one, which has no element a caller could change.
     */
    long[] exact() {
      return n == 0 ? NO_LONGS : Arrays.copyOf(a, n);
    }
  }

  // ---- protobuf parser ----

  /**
   * Cursor-based wire decoder. Every read advances {@link #pos} and is bounds-checked against the
   * enclosing message end, so each varint is decoded exactly once and a submessage can never read
   * past its own LEN boundary.
   */
  private static final class Parser {
    private final byte[] buf;
    private final int end;
    private int pos;

    // Scratch buffers, reused across all messages of one profile.
    private final LongVec ids = new LongVec(32); // sample stack location ids
    private final LongVec vals = new LongVec(4); // sample values
    private final LongVec lines = new LongVec(2); // flat [functionId, lineNumber] pairs
    private PprofProfile.Label[] labels = new PprofProfile.Label[4];
    private int labelCount;

    // The string table, complete before any other field is decoded (see scan()).
    private final List<String> stringTable = new ArrayList<>();
    private String[] strings;

    // One array per repeated field, of the size scan() counted.
    private PprofProfile.ValueType[] sampleTypes;
    private PprofProfile.Sample[] samples;
    private PprofProfile.Mapping[] mappings;
    private PprofProfile.Location[] locations;
    private PprofProfile.Function[] functions;
    private int sampleTypeCount;
    private int sampleCount;
    private int mappingCount;
    private int locationCount;
    private int functionCount;

    private PprofProfile.ValueType periodType;
    private long timeNanos;
    private long durationNanos;
    private long period;

    Parser(byte[] buf, int start, int end) {
      this.buf = buf;
      this.end = end;
      this.pos = start;
    }

    // ---- varint decoding (single pass: value + position advance) ----

    private long readVarint(int end) throws IOException {
      // One- and two-byte varints are nearly all of a profile: tags, lengths, string indices and
      // most ids.
      int p = pos;
      if (p < end) {
        byte b0 = buf[p];
        if (b0 >= 0) {
          pos = p + 1;
          return b0;
        }
        if (p + 1 < end) {
          byte b1 = buf[p + 1];
          if (b1 >= 0) {
            pos = p + 2;
            return (b0 & 0x7F) | (b1 << 7);
          }
        }
      }
      return readLongVarint(end);
    }

    private long readLongVarint(int end) throws IOException {
      long result = 0;
      int shift = 0;
      int p = pos;
      while (true) {
        if (p >= end) {
          throw new IOException("Truncated protobuf: varint extends past message end");
        }
        byte b = buf[p++];
        result |= (long) (b & 0x7F) << shift;
        if ((b & 0x80) == 0) {
          break;
        }
        shift += 7;
        if (shift > 63) {
          throw new IOException("Malformed protobuf: varint exceeds 64 bits");
        }
      }
      pos = p;
      return result;
    }

    private int readLen(int end) throws IOException {
      long raw = readVarint(end);
      // Overflow-safe bound: raw bytes must fit in the enclosing message (end >= pos).
      if (raw > end - pos) {
        throw new IOException("Truncated protobuf: field length " + raw + " past message end");
      }
      if (raw < 0 || raw > Integer.MAX_VALUE - 8) {
        throw new IOException("Protobuf field length out of range: " + raw);
      }
      return (int) raw;
    }

    /** Skips a field of the given wire type, bounds-checked against {@code end}. */
    private void skipField(int wireType, int end) throws IOException {
      switch (wireType) {
        case WIRE_VARINT -> readVarint(end);
        case WIRE_I64 -> {
          if (pos + 8 > end) {
            throw new IOException("Truncated protobuf: fixed64 extends past message end");
          }
          pos += 8;
        }
        case WIRE_LEN -> pos += readLen(end);
        case WIRE_I32 -> {
          if (pos + 4 > end) {
            throw new IOException("Truncated protobuf: fixed32 extends past message end");
          }
          pos += 4;
        }
        default -> throw new IOException("Cannot skip unknown wire type " + wireType);
      }
    }

    // ---- profile message ----

    /**
     * Walks the top-level fields once before anything is decoded: it reads the string table and
     * counts the entries of each repeated field.
     *
     * <p>A file may hold its string table anywhere, and Go writes it last. Knowing it first lets
     * every record be built with its strings when it is decoded, and knowing the counts lets each
     * be stored once, in an array of the final size. The walk only reads one tag and one length per
     * top-level field.
     *
     * <p>The walk reports no error. It stops at the first field it cannot frame, and the decode
     * that follows reaches the same field, or a malformed one nested before it, and reports that.
     * It never gets past the point where the walk stopped, so the counts cover what it stores.
     */
    private void scan() {
      int start = pos;
      try {
        while (pos < end) {
          long tag = readVarint(end);
          int fieldNumber = (int) (tag >>> 3);
          int wireType = (int) (tag & 7);
          if (wireType == WIRE_LEN) {
            int len = readLen(end);
            switch (fieldNumber) {
              case PROFILE_SAMPLE_TYPE -> sampleTypeCount++;
              case PROFILE_SAMPLE -> sampleCount++;
              case PROFILE_MAPPING -> mappingCount++;
              case PROFILE_LOCATION -> locationCount++;
              case PROFILE_FUNCTION -> functionCount++;
              case PROFILE_STRING_TABLE ->
                  stringTable.add(new String(buf, pos, len, StandardCharsets.UTF_8));
              default -> {
                /* not counted */
              }
            }
            pos += len;
          } else {
            skipField(wireType, end);
          }
        }
      } catch (IOException e) {
        // parseProfile() reports it, or whatever malformed field comes before it
      }
      pos = start;
      strings = stringTable.toArray(new String[0]);
      sampleTypes = new PprofProfile.ValueType[sampleTypeCount];
      samples = new PprofProfile.Sample[sampleCount];
      mappings = new PprofProfile.Mapping[mappingCount];
      locations = new PprofProfile.Location[locationCount];
      functions = new PprofProfile.Function[functionCount];
      sampleTypeCount = 0;
      sampleCount = 0;
      mappingCount = 0;
      locationCount = 0;
      functionCount = 0;
    }

    PprofProfile.Profile parseProfile() throws IOException {
      scan();
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        switch (wireType) {
          case WIRE_LEN -> {
            int len = readLen(end);
            int msgEnd = pos + len;
            switch (fieldNumber) {
              case PROFILE_SAMPLE_TYPE -> sampleTypes[sampleTypeCount++] = parseValueType(msgEnd);
              case PROFILE_SAMPLE -> samples[sampleCount++] = parseSample(msgEnd);
              case PROFILE_MAPPING -> mappings[mappingCount++] = parseMapping(msgEnd);
              case PROFILE_LOCATION -> locations[locationCount++] = parseLocation(msgEnd);
              case PROFILE_FUNCTION -> functions[functionCount++] = parseFunction(msgEnd);
              // Protobuf semantics: last occurrence of a singular field wins.
              case PROFILE_PERIOD_TYPE -> periodType = parseValueType(msgEnd);
              default -> {
                /* string table: read by scan(); anything else: unknown */
              }
            }
            pos = msgEnd;
          }
          case WIRE_VARINT -> {
            long value = readVarint(end);
            switch (fieldNumber) {
              case PROFILE_TIME_NANOS -> timeNanos = value;
              case PROFILE_DURATION_NANOS -> durationNanos = value;
              case PROFILE_PERIOD -> period = value;
              default -> {
                /* skip */
              }
            }
          }
          case WIRE_I64 -> {
            if (pos + 8 > end) {
              throw new IOException("Truncated protobuf: fixed64 extends past buffer end");
            }
            pos += 8;
          }
          case WIRE_I32 -> {
            if (pos + 4 > end) {
              throw new IOException("Truncated protobuf: fixed32 extends past buffer end");
            }
            pos += 4;
          }
          default ->
              throw new IOException("Unknown wire type " + wireType + " at offset " + (pos - 1));
        }
      }
      return new PprofProfile.Profile(
          List.of(sampleTypes),
          List.of(samples),
          List.of(mappings),
          List.of(locations),
          List.of(functions),
          List.of(strings),
          period,
          periodType,
          durationNanos,
          timeNanos);
    }

    // ---- sub-message parsers ----

    private PprofProfile.ValueType parseValueType(int end) throws IOException {
      long type = 0;
      long unit = 0;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        if (wireType == WIRE_VARINT) {
          long value = readVarint(end);
          if (fieldNumber == VALUE_TYPE_TYPE) type = value;
          else if (fieldNumber == VALUE_TYPE_UNIT) unit = value;
        } else {
          skipField(wireType, end);
        }
      }
      return new PprofProfile.ValueType(resolve(type), resolve(unit));
    }

    private PprofProfile.Sample parseSample(int end) throws IOException {
      ids.clear();
      vals.clear();
      labelCount = 0;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        switch (fieldNumber) {
          case SAMPLE_LOCATION_ID -> {
            if (wireType == WIRE_VARINT) {
              ids.add(readVarint(end));
            } else if (wireType == WIRE_LEN) {
              readPacked(ids, end);
            } else {
              skipField(wireType, end);
            }
          }
          case SAMPLE_VALUE -> {
            if (wireType == WIRE_VARINT) {
              vals.add(readVarint(end));
            } else if (wireType == WIRE_LEN) {
              readPacked(vals, end);
            } else {
              skipField(wireType, end);
            }
          }
          case SAMPLE_LABEL -> {
            if (wireType == WIRE_LEN) {
              // len first, then msgEnd: in `pos + readLen(end)` Java captures pos before
              // readLen advances it (JLS 15.7.1), shorting msgEnd by the len varint.
              int len = readLen(end);
              int msgEnd = pos + len;
              parseLabel(msgEnd);
              pos = msgEnd;
            } else {
              skipField(wireType, end);
            }
          }
          default -> skipField(wireType, end);
        }
      }
      List<PprofProfile.Label> labelList;
      if (labelCount == 0) {
        labelList = List.of();
      } else if (labelCount == 1) {
        labelList = List.of(labels[0]);
      } else {
        labelList = List.of(Arrays.copyOf(labels, labelCount));
      }
      return new PprofProfile.Sample(ids.exact(), vals.exact(), labelList);
    }

    /** Reads a packed repeated varint field body into {@code out}. */
    private void readPacked(LongVec out, int end) throws IOException {
      int len = readLen(end);
      int packEnd = pos + len;
      while (pos < packEnd) {
        out.add(readVarint(packEnd));
      }
    }

    private void parseLabel(int end) throws IOException {
      long key = 0;
      long str = 0;
      long num = 0;
      long numUnit = 0;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        if (wireType == WIRE_VARINT) {
          long value = readVarint(end);
          switch (fieldNumber) {
            case LABEL_KEY -> key = value;
            case LABEL_STR -> str = value;
            case LABEL_NUM -> num = value;
            case LABEL_NUM_UNIT -> numUnit = value;
            default -> {}
          }
        } else {
          skipField(wireType, end);
        }
      }
      if (labelCount == labels.length) {
        labels = Arrays.copyOf(labels, labelCount << 1);
      }
      labels[labelCount++] =
          new PprofProfile.Label(
              resolve(key),
              str != 0 ? resolve(str) : null,
              num,
              numUnit != 0 ? resolve(numUnit) : null);
    }

    private PprofProfile.Location parseLocation(int end) throws IOException {
      long id = 0;
      long mappingId = 0;
      long address = 0;
      boolean isFolded = false;
      lines.clear();
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        switch (fieldNumber) {
          case LOCATION_ID -> {
            if (wireType == WIRE_VARINT) {
              id = readVarint(end);
            } else {
              skipField(wireType, end);
            }
          }
          case LOCATION_MAPPING_ID -> {
            if (wireType == WIRE_VARINT) {
              mappingId = readVarint(end);
            } else {
              skipField(wireType, end);
            }
          }
          case LOCATION_ADDRESS -> {
            if (wireType == WIRE_VARINT) {
              address = readVarint(end);
            } else {
              skipField(wireType, end);
            }
          }
          case LOCATION_LINE -> {
            if (wireType == WIRE_LEN) {
              // len first, then msgEnd — see SAMPLE_LABEL for the operand-order trap.
              int len = readLen(end);
              int msgEnd = pos + len;
              parseLine(msgEnd);
              pos = msgEnd;
            } else {
              skipField(wireType, end);
            }
          }
          case LOCATION_IS_FOLDED -> {
            if (wireType == WIRE_VARINT) {
              isFolded = readVarint(end) != 0;
            } else {
              skipField(wireType, end);
            }
          }
          default -> skipField(wireType, end);
        }
      }
      int lineCount = lines.n / 2;
      List<PprofProfile.Line> lineList;
      if (lineCount == 0) {
        lineList = List.of();
      } else if (lineCount == 1) {
        lineList = List.of(new PprofProfile.Line(lines.a[0], lines.a[1]));
      } else {
        PprofProfile.Line[] lineArr = new PprofProfile.Line[lineCount];
        for (int i = 0, j = 0; i < lineCount; i++, j += 2) {
          lineArr[i] = new PprofProfile.Line(lines.a[j], lines.a[j + 1]);
        }
        lineList = List.of(lineArr);
      }
      return new PprofProfile.Location(id, mappingId, address, lineList, isFolded);
    }

    private void parseLine(int end) throws IOException {
      long functionId = 0;
      long lineNumber = 0;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        if (wireType == WIRE_VARINT) {
          long value = readVarint(end);
          if (fieldNumber == LINE_FUNCTION_ID) functionId = value;
          else if (fieldNumber == LINE_LINE) lineNumber = value;
        } else {
          skipField(wireType, end);
        }
      }
      lines.add(functionId);
      lines.add(lineNumber);
    }

    private PprofProfile.Function parseFunction(int end) throws IOException {
      long id = 0;
      long name = 0;
      long systemName = 0;
      long filename = 0;
      long startLine = 0;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        if (wireType == WIRE_VARINT) {
          long value = readVarint(end);
          switch (fieldNumber) {
            case FUNCTION_ID -> id = value;
            case FUNCTION_NAME -> name = value;
            case FUNCTION_SYSTEM_NAME -> systemName = value;
            case FUNCTION_FILENAME -> filename = value;
            case FUNCTION_START_LINE -> startLine = value;
            default -> {}
          }
        } else {
          skipField(wireType, end);
        }
      }
      return new PprofProfile.Function(
          id, resolve(name), resolve(systemName), resolve(filename), startLine);
    }

    private PprofProfile.Mapping parseMapping(int end) throws IOException {
      long id = 0;
      long memoryStart = 0;
      long memoryLimit = 0;
      long fileOffset = 0;
      long filename = 0;
      boolean hasFunctions = false;
      while (pos < end) {
        long tag = readVarint(end);
        int fieldNumber = (int) (tag >>> 3);
        int wireType = (int) (tag & 7);
        if (wireType == WIRE_VARINT) {
          long value = readVarint(end);
          switch (fieldNumber) {
            case MAPPING_ID -> id = value;
            case MAPPING_MEMORY_START -> memoryStart = value;
            case MAPPING_MEMORY_LIMIT -> memoryLimit = value;
            case MAPPING_FILE_OFFSET -> fileOffset = value;
            case MAPPING_FILENAME -> filename = value;
            case MAPPING_HAS_FUNCTIONS -> hasFunctions = value != 0;
            default -> {}
          }
        } else {
          skipField(wireType, end);
        }
      }
      return new PprofProfile.Mapping(
          id, memoryStart, memoryLimit, fileOffset, resolve(filename), hasFunctions);
    }

    /** Resolves a string table index (0 = empty string, out-of-range = empty string). */
    private String resolve(long index) {
      // Bounds-check BEFORE narrowing: a wire-decoded 64-bit index that truncates to an
      // in-range int would silently resolve to the wrong string.
      if (index <= 0 || index >= strings.length) {
        return "";
      }
      return strings[(int) index];
    }
  }
}
