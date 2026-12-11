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
   * </ul>
   */
  static JfrSampleWeight forJfrEventType(String eventType) {
    if (eventType == null) {
      return null;
    }
    return switch (eventType) {
      case "profiler.WallClockSample" -> new JfrSampleWeight("samples", "count", true);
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
        : "weights: the " + field + " field (" + unit + "); counts: one per event";
  }
}
