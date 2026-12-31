package io.jafar.parser.impl;

import io.jafar.parser.TypeFilter;
import io.jafar.parser.api.Control;
import io.jafar.parser.api.EventDecodingException;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.internal_api.CheckpointEvent;
import io.jafar.parser.internal_api.ChunkHeader;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.GenericValueReader;
import io.jafar.parser.internal_api.RecordingStream;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataEvent;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Abstract base class for event stream processing in JFR recordings.
 *
 * <p>This class implements ChunkParserListener and provides a framework for processing JFR events
 * with support for constant pools and value processing.
 */
@SuppressWarnings("unchecked")
public abstract class EventStream implements ChunkParserListener {
  /** The delegate chunk parser listener. */
  private final ChunkParserListener delegate;

  /**
   * Abort state shared by every chunk of one parse. Chunks are parsed on parallel threads, so a
   * per-thread flag would stop only the chunk whose handler called {@link Control#abort()}.
   */
  private final AtomicBoolean aborted = new AtomicBoolean();

  private final ThreadLocal<Control> control =
      ThreadLocal.withInitial(() -> new ControlImpl(aborted));

  /**
   * Constructs a new EventStream with the specified delegate.
   *
   * @param delegate the delegate chunk parser listener
   */
  public EventStream(ChunkParserListener delegate) {
    this.delegate = delegate;
  }

  @Override
  public final boolean onMetadata(ParserContext context, MetadataEvent metadata) {
    if (aborted.get()) {
      // Aborted after this chunk started: skip binding the chunk's metadata, its constant pools
      // and its events. The parser then calls onChunkEnd with skipped=true.
      return false;
    }
    // use this callback to inspect/process metadata registrations
    return delegate == null
        || delegate.onMetadata(context, metadata); // can return 'false' to abort processing
  }

  @Override
  public void onUnfinishedChunk(ParserContext context, ChunkHeader header) {
    if (delegate != null) {
      delegate.onUnfinishedChunk(context, header);
    }
  }

  @Override
  public final boolean onChunkStart(ParserContext context, int chunkIndex, ChunkHeader header) {
    ((ControlImpl) control.get()).setStream(context.get(RecordingStream.class));
    context.put(Control.ChunkInfo.class, new ChunkInfoImpl(header));

    MapValueBuilder builder = new MapValueBuilder(context);
    GenericValueReader r = new GenericValueReader(builder);

    // Make sure we hava the generic value reader available
    context.put(GenericValueReader.class, r);
    // We do this in the untyped parser -> we need 'all accepting' type filter
    context.put(TypeFilter.class, t -> true);

    boolean proceed = delegate == null || delegate.onChunkStart(context, chunkIndex, header);
    // A chunk that starts after an abort is skipped; onChunkEnd still runs, with skipped=true.
    return proceed && !aborted.get();
  }

  @Override
  public final boolean onChunkEnd(ParserContext context, int chunkIndex, boolean skipped) {
    context.remove(GenericValueReader.class);
    context.remove(TypeFilter.class);

    return delegate == null || delegate.onChunkEnd(context, chunkIndex, skipped);
  }

  /**
   * Decodes the event into a map and hands it to {@link #onEventValue}.
   *
   * <p>A payload that cannot be decoded is passed to {@link #onDecodeError}; unless that returns
   * {@code true} the parse fails with the {@link EventDecodingException}, which names the type,
   * chunk and position. The half-built map is never delivered. (Both used to happen: the partial
   * map was delivered from a {@code finally}, and for an {@link IOException} this method then
   * returned {@code false}, which the chunk parser reads as "skip the rest of the chunk", so every
   * later event in the chunk was dropped without an error.)
   */
  @Override
  public final boolean onEvent(
      ParserContext context, long typeId, long eventStartPos, long rawSize, long payloadSize) {
    ControlImpl ctl = (ControlImpl) control.get();
    if (ctl.isAborted()) {
      // aborted by a handler in this or another chunk: deliver nothing more, skip the chunk rest
      return false;
    }
    GenericValueReader r = context.get(GenericValueReader.class);
    MapValueBuilder builder = r != null ? r.getProcessor() : null;
    if (builder == null) {
      // onChunkStart installs the reader for every chunk whose events are read; without it no event
      // could be decoded, so fail rather than skip (Verification.md R3).
      throw new IllegalStateException(
          "No GenericValueReader in chunk " + context.getChunkIndex() + "; onChunkStart not run?");
    }

    MetadataClass eventClz = context.getMetadataLookup().getClass(typeId);
    // Decided before decoding: an event no handler wants costs its header and nothing else. An id
    // the metadata does not declare is not skipped, so it is still reported as undecodable.
    Object selection =
        eventClz == null ? Boolean.TRUE : select(context, typeId, eventClz, rawSize, ctl);
    if (selection == null) {
      // The listener still sees the event; StreamingChunkParser repositions past its payload. A
      // header handler may have aborted (in select): then nothing more of this chunk is read.
      if (ctl.isAborted()) {
        return false;
      }
      if (delegate == null) {
        return true;
      }
      // select may have read into the payload: the listener gets the stream at its start, as
      // it would without select
      context.get(RecordingStream.class).position(eventStartPos + rawSize - payloadSize);
      return delegate.onEvent(context, typeId, eventStartPos, rawSize, payloadSize);
    }
    Map<String, Object> value;
    try {
      builder.reset();
      builder.onComplexValueStart(null, null, eventClz);
      r.readValue(context.get(RecordingStream.class), eventClz);
      builder.onComplexValueEnd(null, null, eventClz);
      value = builder.getRoot();
    } catch (Exception e) {
      EventDecodingException failure =
          new EventDecodingException(
              eventClz != null ? eventClz.getName() : null,
              typeId,
              context.getChunkIndex(),
              eventStartPos,
              rawSize,
              e);
      builder.reset(); // drop whatever the failed event left on the builder's stack
      if (!onDecodeError(failure)) {
        throw failure;
      }
      // Skipped. StreamingChunkParser repositions to eventStartPos + rawSize after onEvent returns
      // true, so the next event is read from its own start whatever the decoder consumed.
      return !ctl.isAborted()
          && (delegate == null
              || delegate.onEvent(context, typeId, eventStartPos, rawSize, payloadSize));
    }
    // Outside the try: an exception from the handler is the handler's, not a decoding failure.
    onEventValue(eventClz, value, ctl, selection);
    return !ctl.isAborted()
        && (delegate == null
            || delegate.onEvent(context, typeId, eventStartPos, rawSize, payloadSize));
  }

