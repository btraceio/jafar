package io.jafar.shell.jfrpath;

import io.jafar.parser.TimeRange;
import java.util.List;
import java.util.Locale;

/**
 * The range of {@code startTime} values a query's filter can accept, for the parser to skip chunks
 * by ({@link io.jafar.parser.api.UntypedJafarParser#handle(io.jafar.parser.TypeFilter, TimeRange,
 * io.jafar.parser.api.UntypedJafarParser.EventHandler)}).
 *
 * <p>The range is only ever wider than the filter, never narrower: the filter is still evaluated on
 * every event that is read, so a range that is too wide costs time and one that is too narrow loses
 * rows. Whatever this class does not recognise therefore contributes no bound:
 *
 * <ul>
 *   <li>only the event's own {@code startTime} field counts, compared with a literal;
 *   <li>{@code a and b} narrows to both, {@code a or b} widens to cover both, {@code not} is
 *       ignored;
 *   <li>an argument that cannot be read as a time yields no bound, and the filter reports the
 *       problem as it always did, when it meets an event.
 * </ul>
 *
 * <p>Times are converted by the same {@link TimeFormats} methods {@link MatchEngine} uses.
 */
final class StartTimeBounds {
  private static final List<String> START_TIME = List.of("startTime");

  private StartTimeBounds() {}

  /** The start times that can satisfy all of {@code predicates}, which are combined with AND. */
  static TimeRange of(List<JfrPath.Predicate> predicates) {
    TimeRange range = TimeRange.all();
    for (JfrPath.Predicate predicate : predicates) {
      range = range.intersect(of(predicate));
    }
    return range;
  }

  /**
   * The start times at which all of {@code predicates} certainly hold, when they test nothing but
   * the event's {@code startTime}; {@code null} when any of them tests anything else, or one this
   * class cannot read exactly. The opposite of {@link #of}: never wider than the filter, so an
   * event whose start time is in the range is certainly accepted, and a range that is too narrow
   * only costs a read. A ranged {@code count()} counts the chunks whose events all start in it from
   * the recording's index without reading them.
   *
   * <p>Understood: {@code startTime} compared with a number ({@code > >= < <=}), {@code and}, and
   * {@code after}, {@code before}, {@code between} and {@code on} with literal arguments. Not
   * understood, so {@code null}: {@code or}, {@code not}, {@code =} and {@code !=}, a string
   * compared with {@code <}, any other field or function.
   */
  static TimeRange inner(List<JfrPath.Predicate> predicates) {
    if (predicates.isEmpty()) {
      return null; // count() without a filter has its own path
    }
    TimeRange range = TimeRange.all();
    try {
      for (JfrPath.Predicate predicate : predicates) {
        TimeRange one = innerOf(predicate);
        if (one == null) {
          return null;
        }
        range = range.intersect(one);
      }
    } catch (RuntimeException unreadable) {
      return null; // the filter reports it when it meets an event, as it always did
    }
    return range;
  }

  private static TimeRange innerOf(JfrPath.Predicate predicate) {
    if (predicate instanceof JfrPath.FieldPredicate fp) {
      if (!START_TIME.equals(fp.fieldPath)
          || (fp.matchMode != null && fp.matchMode != JfrPath.MatchMode.ANY)) {
        return null;
      }
      return innerComparison(fp.op, fp.literal);
    }
    if (predicate instanceof JfrPath.ExprPredicate ep) {
      return innerOf(ep.expr);
    }
    return null;
  }

  private static TimeRange innerOf(JfrPath.BoolExpr expr) {
    if (expr instanceof JfrPath.CompExpr ce) {
      return ce.lhs instanceof JfrPath.PathRef ref && START_TIME.equals(ref.path)
          ? innerComparison(ce.op, ce.literal)
          : null;
    }
    if (expr instanceof JfrPath.LogicalExpr le && le.op == JfrPath.LogicalExpr.Lop.AND) {
      TimeRange left = innerOf(le.left);
      TimeRange right = left == null ? null : innerOf(le.right);
      return right == null ? null : left.intersect(right);
    }
    if (expr instanceof JfrPath.FuncBoolExpr fb) {
      return innerFunction(fb);
    }
    return null; // or, not, and anything added later
  }

