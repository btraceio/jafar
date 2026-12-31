package io.jafar.parser.impl;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser.EventHeaderHandler;
import io.jafar.parser.internal_api.CheckpointEvent;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.collections.LongObjectHashMap;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects the per-chunk statistics of a {@link RecordingIndex} during one parse.
 *
 * <p>Chunks are parsed concurrently, so nothing here is shared per event: each chunk accumulates
 * into its own {@link Chunk}, kept in the chunk's {@link ParserContext} and touched only by the
 * thread parsing that chunk, with one accumulator per event type looked up once per type (the
 * chunk's {@code TypeTargets} keeps a reference to it). A finished chunk is published once, into a
 * concurrent map keyed by its order: one map operation per chunk, none per event.
 */
final class IndexCollector {
  /** Chunk order to the chunk's statistics, written once per chunk. */
  private final Map<Integer, ChunkStats> finished = new ConcurrentHashMap<>();

  /** Chunks that ended without their events being read, by order. */
  private final Map<Integer, Boolean> skipped = new ConcurrentHashMap<>();

  /**
   * The index whose chunks this parse reuses instead of reading: chunks 1 to its chunk count are
   * skipped in {@code onChunkStart} and their statistics taken from it. {@code null} for a full
   * build.
   */
  private final RecordingIndex prefix;

  IndexCollector() {
    this(null);
  }

  /**
   * A collector that reuses {@code prefix}'s chunks, for extending an index of a file that grew.
   *
   * @param prefix the index of the file's first chunks, or {@code null}
   */
  IndexCollector(RecordingIndex prefix) {
    this.prefix = prefix;
  }

  /** How many leading chunks come from {@link #prefix} instead of the parse. */
  private int reused() {
    return prefix == null ? 0 : prefix.chunks().size();
  }

  /** One event type's numbers in one chunk. Confined to the chunk's thread. */
  static final class TypeStats {
    final String name;
    long count;
    long bytes;
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    boolean startTimeUnknown;

    TypeStats(String name) {
      this.name = name;
    }

    void add(long size, long startTime) {
      count++;
      bytes += size;
      if (startTime == EventHeaderHandler.NO_START_TIME) {
        startTimeUnknown = true;
      } else {
        if (startTime < min) {
          min = startTime;
        }
        if (startTime > max) {
          max = startTime;
        }
      }
    }
  }

  /** One chunk's accumulators, in the chunk's context. Confined to the chunk's thread. */
  static final class Chunk {
    final IndexCollector collector;
    final ChunkHeader header;
    private final LongObjectHashMap<TypeStats> byTypeId = new LongObjectHashMap<>();

    Chunk(IndexCollector collector, ChunkHeader header) {
      this.collector = collector;
      this.header = header;
    }

    /** The accumulator of {@code type}, created on first use. */
    TypeStats forType(long typeId, MetadataClass type) {
      TypeStats stats = byTypeId.get(typeId);
      if (stats == null) {
        stats = new TypeStats(type.getName());
        byTypeId.put(typeId, stats);
      }
      return stats;
    }

    ChunkStats toStats() {
      // Merged by name: a chunk's metadata declares a type once, but nothing here relies on that
      Map<String, TypeStats> byName = new LinkedHashMap<>();
      for (TypeStats stats : byTypeId.values()) {
        if (stats.count == 0) {
          continue;
        }
        TypeStats merged = byName.get(stats.name);
        if (merged == null) {
          merged = new TypeStats(stats.name);
          byName.put(stats.name, merged);
        }
        merged.count += stats.count;
        merged.bytes += stats.bytes;
        merged.min = Math.min(merged.min, stats.min);
        merged.max = Math.max(merged.max, stats.max);
        merged.startTimeUnknown |= stats.startTimeUnknown;
      }
      int n = byName.size();
      String[] names = new String[n];
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      int i = 0;
      for (TypeStats stats : byName.values()) {
        names[i] = stats.name;
        counts[i] = stats.count;
        bytes[i] = stats.bytes;
        // One event without a known start time makes the type's bounds unknown: an index may
        // only ever claim less than the events hold, never more.
        boolean unknown = stats.startTimeUnknown || stats.min > stats.max;
        mins[i] = unknown ? ChunkStats.NO_START_TIME : stats.min;
        maxs[i] = unknown ? ChunkStats.NO_START_TIME : stats.max;
        i++;
      }
      return new ChunkStats(
          header.order,
          header.offset,
          header.size,
          header.startNanos,
          header.duration,
          header.startTicks,
          header.frequency,
          names,
          counts,
          mins,
          maxs,
          bytes);
    }
  }

  /**
   * The listener that gives each chunk its accumulators and publishes them when the chunk ends. It
   * sits between the event stream and the next listener.
   */
  ChunkParserListener listener(ChunkParserListener delegate) {
    return new ChunkParserListener() {
      @Override
      public void onRecordingStart(ParserContext context) {
        if (delegate != null) {
          delegate.onRecordingStart(context);
        }
      }

      @Override
      public void onUnfinishedChunk(ParserContext context, ChunkHeader header) {
        if (delegate != null) {
          delegate.onUnfinishedChunk(context, header);
        }
      }

      @Override
      public boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
        if (chunkIndex <= reused()) {
          // Taken from the prefix index: nothing of this chunk past its header is read
          if (delegate != null) {
            delegate.onChunkStart(context, chunkIndex, header);
          }
          return false;
        }
        context.put(Chunk.class, new Chunk(IndexCollector.this, header));
        return delegate == null || delegate.onChunkStart(context, chunkIndex, header);
      }

      @Override
      public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
        return delegate == null || delegate.onMetadata(context, metadata);
      }

      @Override
      public boolean onCheckpoint(ParserContext context, CheckpointEvent checkpoint) {
        return delegate == null || delegate.onCheckpoint(context, checkpoint);
      }

      @Override
      public boolean onEvent(
          ParserContext context, long typeId, long eventStartPos, long rawSize, long payloadSize) {
        return delegate == null
            || delegate.onEvent(context, typeId, eventStartPos, rawSize, payloadSize);
      }

      @Override
      public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean wasSkipped) {
        Chunk chunk = context.get(Chunk.class);
        context.remove(Chunk.class);
        if (chunk != null && chunk.collector == IndexCollector.this) {
          // A chunk with nothing after its header is reported as skipped, and holds no event
          boolean empty = chunk.header.size <= chunk.header.headerSize();
          if (wasSkipped && !empty) {
            skipped.put(chunkIndex, Boolean.TRUE);
          } else {
            finished.put(chunkIndex, chunk.toStats());
          }
        }
        return delegate == null || delegate.onChunkEnd(context, chunkIndex, wasSkipped);
      }

      @Override
      public void onRecordingEnd(ParserContext context) {
        if (delegate != null) {
          delegate.onRecordingEnd(context);
        }
      }
    };
  }

  /**
   * The index of the parse just finished, for the file {@code fingerprint} was taken of before it.
   *
   * @throws IOException if a chunk was not read, or the chunks parsed are not the fingerprint's
   */
  RecordingIndex result(RecordingIndex.Fingerprint fingerprint) throws IOException {
    if (!skipped.isEmpty()) {
      throw new IOException(
          "no index: the events of chunk(s) "
              + new java.util.TreeSet<>(skipped.keySet())
              + " were not read (the parse was aborted or a listener skipped them)");
    }
    int count = fingerprint.chunkCount();
    int reused = reused();
    if (finished.size() != count - reused) {
      throw new IOException(
          "no index: "
              + finished.size()
              + " chunk(s) parsed, "
              + (count - reused)
              + " in the file after the "
              + reused
              + " reused");
    }
    List<ChunkStats> chunks = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ChunkStats chunk = i < reused ? prefix.chunks().get(i) : finished.get(i + 1);
      if (chunk == null
          || chunk.offset() != fingerprint.chunkOffset(i)
          || chunk.size() != fingerprint.chunkSize(i)) {
        throw new IOException("no index: chunk " + (i + 1) + " differs from the file's headers");
      }
      chunks.add(chunk);
    }
    boolean partial = fingerprint.hasUnfinishedTail();
    long covered =
        count == 0 ? 0 : fingerprint.chunkOffset(count - 1) + fingerprint.chunkSize(count - 1);
    return new RecordingIndex(
        partial ? covered : fingerprint.size(),
        fingerprint.mtimeMillis(),
        fingerprint.chunkHeaderDigest(),
        RecordingIndex.currentBuilder(),
        chunks,
        partial);
  }
}
