package io.jafar.parser.impl;

import io.jafar.parser.TimeRange;
import io.jafar.parser.TypeFilter;
import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.Control;
import io.jafar.parser.api.EventDecodingException;
import io.jafar.parser.api.HandlerRegistration;
import io.jafar.parser.api.JafarParser;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.UntypedStrategy;
import io.jafar.parser.internal_api.CheckpointEvent;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.RecordingStream;
import io.jafar.parser.internal_api.StreamingChunkParser;
import io.jafar.parser.internal_api.TypeSkipper;
import io.jafar.parser.internal_api.UntypedEventStreamFactory;
import io.jafar.parser.internal_api.collections.LongObjectHashMap;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import io.jafar.parser.internal_api.metadata.MetadataField;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Implementation of UntypedJafarParser for processing JFR recordings without type safety.
 *
 * <p>This class provides untyped parsing of JFR recordings, exposing events as maps of field names
 * to values rather than strongly-typed objects.
 */
public final class UntypedJafarParserImpl implements UntypedJafarParser {
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(UntypedJafarParserImpl.class);

  /**
   * Implementation of HandlerRegistration for untyped event handlers.
   *
   * @param <T> the type parameter (unused in untyped parsing)
   */
  private final class HandlerRegistrationImpl<T> implements HandlerRegistration<T> {
    /** The event handler associated with this registration. */
    private final EventHandler handler;

    /** The registry generation this registration was counted in. */
    private final long registeredIn;

    private final AtomicBoolean closed = new AtomicBoolean();

    HandlerRegistrationImpl(EventHandler handler, long registeredIn) {
      this.handler = handler;
      this.registeredIn = registeredIn;
    }

    @Override
    public void close() {
      // once per registration: a second close() must not release another registration's count
      if (closed.compareAndSet(false, true)) {
        handlers.remove(handler, registeredIn);
      }
    }

    @Override
    @Deprecated
    public void destroy(JafarParser cookie) {
      if (cookie instanceof UntypedJafarParserImpl
          && ((UntypedJafarParserImpl) cookie).handlers == handlers) {
        close();
      }
    }
  }

  /** The chunk parser listener for this parser. */
  private final ChunkParserListener parserListener;

  /** The path to the JFR recording file; {@code null} for a recording held in memory. */
  private final Path path;

  /** The recording held in memory; {@code null} for a file. */
  private final ByteBuffer buffer;

  /** The parsing context for this parser. */
  private final ParsingContext context;

  /** The optimization strategy for event deserialization. */
  private final UntypedStrategy strategy;

  /**
   * The registered event handlers. Shared with the copies {@link #withParserListener} makes, so a
   * handler registered or deregistered through one of them is registered or deregistered for all.
   */
  private final HandlerRegistry<EventHandler> handlers;

  /**
   * How many parsers share {@link #handlers} and have not been closed; the handlers are cleared
   * when the last one closes.
   */
  private final AtomicInteger owners;

  /** Whether this parser has given up its share of {@link #handlers}. */
  private final AtomicBoolean released = new AtomicBoolean();

  private volatile DecodeErrorHandler decodeErrorHandler;

  /** The index chunks are skipped by ({@link #withIndex}), or {@code null}. */
  private volatile RecordingIndex index;

  /**
   * Constructs a new UntypedJafarParserImpl for the specified path and context.
   *
   * @param path the path to the JFR recording file
   * @param context the parsing context to use
   */
  public UntypedJafarParserImpl(Path path, ParsingContext context) {
    this(path, context, UntypedStrategy.SPARSE_ACCESS);
  }

  /**
   * Constructs a new UntypedJafarParserImpl for the specified path, context, and strategy.
   *
   * @param path the path to the JFR recording file
   * @param context the parsing context to use
   * @param strategy the optimization strategy for event deserialization
   */
  public UntypedJafarParserImpl(Path path, ParsingContext context, UntypedStrategy strategy) {
    this(path, null, context, strategy);
  }

  /**
   * Constructs a new UntypedJafarParserImpl for a recording held in memory.
   *
   * @param buffer the recording: the bytes between the buffer's position and limit
   * @param context the parsing context to use
   * @param strategy the optimization strategy for event deserialization
   */
  public UntypedJafarParserImpl(
      ByteBuffer buffer, ParsingContext context, UntypedStrategy strategy) {
    this(null, Objects.requireNonNull(buffer, "buffer").slice(), context, strategy);
  }