  /**
   * {@code startTime <op> literal}, which the filter decides on doubles ({@code
   * Coerce.compareNumeric}). Every long at or past {@link #ceil} (at or before {@link #floor})
   * converts to a double at or past (before) the literal's, since the conversion is monotonic and
   * those bounds are a whole double step beyond the literal where doubles are more than 1 apart;
   * one more makes a strict comparison strict.
   */
  private static TimeRange innerComparison(JfrPath.Op op, Object literal) {
    if (!(literal instanceof Number n) || !representable(n)) {
      return null;
    }
    return switch (op) {
      case GE -> TimeRange.since(ceil(n));
      case GT -> TimeRange.since(ceil(n) + 1);
      case LE -> TimeRange.until(floor(n));
      case LT -> TimeRange.until(floor(n) - 1);
      default -> null; // = and != hold at single values or almost everywhere: not a range
    };
  }

  /** As {@code MatchEngine} evaluates these functions on an event's {@code startTime}. */
  private static TimeRange innerFunction(JfrPath.FuncBoolExpr fb) {
    List<JfrPath.Arg> args = fb.args;
    if (args.isEmpty()
        || !(args.get(0) instanceof JfrPath.PathArg field)
        || !START_TIME.equals(field.path)) {
      return null;
    }
    for (int i = 1; i < args.size(); i++) {
      if (!(args.get(i) instanceof JfrPath.LiteralArg)) {
        return null;
      }
    }
    switch (fb.name.toLowerCase(Locale.ROOT)) {
      case "after": // value > threshold, on longs
        return args.size() == 2
            ? TimeRange.since(Math.addExact(TimeFormats.timeArgument(literal(args, 1)), 1))
            : null;
      case "before": // value < threshold, on longs
        return args.size() == 2
            ? TimeRange.until(Math.subtractExact(TimeFormats.timeArgument(literal(args, 1)), 1))
            : null;
      case "on": // first instant of the day <= value < first instant of the next, on longs
        if (args.size() != 2) {
          return null;
        }
        long[] day = TimeFormats.dayBounds(String.valueOf(literal(args, 1)));
        return TimeRange.between(day[0], day[1] - 1);
      case "between":
        if (args.size() != 3) {
          return null;
        }
        Object lo = literal(args, 1);
        Object hi = literal(args, 2);
        if (lo instanceof String && hi instanceof String) { // on longs, both inclusive
          return TimeRange.between(
              TimeFormats.parseEpochNanos((String) lo), TimeFormats.parseEpochNanos((String) hi));
        }
        if (lo instanceof Number l
            && hi instanceof Number h
            && representable(l)
            && representable(h)) { // on doubles, both inclusive
          return TimeRange.between(ceil(l), floor(h));
        }
        return null;
      default:
        return null;
    }
  }

  /**
   * Whether {@link #floor} and {@link #ceil} of {@code n}, and one past them, are longs that
   * convert back to doubles on the right side of {@code n}: a finite value well inside the long
   * range.
   */
  private static boolean representable(Number n) {
    double d = n.doubleValue();
    return Double.isFinite(d) && Math.abs(d) < 0x1p62;
  }

  private static TimeRange of(JfrPath.Predicate predicate) {
    try {
      if (predicate instanceof JfrPath.FieldPredicate fp) {
        return START_TIME.equals(fp.fieldPath) ? comparison(fp.op, fp.literal) : TimeRange.all();
      }
      if (predicate instanceof JfrPath.ExprPredicate ep) {
        return of(ep.expr);
      }
    } catch (RuntimeException unreadable) {
      // An argument the filter cannot read either; it says so when it evaluates an event.
    }
    return TimeRange.all();
  }

  private static TimeRange of(JfrPath.BoolExpr expr) {
    if (expr instanceof JfrPath.CompExpr ce) {
      return ce.lhs instanceof JfrPath.PathRef ref && START_TIME.equals(ref.path)
          ? comparison(ce.op, ce.literal)
          : TimeRange.all();
    }
    if (expr instanceof JfrPath.LogicalExpr le) {
      TimeRange left = ofGuarded(le.left);
      TimeRange right = ofGuarded(le.right);
      return le.op == JfrPath.LogicalExpr.Lop.AND ? left.intersect(right) : cover(left, right);
    }
    if (expr instanceof JfrPath.FuncBoolExpr fb) {
      return function(fb);
    }
    return TimeRange.all(); // NotExpr and anything added later
  }

