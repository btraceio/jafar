package io.jafar.parser.internal_api;

import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataField;

/**
 * Shares the decoded values of one chunk's inline structures that have the same bytes.
 *
 * <p>A stack trace is stored with its frames inline, so every trace decodes its own frame objects
 * although few frames are distinct: a 179 MB async-profiler recording holds 23,757,417 frames in
 * 564,474 traces and 9,115 distinct ones. Both typed handler generators read an element of an
 * inline array through this class: {@link #find} reads the element's bytes and answers with the
 * value decoded earlier from the same bytes, if one was kept. A value is kept from its second
 * sighting, so a recording whose values do not repeat pays a fixed 4 KB per type and chunk.
 *
 * <p>Only a type whose fields are all LEB128 varints ({@code short}, {@code char}, {@code int},
 * {@code long} and constant-pool references, none an array) is interned, and only an element of at
 * most {@value #MAX_KEY_BYTES} bytes. The bytes are the key: within a chunk, equal bytes decode to
 * equal values, because the metadata and the constant pools the values refer to are the chunk's.
 * Different encodings of one number are different keys, which only costs a missed match.
 *
 * <p>Not synchronized. Like the decoded entries of {@link MutableConstantPool}, an interner is used
 * by the one thread that reads its chunk's values.
 */
public final class InlineValueInterner {
  /** {@link #find} result: the element is not interned; the caller decodes it and keeps it. */
  public static final int NONE = Integer.MIN_VALUE;

  static final int MAX_KEY_BYTES = 16;

  /** Values kept per type and chunk; a type with more distinct values stops adding them. */
  static final int MAX_VALUES = 1 << 16;

  private static final int INITIAL_CAPACITY = 64;

  /** Slots of {@link #seenOnce}; a power of two. */
  static final int SEEN_SLOTS = 1024;

  private final int varints;
  private long[] keys = new long[2 * INITIAL_CAPACITY];
  private Object[] values = new Object[INITIAL_CAPACITY];
  private int size;

  /**
   * The hash of the element last seen in each slot that was not in the table. An element enters the
   * table when it is seen while its hash is still here, that is from its second sighting: values
   * that never repeat then cost this array and no table. A slot is overwritten by the next element
   * that maps to it, so a value that repeats rarely among many others may wait for a later pair of
   * sightings.
   */
  private final int[] seenOnce = new int[SEEN_SLOTS];

  InlineValueInterner(int varints) {
    this.varints = varints;
  }

  /**
   * An interner for values of {@code type}, or {@code null} if the type is not one this class
   * handles.
   *
   * @param type the type of an inline structure
   * @return a new interner, or {@code null}
   */
  public static InlineValueInterner forType(MetadataClass type) {
    int n = 0;
    for (MetadataField field : type.getFields()) {
      if (field.getDimension() > 0) {
        return null;
      }
      if (!field.hasConstantPool()) {
        MetadataClass fieldType = field.getType();
        if (fieldType == null) {
          return null;
        }
        switch (fieldType.getName()) {
          case "short":
          case "char":
          case "int":
          case "long":
            break;
          default:
            return null;
        }
      }
      n++;
    }
    // More fields than key bytes cannot fit; no fields leaves nothing to tell values apart by.
    return n == 0 || n > MAX_KEY_BYTES ? null : new InlineValueInterner(n);
  }

  /**
   * Reads one element at the stream's position and looks it up.
   *
   * @param stream the stream, positioned at the element
   * @return a slot {@code >= 0} whose {@link #valueAt value} is the element, with the stream after
   *     the element; or a negative number with the stream back at the element, which the caller
   *     decodes and, unless the number is {@link #NONE} (not kept: too long, seen for the first
   *     time, or the table is full), hands to {@link #put}
   */
  public int find(RecordingStream stream) {
    long start = stream.position();
    long k0 = 0;
    long k1 = 0;
    int len = 0;
    for (int f = 0; f < varints; f++) {
      // LEB128 as the stream decodes it: at most nine bytes, the ninth taken whole.
      for (int i = 0; ; i++) {
        byte b = stream.read();
        if (len < 8) {
          k0 |= (b & 0xffL) << (len << 3);
        } else if (len < MAX_KEY_BYTES) {
          k1 |= (b & 0xffL) << ((len - 8) << 3);
        }
        len++;
        if (b >= 0 || i == 8) {
          break;
        }
      }
    }
    if (len > MAX_KEY_BYTES) {
      stream.position(start);
      return NONE;
    }
    // A parse of the same number of varints cannot yield two byte strings one of which is the
    // other plus zero bytes, so the zero padding of k0/k1 cannot make two elements collide.
    Object[] vals = values;
    int mask = vals.length - 1;
    int hash = hash(k0, k1);
    int i = hash & mask;
    while (vals[i] != null) {
      if (keys[2 * i] == k0 && keys[2 * i + 1] == k1) {
        return i;
      }
      i = (i + 1) & mask;
    }
    stream.position(start);
    if (size >= MAX_VALUES) {
      return NONE;
    }
    // The table index uses the hash's low bits; this uses its high ones. Zero marks a free slot.
    int seenSlot = (hash >>> 20) & (SEEN_SLOTS - 1);
    if (seenOnce[seenSlot] != (hash | 1)) {
      seenOnce[seenSlot] = hash | 1;
      return NONE;
    }
    if (2 * (size + 1) > vals.length) {
      grow();
      mask = values.length - 1;
      i = hash & mask;
      while (values[i] != null) {
        i = (i + 1) & mask;
      }
    }
    // The key is written now and counts only once put() gives it a value: a slot without a value
    // is free, so an element that fails to decode leaves nothing behind.
    keys[2 * i] = k0;
    keys[2 * i + 1] = k1;
    return -1 - i;
  }

  /**
   * The value of a slot {@link #find} returned.
   *
   * @param slot a result of {@link #find} that is {@code >= 0}
   * @return the interned value
   */
  public Object valueAt(int slot) {
    return values[slot];
  }

  /**
   * Keeps the value decoded after {@link #find} missed. Nothing else may be looked up in this
   * interner between the two calls.
   *
   * @param missed the negative result of {@link #find}, not {@link #NONE}
   * @param value the decoded element; {@code null} is not kept
   */
  public void put(int missed, Object value) {
    if (value != null) {
      values[-1 - missed] = value;
      size++;
    }
  }

  int size() {
    return size;
  }

  private void grow() {
    long[] oldKeys = keys;
    Object[] oldValues = values;
    int capacity = oldValues.length * 2;
    keys = new long[2 * capacity];
    values = new Object[capacity];
    int mask = capacity - 1;
    for (int j = 0; j < oldValues.length; j++) {
      if (oldValues[j] != null) {
        int i = hash(oldKeys[2 * j], oldKeys[2 * j + 1]) & mask;
        while (values[i] != null) {
          i = (i + 1) & mask;
        }
        keys[2 * i] = oldKeys[2 * j];
        keys[2 * i + 1] = oldKeys[2 * j + 1];
        values[i] = oldValues[j];
      }
    }
  }

  private static int hash(long k0, long k1) {
    long h = (k0 * 0x9E3779B97F4A7C15L) ^ (k1 * 0xC2B2AE3D27D4EB4FL);
    h ^= h >>> 29;
    h *= 0xBF58476D1CE4E5B9L;
    return (int) (h ^ (h >>> 32));
  }
}
