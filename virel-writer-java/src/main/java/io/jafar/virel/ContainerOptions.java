package io.jafar.virel;

/** What a {@link ContainerSink} declares about the container and its one stream. */
public final class ContainerOptions {
  final long containerId;
  final int streamId;
  final String format;
  final String label;

  private ContainerOptions(Builder b) {
    this.containerId = b.containerId;
    this.streamId = b.streamId;
    this.format = b.format;
    this.label = b.label;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builds {@link ContainerOptions}. */
  public static final class Builder {
    private long containerId;
    private int streamId = 1;
    private String format = "virel";
    private String label;

    private Builder() {}

    /** The id in the container header (default 0). */
    public Builder containerId(long id) {
      this.containerId = id;
      return this;
    }

    /** The stream id, non-zero (default 1). An unsigned 32-bit value. */
    public Builder streamId(int id) {
      this.streamId = id;
      return this;
    }

    /** The stream's {@code format} descriptor entry (default {@code virel}: native chunks). */
    public Builder format(String format) {
      this.format = format;
      return this;
    }

    /** A human-readable label for the stream (default none). */
    public Builder label(String label) {
      this.label = label;
      return this;
    }

    public ContainerOptions build() {
      if (streamId == 0) {
        throw new IllegalArgumentException("VIREL container: stream id must be non-zero");
      }
      if (format == null || format.isEmpty()) {
        throw new IllegalArgumentException("VIREL container: format must be non-empty");
      }
      return new ContainerOptions(this);
    }
  }
}