  /** One side of {@code and}/{@code or}: unreadable on its own, without spoiling the other side. */
  private static TimeRange ofGuarded(JfrPath.BoolExpr expr) {
    try {
      return of(expr);
    } catch (RuntimeException unreadable) {
      return TimeRange.all();
    }
  }

  private static TimeRange cover(TimeRange a, TimeRange b) {
    return TimeRange.between(
        Math.min(a.fromEpochNanos(), b.fromEpochNanos()),
        Math.max(a.toEpochNanos(), b.toEpochNanos()));
  }

  /**
   * {@code startTime <op> literal}. The filter compares numbers as doubles, which near today's
   * epoch nanoseconds are 256 ns apart, so the bound is widened by one double step ({@link
   * #floor}); a strict comparison becomes an inclusive bound, which is wider.
   */
  private static TimeRange comparison(JfrPath.Op op, Object literal) {
    if (!(literal instanceof Number n)) {
      return TimeRange.all();
    }
    long floor = floor(n);
    long ceil = ceil(n);
    return switch (op) {
      case GT, GE -> TimeRange.since(floor);
      case LT, LE -> TimeRange.until(ceil);
      case EQ -> TimeRange.between(floor, ceil);
      default -> TimeRange.all();
    };
  }

  private static TimeRange function(JfrPath.FuncBoolExpr fb) {
    List<JfrPath.Arg> args = fb.args;
    if (args.isEmpty()
        || !(args.get(0) instanceof JfrPath.PathArg field)
        || !START_TIME.equals(field.path)) {
      return TimeRange.all();
    }
    for (int i = 1; i < args.size(); i++) {
      if (!(args.get(i) instanceof JfrPath.LiteralArg)) {
        return TimeRange.all(); // compared with another field of the event: no fixed bound
      }
    }
    switch (fb.name.toLowerCase(Locale.ROOT)) {
      case "after":
        return args.size() == 2
            ? TimeRange.since(TimeFormats.timeArgument(literal(args, 1)))
            : all();
      case "before":
        return args.size() == 2
            ? TimeRange.until(TimeFormats.timeArgument(literal(args, 1)))
            : all();
      case "on":
        if (args.size() != 2) {
          return all();
        }
        long[] day = TimeFormats.dayBounds(String.valueOf(literal(args, 1)));
        return TimeRange.between(day[0], day[1]);
      case "between":
        if (args.size() != 3) {
          return all();
        }
        Object lo = literal(args, 1);
        Object hi = literal(args, 2);
        if (lo instanceof String && hi instanceof String) {
          return TimeRange.between(
              TimeFormats.parseEpochNanos((String) lo), TimeFormats.parseEpochNanos((String) hi));
        }
        if (lo instanceof Number l && hi instanceof Number h) {
          return TimeRange.between(floor(l), ceil(h));
        }
        return all(); // mixed: the filter coerces both to doubles in its own way
      default:
        return all();
    }
  }

  private static TimeRange all() {
    return TimeRange.all();
  }

  private static Object literal(List<JfrPath.Arg> args, int index) {
    return ((JfrPath.LiteralArg) args.get(index)).value;
  }

  /**
   * The smallest start time a comparison with {@code n} can accept. The filter compares the event's
   * value and the literal as doubles ({@code Coerce.compareNumeric}), which near today's epoch
   * nanoseconds are 256 ns apart, so an event on the other side of the literal can compare equal to
   * it: on tck-test.jfr, {@code startTime <= 1765998909896267350} accepts the event at
   * 1765998909896267351. Beyond 2^53, where doubles are more than 1 apart, the bound therefore goes
   * a whole step (one ulp) past the literal's double. (A recording index skips chunks by these
   * bounds exactly; the 1 s margin of time pruning used to hide the difference.)
   */
  private static long floor(Number n) {
    double d = n.doubleValue();
    long exact = isIntegral(n) ? n.longValue() : (long) Math.floor(d);
    return Math.ulp(d) < 1 ? exact : Math.min(exact, (long) Math.floor(d - Math.ulp(d)));
  }

  /** The largest start time a comparison with {@code n} can accept; see {@link #floor}. */
  private static long ceil(Number n) {
    double d = n.doubleValue();
    long exact = isIntegral(n) ? n.longValue() : (long) Math.ceil(d);
    return Math.ulp(d) < 1 ? exact : Math.max(exact, (long) Math.ceil(d + Math.ulp(d)));
  }

  private static boolean isIntegral(Number n) {
    return n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte;
  }
}