  private UntypedJafarParserImpl(
      Path path, ByteBuffer buffer, ParsingContext context, UntypedStrategy strategy) {
    this.path = path;
    this.buffer = buffer;
    this.context = context;
    this.strategy = strategy != null ? strategy : UntypedStrategy.SPARSE_ACCESS;
    this.handlers = new HandlerRegistry<>(new EventHandler[0]);
    this.owners = new AtomicInteger(1);
    this.parserListener = null;
  }

  /**
   * Constructs a new UntypedJafarParserImpl as a copy of another instance.
   *
   * @param other the instance to copy from
   * @param listener the chunk parser listener to use
   */
  private UntypedJafarParserImpl(UntypedJafarParserImpl other, ChunkParserListener listener) {
    this.path = other.path;
    this.buffer = other.buffer;
    this.context = other.context;
    this.strategy = other.strategy;

    this.handlers = other.handlers;
    this.owners = other.owners;
    this.owners.incrementAndGet();
    this.decodeErrorHandler = other.decodeErrorHandler;
    this.index = other.index;
    this.parserListener = listener;
  }

  @Override
  public HandlerRegistration<?> handle(EventHandler handler) {
    Objects.requireNonNull(handler, "handler");
    return new HandlerRegistrationImpl<>(handler, handlers.add(handler));
  }

  @Override
  public HandlerRegistration<?> handle(TypeFilter filter, EventHandler handler) {
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(handler, "handler");
    EventHandler filtered = new FilteredHandler(filter, null, handler);
    return new HandlerRegistrationImpl<>(filtered, handlers.add(filtered));
  }

  @Override
  public HandlerRegistration<?> handle(
      TypeFilter filter, TimeRange startTime, EventHandler handler) {
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(startTime, "startTime");
    Objects.requireNonNull(handler, "handler");
    EventHandler filtered =
        new FilteredHandler(filter, startTime.isUnbounded() ? null : startTime, handler);
    return new HandlerRegistrationImpl<>(filtered, handlers.add(filtered));
  }

  @Override
  public HandlerRegistration<?> handleHeaders(TypeFilter filter, EventHeaderHandler handler) {
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(handler, "handler");
    return addHeaderHandler(new HeaderHandler(filter, handler, true));
  }

  private HandlerRegistration<?> addHeaderHandler(HeaderHandler registered) {
    return new HandlerRegistrationImpl<>(registered, handlers.add(registered));
  }

  @Override
  public SortedMap<String, Long> countEvents(TypeFilter filter) throws IOException {
    Objects.requireNonNull(filter, "filter");
    ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();
    // Counting needs no start time: without one, no event's payload is read at all.
    HandlerRegistration<?> registration =
        addHeaderHandler(
            new HeaderHandler(
                filter,
                (type, size, startTime, ctl) -> {
                  // get() first: on JDK 8 computeIfAbsent locks its bin even when the key is
                  // present.
                  LongAdder count = counts.get(type.getName());
                  if (count == null) {
                    count = counts.computeIfAbsent(type.getName(), k -> new LongAdder());
                  }
                  count.increment();
                },
                false));
    try {
      run();
    } finally {
      registration.close();
    }
    SortedMap<String, Long> result = new TreeMap<>();
    for (Map.Entry<String, LongAdder> entry : counts.entrySet()) {
      result.put(entry.getKey(), entry.getValue().sum());
    }
    return result;
  }

  @Override
  public RecordingIndex buildIndex() throws IOException {
    return buildIndex(null);
  }

  @Override
  public RecordingIndex buildIndex(RecordingIndex prefix) throws IOException {
    if (path == null) {
      // An index answers for a file whose size, modification time and chunk headers it recorded.
      throw new UnsupportedOperationException(
          "A recording held in memory has no file to build an index for");
    }
    RecordingIndex.Fingerprint before = RecordingIndex.fingerprint(path);
    // A prefix that is not this file's first chunks is not trusted: the whole file is read
    IndexCollector collector =
        new IndexCollector(prefix != null && prefix.isPrefixOf(before) ? prefix : null);
    HandlerRegistration<?> registration =
        addHeaderHandler(
            new HeaderHandler(type -> true, (type, size, startTime, ctl) -> {}, true, collector));
    try {
      run();
    } finally {
      registration.close();
    }
    RecordingIndex.Fingerprint after = RecordingIndex.fingerprint(path);
    // A recording still being written grows in its unfinished chunk during the parse; the index
    // covers only the finished chunks, which must not have changed
    boolean unchanged =
        before.hasUnfinishedTail() ? before.sameFinishedChunks(after) : before.equals(after);
    if (!unchanged) {
      throw new IOException("no index: " + path + " changed while it was being indexed");
    }
    return collector.result(before);
  }

