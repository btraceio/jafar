package io.jafar.otlp.internal;

import io.jafar.otlp.api.OtlpProfile;
import io.jafar.utils.ProtoUtil;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.RandomAccess;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Hand-rolled protobuf wire format decoder for OTLP profiling signal files.
 *
 * <p>Supports VARINT (wire type 0), I64 (wire type 1), LEN (wire type 2), and I32 (wire type 5)
 * fields. Field numbers are hardcoded from
 * opentelemetry/proto/profiles/v1development/profiles.proto as of opentelemetry-proto v1.10.0, the
 * layout async-profiler 4.6 writes; no proto descriptor is needed.
 *
 * <p>The {@code v1development} layout changed between releases with the same package name and
 * overlapping field numbers, so an older file parses without error into nonsense. Two of its fields
 * give an older layout away, and the reader refuses the file then: {@code Profile} field 3 is
 * {@code time_unix_nano} (fixed64) from v1.8.0, but {@code location_indices} (packed) in v1.7.0,
 * which async-profiler 4.1 writes; {@code Sample} field 3 is {@code link_index} (an int32) in
 * v1.10.0, but packed {@code value} in v1.7.0 and packed {@code attribute_indices} in v1.8.0 and
 * v1.9.0. A v1.8.0 or v1.9.0 sample without attributes is not detected.
 *
 * <p>The file is expected to contain a binary-encoded {@code ProfilesData} message (no gzip
 * wrapper).
 *
 * <p>The reader is one cursor ({@link #pos}) over the file's bytes: every read advances it, so a
 * varint is decoded once and no call site adds a length to a position it has just read from (R11).
 * Records that hold no string ({@code Sample}, {@code Stack}, {@code Location}, {@code Line}) are
 * built as their message ends; the ones that do wait, as numbers, for the string table, which may
 * follow them in the file. Repeated numbers are collected in scratch arrays that live as long as
 * the reader, so a sample costs its record and its lists and nothing else.
 *
 * <p>A file that is not a well-formed message fails with an {@link IOException}, never with an
 * unchecked exception and never by reading as something shorter: a length-delimited field must lie
 * inside the message that holds it ({@link #length}), and every message and packed field must end
 * where its length says ({@link #endOf}). The reader this one replaced checked neither; {@code
 * OtlpReaderDifferentialTest} holds the two equal on every input this one accepts.
 */
public final class OtlpReader {

  // ProfilesData field numbers
  private static final int PROFILES_DATA_RESOURCE_PROFILES = 1;
  private static final int PROFILES_DATA_DICTIONARY = 2;

  // ProfilesDictionary field numbers
  private static final int DICT_MAPPING_TABLE = 1;
  private static final int DICT_LOCATION_TABLE = 2;
  private static final int DICT_FUNCTION_TABLE = 3;
  private static final int DICT_STRING_TABLE = 5;
  private static final int DICT_ATTRIBUTE_TABLE = 6;
  private static final int DICT_STACK_TABLE = 7;

  // ResourceProfiles field numbers
  private static final int RESOURCE_PROFILES_SCOPE_PROFILES = 2;

  // ScopeProfiles field numbers
  private static final int SCOPE_PROFILES_PROFILES = 2;

  // Profile field numbers
  private static final int PROFILE_SAMPLE_TYPE = 1;
  private static final int PROFILE_SAMPLES = 2;
  private static final int PROFILE_TIME_UNIX_NANO = 3; // fixed64 (wire type 1)
  private static final int PROFILE_DURATION_NANO = 4;
  private static final int PROFILE_PERIOD_TYPE = 5;
  private static final int PROFILE_PERIOD = 6;

  // ValueType field numbers
  private static final int VALUE_TYPE_TYPE_STRINDEX = 1;
  private static final int VALUE_TYPE_UNIT_STRINDEX = 2;

  // Sample field numbers
  private static final int SAMPLE_STACK_INDEX = 1;
  private static final int SAMPLE_ATTRIBUTE_INDICES = 2;
  private static final int SAMPLE_LINK_INDEX = 3; // int32; packed in older layouts
  private static final int SAMPLE_VALUES = 4;
  private static final int SAMPLE_TIMESTAMPS_UNIX_NANO = 5; // packed fixed64

  // Stack field numbers
  private static final int STACK_LOCATION_INDICES = 1;

  // Location field numbers
  private static final int LOCATION_MAPPING_INDEX = 1;
  private static final int LOCATION_ADDRESS = 2;
  private static final int LOCATION_LINES = 3;
  private static final int LOCATION_ATTRIBUTE_INDICES = 4;

  // Line field numbers
  private static final int LINE_FUNCTION_INDEX = 1;
  private static final int LINE_LINE = 2;
  private static final int LINE_COLUMN = 3;

  // Function field numbers
  private static final int FUNCTION_NAME_STRINDEX = 1;
  private static final int FUNCTION_SYSTEM_NAME_STRINDEX = 2;
  private static final int FUNCTION_FILENAME_STRINDEX = 3;
  private static final int FUNCTION_START_LINE = 4;

  // Mapping field numbers
  private static final int MAPPING_MEMORY_START = 1;
  private static final int MAPPING_MEMORY_LIMIT = 2;
  private static final int MAPPING_FILE_OFFSET = 3;
  private static final int MAPPING_FILENAME_STRINDEX = 4;

  // KeyValueAndUnit field numbers
  private static final int KVU_KEY_STRINDEX = 1;
  private static final int KVU_VALUE = 2;
  private static final int KVU_UNIT_STRINDEX = 3;

  // AnyValue field numbers (oneof)
  private static final int ANY_VALUE_STRING_VALUE = 1;
  // int_value = 2, double_value = 3 (ProtoUtil.WIRE_I64), bool_value = 4
  private static final int ANY_VALUE_BOOL_VALUE = 4;

  private static final VarHandle LONG_LE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

  /** Longs kept per function until the string table is complete. */
  private static final int FUNCTION_STRIDE = 4;

  /** Longs kept per mapping until the string table is complete. */
  private static final int MAPPING_STRIDE = 4;

  /** Longs kept per attribute until the string table is complete; the value is a string already. */
  private static final int ATTRIBUTE_STRIDE = 2;

  private final byte[] buf;
  private int pos;

  // Scratch for the repeated numbers of the message being read. A sample uses all three and a
  // location or a stack the first; none of them nests in another, so one of each is enough.
  // They and the stores below start small and double: a profile of one sample must not pay for
  // the arrays a large one grows into (the allocation budget is measured on such a profile).
  private int[] ints = new int[8];
  private int intCount;
  private long[] longsA = new long[4];
  private int longCountA;
  private long[] longsB = new long[4];
  private int longCountB;

  // Dictionary tables. The ones that hold strings are kept as numbers until the end of the file.
  private final ArrayList<String> strings = new ArrayList<>();
  private final ArrayList<OtlpProfile.Location> locations = new ArrayList<>();
  private final ArrayList<OtlpProfile.Stack> stacks = new ArrayList<>();
  private long[] functions = new long[FUNCTION_STRIDE * 2];
  private int functionLongs;
  private long[] mappings = new long[MAPPING_STRIDE * 2];
  private int mappingLongs;
  private long[] attributes = new long[ATTRIBUTE_STRIDE * 2];
  private int attributeLongs;
  private final ArrayList<String> attributeValues = new ArrayList<>();

  private final ArrayList<PendingProfile> profiles = new ArrayList<>();

  private OtlpReader(byte[] buf) {
    this.buf = buf;
  }

  /**
   * Reads a binary-encoded OTLP profiles file from the given path.
   *
   * @param path path to the .otlp file
   * @return parsed profiles data
   * @throws IOException if reading or parsing fails
   */
  public static OtlpProfile.ProfilesData read(Path path) throws IOException {
    return parse(Files.readAllBytes(path));
  }

  /**
   * Reads a binary-encoded {@code ProfilesData} message held in memory. The array is only read and
   * the result keeps no reference to it.
   *
   * @param raw the message, the whole array
   * @return parsed profiles data
   * @throws IOException if parsing fails
   */
  public static OtlpProfile.ProfilesData parse(byte[] raw) throws IOException {
    return new OtlpReader(raw).readProfilesData();
  }

  /** A profile whose value types wait for the string table. */
  private static final class PendingProfile {
    boolean hasSampleType;
    int sampleTypeStrindex;
    int sampleUnitStrindex;
    boolean hasPeriodType;
    int periodTypeStrindex;
    int periodUnitStrindex;
    final ArrayList<OtlpProfile.Sample> samples = new ArrayList<>();
    long timeUnixNano;
    long durationNano;
    long period;
  }

  // ---- Wire primitives: each reads at the cursor and moves it past what it read ----

  /** Reads a varint (up to 64 bits). */
  private long varint() throws IOException {
    final byte[] b = buf;
    int p = pos;
    // One and two bytes are nearly every tag, length and index.
    if (p + 1 < b.length) {
      byte x0 = b[p];
      if (x0 >= 0) {
        pos = p + 1;
        return x0;
      }
      byte x1 = b[p + 1];
      if (x1 >= 0) {
        pos = p + 2;
        return (x0 & 0x7F) | (x1 << 7);
      }
    }
    return longVarint();
  }

  /** Reads a varint of any length, and fails on one that is cut short or longer than 64 bits. */
  private long longVarint() throws IOException {
    final byte[] b = buf;
    int p = pos;
    long result = 0;
    int shift = 0;
    while (true) {
      if (p >= b.length) {
        throw new IOException("Truncated protobuf: varint extends past buffer end");
      }
      byte x = b[p++];
      result |= (long) (x & 0x7F) << shift;
      if (x >= 0) break;
      shift += 7;
      if (shift > 63) throw new IOException("Malformed protobuf: varint exceeds 64 bits");
    }
    pos = p;
    return result;
  }

  /**
   * Reads the length of a length-delimited field and checks that the field lies inside the message
   * that holds it, which ends at {@code end}. Without the check a wrong length reads the bytes of
   * whatever follows as this field, or lets a file that was cut short read as a complete one.
   */
  private int length(int end) throws IOException {
    long raw = varint();
    if (raw < 0 || raw > Integer.MAX_VALUE) {
      throw new IOException("Protobuf field length out of range: " + raw);
    }
    if (raw > end - pos) {
      throw new IOException(
          "Malformed protobuf: field of "
              + raw
              + " bytes at offset "
              + pos
              + " extends past the end of its message at offset "
              + end);
    }
    return (int) raw;
  }

  /**
   * Checks that the fields of a message, or the elements of a packed field, ended where it does. A
   * varint or a fixed-size value is read without knowing the message's end, so one that crosses it
   * shows only here.
   */
  private void endOf(int end) throws IOException {
    if (pos != end) {
      throw new IOException(
          "Malformed protobuf: field ends at offset "
              + pos
              + ", past the end of its message at offset "
              + end);
    }
  }

  /** Reads a little-endian 64-bit fixed value. */
  private long fixed64() throws IOException {
    final byte[] b = buf;
    int p = pos;
    if (p + 8 > b.length) {
      throw new IOException("Truncated protobuf: fixed64 extends past buffer end");
    }
    pos = p + 8;
    return (long) LONG_LE.get(b, p);
  }

  /** Skips a field of the given wire type in a message that ends at {@code end}. */
  private void skip(int wireType, int end) throws IOException {
    switch (wireType) {
      case ProtoUtil.WIRE_VARINT -> varint();
      case ProtoUtil.WIRE_I64 -> {
        if (pos + 8 > buf.length) {
          throw new IOException("Truncated protobuf: fixed64 extends past buffer end");
        }
        pos += 8;
      }
      case ProtoUtil.WIRE_LEN -> {
        int len = length(end);
        pos += len;
      }
      case ProtoUtil.WIRE_I32 -> {
        if (pos + 4 > buf.length) {
          throw new IOException("Truncated protobuf: fixed32 extends past buffer end");
        }
        pos += 4;
      }
      default -> throw new IOException("Cannot skip unknown wire type " + wireType);
    }
  }

  private void addInt(int value) {
    if (intCount == ints.length) ints = Arrays.copyOf(ints, intCount * 2);
    ints[intCount++] = value;
  }

  private void addPackedInts(int end) throws IOException {
    int len = length(end);
    int packEnd = pos + len;
    // The scratch grows as elements arrive, never from the length the file declares: that
    // length is not checked against the file, and a wrong one must not size an array.
    while (pos < packEnd) {
      addInt((int) varint());
    }
    endOf(packEnd);
  }

  private void addLongA(long value) {
    if (longCountA == longsA.length) longsA = Arrays.copyOf(longsA, longCountA * 2);
    longsA[longCountA++] = value;
  }

  private void addLongB(long value) {
    if (longCountB == longsB.length) longsB = Arrays.copyOf(longsB, longCountB * 2);
    longsB[longCountB++] = value;
  }

  private static List<Integer> intList(int[] a, int n) {
    if (n == 0) return IntList.EMPTY;
    if (n == 1) return IntList.of(a[0]);
    return new IntList(Arrays.copyOf(a, n));
  }

  private static List<Long> longList(long[] a, int n) {
    if (n == 0) return LongList.EMPTY;
    if (n == 1) return LongList.of(a[0]);
    return new LongList(Arrays.copyOf(a, n));
  }

  /**
   * The immutable lists of numbers the model is given: no element is boxed until it is read. Every
   * mutator of the list itself fails, also the ones {@link AbstractList} lets through when they
   * would change nothing. Its views are {@link AbstractList}'s: a {@code subList} or a {@code
   * listIterator} refuses any call that would change the list, but lets one that changes nothing
   * return. A lookup of {@code null} answers "not there" where the JDK's immutable lists throw.
   */
  private abstract static class Numbers<E> extends AbstractList<E> implements RandomAccess {
    private static UnsupportedOperationException immutable() {
      return new UnsupportedOperationException();
    }

    @Override
    public final boolean addAll(Collection<? extends E> c) {
      throw immutable();
    }

    @Override
    public final boolean addAll(int index, Collection<? extends E> c) {
      throw immutable();
    }

    @Override
    public final boolean remove(Object o) {
      throw immutable();
    }

    @Override
    public final boolean removeAll(Collection<?> c) {
      throw immutable();
    }

    @Override
    public final boolean retainAll(Collection<?> c) {
      throw immutable();
    }

    @Override
    public final boolean removeIf(Predicate<? super E> filter) {
      throw immutable();
    }

    @Override
    public final void replaceAll(UnaryOperator<E> operator) {
      throw immutable();
    }

    @Override
    public final void sort(Comparator<? super E> c) {
      throw immutable();
    }

    @Override
    public final void clear() {
      throw immutable();
    }
  }

  /**
   * An immutable {@code List<Integer>}. Most of these lists hold one number (a sample's value, its
   * timestamp, its thread attribute), so one number needs no array: {@code all} is null then. It is
   * one class for every size on purpose: a caller's loop then sees a single list type and a single
   * iterator type, which is what lets the JIT drop the iterator and the boxes.
   */
  private static final class IntList extends Numbers<Integer> {
    static final IntList EMPTY = new IntList(new int[0]);

    /**
     * One-element lists of the small numbers nearly every sample repeats (a thread or a frame-type
     * attribute, a one-frame stack).
     */
    private static final IntList[] SMALL = new IntList[1024];

    static {
      for (int i = 0; i < SMALL.length; i++) SMALL[i] = new IntList((int) i);
    }

    static IntList of(int only) {
      return only >= 0 && only < SMALL.length ? SMALL[(int) only] : new IntList(only);
    }

    private final int only;
    private final int[] all;

    private IntList(int only) {
      this.only = only;
      this.all = null;
    }

    IntList(int[] all) {
      this.only = 0;
      this.all = all;
    }

    @Override
    public Integer get(int index) {
      if (all != null) return all[index];
      if (index != 0) throw new IndexOutOfBoundsException(index);
      return only;
    }

    @Override
    public int size() {
      return all != null ? all.length : 1;
    }

    @Override
    public boolean isEmpty() {
      return all != null && all.length == 0;
    }

    @Override
    public Iterator<Integer> iterator() {
      return new Iter(only, all);
    }

    private static final class Iter implements Iterator<Integer> {
      private final int only;
      private final int[] all;
      private final int size;
      private int next;

      Iter(int only, int[] all) {
        this.only = only;
        this.all = all;
        this.size = all != null ? all.length : 1;
      }

      @Override
      public boolean hasNext() {
        return next < size;
      }

      @Override
      public Integer next() {
        int i = next;
        if (i >= size) throw new NoSuchElementException();
        next = i + 1;
        return all != null ? all[i] : only;
      }
    }
  }

  /**
   * An immutable {@code List<Long>}. Most of these lists hold one number (a sample's value, its
   * timestamp, its thread attribute), so one number needs no array: {@code all} is null then. It is
   * one class for every size on purpose: a caller's loop then sees a single list type and a single
   * iterator type, which is what lets the JIT drop the iterator and the boxes.
   */
  private static final class LongList extends Numbers<Long> {
    static final LongList EMPTY = new LongList(new long[0]);

    /** One-element lists of the small numbers nearly every sample repeats (a count of 1). */
    private static final LongList[] SMALL = new LongList[128];

    static {
      for (int i = 0; i < SMALL.length; i++) SMALL[i] = new LongList((long) i);
    }

    static LongList of(long only) {
      return only >= 0 && only < SMALL.length ? SMALL[(int) only] : new LongList(only);
    }

    private final long only;
    private final long[] all;

    private LongList(long only) {
      this.only = only;
      this.all = null;
    }

    LongList(long[] all) {
      this.only = 0;
      this.all = all;
    }

    @Override
    public Long get(int index) {
      if (all != null) return all[index];
      if (index != 0) throw new IndexOutOfBoundsException(index);
      return only;
    }

    @Override
    public int size() {
      return all != null ? all.length : 1;
    }

    @Override
    public boolean isEmpty() {
      return all != null && all.length == 0;
    }

    @Override
    public Iterator<Long> iterator() {
      return new Iter(only, all);
    }

    private static final class Iter implements Iterator<Long> {
      private final long only;
      private final long[] all;
      private final int size;
      private int next;

      Iter(long only, long[] all) {
        this.only = only;
        this.all = all;
        this.size = all != null ? all.length : 1;
      }

      @Override
      public boolean hasNext() {
        return next < size;
      }

      @Override
      public Long next() {
        int i = next;
        if (i >= size) throw new NoSuchElementException();
        next = i + 1;
        return all != null ? all[i] : only;
      }
    }
  }

  // ---- ProfilesData parser ----

  private OtlpProfile.ProfilesData readProfilesData() throws IOException {
    int end = buf.length;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (wireType == ProtoUtil.WIRE_LEN) {
        int len = length(end);
        int msgEnd = pos + len;
        switch (fieldNumber) {
          case PROFILES_DATA_RESOURCE_PROFILES -> parseResourceProfiles(msgEnd);
          case PROFILES_DATA_DICTIONARY -> parseDictionary(msgEnd);
          default -> {} // skip unknown
        }
        pos = msgEnd;
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    return buildProfilesData();
  }

  private void parseResourceProfiles(int end) throws IOException {
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (wireType == ProtoUtil.WIRE_LEN) {
        int len = length(end);
        int msgEnd = pos + len;
        if (fieldNumber == RESOURCE_PROFILES_SCOPE_PROFILES) {
          parseScopeProfiles(msgEnd);
        }
        pos = msgEnd;
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
  }

  private void parseScopeProfiles(int end) throws IOException {
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (wireType == ProtoUtil.WIRE_LEN) {
        int len = length(end);
        int msgEnd = pos + len;
        if (fieldNumber == SCOPE_PROFILES_PROFILES) {
          profiles.add(parseProfile(msgEnd));
        }
        pos = msgEnd;
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
  }

  private PendingProfile parseProfile(int end) throws IOException {
    PendingProfile profile = new PendingProfile();
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      switch (wireType) {
        case ProtoUtil.WIRE_LEN -> {
          if (fieldNumber == PROFILE_TIME_UNIX_NANO) {
            throw olderLayout("Profile field 3 is packed (v1.7.0 location_indices)");
          }
          int len = length(end);
          int msgEnd = pos + len;
          switch (fieldNumber) {
            case PROFILE_SAMPLE_TYPE -> {
              long valueType = parseValueType(msgEnd);
              profile.hasSampleType = true;
              profile.sampleTypeStrindex = (int) (valueType >>> 32);
              profile.sampleUnitStrindex = (int) valueType;
            }
            case PROFILE_SAMPLES -> profile.samples.add(parseSample(msgEnd));
            case PROFILE_PERIOD_TYPE -> {
              long valueType = parseValueType(msgEnd);
              profile.hasPeriodType = true;
              profile.periodTypeStrindex = (int) (valueType >>> 32);
              profile.periodUnitStrindex = (int) valueType;
            }
            default -> {} // skip unknown
          }
          pos = msgEnd;
        }
        case ProtoUtil.WIRE_VARINT -> {
          if (fieldNumber == PROFILE_TIME_UNIX_NANO) {
            throw olderLayout("Profile field 3 is a varint (v1.7.0 location_indices)");
          }
          long value = varint();
          switch (fieldNumber) {
            case PROFILE_DURATION_NANO -> profile.durationNano = value;
            case PROFILE_PERIOD -> profile.period = value;
            default -> {} // skip
          }
        }
        case ProtoUtil.WIRE_I64 -> {
          long value = fixed64();
          if (fieldNumber == PROFILE_TIME_UNIX_NANO) {
            profile.timeUnixNano = value;
          }
        }
        case ProtoUtil.WIRE_I32 -> pos += 4;
        default ->
            throw new IOException("Unknown wire type " + wireType + " at offset " + (pos - 1));
      }
    }
    endOf(end);
    return profile;
  }

  /** Returns the type string index in the high half and the unit string index in the low one. */
  private long parseValueType(int end) throws IOException {
    int typeStrindex = 0;
    int unitStrindex = 0;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);
      if (wireType == ProtoUtil.WIRE_VARINT) {
        long value = varint();
        if (fieldNumber == VALUE_TYPE_TYPE_STRINDEX) typeStrindex = (int) value;
        else if (fieldNumber == VALUE_TYPE_UNIT_STRINDEX) unitStrindex = (int) value;
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    return ((long) typeStrindex << 32) | (unitStrindex & 0xFFFFFFFFL);
  }

  private OtlpProfile.Sample parseSample(int end) throws IOException {
    int stackIndex = 0;
    intCount = 0; // attribute_indices
    longCountA = 0; // values
    longCountB = 0; // timestamps_unix_nano
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      switch (fieldNumber) {
        case SAMPLE_STACK_INDEX -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            stackIndex = (int) varint();
          } else {
            skip(wireType, end);
          }
        }
        case SAMPLE_ATTRIBUTE_INDICES -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            addInt((int) varint());
          } else if (wireType == ProtoUtil.WIRE_LEN) {
            addPackedInts(end); // packed int32
          } else {
            skip(wireType, end);
          }
        }
        case SAMPLE_VALUES -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            addLongA(varint());
          } else if (wireType == ProtoUtil.WIRE_LEN) {
            // packed int64
            int len = length(end);
            int packEnd = pos + len;
            while (pos < packEnd) {
              addLongA(varint());
            }
            endOf(packEnd);
          } else {
            skip(wireType, end);
          }
        }
        case SAMPLE_TIMESTAMPS_UNIX_NANO -> {
          if (wireType == ProtoUtil.WIRE_I64) {
            addLongB(fixed64());
          } else if (wireType == ProtoUtil.WIRE_LEN) {
            // packed fixed64
            int len = length(end);
            int packEnd = pos + len;
            while (pos < packEnd) {
              addLongB(fixed64());
            }
            endOf(packEnd);
          } else {
            skip(wireType, end);
          }
        }
        case SAMPLE_LINK_INDEX -> {
          if (wireType == ProtoUtil.WIRE_LEN) {
            throw olderLayout(
                "Sample field 3 is packed (v1.7.0 value, or v1.8.0/v1.9.0 attribute_indices)");
          }
          skip(wireType, end);
        }
        default -> skip(wireType, end);
      }
    }
    endOf(end);
    return new OtlpProfile.Sample(
        stackIndex,
        intList(ints, intCount),
        longList(longsA, longCountA),
        longList(longsB, longCountB));
  }

  /**
   * The error for a file in an older {@code v1development} layout: its field numbers overlap with
   * different meanings, so reading on would give wrong stacks and values without any error.
   */
  private static IOException olderLayout(String evidence) {
    return new IOException(
        "unsupported OTLP profiles layout: "
            + evidence
            + "; this reader reads the opentelemetry-proto v1.10.0 layout (async-profiler 4.6"
            + " writes it; async-profiler 4.1 writes v1.7.0)");
  }

  private void parseDictionary(int end) throws IOException {
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (wireType == ProtoUtil.WIRE_LEN) {
        int len = length(end);
        int msgEnd = pos + len;
        switch (fieldNumber) {
          case DICT_MAPPING_TABLE -> parseMapping(msgEnd);
          case DICT_LOCATION_TABLE -> locations.add(parseLocation(msgEnd));
          case DICT_FUNCTION_TABLE -> parseFunction(msgEnd);
          case DICT_STRING_TABLE -> strings.add(new String(buf, pos, len, StandardCharsets.UTF_8));
          case DICT_ATTRIBUTE_TABLE -> parseKeyValueAndUnit(msgEnd);
          case DICT_STACK_TABLE -> stacks.add(parseStack(msgEnd));
          default -> {} // skip unknown
        }
        pos = msgEnd;
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
  }

  private OtlpProfile.Stack parseStack(int end) throws IOException {
    intCount = 0; // location_indices
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (fieldNumber == STACK_LOCATION_INDICES) {
        if (wireType == ProtoUtil.WIRE_VARINT) {
          addInt((int) varint());
        } else if (wireType == ProtoUtil.WIRE_LEN) {
          addPackedInts(end); // packed int32
        } else {
          skip(wireType, end);
        }
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    return new OtlpProfile.Stack(intList(ints, intCount));
  }

  private OtlpProfile.Location parseLocation(int end) throws IOException {
    int mappingIndex = 0;
    long address = 0;
    // A location has one line unless frames were inlined into it: the list is made only then.
    OtlpProfile.Line firstLine = null;
    ArrayList<OtlpProfile.Line> lines = null;
    intCount = 0; // attribute_indices
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      switch (fieldNumber) {
        case LOCATION_MAPPING_INDEX -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            mappingIndex = (int) varint();
          } else {
            skip(wireType, end);
          }
        }
        case LOCATION_ADDRESS -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            address = varint();
          } else {
            skip(wireType, end);
          }
        }
        case LOCATION_LINES -> {
          if (wireType == ProtoUtil.WIRE_LEN) {
            int len = length(end);
            int lineEnd = pos + len;
            OtlpProfile.Line line = parseLine(lineEnd);
            if (firstLine == null) {
              firstLine = line;
            } else {
              if (lines == null) {
                lines = new ArrayList<>(4);
                lines.add(firstLine);
              }
              lines.add(line);
            }
            pos = lineEnd;
          } else {
            skip(wireType, end);
          }
        }
        case LOCATION_ATTRIBUTE_INDICES -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            addInt((int) varint());
          } else if (wireType == ProtoUtil.WIRE_LEN) {
            addPackedInts(end);
          } else {
            skip(wireType, end);
          }
        }
        default -> skip(wireType, end);
      }
    }
    endOf(end);
    List<OtlpProfile.Line> lineList =
        lines != null ? List.copyOf(lines) : firstLine != null ? List.of(firstLine) : List.of();
    return new OtlpProfile.Location(mappingIndex, address, lineList, intList(ints, intCount));
  }

  private OtlpProfile.Line parseLine(int end) throws IOException {
    int functionIndex = 0;
    long line = 0;
    long column = 0;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);
      if (wireType == ProtoUtil.WIRE_VARINT) {
        long value = varint();
        switch (fieldNumber) {
          case LINE_FUNCTION_INDEX -> functionIndex = (int) value;
          case LINE_LINE -> line = value;
          case LINE_COLUMN -> column = value;
          default -> {} // skip
        }
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    return new OtlpProfile.Line(functionIndex, line, column);
  }

  private void parseFunction(int end) throws IOException {
    int nameStrindex = 0;
    int systemNameStrindex = 0;
    int filenameStrindex = 0;
    long startLine = 0;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);
      if (wireType == ProtoUtil.WIRE_VARINT) {
        long value = varint();
        switch (fieldNumber) {
          case FUNCTION_NAME_STRINDEX -> nameStrindex = (int) value;
          case FUNCTION_SYSTEM_NAME_STRINDEX -> systemNameStrindex = (int) value;
          case FUNCTION_FILENAME_STRINDEX -> filenameStrindex = (int) value;
          case FUNCTION_START_LINE -> startLine = value;
          default -> {} // skip
        }
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    int n = functionLongs;
    if (n == functions.length) functions = Arrays.copyOf(functions, n * 2);
    long[] f = functions;
    f[n] = nameStrindex;
    f[n + 1] = systemNameStrindex;
    f[n + 2] = filenameStrindex;
    f[n + 3] = startLine;
    functionLongs = n + FUNCTION_STRIDE;
  }

  private void parseMapping(int end) throws IOException {
    long memoryStart = 0;
    long memoryLimit = 0;
    long fileOffset = 0;
    int filenameStrindex = 0;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);
      if (wireType == ProtoUtil.WIRE_VARINT) {
        long value = varint();
        switch (fieldNumber) {
          case MAPPING_MEMORY_START -> memoryStart = value;
          case MAPPING_MEMORY_LIMIT -> memoryLimit = value;
          case MAPPING_FILE_OFFSET -> fileOffset = value;
          case MAPPING_FILENAME_STRINDEX -> filenameStrindex = (int) value;
          default -> {} // skip
        }
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    int n = mappingLongs;
    if (n == mappings.length) mappings = Arrays.copyOf(mappings, n * 2);
    long[] m = mappings;
    m[n] = memoryStart;
    m[n + 1] = memoryLimit;
    m[n + 2] = fileOffset;
    m[n + 3] = filenameStrindex;
    mappingLongs = n + MAPPING_STRIDE;
  }

  private void parseKeyValueAndUnit(int end) throws IOException {
    int keyStrindex = 0;
    String value = "";
    int unitStrindex = 0;
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      switch (fieldNumber) {
        case KVU_KEY_STRINDEX -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            keyStrindex = (int) varint();
          } else {
            skip(wireType, end);
          }
        }
        case KVU_VALUE -> {
          if (wireType == ProtoUtil.WIRE_LEN) {
            int len = length(end);
            int valueEnd = pos + len;
            // AnyValue — extract string_value if present (field 1 of AnyValue)
            value = parseAnyValueAsString(valueEnd);
            pos = valueEnd;
          } else {
            skip(wireType, end);
          }
        }
        case KVU_UNIT_STRINDEX -> {
          if (wireType == ProtoUtil.WIRE_VARINT) {
            unitStrindex = (int) varint();
          } else {
            skip(wireType, end);
          }
        }
        default -> skip(wireType, end);
      }
    }
    endOf(end);
    int n = attributeLongs;
    if (n == attributes.length) attributes = Arrays.copyOf(attributes, n * 2);
    attributes[n] = keyStrindex;
    attributes[n + 1] = unitStrindex;
    attributeLongs = n + ATTRIBUTE_STRIDE;
    attributeValues.add(value);
  }

  private String parseAnyValueAsString(int end) throws IOException {
    while (pos < end) {
      long tag = varint();
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);

      if (wireType == ProtoUtil.WIRE_LEN) {
        int len = length(end);
        if (fieldNumber == ANY_VALUE_STRING_VALUE) {
          return new String(buf, pos, len, StandardCharsets.UTF_8);
        }
        pos += len;
      } else if (wireType == ProtoUtil.WIRE_VARINT) {
        long value = varint();
        if (fieldNumber == ANY_VALUE_BOOL_VALUE) {
          // bool_value: map to boolean string
          return value != 0 ? "true" : "false";
        }
        // int_value (field 2) or any other varint field
        return String.valueOf(value);
      } else if (wireType == ProtoUtil.WIRE_I64) {
        // double_value (field 3): encoded as fixed64 IEEE 754
        return String.valueOf(Double.longBitsToDouble(fixed64()));
      } else {
        skip(wireType, end);
      }
    }
    endOf(end);
    return "";
  }

  // ---- Build phase: resolve string indices ----

  private OtlpProfile.ProfilesData buildProfilesData() {
    ArrayList<String> st = strings;

    OtlpProfile.Mapping[] mappingTable = new OtlpProfile.Mapping[mappingLongs / MAPPING_STRIDE];
    for (int i = 0, n = 0; i < mappingTable.length; i++, n += MAPPING_STRIDE) {
      mappingTable[i] =
          new OtlpProfile.Mapping(
              mappings[n], mappings[n + 1], mappings[n + 2], resolve(st, (int) mappings[n + 3]));
    }

    OtlpProfile.Function[] functionTable =
        new OtlpProfile.Function[functionLongs / FUNCTION_STRIDE];
    for (int i = 0, n = 0; i < functionTable.length; i++, n += FUNCTION_STRIDE) {
      String name = resolve(st, (int) functions[n]);
      String sysName = resolve(st, (int) functions[n + 1]);
      functionTable[i] =
          new OtlpProfile.Function(
              name.isEmpty() ? sysName : name,
              sysName,
              resolve(st, (int) functions[n + 2]),
              functions[n + 3]);
    }

    OtlpProfile.Attribute[] attributeTable =
        new OtlpProfile.Attribute[attributeLongs / ATTRIBUTE_STRIDE];
    for (int i = 0, n = 0; i < attributeTable.length; i++, n += ATTRIBUTE_STRIDE) {
      attributeTable[i] =
          new OtlpProfile.Attribute(
              resolve(st, (int) attributes[n]),
              attributeValues.get(i),
              resolve(st, (int) attributes[n + 1]));
    }

    OtlpProfile.Dictionary dictionary =
        new OtlpProfile.Dictionary(
            List.of(mappingTable),
            List.copyOf(locations),
            List.of(functionTable),
            List.copyOf(st),
            List.of(attributeTable),
            List.copyOf(stacks));

    OtlpProfile.Profile[] resolved = new OtlpProfile.Profile[profiles.size()];
    for (int i = 0; i < resolved.length; i++) {
      PendingProfile p = profiles.get(i);
      OtlpProfile.ValueType sampleType =
          p.hasSampleType
              ? new OtlpProfile.ValueType(
                  resolve(st, p.sampleTypeStrindex), resolve(st, p.sampleUnitStrindex))
              : new OtlpProfile.ValueType("", "");
      OtlpProfile.ValueType periodType =
          p.hasPeriodType
              ? new OtlpProfile.ValueType(
                  resolve(st, p.periodTypeStrindex), resolve(st, p.periodUnitStrindex))
              : null;
      resolved[i] =
          new OtlpProfile.Profile(
              sampleType,
              List.copyOf(p.samples),
              p.timeUnixNano,
              p.durationNano,
              periodType,
              p.period);
    }

    return new OtlpProfile.ProfilesData(List.of(resolved), dictionary);
  }

  /** Resolves a string table index (0 = empty string). */
  private static String resolve(List<String> stringTable, int index) {
    if (index <= 0 || index >= stringTable.size()) return "";
    return stringTable.get(index);
  }
}
