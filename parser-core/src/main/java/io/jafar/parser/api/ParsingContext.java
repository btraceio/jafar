package io.jafar.parser.api;

import io.jafar.parser.impl.ParsingContextImpl;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * Cross-recording context. Implementation specific, but allows sharing computationally intensive
 * resources between parsing sessions.
 *
 * <p>Reuse a single {@code ParsingContext} across multiple parser instances to enable caching and
 * reduce initialization overhead.
 *
 * <p>The parser automatically detects metadata compatibility through fingerprinting and safely
 * reuses generated handler classes across recordings with identical metadata structures. This
 * eliminates metaspace bloat and significantly improves parsing performance through JIT compilation
 * benefits when handlers are reused across multiple parsing sessions.
 *
 * <p>Handler classes accumulate JIT optimizations with each use, typically achieving 2-3x
 * throughput improvement after warm-up when parsing recordings with compatible metadata.
 *
 * <p>Untyped parsers share too. When the generated reader is in use ({@code parser-codegen} on the
 * classpath), every untyped parser made from one context, every {@code run()} of each, and every
 * {@link #withParallelism(int)} view of the context use one cache of generated event deserializers:
 * an event type is generated once per context and strategy, and reused whenever a later chunk or
 * recording declares it with the same ids and layout. The number of cached deserializers is
 * bounded; a context that has met more distinct layouts than the bound starts its cache afresh.
 * Parsers opened without a context ({@code UntypedJafarParser.open(path)}) share nothing between
 * parses.
 */
public interface ParsingContext {
  /**
   * Create a new instance of ParsingContext.
   *
   * @return a new instance of ParsingContext
   */
  static ParsingContext create() {
    return new ParsingContextImpl();
  }

  /**
   * Creates a new instance of a {@link TypedJafarParser} for the given path.
   *
   * @param path the path to the recording
   * @return a new {@link TypedJafarParser} instance
   */
  TypedJafarParser newTypedParser(Path path);

  /**
   * Creates a new instance of an {@link UntypedJafarParser} for the given path.
   *
   * <p>Uses {@link UntypedStrategy#SPARSE_ACCESS} by default.
   *
   * @param path the path to the recording
   * @return a new {@link UntypedJafarParser} instance
   */
  UntypedJafarParser newUntypedParser(Path path);

  /**
   * Creates a new instance of an {@link UntypedJafarParser} for the given path with a specific
   * optimization strategy.
   *
   * <p>Different access patterns benefit from different deserialization strategies:
   *
   * <ul>
   *   <li>{@link UntypedStrategy#SPARSE_ACCESS} - Optimized for accessing 1-5 fields per event
   *       (filtering, sampling)
   *   <li>{@link UntypedStrategy#FULL_ITERATION} - Optimized for iterating all fields (bulk export,
   *       conversion)
   *   <li>{@link UntypedStrategy#AUTO} - Auto-detect access pattern (future feature)
   * </ul>
   *
   * @param path the path to the recording
   * @param strategy the optimization strategy
   * @return a new {@link UntypedJafarParser} instance
   */
  UntypedJafarParser newUntypedParser(Path path, UntypedStrategy strategy);

  /**
   * Creates a typed parser for a recording held in memory: the bytes between the buffer's position
   * and its limit. For a caller that already has the recording, such as a server that received it
   * over the network: no file is written or mapped, so no mapping outlives the parser. The memory
   * is the buffer's and is released when the buffer is.
   *
   * <p>The buffer's position and limit are not changed. Its content is read in place, not copied:
   * it must not change until the parser is closed and every value obtained from it is no longer
   * used, because references into constant pools are resolved on first use. A recording larger than
   * a buffer can hold (2 GiB) must be parsed from a file.
   *
   * <p>The default implementation throws {@link UnsupportedOperationException}, so that existing
   * implementations of this interface keep compiling; contexts created by {@link #create()} support
   * it.
   *
   * @param recording the buffer holding an uncompressed JFR recording
   * @return a new typed parser
   * @throws UnsupportedOperationException if this implementation does not support it
   */
  default TypedJafarParser newTypedParser(ByteBuffer recording) {
    throw new UnsupportedOperationException(
        getClass().getName() + " does not support parsing from a buffer");
  }

  /**
   * Creates an untyped parser for a recording held in memory, with the default strategy. See {@link
   * #newTypedParser(ByteBuffer)} for how the buffer is used. Such a parser cannot build a recording
   * index ({@link UntypedJafarParser#buildIndex()} throws {@link UnsupportedOperationException}):
   * an index answers for a file.
   *
   * @param recording the buffer holding an uncompressed JFR recording
   * @return a new untyped parser
   * @throws UnsupportedOperationException if this implementation does not support it
   */
  default UntypedJafarParser newUntypedParser(ByteBuffer recording) {
    throw new UnsupportedOperationException(
        getClass().getName() + " does not support parsing from a buffer");
  }

  /**
   * Creates an untyped parser for a recording held in memory, with the given strategy. See {@link
   * #newUntypedParser(ByteBuffer)}.
   *
   * @param recording the buffer holding an uncompressed JFR recording
   * @param strategy the optimization strategy for parsing
   * @return a new untyped parser
   * @throws UnsupportedOperationException if this implementation does not support it
   */
  default UntypedJafarParser newUntypedParser(ByteBuffer recording, UntypedStrategy strategy) {
    throw new UnsupportedOperationException(
        getClass().getName() + " does not support parsing from a buffer");
  }

  /**
   * Returns a context that shares this context's cached resources but whose parsers read chunks on
   * {@code parallelism} threads instead of the default {@code availableProcessors}.
   *
   * <p>With {@code withParallelism(1)} a parser delivers events strictly one at a time, in the
   * order they appear in the file, chunk after chunk, and every handler call is complete before
   * {@code run()} returns. Handlers then need no synchronization of their own. Handlers are still
   * called on a parser-owned thread, not on the thread that called {@code run()}. With any larger
   * value, chunks are parsed concurrently: handlers must be thread-safe, events keep file order
   * only within one chunk, and there is no order between chunks.
   *
   * <p>This context is not changed; parsers already created from it keep their setting.
   *
   * <p>The default implementation throws {@link UnsupportedOperationException}, so that existing
   * implementations of this interface keep compiling; contexts created by {@link #create()} support
   * it.
   *
   * @param parallelism the number of chunk parsing threads, at least 1
   * @return a context sharing this context's resources, with the given parallelism
   * @throws IllegalArgumentException if {@code parallelism} is less than 1
   * @throws UnsupportedOperationException if this implementation does not support it
   */
  default ParsingContext withParallelism(int parallelism) {
    throw new UnsupportedOperationException(
        getClass().getName() + " does not support withParallelism");
  }

  /**
   * The number of chunk parsing threads requested with {@link #withParallelism(int)}.
   *
   * <p>Code that reads a recording with this context's settings but without one of its parsers uses
   * this to size its own chunk pool.
   *
   * @return the requested number of chunk parsing threads, or {@code 0} when none was requested and
   *     the default, {@code availableProcessors}, applies
   */
  default int parallelism() {
    return 0;
  }

  /**
   * Returns the uptime of the parsing context in nanoseconds.
   *
   * <p>Measures cumulative time since creation, across all parser sessions using this context.
   *
   * @return the uptime in nanoseconds
   */
  long uptime();
}