  @Override
  public final void onRecordingStart(ParserContext context) {
    // A listener instance may be handed to more than one parse; each starts un-aborted.
    aborted.set(false);
    if (delegate != null) {
      delegate.onRecordingStart(context);
    } else {
      ChunkParserListener.super.onRecordingStart(context);
    }
  }

  @Override
  public final boolean onCheckpoint(ParserContext context, CheckpointEvent checkpoint) {
    if (aborted.get()) {
      // Aborted while this chunk's constant pools are being read: skip the rest of the chain.
      return false;
    }
    return delegate != null
        ? delegate.onCheckpoint(context, checkpoint)
        : ChunkParserListener.super.onCheckpoint(context, checkpoint);
  }

  @Override
  public final void onRecordingEnd(ParserContext context) {
    if (delegate != null) {
      delegate.onRecordingEnd(context);
    } else {
      ChunkParserListener.super.onRecordingEnd(context);
    }
  }

  /**
   * Called when an event's payload cannot be decoded, on the thread parsing its chunk.
   *
   * <p>Chunks are decoded in parallel, so this can be called concurrently from several threads and
   * must be thread-safe.
   *
   * <p>When it returns {@code true}, the delegate listener's {@code onEvent} is still called for
   * the skipped event (its position and size are valid); {@link #onEventValue} is not.
   *
   * @param failure names the event type, chunk and position; its cause is the decoder's reason
   * @return {@code true} to skip the event and continue with the next one, {@code false} to fail
   *     the parse with {@code failure}. The default fails the parse.
   */
  protected boolean onDecodeError(EventDecodingException failure) {
    return false;
  }

  /**
   * Called when an event value is processed.
   *
   * <p>This method is called for each event value that is successfully parsed and should be
   * implemented by subclasses to handle the event data.
   *
   * @param type the metadata class type of the event
   * @param value the parsed event value as a map
   * @param ctl parser {@linkplain Control} object
   */
  protected abstract void onEventValue(MetadataClass type, Map<String, Object> value, Control ctl);

  /**
   * Decides, before an event is decoded, whether anything wants it.
   *
   * <p>Called on the chunk's thread for every event whose type the chunk's metadata declares. The
   * default wants every event.
   *
   * @param context the chunk's context
   * @param typeId the event's type id, local to the chunk
   * @param type the event's type
   * @return {@code null} to skip the event without decoding it; anything else to decode it, and
   *     that object is handed back to {@link #onEventValue(MetadataClass, Map, Control, Object)}
   */
  protected Object select(ParserContext context, long typeId, MetadataClass type) {
    return Boolean.TRUE;
  }

  /**
   * {@link #select(ParserContext, long, MetadataClass)} with the event's size and the parse's
   * control, called with the chunk's {@code RecordingStream} at the start of the event's payload.
   * An override may read from the stream to look at the payload. When it returns a selection it
   * must leave the stream at that position, for the event is decoded from there; when it returns
   * {@code null} it may leave the stream anywhere within the event, and the stream is put back at
   * the payload's start before the chunk parser listener sees the event. The default calls {@link
   * #select(ParserContext, long, MetadataClass)}.
   *
   * @param size the event's size in bytes, header included
   * @param ctl the control object for this parsing session
   */
  protected Object select(
      ParserContext context, long typeId, MetadataClass type, long size, Control ctl) {
    return select(context, typeId, type);
  }

  /**
   * Called for each decoded event with what {@link #select} returned for it. The default ignores
   * the selection and calls {@link #onEventValue(MetadataClass, Map, Control)}.
   *
   * @param type the metadata class type of the event
   * @param value the decoded event
   * @param ctl the control object for this parsing session
   * @param selection the non-null object {@link #select} returned for this event
   */
  protected void onEventValue(
      MetadataClass type, Map<String, Object> value, Control ctl, Object selection) {
    onEventValue(type, value, ctl);
  }
}
