package io.jafar.virel;

/** How a chunk starts: its time base, its writer id, and whether it streams. */
public final class ChunkOptions {
  final long startNanos;
  final long startTicks;
  final long ticksPerSecond;
  final long writerId;
  final boolean streaming;

  private ChunkOptions(Builder b) {
    this.startNanos = b.startNanos;
    this.startTicks = b.startTicks;
    this.ticksPerSecond = b.ticksPerSecond;
    this.writerId = b.writerId;
    this.streaming = b.streaming;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builds {@link ChunkOptions}. */
  public static final class Builder {
    private long startNanos;
    private long startTicks;
    private long ticksPerSecond = 1_000_000_000L;
    private long writerId;
    private boolean streaming;

    private Builder() {}

    /** The chunk start, in nanoseconds since the epoch. */
    public Builder startNanos(long v) {
      this.startNanos = v;
      return this;
    }

    /**
     * The producer's tick counter at the chunk start. Informational: native event ticks are
     * relative to the chunk start (spec section 4.2).
     */
    public Builder startTicks(long v) {
      this.startTicks = v;
      return this;
    }

    /** Ticks per second, positive (default 1e9: ticks are nanoseconds). */
    public Builder ticksPerSecond(long v) {
      this.ticksPerSecond = v;
      return this;
    }

    /** An id for the producer, written into the header (default 0). */
    public Builder writerId(long v) {
      this.writerId = v;
      return this;
    }

    /**
     * A streaming chunk: its header is written once, with size 0, and readers find its end by
     * walking to END_OF_PARTITION (spec section 3.9.6). Works on every sink; required on sinks that
     * cannot patch ({@link VirelSink#stream}, {@link ContainerSink}). Default false: a finalized
     * chunk, whose header is filled in when it ends.
     */
    public Builder streaming(boolean v) {
      this.streaming = v;
      return this;
    }

    public ChunkOptions build() {
      if (ticksPerSecond <= 0) {
        throw new IllegalArgumentException("VIREL chunk: ticksPerSecond must be positive");
      }
      return new ChunkOptions(this);
    }
  }
}