  /**
   * A header handler, in the registry among the value handlers so that registration counting and
   * removal work as for them. Dispatch never calls {@link #handle}: {@link #select} calls {@link
   * #handler} with the header of each event whose type {@link #filter} accepts.
   */
  private static final class HeaderHandler implements EventHandler {
    final TypeFilter filter;
    final EventHeaderHandler handler;

    /**
     * Whether {@link #handler} uses the start time. When no handler that wants a type does, its
     * events' headers carry {@link EventHeaderHandler#NO_START_TIME} and no payload is read.
     */
    final boolean startTime;

    /**
     * The index builder this registration feeds, or {@code null} for an ordinary header handler. A
     * builder's registration accepts every type and wants start times; {@link #select} adds each
     * header to the chunk's accumulator instead of calling {@link #handler}.
     */
    final IndexCollector collector;

    HeaderHandler(TypeFilter filter, EventHeaderHandler handler, boolean startTime) {
      this(filter, handler, startTime, null);
    }

    HeaderHandler(
        TypeFilter filter,
        EventHeaderHandler handler,
        boolean startTime,
        IndexCollector collector) {
      this.filter = filter;
      this.handler = handler;
      this.startTime = startTime;
      this.collector = collector;
    }

    @Override
    public void handle(MetadataClass type, Map<String, Object> value, Control ctl) {
      // never called: a header handler receives headers, through select
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof HeaderHandler)) {
        return false;
      }
      HeaderHandler other = (HeaderHandler) o;
      return startTime == other.startTime
          && collector == other.collector
          && filter.equals(other.filter)
          && handler.equals(other.handler);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * filter.hashCode() + handler.hashCode()) + Boolean.hashCode(startTime);
    }
  }

  /**
   * A handler registered with a type filter. It sits in the registry in place of the handler, so
   * that registration counting and removal work as for any other; dispatch never calls it, it calls
   * {@link #handler} for the types {@link #filter} accepts.
   */
  private static final class FilteredHandler implements EventHandler {
    final TypeFilter filter;

    /** The start times the handler asked for, or {@code null} when it did not restrict them. */
    final TimeRange startTime;

    final EventHandler handler;

    FilteredHandler(TypeFilter filter, TimeRange startTime, EventHandler handler) {
      this.filter = filter;
      this.startTime = startTime;
      this.handler = handler;
    }

    @Override
    public void handle(MetadataClass type, Map<String, Object> value, Control ctl) {
      if (filter.test(type)) {
        handler.handle(type, value, ctl);
      }
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof FilteredHandler)) {
        return false;
      }
      FilteredHandler other = (FilteredHandler) o;
      return filter.equals(other.filter)
          && Objects.equals(startTime, other.startTime)
          && handler.equals(other.handler);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * filter.hashCode() + Objects.hashCode(startTime)) + handler.hashCode();
    }
  }

  /**
   * Skips the chunks no registered handler can need, by start time. It sits between the event
   * stream and the caller's parser listener; see {@link ChunkPruning} for the rules.
   *
   * <p>The decision is taken once per chunk, when its metadata has been read and before its
   * constant pools and events are: a skipped chunk costs its header and its metadata. A handler
   * registered without a start-time range, or no handler at all, keeps every chunk.
   */
  private static final class PruningListener implements ChunkParserListener {
    private final ChunkParserListener delegate;
    private final HandlerRegistry<EventHandler> handlers;

    PruningListener(ChunkParserListener delegate, HandlerRegistry<EventHandler> handlers) {
      this.delegate = delegate;
      this.handlers = handlers;
    }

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
      context.put(ChunkHeader.class, header);
      return delegate == null || delegate.onChunkStart(context, chunkIndex, header);
    }

    @Override
    public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
      if (delegate != null && !delegate.onMetadata(context, metadata)) {
        return false;
      }
      ChunkHeader header = context.get(ChunkHeader.class);
      EventHandler[] registered = handlers.snapshot();
      if (header == null || registered.length == 0) {
        return true;
      }
      for (int i = 0; i < registered.length; i++) {
        if (!(registered[i] instanceof FilteredHandler)) {
          return true;
        }
        FilteredHandler handler = (FilteredHandler) registered[i];
        if (handler.startTime == null
            || ChunkPruning.needsChunk(
                handler.filter,
                handler.startTime,
                header.startNanos,
                header.duration,
                metadata.getClasses())) {
          return true;
        }
      }
      if (LOG.isDebugEnabled()) {
        LOG.debug(
            "Chunk {} skipped: it spans [{}, {}] ns and no handler's start-time range reaches it",
            context.getChunkIndex(),
            header.startNanos,
            header.startNanos + header.duration);
      }
      return false;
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
    public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean skipped) {
      context.remove(ChunkHeader.class);
      return delegate == null || delegate.onChunkEnd(context, chunkIndex, skipped);
    }

    @Override
    public void onRecordingEnd(ParserContext context) {
      if (delegate != null) {
        delegate.onRecordingEnd(context);
      }
    }
  }

  /**
   * The listener the event stream delegates to: the caller's, wrapped for chunk skipping when a
   * handler registered so far asked for a start-time range, and for collecting a recording index
   * while {@link #buildIndex()} runs. Without one nothing is wrapped, so parsers that do not use
   * ranges pay nothing for them; a range registered after {@code run()} began therefore skips no
   * chunk, which the range's contract allows.
   */
  private ChunkParserListener delegateListener() {
    EventHandler[] registered = handlers.snapshot();
    ChunkParserListener listener = parserListener;
    for (int i = 0; i < registered.length; i++) {
      if (registered[i] instanceof FilteredHandler
          && ((FilteredHandler) registered[i]).startTime != null) {
        listener = new PruningListener(parserListener, handlers);
        break;
      }
    }
    IndexCollector collector = collectorOf(registered);
    if (collector != null) {
      listener = collector.listener(listener);
    }
    RecordingIndex skipBy = index;
    if (skipBy != null) {
      listener = new IndexSkippingListener(listener, handlers, skipBy);
    }
    return listener;
  }

  /**
   * Skips the chunks a {@link RecordingIndex} shows no registered handler can need (see {@link
   * #withIndex}). Decides in {@code onChunkStart} when every handler's filter is a {@link
   * TypeFilter.Named}, else in {@code onMetadata}; the decision for a chunk lives in the chunk's
   * context, so concurrent chunks never share it.
   */
  private static final class IndexSkippingListener implements ChunkParserListener {
    private enum Decision {
      KEEP,
      SKIP,
      AFTER_METADATA
    }

    /** The chunk's index record, while its decision waits for the metadata. */
    private static final class Pending {
      final ChunkStats stats;

      Pending(ChunkStats stats) {
        this.stats = stats;
      }
    }

    private final ChunkParserListener delegate;
    private final HandlerRegistry<EventHandler> handlers;
    private final RecordingIndex index;

    IndexSkippingListener(
        ChunkParserListener delegate,
        HandlerRegistry<EventHandler> handlers,
        RecordingIndex index) {
      this.delegate = delegate;
      this.handlers = handlers;
      this.index = index;
    }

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
      boolean proceed = delegate == null || delegate.onChunkStart(context, chunkIndex, header);
      ChunkStats stats = index.chunk(chunkIndex);
      if (stats == null || !sameChunk(stats, header)) {
        if (LOG.isDebugEnabled()) {
          LOG.debug(
              "Chunk {} read: the index has no record of a chunk at offset {} with this header",
              chunkIndex,
              header.offset);
        }
        return proceed;
      }
      Decision decision = decideByName(stats, handlers.snapshot());
      if (decision == Decision.SKIP) {
        if (LOG.isDebugEnabled()) {
          LOG.debug("Chunk {} skipped: the index shows no event any handler wants", chunkIndex);
        }
        return false;
      }
      if (decision == Decision.AFTER_METADATA) {
        context.put(Pending.class, new Pending(stats));
      }
      return proceed;
    }

    @Override
    public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
      if (delegate != null && !delegate.onMetadata(context, metadata)) {
        return false;
      }
      Pending pending = context.get(Pending.class);
      if (pending == null) {
        return true;
      }
      context.remove(Pending.class);
      if (needed(pending.stats, handlers.snapshot(), metadata.getClasses())) {
        return true;
      }
      if (LOG.isDebugEnabled()) {
        LOG.debug(
            "Chunk {} skipped after its metadata: the index shows no event any handler wants",
            context.getChunkIndex());
      }
      return false;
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
    public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean skipped) {
      context.remove(Pending.class);
      return delegate == null || delegate.onChunkEnd(context, chunkIndex, skipped);
    }

    @Override
    public void onRecordingEnd(ParserContext context) {
      if (delegate != null) {
        delegate.onRecordingEnd(context);
      }
    }

    /** Whether the index's record is of this very chunk, as far as its header tells. */
    private static boolean sameChunk(ChunkStats stats, ChunkHeader header) {
      return stats.offset() == header.offset
          && stats.size() == header.size
          && stats.startNanos() == header.startNanos
          && stats.durationNanos() == header.duration
          && stats.startTicks() == header.startTicks
          && stats.frequency() == header.frequency;
    }

    /** The decision from the handlers' filters' names alone, before the chunk's metadata. */
    private static Decision decideByName(ChunkStats stats, EventHandler[] registered) {
      if (registered.length == 0) {
        return Decision.KEEP; // no handler at all keeps every chunk, as without an index
      }
      boolean deferred = false;
      for (int i = 0; i < registered.length; i++) {
        if (!(registered[i] instanceof FilteredHandler)) {
          return Decision.KEEP; // unfiltered, or a header handler: wants every chunk
        }
        FilteredHandler handler = (FilteredHandler) registered[i];
        if (!(handler.filter instanceof TypeFilter.Named)) {
          deferred = true;
          continue;
        }
        for (String name : ((TypeFilter.Named) handler.filter).names()) {
          int type = stats.indexOf(name);
          if (type >= 0 && inRange(stats, type, handler.startTime)) {
            return Decision.KEEP;
          }
        }
      }
      return deferred ? Decision.AFTER_METADATA : Decision.SKIP;
    }

    /** Whether a handler needs the chunk, asking its filter about each of the chunk's types. */
    private static boolean needed(
        ChunkStats stats, EventHandler[] registered, java.util.Collection<MetadataClass> classes) {
      for (int i = 0; i < registered.length; i++) {
        if (!(registered[i] instanceof FilteredHandler)) {
          return true;
        }
        FilteredHandler handler = (FilteredHandler) registered[i];
        for (MetadataClass type : classes) {
          int found = stats.indexOf(type.getName());
          if (found >= 0 && handler.filter.test(type) && inRange(stats, found, handler.startTime)) {
            return true;
          }
        }
      }
      return false;
    }

    private static boolean inRange(ChunkStats stats, int type, TimeRange range) {
      return range == null
          || stats.mayHoldStartTimeIn(type, range.fromEpochNanos(), range.toEpochNanos());
    }
  }

  /**
   * Which handlers want each event type of one chunk. Held in the chunk's {@link ParserContext} and
   * touched only by the thread parsing that chunk, so it needs no synchronisation.
   *
   * <p>An entry is valid for one set of registered handlers and one {@link MetadataClass} instance:
   * type ids are local to a chunk, and the instance check keeps an entry from answering for another
   * chunk's type should a context ever be reused.
   */
  private static final class ChunkSelection {
    EventHandler[] registered;
    LongObjectHashMap<TypeTargets> byTypeId = new LongObjectHashMap<>();

    /**
     * The chunk's stream and timing, which a header's start time needs: looked up in the chunk's
     * context once, not for every event.
     */
    final RecordingStream stream;

    final Control.ChunkInfo chunkInfo;

    /** The chunk's index accumulators while an index is being built, else {@code null}. */
    final IndexCollector.Chunk indexChunk;

    ChunkSelection(ParserContext context) {
      this.stream = context.get(RecordingStream.class);
      Control.ChunkInfo info = context.get(Control.ChunkInfo.class);
      this.chunkInfo = info != null ? info : Control.ChunkInfo.NONE;
      this.indexChunk = context.get(IndexCollector.Chunk.class);
    }
  }

  private static final class TypeTargets {
    final MetadataClass type;

    /** The value handlers that want the type; decoded for them. */
    final EventHandler[] handlers;

    /** The header handlers that want the type. */
    final EventHeaderHandler[] headers;

    /**
     * The skippers of the fields before the type's {@code startTime} field, in order, or {@code
     * null} when the type has no {@code startTime} the header can carry.
     */
    final TypeSkipper[] beforeStartTime;

    /**
     * How a decoded event's {@code startTime} is converted ({@link TemporalNormalizer#kindOf}), so
     * that the header carries the same value.
     */
    final int startTimeKind;

    /**
     * Where the type's headers are counted for the index being built, or {@code null}. Chunk-local,
     * like this object.
     */
    final IndexCollector.TypeStats index;

    TypeTargets(
        MetadataClass type,
        EventHandler[] handlers,
        EventHeaderHandler[] headers,
        boolean startTimeWanted,
        IndexCollector.TypeStats index) {
      this.type = type;
      this.handlers = handlers;
      this.headers = headers;
      this.index = index;
      this.beforeStartTime = startTimeWanted ? fieldsBeforeStartTime(type) : null;
      this.startTimeKind =
          beforeStartTime != null ? TemporalNormalizer.kindOf(type, "startTime") : 0;
    }
  }

  private static final EventHandler[] NO_HANDLERS = new EventHandler[0];
  private static final EventHeaderHandler[] NO_HEADERS = new EventHeaderHandler[0];

  /**
   * The skippers of the fields that precede {@code type}'s {@code startTime} field, or {@code null}
   * when the type has no {@code startTime} field of type {@code long} that is neither an array nor
   * a constant-pool reference. Such a field is written as a varint like every {@code long}, so a
   * header can carry it by skipping the fields before it and reading one varint, without decoding
   * the event.
   */
  static TypeSkipper[] fieldsBeforeStartTime(MetadataClass type) {
    List<MetadataField> fields = type.getFields();
    for (int i = 0; i < fields.size(); i++) {
      MetadataField field = fields.get(i);
      if (!"startTime".equals(field.getName())) {
        continue;
      }
      MetadataClass fieldType = field.getType();
      if (field.getDimension() > 0
          || field.hasConstantPool()
          || fieldType == null
          || !"long".equals(fieldType.getName())) {
        return null;
      }
      TypeSkipper[] before = new TypeSkipper[i];
      try {
        for (int j = 0; j < i; j++) {
          before[j] = fields.get(j).skipper();
        }
      } catch (RuntimeException e) {
        // A field before startTime cannot be skipped (its type is not declared in the metadata,
        // or nests too deep): the header cannot reach the start time, as when reading it fails,
        // and nothing is decoded for the header to fail on.
        return null;
      }
      return before;
    }
    return null;
  }

  /**
   * The value handlers that want events of {@code type}, or {@code null} when none does and the
   * event need not be decoded. A filter is asked once per chunk, type and set of registered
   * handlers.
   */
  private EventHandler[] targetsFor(ParserContext context, long typeId, MetadataClass type) {
    EventHandler[] registered = handlers.snapshot();
    ChunkSelection selection = selection(context, registered);
    if (selection == null) {
      // No filter in play: every handler gets every event, and with no handler at all the event
      // is still decoded, as before filters existed (a parser listener may rely on decode errors).
      return registered;
    }
    EventHandler[] targets = targets(selection, typeId, type, registered).handlers;
    return targets.length == 0 ? null : targets;
  }

  /**
   * {@link #targetsFor}, after calling the header handlers that want the event. Called with the
   * chunk's stream at the start of the event's payload; leaves it there when the event is to be
   * decoded, and may leave it further into the event otherwise.
   */
  private EventHandler[] select(
      ParserContext context, long typeId, MetadataClass type, long size, Control ctl) {
    EventHandler[] registered = handlers.snapshot();
    ChunkSelection selection = selection(context, registered);
    if (selection == null) {
      return registered;
    }
    TypeTargets targets = targets(selection, typeId, type, registered);
    EventHeaderHandler[] headers = targets.headers;
    IndexCollector.TypeStats index = targets.index;
    if (headers.length > 0 || index != null) {
      long startTime = EventHeaderHandler.NO_START_TIME;
      if (targets.beforeStartTime != null) {
        // With no value handler to decode the event, select returns null and nothing reads the
        // payload after the header: the event stream puts the stream back for a parser listener,
        // and the chunk parser seeks to the next event's absolute position whatever this leaves.
        boolean restore = targets.handlers.length > 0;
        long raw = peekStartTime(selection.stream, targets.beforeStartTime, restore);
        startTime =
            raw == EventHeaderHandler.NO_START_TIME
                ? raw
                : TemporalNormalizer.normalizeKind(targets.startTimeKind, raw, selection.chunkInfo);
      }
      if (index != null) {
        index.add(size, startTime);
      }
      for (int i = 0; i < headers.length; i++) {
        headers[i].onEvent(type, size, startTime, ctl);
        if (((ControlImpl) ctl).isAborted()) {
          // as in value dispatch: no further handler sees this event after abort(), and the
          // event is not decoded for the value handlers
          return null;
        }
      }
    }
    return targets.handlers.length == 0 ? null : targets.handlers;
  }

  /**
   * Skips the fields before the event's {@code startTime} and reads it; with {@code restore}, puts
   * the stream back at the start of the payload. A payload that cannot hold it (a corrupted event;
   * the event is not decoded, so nothing else would report it) yields {@link
   * EventHeaderHandler#NO_START_TIME}, and the stream is always put back.
   */
  private static long peekStartTime(RecordingStream stream, TypeSkipper[] before, boolean restore) {
    long position = stream.position();
    try {
      for (int i = 0; i < before.length; i++) {
        before[i].skip(stream);
      }
      long startTime = stream.readVarint();
      if (restore) {
        stream.position(position);
      }
      return startTime;
    } catch (IOException | RuntimeException e) {
      stream.position(position);
      return EventHeaderHandler.NO_START_TIME;
    }
  }

  /**
   * The chunk's selection, emptied when the {@code registered} handlers are not those it was made
   * for, or {@code null} when no registered handler has a filter, so that every handler wants every
   * event.
   */
  private static ChunkSelection selection(ParserContext context, EventHandler[] registered) {
    boolean filtered = false;
    for (int i = 0; i < registered.length; i++) {
      if (registered[i] instanceof FilteredHandler || registered[i] instanceof HeaderHandler) {
        filtered = true;
        break;
      }
    }
    if (!filtered) {
      return null;
    }
    ChunkSelection selection = context.get(ChunkSelection.class);
    if (selection == null) {
      selection = new ChunkSelection(context);
      context.put(ChunkSelection.class, selection);
    }
    if (selection.registered != registered) {
      selection.registered = registered;
      selection.byTypeId = new LongObjectHashMap<>();
    }
    return selection;
  }

  /** The cached targets of {@code type} in the chunk {@code selection} is of. */
  private static TypeTargets targets(
      ChunkSelection selection, long typeId, MetadataClass type, EventHandler[] registered) {
    TypeTargets targets = selection.byTypeId.get(typeId);
    if (targets == null || targets.type != type) {
      IndexCollector collector = collectorOf(registered);
      IndexCollector.Chunk chunk = selection.indexChunk;
      targets =
          new TypeTargets(
              type,
              accepting(registered, type),
              headersAccepting(registered, type),
              startTimeWanted(registered, type),
              collector != null && chunk != null && chunk.collector == collector
                  ? chunk.forType(typeId, type)
                  : null);
      selection.byTypeId.put(typeId, targets);
    }
    return targets;
  }

  /** The index builder registered among {@code registered}, or {@code null}. */
  private static IndexCollector collectorOf(EventHandler[] registered) {
    for (int i = 0; i < registered.length; i++) {
      if (registered[i] instanceof HeaderHandler
          && ((HeaderHandler) registered[i]).collector != null) {
        return ((HeaderHandler) registered[i]).collector;
      }
    }
    return null;
  }

  /** Whether a header handler of {@code registered} that accepts {@code type} uses start times. */
  private static boolean startTimeWanted(EventHandler[] registered, MetadataClass type) {
    for (int i = 0; i < registered.length; i++) {
      if (registered[i] instanceof HeaderHandler) {
        HeaderHandler header = (HeaderHandler) registered[i];
        if (header.startTime && header.filter.test(type)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The header handlers of {@code registered} that accept {@code type}, each once. */
  private static EventHeaderHandler[] headersAccepting(
      EventHandler[] registered, MetadataClass type) {
    EventHeaderHandler[] accepted = null;
    int count = 0;
    for (int i = 0; i < registered.length; i++) {
      if (!(registered[i] instanceof HeaderHandler)) {
        continue;
      }
      HeaderHandler header = (HeaderHandler) registered[i];
      if (header.collector != null || !header.filter.test(type)) {
        continue; // an index builder's headers go to its accumulators, see select
      }
      if (accepted == null) {
        accepted = new EventHeaderHandler[registered.length];
      }
      boolean present = false;
      for (int j = 0; j < count; j++) {
        if (accepted[j].equals(header.handler)) {
          present = true;
          break;
        }
      }
      if (!present) {
        accepted[count++] = header.handler;
      }
    }
    return count == 0 ? NO_HEADERS : Arrays.copyOf(accepted, count);
  }

  /** The handlers of {@code registered} that accept {@code type}, each once. */
  private static EventHandler[] accepting(EventHandler[] registered, MetadataClass type) {
    EventHandler[] accepted = new EventHandler[registered.length];
    int count = 0;
    for (int i = 0; i < registered.length; i++) {
      EventHandler candidate = registered[i];
      if (candidate instanceof HeaderHandler) {
        continue; // receives headers, never values
      }
      if (candidate instanceof FilteredHandler) {
        FilteredHandler filtered = (FilteredHandler) candidate;
        if (!filtered.filter.test(type)) {
          continue;
        }
        candidate = filtered.handler;
      }
      boolean present = false;
      for (int j = 0; j < count; j++) {
        if (accepted[j].equals(candidate)) {
          // registered both with and without a filter: still one call per event
          present = true;
          break;
        }
      }
      if (!present) {
        accepted[count++] = candidate;
      }
    }
    return count == 0 ? NO_HANDLERS : Arrays.copyOf(accepted, count);
  }

  /** System property that, when {@code false}, forces the generic reader. */
  public static final String GENERATED_PROPERTY = "jafar.untyped.generated";

  /**
   * Whether {@link #run()} will read events with the bytecode-generated, strategy-aware reader
   * ({@code parser-codegen}) rather than the generic one. It does when {@code parser-codegen} is on
   * the classpath, unless runtime codegen is disabled by {@value
   * ParsingContextImpl#CODEGEN_PROPERTY}, {@value #GENERATED_PROPERTY}, or GraalVM {@code
   * native-image} detection. Evaluated dynamically per parse.
   *
   * @return {@code true} if the next {@link #run()} will use generated deserializers
   */
  public boolean usesGeneratedReader() {
    return CodegenPolicy.untypedDisabledReason() == null
        && ParsingContextImpl.untypedStreamFactory() != null;
  }

  @Override
  public void run() throws IOException {
    try (StreamingChunkParser parser =
        new StreamingChunkParser(
            ((ParsingContextImpl) context).untypedContextFactory(strategy),
            ((ParsingContextImpl) context).parallelism())) {
      if (buffer != null) {
        parser.parse(buffer, newListener());
      } else {
        parser.parse(path, newListener());
      }
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  @Override
  public UntypedJafarParser withIndex(RecordingIndex index) {
    this.index = index;
    return this;
  }

  @Override
  public UntypedJafarParser onDecodeError(DecodeErrorHandler handler) {
    this.decodeErrorHandler = handler;
    return this;
  }

  private ChunkParserListener newListener() {
    UntypedEventStreamFactory.Sink sink =
        new UntypedEventStreamFactory.Sink() {
          @Override
          public Object select(ParserContext context, long typeId, MetadataClass type) {
            return targetsFor(context, typeId, type);
          }

          @Override
          public Object select(
              ParserContext context, long typeId, MetadataClass type, long size, Control ctl) {
            return UntypedJafarParserImpl.this.select(context, typeId, type, size, ctl);
          }

          @Override
          public void onEventValue(MetadataClass type, Map<String, Object> value, Control ctl) {
            onEventValue(type, value, ctl, handlers.snapshot());
          }

          @Override
          public void onEventValue(
              MetadataClass type, Map<String, Object> value, Control ctl, Object selection) {
            // The handlers were read once, when the event was selected: a handler deregistered
            // while this event is being dispatched (from a handler or from another thread) still
            // receives it, and no later one.
            EventHandler[] current = (EventHandler[]) selection;
            for (int i = 0; i < current.length; i++) {
              current[i].handle(type, value, ctl);
              if (((ControlImpl) ctl).isAborted()) {
                // same as the typed parser: no further handler sees this event after abort()
                break;
              }
            }
          }

          @Override
          public boolean onDecodeError(EventDecodingException failure) {
            DecodeErrorHandler h = decodeErrorHandler;
            return h != null && h.onDecodeError(failure);
          }
        };
    ChunkParserListener delegate = delegateListener();
    String disabledReason = CodegenPolicy.untypedDisabledReason();
    UntypedEventStreamFactory factory =
        disabledReason == null ? ParsingContextImpl.untypedStreamFactory() : null;
    if (factory != null) {
      return factory.create(delegate, sink);
    }
    if (LOG.isDebugEnabled()) {
      LOG.debug(
          "Untyped parser strategy {} reads with the generic reader: {}",
          strategy,
          disabledReason != null ? disabledReason : "parser-codegen is not on the classpath");
    }
    return new EventStream(delegate) {
      @Override
      protected void onEventValue(MetadataClass type, Map<String, Object> value, Control ctl) {
        sink.onEventValue(type, value, ctl);
      }

      @Override
      protected Object select(
          ParserContext context, long typeId, MetadataClass type, long size, Control ctl) {
        return sink.select(context, typeId, type, size, ctl);
      }

      @Override
      protected void onEventValue(
          MetadataClass type, Map<String, Object> value, Control ctl, Object selection) {
        sink.onEventValue(type, value, ctl, selection);
      }

      @Override
      protected boolean onDecodeError(EventDecodingException failure) {
        return sink.onDecodeError(failure);
      }
    };
  }

  @Override
  public void close() throws Exception {
    if (released.compareAndSet(false, true) && owners.decrementAndGet() == 0) {
      handlers.clear();
    }
  }

  /**
   * Creates a new instance with the specified parser listener.
   *
   * @param listener the chunk parser listener to use
   * @return a new UntypedJafarParserImpl instance
   */
  @SuppressWarnings("unchecked")
  @Override
  public UntypedJafarParserImpl withParserListener(ChunkParserListener listener) {
    return new UntypedJafarParserImpl(this, listener);
  }
}
