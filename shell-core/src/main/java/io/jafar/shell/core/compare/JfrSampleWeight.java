package io.jafar.shell.core.compare;

/**
 * The field that weighs each event of a JFR sample type in a comparison, for the types where an
 * event is not simply one sample (decision D6 of the cross-format design; {@code
 * doc/plans/sample-weights.md}). Every other type weighs 1 per event, and counts 1 per event.
 *
 * @param field the event field holding the weight
 * @param unit the unit of the weights, as {@link RecordingProfile#sampleUnit()} names it
 * @param counts whether the field also gives the observation count: true when an event folds that
 *     many samples into one, so each folded sample is one observation; false when the field is an
 *     amount and each event is one observation
 */
record JfrSampleWeight(String field, String unit, boolean counts) {

  /**
   * The weighting of {@code eventType}, or {@code null} when each event weighs 1:
   *
   * <ul>
   *   <li>async-profiler's {@code profiler.WallClockSample}: its unsigned {@code samples} field
   *       folds that many wall-clock samples of one thread into one event, so it is both the weight
   *       and the count. {@code ap-wall.jfr} (pprof-shell's real fixtures): 296 events, {@code
   *       sum(samples)} 945, the 945 samples of its {@code jfrconv} pprof conversion.
   *   <li>{@code jdk.ObjectAllocationSample}: its {@code weight} field, which the JDK declares
   *       {@code @DataAmount("BYTES")}: the bytes the thread allocated since its previous sample.
   *       It is the weight, so shares are shares of bytes ({@link SamplerKind#ALLOC_BYTES}); each
   *       event is one observation. The JDK throttles the event by rate, not by bytes, so counting
   *       one per event misstates shares: in {@code jdk-alloc-sample.jfr} (shell-core's test
   *       resources) a thread that allocated 62.0% of the bytes has 80.7% of the events and 61.9%
   *       of the weight.
   *   <li>{@code datadog.ExecutionSample}: its {@code weight} field ({@code @Label("Sample
   *       weight")}, no unit); each event is one observation. In the one Datadog recording checked
   *       ({@code tck-test.jfr}, ddprof 1.34.0) every one of its 14,202 events has weight 1, and
   *       the producer's source writes 1 for every CPU sample (java-profiler 1.34.0 to 1.53.0;
   *       {@code doc/plans/sample-weights.md} section 6), so this changes no share.
   *   <li>{@code datadog.MethodSample}: its {@code weight} field is, from java-profiler 1.46.0 on,
   *       1 plus the wall-clock samples of a blocked thread skipped since the last one recorded
   *       (one in ten is recorded), so like {@code profiler.WallClockSample}'s {@code samples} it
   *       is both the weight and the count. Before 1.46.0 every weight is 1 ({@code tck-test.jfr},
   *       1.34.0: all 12,813).
   * </ul>
   */
  static JfrSampleWeight forJfrEventType(String eventType) {
    if (eventType == null) {
      return null;
    }
    return switch (eventType) {
      case "profiler.WallClockSample" -> new JfrSampleWeight("samples", "count", true);
      case "jdk.ObjectAllocationSample" -> new JfrSampleWeight("weight", "bytes", false);
      case "datadog.ExecutionSample" -> new JfrSampleWeight("weight", "count", false);
      case "datadog.MethodSample" -> new JfrSampleWeight("weight", "count", true);
      default -> null;
    };
  }

  /**
   * The weight {@code value} gives, or {@code -1} when it gives none: not a number, or negative. An
   * {@code Integer} is read unsigned, as async-profiler declares {@code samples}.
   */
  static long weightOf(Object value) {
    if (value instanceof Integer i) {
      return Integer.toUnsignedLong(i);
    }
    if (value instanceof Number n && n.longValue() >= 0) {
      return n.longValue();
    }
    return -1;
  }

  /** How the weights and counts were read, for the side's description. */
  String describe() {
    return counts
        ? "weights and counts: the " + field + " field (samples folded into one event)"
        : "weights: the "
            + field
            + " field"
            + ("count".equals(unit) ? "" : " (" + unit + ")")
            + "; counts: one per event";
  }
}
