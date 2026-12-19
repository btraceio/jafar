package io.jafar.shell.jfrpath;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class JfrPathParserTest {

  /** Was "Unknown pipeline function: crossref" although the evaluator advertised the operator. */
  @Test
  void parsesCrossref() {
    for (String q :
        new String[] {
          "constants/jdk.types.StackTrace | crossref()",
          "constants/jdk.types.StackTrace|CrossRef()",
          "constants/jdk.types.StackTrace | crossref"
        }) {
      JfrPath.Query query = JfrPathParser.parse(q);
      assertEquals(JfrPath.Root.CONSTANTS, query.root, q);
      assertEquals(java.util.List.of("jdk.types.StackTrace"), query.segments, q);
      assertEquals(1, query.pipeline.size(), q);
      assertInstanceOf(JfrPath.CrossrefOp.class, query.pipeline.get(0), q);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> JfrPathParser.parse("constants/jdk.types.StackTrace | crossref(x)"));
  }

  /** A dotted field name in backticks is one segment; unquoted, the dots split it into a path. */
  @Test
  void backtickQuotedFieldNameIsOneSegment() {
    var gb =
        (JfrPath.GroupByOp)
            JfrPathParser.parse("events/datadog.MethodSample | groupBy(`_dd.trace.operation`)")
                .pipeline
                .get(0);
    assertEquals(java.util.List.of("_dd.trace.operation"), gb.keyPath);

    var unquoted =
        (JfrPath.GroupByOp)
            JfrPathParser.parse("events/datadog.MethodSample | groupBy(_dd.trace.operation)")
                .pipeline
                .get(0);
    assertEquals(java.util.List.of("_dd", "trace", "operation"), unquoted.keyPath);

    // Nested after a quoted segment, and in a filter
    var nested =
        (JfrPath.GroupByOp)
            JfrPathParser.parse("events/x | groupBy(ctx/`a.b`/name)").pipeline.get(0);
    assertEquals(java.util.List.of("ctx", "a.b", "name"), nested.keyPath);

    var q = JfrPathParser.parse("events/x[`_dd.trace.operation` ~ \"servlet\"]");
    var pred = q.predicates.get(0);
    java.util.List<String> path =
        pred instanceof JfrPath.FieldPredicate p
            ? p.fieldPath
            : ((JfrPath.PathRef) ((JfrPath.CompExpr) ((JfrPath.ExprPredicate) pred).expr).lhs).path;
    assertEquals(java.util.List.of("_dd.trace.operation"), path);

    // A '-' inside backticks is part of the name, not a subtraction
    var dashed =
        (JfrPath.GroupByOp) JfrPathParser.parse("events/x | groupBy(`a-b.c`)").pipeline.get(0);
    assertEquals(java.util.List.of("a-b.c"), dashed.keyPath);

    assertThrows(
        IllegalArgumentException.class, () -> JfrPathParser.parse("events/x | groupBy(`a.b)"));
    assertThrows(
        IllegalArgumentException.class, () -> JfrPathParser.parse("events/x | groupBy(``)"));
  }

  @Test
  void parsesRootSegmentsAndSimpleFilter() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample[thread/name~\"main\"]");
    assertEquals(JfrPath.Root.EVENTS, q.root);
    assertEquals(1, q.segments.size());
    assertEquals("jdk.ExecutionSample", q.segments.get(0));
    assertEquals(1, q.predicates.size());
    var pred = q.predicates.get(0);
    if (pred instanceof JfrPath.FieldPredicate p) {
      assertEquals(JfrPath.Op.REGEX, p.op);
      assertEquals("main", p.literal);
      assertEquals(2, p.fieldPath.size());
      assertEquals("thread", p.fieldPath.get(0));
      assertEquals("name", p.fieldPath.get(1));
    } else if (pred instanceof JfrPath.ExprPredicate ep) {
      assertTrue(ep.expr instanceof JfrPath.CompExpr);
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(JfrPath.Op.REGEX, ce.op);
      assertEquals("main", ce.literal);
      assertTrue(ce.lhs instanceof JfrPath.PathRef);
      var pr = (JfrPath.PathRef) ce.lhs;
      assertEquals(java.util.List.of("thread", "name"), pr.path);
    } else {
      fail("Unexpected predicate type: " + pred.getClass());
    }
  }

  @Test
  void parsesNumericComparison() {
    var q = JfrPathParser.parse("events/jdk.FileRead[bytes>1000]");
    var pred2 = q.predicates.get(0);
    if (pred2 instanceof JfrPath.FieldPredicate p) {
      assertEquals(JfrPath.Op.GT, p.op);
      assertTrue(p.literal instanceof Number);
    } else if (pred2 instanceof JfrPath.ExprPredicate ep) {
      assertTrue(ep.expr instanceof JfrPath.CompExpr);
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(JfrPath.Op.GT, ce.op);
      assertTrue(ce.literal instanceof Number);
      assertTrue(ce.lhs instanceof JfrPath.PathRef);
    } else {
      fail("Unexpected predicate type: " + pred2.getClass());
    }
  }

  @Test
  void parsesRegexFilterWithEqualsTilde() {
    var q = JfrPathParser.parse("events/jdk.GarbageCollection[name=~\".*Young.*\"]");
    assertEquals(JfrPath.Root.EVENTS, q.root);
    assertEquals(1, q.segments.size());
    assertEquals("jdk.GarbageCollection", q.segments.get(0));
    assertEquals(1, q.predicates.size());
    var pred = q.predicates.get(0);
    if (pred instanceof JfrPath.FieldPredicate p) {
      assertEquals(JfrPath.Op.REGEX, p.op);
      assertEquals(".*Young.*", p.literal);
      assertEquals(1, p.fieldPath.size());
      assertEquals("name", p.fieldPath.get(0));
    } else if (pred instanceof JfrPath.ExprPredicate ep) {
      assertTrue(ep.expr instanceof JfrPath.CompExpr);
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(JfrPath.Op.REGEX, ce.op);
      assertEquals(".*Young.*", ce.literal);
      assertTrue(ce.lhs instanceof JfrPath.PathRef);
      var pr = (JfrPath.PathRef) ce.lhs;
      assertEquals(java.util.List.of("name"), pr.path);
    } else {
      fail("Unexpected predicate type: " + pred.getClass());
    }
  }

  @Test
  void parsesMultipleChainedFilters() {
    var q =
        JfrPathParser.parse("events/jdk.GarbageCollection[name=~\".*Young.*\"][duration>50000000]");
    assertEquals(JfrPath.Root.EVENTS, q.root);
    assertEquals(1, q.segments.size());
    assertEquals("jdk.GarbageCollection", q.segments.get(0));
    assertEquals(2, q.predicates.size());

    // First predicate: regex filter
    var pred1 = q.predicates.get(0);
    if (pred1 instanceof JfrPath.FieldPredicate p) {
      assertEquals(JfrPath.Op.REGEX, p.op);
      assertEquals(".*Young.*", p.literal);
      assertEquals(1, p.fieldPath.size());
      assertEquals("name", p.fieldPath.get(0));
    } else if (pred1 instanceof JfrPath.ExprPredicate ep) {
      assertTrue(ep.expr instanceof JfrPath.CompExpr);
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(JfrPath.Op.REGEX, ce.op);
      assertEquals(".*Young.*", ce.literal);
    }

    // Second predicate: numeric comparison
    var pred2 = q.predicates.get(1);
    if (pred2 instanceof JfrPath.FieldPredicate p) {
      assertEquals(JfrPath.Op.GT, p.op);
      assertTrue(p.literal instanceof Number);
      assertEquals(1, p.fieldPath.size());
      assertEquals("duration", p.fieldPath.get(0));
    } else if (pred2 instanceof JfrPath.ExprPredicate ep) {
      assertTrue(ep.expr instanceof JfrPath.CompExpr);
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(JfrPath.Op.GT, ce.op);
      assertTrue(ce.literal instanceof Number);
    }
  }

  @Test
  void parsesSelectWithSingleField() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | select(startTime)");
    assertEquals(JfrPath.Root.EVENTS, q.root);
    assertEquals(1, q.segments.size());
    assertEquals("jdk.ExecutionSample", q.segments.get(0));
    assertEquals(1, q.pipeline.size());

    var op = q.pipeline.get(0);
    assertTrue(op instanceof JfrPath.SelectOp);
    var selectOp = (JfrPath.SelectOp) op;
    assertEquals(1, selectOp.fieldPaths().size());
    assertEquals(java.util.List.of("startTime"), selectOp.fieldPaths().get(0));
  }

  @Test
  void parsesSelectWithMultipleFields() {
    var q =
        JfrPathParser.parse("events/jdk.ExecutionSample | select(startTime, duration, stackTrace)");
    assertEquals(1, q.pipeline.size());

    var op = q.pipeline.get(0);
    assertTrue(op instanceof JfrPath.SelectOp);
    var selectOp = (JfrPath.SelectOp) op;
    assertEquals(3, selectOp.fieldPaths().size());
    assertEquals(java.util.List.of("startTime"), selectOp.fieldPaths().get(0));
    assertEquals(java.util.List.of("duration"), selectOp.fieldPaths().get(1));
    assertEquals(java.util.List.of("stackTrace"), selectOp.fieldPaths().get(2));
  }

  @Test
  void parsesSelectWithNestedPaths() {
    var q =
        JfrPathParser.parse(
            "events/jdk.ExecutionSample | select(eventThread/javaThreadId, eventThread/name)");
    assertEquals(1, q.pipeline.size());

    var op = q.pipeline.get(0);
    assertTrue(op instanceof JfrPath.SelectOp);
    var selectOp = (JfrPath.SelectOp) op;
    assertEquals(2, selectOp.fieldPaths().size());
    assertEquals(java.util.List.of("eventThread", "javaThreadId"), selectOp.fieldPaths().get(0));
    assertEquals(java.util.List.of("eventThread", "name"), selectOp.fieldPaths().get(1));
  }

  @Test
  void parsesSelectAfterOtherPipelineOps() {
    var q = JfrPathParser.parse("events/jdk.FileRead | groupBy(path) | select(key, value)");
    assertEquals(2, q.pipeline.size());

    assertTrue(q.pipeline.get(0) instanceof JfrPath.GroupByOp);
    assertTrue(q.pipeline.get(1) instanceof JfrPath.SelectOp);

    var selectOp = (JfrPath.SelectOp) q.pipeline.get(1);
    assertEquals(2, selectOp.fieldPaths().size());
    assertEquals(java.util.List.of("key"), selectOp.fieldPaths().get(0));
    assertEquals(java.util.List.of("value"), selectOp.fieldPaths().get(1));
  }

  @Test
  void parsesToMapWithSimpleFields() {
    var q =
        JfrPathParser.parse("events/jdk.ActiveSetting | select(name, value) | toMap(name, value)");
    assertEquals(2, q.pipeline.size());

    var op = q.pipeline.get(1);
    assertTrue(op instanceof JfrPath.ToMapOp);
    var toMapOp = (JfrPath.ToMapOp) op;
    assertEquals(java.util.List.of("name"), toMapOp.keyField);
    assertEquals(java.util.List.of("value"), toMapOp.valueField);
  }

  @Test
  void parsesToMapWithNestedFields() {
    var q = JfrPathParser.parse("events/X | toMap(thread/name, duration)");
    assertEquals(1, q.pipeline.size());

    var op = q.pipeline.get(0);
    assertTrue(op instanceof JfrPath.ToMapOp);
    var toMapOp = (JfrPath.ToMapOp) op;
    assertEquals(java.util.List.of("thread", "name"), toMapOp.keyField);
    assertEquals(java.util.List.of("duration"), toMapOp.valueField);
  }

  @Test
  void toMapRequiresTwoArguments() {
    assertThrows(IllegalArgumentException.class, () -> JfrPathParser.parse("events/X | toMap()"));
    assertThrows(
        IllegalArgumentException.class, () -> JfrPathParser.parse("events/X | toMap(name)"));
  }

  @Test
  void toMapToStringFormat() {
    var q = JfrPathParser.parse("events/X | toMap(name, value)");
    var op = (JfrPath.ToMapOp) q.pipeline.get(0);
    assertEquals("toMap(name, value)", op.toString());
  }

  @Test
  void parsesTimerangeDefault() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | timerange()");
    assertEquals(1, q.pipeline.size());
    assertTrue(q.pipeline.get(0) instanceof JfrPath.TimeRangeOp);
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertNull(op.format);
  }

  @Test
  void parsesTimerangeWithPath() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | timerange(startTime)");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertNull(op.format);
  }

  @Test
  void parsesTimerangeWithFormat() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | timerange(format=\"yyyy-MM-dd\")");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertEquals("yyyy-MM-dd", op.format);
  }

  @Test
  void parsesTimerangeWithPathAndFormat() {
    var q =
        JfrPathParser.parse(
            "events/jdk.ExecutionSample | timerange(startTime, format=\"HH:mm:ss\")");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertEquals("HH:mm:ss", op.format);
  }

  @Test
  void timerangeToStringFormat() {
    var q = JfrPathParser.parse("events/X | timerange(startTime, format=\"yyyy-MM-dd\")");
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals("timerange(startTime, format=yyyy-MM-dd)", op.toString());
  }

  @Test
  void parsesTimerangeWithDuration() {
    var q = JfrPathParser.parse("events/jdk.FileRead | timerange(startTime, duration=duration)");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertEquals(java.util.List.of("duration"), op.durationPath);
    assertNull(op.format);
  }

  @Test
  void parsesTimerangeWithDurationAndFormat() {
    var q =
        JfrPathParser.parse(
            "events/jdk.FileRead | timerange(startTime, duration=duration, format=\"HH:mm:ss\")");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("startTime"), op.valuePath);
    assertEquals(java.util.List.of("duration"), op.durationPath);
    assertEquals("HH:mm:ss", op.format);
  }

  @Test
  void timerangeWithDurationToString() {
    var q = JfrPathParser.parse("events/X | timerange(startTime, duration=dur)");
    var op = (JfrPath.TimeRangeOp) q.pipeline.get(0);
    assertEquals("timerange(startTime, duration=dur)", op.toString());
  }

  @Test
  void parsesGroupBySortByParam() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | groupBy(thread/name, sortBy=value)");
    assertEquals(1, q.pipeline.size());
    var gb = (JfrPath.GroupByOp) q.pipeline.get(0);
    assertEquals("value", gb.sortBy);
  }

  @Test
  void parsesGroupBySortParam() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | groupBy(thread/name, sort=key)");
    assertEquals(1, q.pipeline.size());
    var gb = (JfrPath.GroupByOp) q.pipeline.get(0);
    assertEquals("key", gb.sortBy);
  }

  @Test
  void parsesTopWithNamedParams() {
    var q = JfrPathParser.parse("events/jdk.FileRead | top(10, by=bytes, asc=true)");
    assertEquals(1, q.pipeline.size());
    var top = (JfrPath.TopOp) q.pipeline.get(0);
    assertEquals(10, top.n);
    assertEquals(java.util.List.of("bytes"), top.byPath);
    assertTrue(top.ascending);
  }

  @Test
  void parsesTopWithPositionalFieldAndBareKeyword() {
    var q = JfrPathParser.parse("events/jdk.FileRead | top(5, bytes, desc)");
    assertEquals(1, q.pipeline.size());
    var top = (JfrPath.TopOp) q.pipeline.get(0);
    assertEquals(5, top.n);
    assertEquals(java.util.List.of("bytes"), top.byPath);
    assertFalse(top.ascending);
  }

  @Test
  void parsesTopWithPositionalFieldAsc() {
    var q = JfrPathParser.parse("events/jdk.FileRead | top(5, bytes, asc)");
    var top = (JfrPath.TopOp) q.pipeline.get(0);
    assertEquals(java.util.List.of("bytes"), top.byPath);
    assertTrue(top.ascending);
  }

  @Test
  void parsesSortByMultiField() {
    var q = JfrPathParser.parse("events/jdk.FileRead | sortBy(path asc, bytes desc)");
    assertEquals(1, q.pipeline.size());
    var sort = (JfrPath.SortByOp) q.pipeline.get(0);
    assertEquals(2, sort.fields.size());
    assertEquals("path", sort.fields.get(0).field());
    assertFalse(sort.fields.get(0).descending());
    assertEquals("bytes", sort.fields.get(1).field());
    assertTrue(sort.fields.get(1).descending());
  }

  @Test
  void parsesSortByAliases() {
    // sort alias
    var q1 = JfrPathParser.parse("events/jdk.FileRead | sort(bytes)");
    assertTrue(q1.pipeline.get(0) instanceof JfrPath.SortByOp);

    // orderBy alias
    var q2 = JfrPathParser.parse("events/jdk.FileRead | orderBy(bytes)");
    assertTrue(q2.pipeline.get(0) instanceof JfrPath.SortByOp);

    // order alias
    var q3 = JfrPathParser.parse("events/jdk.FileRead | order(bytes)");
    assertTrue(q3.pipeline.get(0) instanceof JfrPath.SortByOp);
  }

  @Test
  void parsesSortByWithAscParam() {
    var q = JfrPathParser.parse("events/jdk.FileRead | sortBy(bytes, asc=true)");
    var sort = (JfrPath.SortByOp) q.pipeline.get(0);
    assertEquals(1, sort.fields.size());
    assertEquals("bytes", sort.fields.get(0).field());
    assertFalse(sort.fields.get(0).descending());
  }

  @Test
  void parsesSizeUnitKB() {
    var q = JfrPathParser.parse("events/jdk.FileRead[bytes > 10KB]");
    assertEquals(1, q.predicates.size());
    if (q.predicates.get(0) instanceof JfrPath.FieldPredicate p) {
      assertEquals(10L * 1024, ((Number) p.literal).longValue());
    } else if (q.predicates.get(0) instanceof JfrPath.ExprPredicate ep) {
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(10L * 1024, ((Number) ce.literal).longValue());
    }
  }

  private static long literalOf(JfrPath.Query q) {
    var pred = q.predicates.get(0);
    if (pred instanceof JfrPath.FieldPredicate p) {
      return ((Number) p.literal).longValue();
    }
    var ce = (JfrPath.CompExpr) ((JfrPath.ExprPredicate) pred).expr;
    return ((Number) ce.literal).longValue();
  }

  @Test
  void parsesDurationUnitMs() {
    var q = JfrPathParser.parse("events/jdk.GCPhasePause[duration > 10ms]");
    assertEquals(1, q.predicates.size());
    assertEquals(10L * 1_000_000, literalOf(q));
  }

  @Test
  void parsesDurationUnitsNsUsAndS() {
    assertEquals(500L, literalOf(JfrPathParser.parse("events/jdk.FileRead[duration > 500ns]")));
    assertEquals(
        250L * 1_000, literalOf(JfrPathParser.parse("events/jdk.FileRead[duration > 250us]")));
    assertEquals(
        2L * 1_000_000_000, literalOf(JfrPathParser.parse("events/jdk.FileRead[duration > 2s]")));
  }

  @Test
  void durationUnitsAreCaseInsensitive() {
    assertEquals(10L * 1_000_000, literalOf(JfrPathParser.parse("events/x[duration > 10MS]")));
  }

  @Test
  void durationSuffixDoesNotShadowMegabyteSuffix() {
    // "1M" must stay mebibytes; only "1ms" is a duration.
    assertEquals(1L * 1024 * 1024, literalOf(JfrPathParser.parse("events/x[bytes > 1M]")));
    assertEquals(1L * 1_000_000, literalOf(JfrPathParser.parse("events/x[duration > 1ms]")));
  }

  @Test
  void parsesDurationUnitWithDecimal() {
    assertEquals(1_500_000L, literalOf(JfrPathParser.parse("events/x[duration > 1.5ms]")));
  }

  @Test
  void parsesSizeUnitMB() {
    var q = JfrPathParser.parse("events/jdk.FileRead[bytes > 1MB]");
    assertEquals(1, q.predicates.size());
    if (q.predicates.get(0) instanceof JfrPath.FieldPredicate p) {
      assertEquals(1L * 1024 * 1024, ((Number) p.literal).longValue());
    } else if (q.predicates.get(0) instanceof JfrPath.ExprPredicate ep) {
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(1L * 1024 * 1024, ((Number) ce.literal).longValue());
    }
  }

  @Test
  void parsesSizeUnitGB() {
    var q = JfrPathParser.parse("events/jdk.FileRead[bytes > 2GB]");
    assertEquals(1, q.predicates.size());
    if (q.predicates.get(0) instanceof JfrPath.FieldPredicate p) {
      assertEquals(2L * 1024 * 1024 * 1024, ((Number) p.literal).longValue());
    } else if (q.predicates.get(0) instanceof JfrPath.ExprPredicate ep) {
      var ce = (JfrPath.CompExpr) ep.expr;
      assertEquals(2L * 1024 * 1024 * 1024, ((Number) ce.literal).longValue());
    }
  }

  @Test
  void parsesHeadOp() {
    var q = JfrPathParser.parse("events/jdk.FileRead | head(20)");
    assertEquals(1, q.pipeline.size());
    assertInstanceOf(JfrPath.HeadOp.class, q.pipeline.get(0));
    assertEquals(20, ((JfrPath.HeadOp) q.pipeline.get(0)).n);
  }

  @Test
  void parsesTailOp() {
    var q = JfrPathParser.parse("events/jdk.FileRead | tail(5)");
    assertEquals(1, q.pipeline.size());
    assertInstanceOf(JfrPath.TailOp.class, q.pipeline.get(0));
    assertEquals(5, ((JfrPath.TailOp) q.pipeline.get(0)).n);
  }

  @Test
  void parsesFilterOp() {
    var q = JfrPathParser.parse("events/jdk.FileRead | groupBy(path) | filter(count > 100)");
    assertEquals(2, q.pipeline.size());
    assertInstanceOf(JfrPath.FilterOp.class, q.pipeline.get(1));
    var filter = (JfrPath.FilterOp) q.pipeline.get(1);
    assertInstanceOf(JfrPath.ExprPredicate.class, filter.predicate);
    var ep = (JfrPath.ExprPredicate) filter.predicate;
    assertInstanceOf(JfrPath.CompExpr.class, ep.expr);
    var ce = (JfrPath.CompExpr) ep.expr;
    assertEquals(JfrPath.Op.GT, ce.op);
    assertEquals(100L, ((Number) ce.literal).longValue());
  }

  @Test
  void parsesWhereAlias() {
    var q = JfrPathParser.parse("events/jdk.FileRead | where(bytes > 1000)");
    assertEquals(1, q.pipeline.size());
    assertInstanceOf(JfrPath.FilterOp.class, q.pipeline.get(0));
  }

  @Test
  void parsesDistinctOp() {
    var q = JfrPathParser.parse("events/jdk.FileRead | distinct(path)");
    assertEquals(1, q.pipeline.size());
    assertInstanceOf(JfrPath.DistinctOp.class, q.pipeline.get(0));
    assertEquals("path", ((JfrPath.DistinctOp) q.pipeline.get(0)).field);
  }

  @Test
  void parsesUniqueAlias() {
    var q = JfrPathParser.parse("events/jdk.FileRead | unique(path)");
    assertEquals(1, q.pipeline.size());
    assertInstanceOf(JfrPath.DistinctOp.class, q.pipeline.get(0));
    assertEquals("path", ((JfrPath.DistinctOp) q.pipeline.get(0)).field);
  }

  @Test
  void parsesStackProfileNoArgsRequiresParens() {
    assertThrows(
        IllegalArgumentException.class,
        () -> JfrPathParser.parse("events/jdk.ExecutionSample | stackprofile"));
  }

  @Test
  void parsesStackProfileEmptyParens() {
    var q = JfrPathParser.parse("events/jdk.ExecutionSample | stackprofile()");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.StackProfileOp) q.pipeline.get(0);
    assertEquals("top-down", op.direction);
    assertEquals(10, op.buckets);
    assertEquals(1.0, op.minPct, 0.001);
  }

  @Test
  void parsesStackProfileAllParams() {
    var q =
        JfrPathParser.parse(
            "events/jdk.ExecutionSample | stackprofile(direction=bottom-up, buckets=20, minPct=0.5)");
    assertEquals(1, q.pipeline.size());
    var op = (JfrPath.StackProfileOp) q.pipeline.get(0);
    assertEquals("bottom-up", op.direction);
    assertEquals(20, op.buckets);
    assertEquals(0.5, op.minPct, 0.001);
  }

  /** A bare index/slice bracket with no preceding named segment is a parse error, not a segment. */
  @Test
  void rejectsBareIndexBracketWithoutSegment() {
    assertThrows(
        IllegalArgumentException.class, () -> JfrPathParser.parse("events/jdk.FileRead[0]"));
    assertThrows(IllegalArgumentException.class, () -> JfrPathParser.parse("events/(A|B)[0]"));
    assertThrows(
        IllegalArgumentException.class, () -> JfrPathParser.parse("events/jdk.FileRead[f=1][0]"));
    assertThrows(IllegalArgumentException.class, () -> JfrPathParser.parse("chunks[0]"));
  }

  /** Index brackets still attach to the preceding segment, including stacked brackets. */
  @Test
  void parsesIndexBracketsAttachedToSegments() {
    var q = JfrPathParser.parse("events/jdk.FileRead/frames[0]");
    assertTrue(q.segments.get(q.segments.size() - 1).endsWith("[0]"), q.segments.toString());

    var stacked = JfrPathParser.parse("events/jdk.FileRead/frames[0][1]");
    assertTrue(
        stacked.segments.get(stacked.segments.size() - 1).endsWith("[0][1]"),
        stacked.segments.toString());
  }

  /** A quoted groupBy key without ${} interpolation is a constant key — a parse error. */
  @Test
  void rejectsConstantLiteralGroupByKey() {
    assertThrows(
        IllegalArgumentException.class,
        () -> JfrPathParser.parse("events/jdk.FileRead | groupBy(\"path\")"));
    assertThrows(
        IllegalArgumentException.class,
        () -> JfrPathParser.parse("events/jdk.FileRead | groupBy('path')"));
    assertThrows(
        IllegalArgumentException.class,
        () -> JfrPathParser.parse("events/jdk.FileRead | groupBy(3)"));
  }

  /** Template keys and computed-expression keys stay legal; unquoted paths untouched. */
  @Test
  void parsesComputedAndTemplateGroupByKeys() {
    var template =
        JfrPathParser.parse("events/jdk.FileRead | groupBy(\"${frames[0]}#${n}\", agg=count)");
    var templateOp = (JfrPath.GroupByOp) template.pipeline.get(0);
    assertInstanceOf(JfrPath.StringTemplate.class, templateOp.keyExpr);

    var expr = JfrPathParser.parse("events/jdk.ExecutionSample | groupBy(n * 10)");
    var exprOp = (JfrPath.GroupByOp) expr.pipeline.get(0);
    assertInstanceOf(JfrPath.BinExpr.class, exprOp.keyExpr);

    var plain = JfrPathParser.parse("events/jdk.FileRead | groupBy(frames[0])");
    var plainOp = (JfrPath.GroupByOp) plain.pipeline.get(0);
    assertNull(plainOp.keyExpr);
    assertEquals(java.util.List.of("frames[0]"), plainOp.keyPath);
  }
}
