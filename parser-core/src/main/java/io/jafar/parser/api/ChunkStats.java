package io.jafar.parser.api;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What one chunk of a recording holds, as a {@link RecordingIndex} records it: the chunk's position
 * and timing from its header, and, for every event type with at least one event in the chunk, the
 * number of events, the smallest and largest {@code startTime} and the bytes they take.
 *
 * <p>The start times are the events' own, never the chunk's header bounds: an event is written when
 * it is committed, with whatever start time its writer gave it, and {@code tck-test.jfr} holds
 * {@code datadog.HeapLiveObject} events stamped up to 36 minutes before their chunk started. A
 * start time is the value a decoded event carries under {@code "startTime"} (see {@link
 * UntypedJafarParser.EventHeaderHandler#onEvent}): epoch nanoseconds for a tick timestamp,
 * otherwise the stored value. A type without such a field, or with an event whose start time could
 * not be read, has {@link #NO_START_TIME} as both its minimum and maximum.
 *
 * <p>Immutable and thread-safe. Types are numbered {@code 0} to {@link #typeCount()}{@code - 1} in
 * no particular order.
 */
public final class ChunkStats {
  /** The minimum and maximum start time of a type whose events' start times are not all known. */
  public static final long NO_START_TIME = UntypedJafarParser.EventHeaderHandler.NO_START_TIME;

  private final int order;
  private final long offset;
  private final long size;
  private final long startNanos;
  private final long durationNanos;
  private final long startTicks;
  private final long frequency;
  private final String[] typeNames;
  private final long[] counts;
  private final long[] minStartTimes;
  private final long[] maxStartTimes;
  private final long[] bytes;
  private final Map<String, Integer> byName;

  /**
   * Creates the statistics of one chunk. The arrays are copied.
   *
   * @param order the chunk's position in the recording, from 1
   * @param offset the chunk's byte offset in the recording
   * @param size the chunk's size in bytes
   * @param startNanos the chunk's start in epoch nanoseconds, from its header
   * @param durationNanos the chunk's duration in nanoseconds, from its header
   * @param startTicks the chunk's start in ticks, from its header
   * @param frequency the chunk's ticks per second, from its header
   * @param typeNames the names of the event types with at least one event in the chunk, distinct
   * @param counts the number of events of each type, at least 1
   * @param minStartTimes the smallest start time of each type, or {@link #NO_START_TIME}
   * @param maxStartTimes the largest start time of each type, or {@link #NO_START_TIME}
   * @param bytes the bytes the events of each type take, headers included
   * @throws IllegalArgumentException if the arrays differ in length, a name is null or repeated, a
   *     count is below 1, a byte total is negative, or a type's start times are neither both {@link
   *     #NO_START_TIME} nor a minimum no larger than its maximum
   */
  public ChunkStats(
      int order,
      long offset,
      long size,
      long startNanos,
      long durationNanos,
      long startTicks,
      long frequency,
      String[] typeNames,
      long[] counts,
      long[] minStartTimes,
      long[] maxStartTimes,
      long[] bytes) {
    int n = typeNames.length;
    if (counts.length != n
        || minStartTimes.length != n
        || maxStartTimes.length != n
        || bytes.length != n) {
      throw new IllegalArgumentException("per-type arrays differ in length");
    }
    this.order = order;
    this.offset = offset;
    this.size = size;
    this.startNanos = startNanos;
    this.durationNanos = durationNanos;
    this.startTicks = startTicks;
    this.frequency = frequency;
    this.typeNames = typeNames.clone();
    this.counts = counts.clone();
    this.minStartTimes = minStartTimes.clone();
    this.maxStartTimes = maxStartTimes.clone();
    this.bytes = bytes.clone();
    this.byName = new HashMap<>(n * 2);
    for (int i = 0; i < n; i++) {
      String name = this.typeNames[i];
      if (name == null) {
        throw new IllegalArgumentException("type " + i + " has no name");
      }
      if (byName.put(name, i) != null) {
        throw new IllegalArgumentException("type " + name + " is listed twice");
      }
      if (this.counts[i] < 1) {
        throw new IllegalArgumentException(name + ": count " + this.counts[i]);
      }
      if (this.bytes[i] < 0) {
        throw new IllegalArgumentException(name + ": bytes " + this.bytes[i]);
      }
      long min = this.minStartTimes[i];
      long max = this.maxStartTimes[i];
      boolean unknown = min == NO_START_TIME && max == NO_START_TIME;
      if (!unknown && (min == NO_START_TIME || max == NO_START_TIME || min > max)) {
        throw new IllegalArgumentException(name + ": start times [" + min + ", " + max + "]");
      }
    }
  }

  /**
   * The chunk's position in the recording, from 1, as the parser numbers chunks.
   *
   * @return the chunk's order
   */
  public int order() {
    return order;
  }

  /**
   * The chunk's byte offset in the recording.
   *
   * @return the offset
   */
  public long offset() {
    return offset;
  }

  /**
   * The chunk's size in bytes, header included.
   *
   * @return the size
   */
  public long size() {
    return size;
  }

  /**
   * The chunk's start in epoch nanoseconds, from its header.
   *
   * @return the start
   */
  public long startNanos() {
    return startNanos;
  }

  /**
   * The chunk's duration in nanoseconds, from its header; 0 for a chunk that was never finished.
   *
   * @return the duration
   */
  public long durationNanos() {
    return durationNanos;
  }

  /**
   * The chunk's start in ticks, from its header.
   *
   * @return the start ticks
   */
  public long startTicks() {
    return startTicks;
  }

  /**
   * The chunk's tick frequency (ticks per second), from its header.
   *
   * @return the frequency
   */
  public long frequency() {
    return frequency;
  }

  /**
   * The number of event types with at least one event in the chunk.
   *
   * @return the type count
   */
  public int typeCount() {
    return typeNames.length;
  }

  /**
   * The name of type {@code i}.
   *
   * @param i the type's number, from 0
   * @return the type's name
   */
  public String typeName(int i) {
    return typeNames[i];
  }

  /**
   * The number of events of type {@code i}, at least 1.
   *
   * @param i the type's number, from 0
   * @return the event count
   */
  public long count(int i) {
    return counts[i];
  }

  /**
   * The smallest start time of the events of type {@code i}, or {@link #NO_START_TIME}.
   *
   * @param i the type's number, from 0
   * @return the smallest start time
   */
  public long minStartTime(int i) {
    return minStartTimes[i];
  }

  /**
   * The largest start time of the events of type {@code i}, or {@link #NO_START_TIME}.
   *
   * @param i the type's number, from 0
   * @return the largest start time
   */
  public long maxStartTime(int i) {
    return maxStartTimes[i];
  }

  /**
   * The bytes the events of type {@code i} take in the chunk, their headers included.
   *
   * @param i the type's number, from 0
   * @return the byte total
   */
  public long bytes(int i) {
    return bytes[i];
  }

  /**
   * The number of the type named {@code typeName}, or {@code -1} when the chunk holds no event of
   * it.
   *
   * @param typeName a fully qualified event type name
   * @return the type's number, or {@code -1}
   */
  public int indexOf(String typeName) {
    Integer i = byName.get(typeName);
    return i == null ? -1 : i;
  }

  /**
   * The number of events of the type named {@code typeName}; 0 when the chunk holds none.
   *
   * @param typeName a fully qualified event type name
   * @return the event count
   */
  public long count(String typeName) {
    int i = indexOf(typeName);
    return i < 0 ? 0 : counts[i];
  }

  /**
   * Whether the chunk can hold an event of type {@code i} whose start time is between {@code from}
   * and {@code to}, both inclusive: always when the type's start times are unknown.
   *
   * @param i the type's number, from 0
   * @param from the smallest start time wanted
   * @param to the largest start time wanted
   * @return {@code false} only when every event of the type starts outside the range
   */
  public boolean mayHoldStartTimeIn(int i, long from, long to) {
    long min = minStartTimes[i];
    if (min == NO_START_TIME) {
      return true;
    }
    return maxStartTimes[i] >= from && min <= to;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof ChunkStats)) {
      return false;
    }
    ChunkStats other = (ChunkStats) o;
    if (order != other.order
        || offset != other.offset
        || size != other.size
        || startNanos != other.startNanos
        || durationNanos != other.durationNanos
        || startTicks != other.startTicks
        || frequency != other.frequency
        || typeNames.length != other.typeNames.length) {
      return false;
    }
    // Same types in any numbering
    for (int i = 0; i < typeNames.length; i++) {
      int j = other.indexOf(typeNames[i]);
      if (j < 0
          || counts[i] != other.counts[j]
          || minStartTimes[i] != other.minStartTimes[j]
          || maxStartTimes[i] != other.maxStartTimes[j]
          || bytes[i] != other.bytes[j]) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = Objects.hash(order, offset, size, startNanos, durationNanos, startTicks, frequency);
    int types = 0;
    for (int i = 0; i < typeNames.length; i++) {
      // order-independent, like equals
      types +=
          typeNames[i].hashCode()
              ^ Long.hashCode(counts[i])
              ^ Long.hashCode(minStartTimes[i] * 31 + maxStartTimes[i])
              ^ Long.hashCode(bytes[i]);
    }
    return 31 * h + types;
  }

  @Override
  public String toString() {
    StringBuilder sb =
        new StringBuilder("ChunkStats{order=")
            .append(order)
            .append(", offset=")
            .append(offset)
            .append(", size=")
            .append(size)
            .append(", startNanos=")
            .append(startNanos)
            .append(", durationNanos=")
            .append(durationNanos)
            .append(", types=[");
    String[] sorted = typeNames.clone();
    Arrays.sort(sorted);
    for (int k = 0; k < sorted.length; k++) {
      int i = byName.get(sorted[k]);
      if (k > 0) {
        sb.append(", ");
      }
      sb.append(sorted[k])
          .append(" x")
          .append(counts[i])
          .append(" [")
          .append(minStartTimes[i])
          .append(", ")
          .append(maxStartTimes[i])
          .append("] ")
          .append(bytes[i])
          .append("B");
    }
    return sb.append("]}").toString();
  }
}
